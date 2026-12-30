package practice.iso;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/**
 * The issuer's decision logic: takes a request, returns the response and a
 * one-line reason. It knows nothing about sockets, so it is easy to read.
 *
 * Checks run in the order a real issuer host typically runs them: message
 * format, duplicates, card lookup, card status, expiry, processing code, PIN,
 * international use, then amount, limit and funds.
 *
 * It also follows a few Mastercard Transaction Processing Rules (June 2025),
 * simplified for practice:
 *   - an 0100 above zero must be a preauthorization or a final authorization (Asia/Pacific);
 *   - a preauthorization can be increased (incremental) and completed for less;
 *   - a final authorization must be completed for exactly the authorized amount;
 *   - refunds are authorized online and never answered 51 or 10;
 *   - purchase with cash back (DE 3 = 09) needs a PIN, and 87 approves the purchase only;
 *   - partial approval (10) for purchases, never for cash;
 *   - stand-in advices (0120 / 0121) are always posted: the issuer is liable for what stand-in approved.
 *
 * ATM cash also has daily limits per card: an amount (61) and a count (65).
 *
 * RuPay (NPCI Online Switching Interface Specification v1.20 and the MAC overview v2.2):
 *   - RuPay messages carry a MAC in DE 48 tag 099; a missing or wrong MAC gets 89;
 *   - the network can replace the ZPK or ZAK online (0800, DE 70 = 184 / 185);
 *   - a duplicate reversal gets 98, and a reversal is accepted until 3 cutovers have passed;
 *   - stand-in advices should say why in DE 60 (1001 signed off, 1002 timed out, 1003 small ticket).
 *
 * PIN blocks (DE 52) arrive encrypted under the ZPK, as they do from a real network.
 * Responses leave out the fields RuPay says must not be echoed: DE 14, 18, 22, 25, 35, 45, 52, 55, 61, 63.
 *
 * Visa repeat authorizations (0101) are matched to the original; a repeat of a
 * request already processed gets 94, a repeat of one never received is processed as new.
 *
 * Other Visa rules (VisaNet authorization-only specification, chapter 4), for Visa cards only:
 *   - account verification: DE 4 = 0 with DE 25 = 51 is answered 85, no hold; DE 25 = 51 with an amount is a format error;
 *   - a partial approval (10) carries the original amount in DE 54 (amount type 57);
 *   - every ATM cash withdrawal carries DE 28 (access fee, C/D + 8 digits, zeros if no fee); DE 4 includes the fee;
 *   - a reversal's DE 4 is the authorized amount (the approved amount after a partial approval);
 *   - a partial reversal's DE 95 must be more than zero and less than DE 4;
 *   - a reversal carries no track data (DE 35, 45) and no PIN (DE 52);
 *   - an ATM reversal gives its reason in DE 63 (63.3): 2501-2503 for a full reversal, 2504 for a partial dispense;
 *   - a reversal that matches no original gets 76 (unsolicited reversal), which only VisaNet may send.
 */
final class AuthEngine {

    /** What the host should send back, why, and how long to wait before sending it. */
    record Outcome(ISOMsg response, String reason, long delayMs) {
    }

    private static final DateTimeFormatter YYMM = DateTimeFormatter.ofPattern("yyMM");

    private final CardStore cards;
    private final Path outputDir;
    /** Approved transactions keyed by original MTI + STAN + DE 7, the same values DE 90 carries. */
    private final Map<String, Transaction> approved = new LinkedHashMap<>();
    /** Terminal + STAN + DE 7 of every financial request seen, for duplicate detection. */
    private final Set<String> seen = new HashSet<>();
    /** Stand-in advices already recorded (key: 0120 + STAN + DE 7), so a repeat is not posted twice. */
    private final java.util.Set<String> advices = new java.util.HashSet<>();
    /** Every request and decision since the last cutover; written to the AUTHLOG file. */
    private final List<SchemeFiles.LogRow> log = new ArrayList<>();
    private final Map<LocalDate, Integer> cutoversByDate = new HashMap<>();
    private final Random random = new Random();
    /** This host's ZMK, ZPK and ZAK. */
    private final Keys keys = Keys.practice();
    /** Cutovers since the host started; a settled transaction remembers the one that settled it. */
    private int cutovers;
    /** A RuPay reversal is accepted until this many cutovers have passed since the transaction (RuPay spec 9.2.1). */
    static final int RUPAY_REVERSAL_CUTOVERS = 3;

    /** Billing amount and fee of the request being handled, for the log. */
    private long currentBilled;
    private long currentFee;

    /** Practice maximum cash back per purchase with cash back. Real limits come from RBI circulars and the scheme. */
    static final long MAX_CASHBACK = 2_000_00;

    /** A purchase or withdrawal of exactly this amount is answered late, to simulate a timeout. */
    private long slowAmount = 777_00;
    private long slowDelayMs = 5_000;

    AuthEngine(CardStore cards, Path outputDir) {
        this.cards = cards;
        this.outputDir = outputDir;
    }

    CardStore cards() {
        return cards;
    }

    Keys keys() {
        return keys;
    }

    Path outputDir() {
        return outputDir;
    }

    synchronized void setSlowResponse(long amount, long delayMs) {
        this.slowAmount = amount;
        this.slowDelayMs = delayMs;
    }

    /** Returns null for an MTI this host does not support; the host then sends nothing back. */
    synchronized Outcome handle(ISOMsg req) throws ISOException {
        currentBilled = 0;
        currentFee = 0;
        Outcome out;
        Mac.Check mac = Mac.verify(req, keys.zak());
        if (mac == Mac.Check.MISSING || mac == Mac.Check.INVALID) {
            out = decline(req, "89", "invalid MAC: DE 48 tag 099 is " + (mac == Mac.Check.MISSING ? "missing" : "different from the MAC calculated with this host's ZAK")
                    + "; NPCI would answer the acquirer with 20");
        } else {
            out = dispatch(req);
        }
        if (out != null) {
            Mac.sign(out.response(), keys.zak());
            log.add(SchemeFiles.LogRow.of(req, out, currentBilled, currentFee));
        }
        return out;
    }

    synchronized Outcome reject(ISOMsg req, String code, String reason) throws ISOException {
        Outcome out = decline(req, code, reason);
        log.add(SchemeFiles.LogRow.of(req, out, 0, 0));
        return out;
    }

    private Outcome dispatch(ISOMsg req) throws ISOException {
        switch (req.getMTI()) {
            case "0800":
                return networkManagement(req);
            case "0100":
                return financial(req, false);
            case "0101":
                return repeatAuthorization(req);
            case "0200":
                return financial(req, true);
            case "0220":
                return completion(req);
            case "0120":
            case "0121":
                return standInAdvice(req);
            case "0400":
            case "0420":
                return reversal(req);
            default:
                return null;
        }
    }

    private Outcome networkManagement(ISOMsg req) throws ISOException {
        String code = req.hasField(70) ? req.getString(70) : "";
        switch (code) {
            case "001":
                return new Outcome(respond(req, "00"), "sign-on", 0);
            case "002":
                return new Outcome(respond(req, "00"), "sign-off", 0);
            case "301":
                return new Outcome(respond(req, "00"), "echo test", 0);
            case "201":
                return cutover(req);
            case "184":
                return keyExchange(req, "ZPK");
            case "185":
                return keyExchange(req, "ZAK");
            default:
                return decline(req, "12", "unknown network management code DE 70 = " + code);
        }
    }

    /**
     * Dynamic key exchange from the network (NPCI is the master, the bank the
     * slave): DE 48 = new key encrypted under the ZMK (32 hex) + key check
     * value (6 hex). The host decrypts it, checks the KCV and starts using it.
     * A KCV that does not match means the key was damaged or the ZMKs differ:
     * the host keeps its old key.
     */
    private Outcome keyExchange(ISOMsg req, String kind) throws ISOException {
        String de48 = req.hasField(48) ? req.getString(48) : "";
        if (de48.length() != 38) {
            return decline(req, "30", "key exchange: DE 48 must be the key under the ZMK (32 hex) + check value (6 hex)");
        }
        byte[] key = keys.fromZmk(de48.substring(0, 32));
        String kcv = Keys.kcv(key);
        if (!kcv.equalsIgnoreCase(de48.substring(32))) {
            return decline(req, "63", "key exchange: check value " + de48.substring(32) + " does not match the key received ("
                    + kcv + "); the old " + kind + " stays in use");
        }
        keys.install(kind, key);
        ISOMsg resp = respond(req, "00");
        resp.unset(48);
        return new Outcome(resp, "key exchange: new " + kind + " installed, check value " + kcv
                + (kind.equals("ZPK") ? "; PIN blocks are now decrypted with it" : "; MACs are now calculated with it"), 0);
    }

    /**
     * 0101 repeat authorization (Visa): the acquirer did not get a response and
     * sends the same request again with MTI 0101. If the original was
     * processed, the repeat is not processed twice (94); if the original never
     * arrived, the repeat is handled as a new request. Repeats are not allowed
     * for ATM transactions.
     */
    private Outcome repeatAuthorization(ISOMsg req) throws ISOException {
        if (req.hasField(3) && req.getString(3).startsWith("01")) {
            return decline(req, "12", "repeat (0101) is not allowed for ATM transactions: the acquirer must reverse instead");
        }
        if (req.hasField(41) && req.hasField(11) && req.hasField(7)
                && seen.contains(req.getString(41) + "|" + req.getString(11) + "|" + req.getString(7))) {
            return decline(req, "94", "repeat (0101) of a request already processed: not processed twice");
        }
        Outcome out = financial(req, false);
        return new Outcome(out.response(), "repeat (0101), original never arrived, so handled as new: " + out.reason(), out.delayMs());
    }

    private Outcome financial(ISOMsg req, boolean posts) throws ISOException {
        for (int field : new int[] {2, 3, 4, 7, 11, 41}) {
            if (!req.hasField(field)) {
                return decline(req, "30", "format error: DE " + field + " is missing");
            }
        }
        String dupKey = req.getString(41) + "|" + req.getString(11) + "|" + req.getString(7);
        if (!seen.add(dupKey)) {
            return decline(req, "94", "duplicate: this terminal already sent STAN " + req.getString(11) + " with the same DE 7");
        }

        Card card = cards.find(req.getString(2));
        if (card == null) {
            return decline(req, "14", "no card with this PAN");
        }
        switch (card.status) {
            case LOST:
                return decline(req, "41", "card is reported lost");
            case STOLEN:
                return decline(req, "43", "card is reported stolen");
            case BLOCKED:
                return decline(req, "62", "card is blocked");
            default:
                break;
        }
        if (card.expiry.compareTo(LocalDate.now().format(YYMM)) < 0) {
            return decline(req, "54", "card expired at the end of " + card.expiry + " (YYMM)");
        }
        if (req.hasField(14) && !req.getString(14).equals(card.expiry)) {
            return decline(req, "54", "expiry in DE 14 (" + req.getString(14) + ") does not match the card");
        }

        String type = req.getString(3).substring(0, 2);
        if (!java.util.Set.of("00", "01", "09", "20", "30", "31").contains(type)) {
            return decline(req, "12", "processing code " + type + " is not supported by this host");
        }
        if (type.equals("09") && !posts) {
            return decline(req, "12", "purchase with cash back is sent as an 0200 (single message) on this host");
        }
        if (type.equals("20") && posts) {
            return decline(req, "12", "refunds are sent as an 0100 authorization on this host");
        }

        if (card.wrongPinTries >= 3) {
            return decline(req, "75", "PIN is locked after 3 wrong tries");
        }
        if (req.hasField(52)) {
            String pin = PinBlock.decode(keys.pinBlock(req.getBytes(52), false), card.pan);
            if (!card.pin.equals(pin)) {
                card.wrongPinTries++;
                if (card.wrongPinTries >= 3) {
                    return decline(req, "75", "wrong PIN, 3rd try: PIN is now locked");
                }
                return decline(req, "55", "wrong PIN (try " + card.wrongPinTries + " of 3)");
            }
            card.wrongPinTries = 0;
        } else if (!type.equals("00") && !type.equals("20")) {
            // Refunds need no PIN: an issuer must not decline a refund only because the PIN is missing.
            return decline(req, "55", "this transaction needs a PIN but DE 52 is missing"
                    + (type.equals("09") ? " (cash back always needs a CVM, even for contactless)" : ""));
        }

        // International: a foreign currency in DE 49, or a merchant outside India in DE 19.
        // A DCC transaction is in INR but still cross-border, so it counts too.
        String currency = req.hasField(49) ? req.getString(49) : Iso.INR;
        boolean foreignCurrency = !Iso.INR.equals(currency);
        boolean crossBorder = req.hasField(19) && !Iso.INDIA.equals(req.getString(19));
        boolean dcc = req.hasField(48) && req.getString(48).startsWith("DCC");
        if ((foreignCurrency || crossBorder) && !card.internationalEnabled) {
            return decline(req, "57", "international use is turned off for this card");
        }

        if (type.equals("30") || type.equals("31")) {
            ISOMsg resp = respond(req, "00");
            resp.set(38, authCode());
            resp.set(54, balances(card));
            return new Outcome(resp, "balance inquiry (DE 3 = " + type + ", " + (type.equals("30") ? "Mastercard" : "Visa and most host specs")
                    + " code): available INR " + Iso.inr(card.available()), 0);
        }

        boolean visa = Scheme.fromPan(card.pan) == Scheme.VISA;
        String condition = req.hasField(25) ? req.getString(25) : "";
        if (visa && "51".equals(condition)) {
            return accountVerification(req, card);
        }
        String atmFee = "";
        if (visa && type.equals("01") && "6011".equals(req.hasField(18) ? req.getString(18) : "")) {
            String de28 = req.hasField(28) ? req.getString(28) : "";
            if (!de28.matches("[CD]\\d{8}")) {
                return decline(req, "30", "format error: a Visa ATM withdrawal needs DE 28 (access fee: C or D + 8 digits, zeros when there is no fee)"
                        + (de28.isEmpty() ? "; it is missing" : "; got '" + de28 + "'") + ". VisaNet rejects this with reject code 0308");
            }
            long fee = Long.parseLong(de28.substring(1));
            long requested = Long.parseLong(req.getString(4));
            if (de28.charAt(0) == 'D' && fee >= requested) {
                return decline(req, "13", "DE 28 access fee INR " + Iso.inr(fee) + " is not less than DE 4 INR " + Iso.inr(requested)
                        + ": DE 4 must be the cash plus the fee");
            }
            long cashOut = de28.charAt(0) == 'D' ? requested - fee : requested + fee;
            atmFee = fee == 0 ? "; DE 28 = " + de28 + " (no access fee)"
                    : "; DE 28 = " + de28 + ": the ATM dispenses INR " + Iso.inr(cashOut) + ", DE 4 INR " + Iso.inr(requested)
                            + " includes the access fee of INR " + Iso.inr(fee);
        }

        long amount = Long.parseLong(req.getString(4));
        boolean preauth = !posts && "06".equals(req.hasField(25) ? req.getString(25) : "");
        String flags = req.hasField(60) ? req.getString(60) : "";
        boolean partialSupported = flags.length() >= 1 && flags.charAt(0) == '1';
        boolean finalAuth = flags.length() >= 2 && flags.charAt(1) == '1';

        if (preauth && req.hasField(90)) {
            return incremental(req, card, amount, foreignCurrency || crossBorder);
        }
        if (amount <= 0) {
            return decline(req, "13", "amount must be more than zero");
        }
        if (!posts && !preauth && !finalAuth) {
            return decline(req, "30", "format error: in the Asia/Pacific region an authorization above zero must be a "
                    + "preauthorization (DE 25 = 06) or a final authorization (DE 60 position 2 = 1)");
        }
        if (type.equals("20")) {
            return refund(req, card, amount, foreignCurrency || crossBorder);
        }
        long cashback = 0;
        if (type.equals("09")) {
            if (foreignCurrency || crossBorder) {
                return decline(req, "12", "purchase with cash back is face-to-face and domestic on this host");
            }
            cashback = cashbackAmount(req);
            if (cashback < 0) {
                return decline(req, "30", "format error: purchase with cash back needs the cash amount in DE 54 (amount type 40)");
            }
            if (cashback > amount) {
                return decline(req, "13", "cash back in DE 54 (INR " + Iso.inr(cashback) + ") is more than the total in DE 4");
            }
            if (cashback > MAX_CASHBACK) {
                return decline(req, "61", "cash back INR " + Iso.inr(cashback) + " is over the practice limit of INR "
                        + Iso.inr(MAX_CASHBACK) + " per transaction");
            }
            if (!card.cashbackAllowed) {
                long purchaseOnly = amount - cashback;
                if (purchaseOnly == 0) {
                    return decline(req, "57", "this card cannot get cash at a POS terminal");
                }
                return approvePurchaseOnly(req, card, purchaseOnly, cashback);
            }
        }

        long billed;
        long fee;
        String pricing;
        if (foreignCurrency) {
            Iso.Currency ccy = Iso.currency(currency);
            if (ccy == null) {
                return decline(req, "13", "currency " + currency + " in DE 49 is not supported");
            }
            if (!req.hasField(6) || !req.hasField(10)) {
                return decline(req, "30", "format error: a foreign currency transaction needs DE 6 (billing amount) and DE 10 (conversion rate)");
            }
            billed = Long.parseLong(req.getString(6));
            fee = Iso.percent(billed, Iso.FOREX_MARKUP_BPS);
            pricing = ccy.alpha() + " " + Iso.inr(amount) + " x " + Iso.rateText(req.getString(10)) + " = INR " + Iso.inr(billed)
                    + ", plus forex markup INR " + Iso.inr(fee) + " (" + bpsText(Iso.FOREX_MARKUP_BPS) + ")";
        } else {
            billed = amount;
            fee = crossBorder ? Iso.percent(billed, Iso.CROSS_BORDER_FEE_BPS) : 0;
            pricing = "INR " + Iso.inr(billed) + (crossBorder ? ", plus cross-border fee INR " + Iso.inr(fee) + " ("
                    + bpsText(Iso.CROSS_BORDER_FEE_BPS) + ", INR transaction at a foreign merchant" + (dcc ? ", DCC" : "") + ")" : "");
        }
        long total = billed + fee;
        currentBilled = billed;
        currentFee = fee;

        if (billed > card.perTxnLimit) {
            return decline(req, "61", "INR " + Iso.inr(billed) + " is over the per-transaction limit of INR " + Iso.inr(card.perTxnLimit));
        }
        boolean cash = type.equals("01");
        if (cash) {
            card.rollCashDay(LocalDate.now());
            if (card.cashCountToday >= card.dailyCashCount) {
                return decline(req, "65", "daily ATM withdrawal count reached: " + card.cashCountToday + " of "
                        + card.dailyCashCount + " withdrawals today");
            }
            if (card.cashToday + billed > card.dailyCashLimit) {
                return decline(req, "61", "daily ATM cash limit: INR " + Iso.inr(card.cashToday) + " already withdrawn today, + INR "
                        + Iso.inr(billed) + " would be over the INR " + Iso.inr(card.dailyCashLimit) + " daily limit");
            }
        }
        if (total > card.available() && type.equals("00") && !posts && partialSupported && fee == 0
                && card.available() > 0) {
            return partialApproval(req, card, preauth);
        }
        if (total > card.available()) {
            if (partialSupported && (type.equals("01") || type.equals("09"))) {
                pricing += "; no partial approval: cash must be approved or declined for the full amount";
            }
            return decline(req, "51", "insufficient funds: needs INR " + Iso.inr(total) + " [" + pricing + "], available INR "
                    + Iso.inr(card.available()));
        }

        if (posts) {
            card.ledger -= total;
        } else {
            card.holds += total;
        }
        if (cash) {
            card.cashToday += billed;
            card.cashCountToday++;
            pricing += "; cash today INR " + Iso.inr(card.cashToday) + " in " + card.cashCountToday + " withdrawal(s)" + atmFee;
        }
        String authCode = authCode();
        approved.put(req.getMTI() + req.getString(11) + req.getString(7), new Transaction(req, authCode, posts, billed, fee));

        ISOMsg resp = respond(req, "00");
        resp.set(38, authCode);
        resp.set(54, balances(card));
        String kind = preauth ? "preauthorization approved (estimated amount, clear within 30 days), "
                : type.equals("09") ? "purchase with cash back approved (cash INR " + Iso.inr(cashback) + "), "
                : !posts ? "final authorization approved (must clear for exactly this amount within 4 days in India), " : "";
        String reason = kind + (posts ? "approved, ledger debited" : "approved, hold placed") + " INR " + Iso.inr(total)
                + " [" + pricing + "]; available now INR " + Iso.inr(card.available());
        long delay = amount == slowAmount ? slowDelayMs : 0;
        if (delay > 0) {
            reason += "; replying " + delay + " ms late (timeout test)";
        }
        return new Outcome(resp, reason, delay);
    }

    /** The cash part of a purchase with cash back: the DE 54 entry with amount type 40, or -1 when absent. */
    private static long cashbackAmount(ISOMsg req) {
        String de54 = req.hasField(54) ? req.getString(54) : "";
        for (int i = 0; i + 20 <= de54.length(); i += 20) {
            String entry = de54.substring(i, i + 20);
            if (entry.startsWith("40", 2)) {
                return Long.parseLong(entry.substring(8));
            }
        }
        return -1;
    }

    /**
     * Visa account verification (DE 25 = 51): checks the card is good without
     * taking any money. DE 4 must be zero; the answer is 85 (no reason to
     * decline), with an auth code and no hold.
     */
    private Outcome accountVerification(ISOMsg req, Card card) throws ISOException {
        long amount = Long.parseLong(req.getString(4));
        if (amount != 0) {
            return decline(req, "30", "format error: DE 25 = 51 (verification only) needs DE 4 = 0, got INR " + Iso.inr(amount)
                    + ". VisaNet rejects this with reject code 0018");
        }
        ISOMsg resp = respond(req, "85");
        resp.set(38, authCode());
        return new Outcome(resp, "account verification (DE 25 = 51, DE 4 = 0): card is valid and active, answered 85 "
                + "(no reason to decline); no hold placed, available stays INR " + Iso.inr(card.available()), 0);
    }

    /** 87: the card cannot get cash back, so only the purchase part is approved and posted. DE 4 carries that amount. */
    private Outcome approvePurchaseOnly(ISOMsg req, Card card, long purchaseOnly, long cashback) throws ISOException {
        if (purchaseOnly > card.available()) {
            return decline(req, "51", "insufficient funds even for the purchase part: needs INR " + Iso.inr(purchaseOnly)
                    + ", available INR " + Iso.inr(card.available()));
        }
        card.ledger -= purchaseOnly;
        currentBilled = purchaseOnly;
        String authCode = authCode();
        Transaction txn = new Transaction(req, authCode, true, purchaseOnly, 0);
        txn.txnAmount = purchaseOnly;
        txn.authorized = purchaseOnly;
        approved.put(req.getMTI() + req.getString(11) + req.getString(7), txn);
        ISOMsg resp = respond(req, "87");
        resp.set(4, String.format("%012d", purchaseOnly));
        resp.unset(54);
        resp.set(38, authCode);
        resp.set(54, balances(card));
        return new Outcome(resp, "purchase approved, cash back refused: this card cannot get cash at a POS terminal; posted INR "
                + Iso.inr(purchaseOnly) + " (DE 4 in the response), the merchant must not hand over INR " + Iso.inr(cashback)
                + "; available now INR " + Iso.inr(card.available()), 0);
    }

    /** 10: the terminal supports partial approval, so approve what the card can cover. DE 4 carries the approved amount. */
    private Outcome partialApproval(ISOMsg req, Card card, boolean preauth) throws ISOException {
        long requested = Long.parseLong(req.getString(4));
        long approvedAmount = card.available();
        card.holds += approvedAmount;
        currentBilled = approvedAmount;
        String authCode = authCode();
        Transaction txn = new Transaction(req, authCode, false, approvedAmount, 0);
        txn.txnAmount = approvedAmount;
        txn.authorized = approvedAmount;
        approved.put(req.getMTI() + req.getString(11) + req.getString(7), txn);
        ISOMsg resp = respond(req, "10");
        resp.set(4, String.format("%012d", approvedAmount));
        resp.set(38, authCode);
        boolean visa = Scheme.fromPan(card.pan) == Scheme.VISA;
        // Visa: the original amount goes back in DE 54 with amount type 57
        resp.set(54, balances(card) + (visa ? entry("57", requested) : ""));
        return new Outcome(resp, "partial approval: INR " + Iso.inr(approvedAmount) + " of INR " + Iso.inr(requested)
                + " approved and held (DE 4 in the response); the cardholder pays the remaining INR "
                + Iso.inr(requested - approvedAmount) + " another way" + (preauth ? "" : "; a later reversal may not keep more than the approved amount")
                + (visa ? "; Visa: DE 54 also carries the original amount (amount type 57), and a reversal must send DE 4 = the approved amount" : ""), 0);
    }

    /** Incremental preauthorization: DE 90 points to the original preauthorization; the amount is added to it. */
    private Outcome incremental(ISOMsg req, Card card, long amount, boolean international) throws ISOException {
        String de90 = req.getString(90);
        Transaction txn = de90.length() >= 20 ? approved.get(de90.substring(0, 20)) : null;
        if (txn == null || !txn.preauth || !txn.pan.equals(card.pan)) {
            return decline(req, "25", "incremental preauthorization: DE 90 does not point to an approved preauthorization on this card");
        }
        if (txn.reversed || txn.settled || txn.completed) {
            return decline(req, "12", "incremental preauthorization: the original is already reversed, completed or settled");
        }
        if (international || !Iso.INR.equals(txn.txnCurrency)) {
            return decline(req, "12", "this practice host takes incremental preauthorizations in INR only");
        }
        if (amount < 0) {
            return decline(req, "13", "amount must not be negative");
        }
        if (amount > card.available()) {
            return decline(req, "51", "insufficient funds for the increase: needs INR " + Iso.inr(amount) + ", available INR "
                    + Iso.inr(card.available()));
        }
        card.holds += amount;
        txn.txnAmount += amount;
        txn.authorized += amount;
        txn.billed += amount;
        currentBilled = amount;
        ISOMsg resp = respond(req, "00");
        resp.set(38, txn.authCode);
        resp.set(54, balances(card));
        String reason = amount == 0
                ? "zero-amount incremental preauthorization: total stays INR " + Iso.inr(txn.txnAmount)
                        + ", the 30-day chargeback protection period starts again"
                : "incremental preauthorization: +INR " + Iso.inr(amount) + ", total authorized now INR " + Iso.inr(txn.txnAmount)
                        + "; available now INR " + Iso.inr(card.available());
        return new Outcome(resp, reason, 0);
    }

    /**
     * Refund authorization (0100, DE 3 = 20). Mastercard: the issuer should
     * approve while the account is open, must not answer 51 or 10, and should
     * show it as a pending credit until the clearing record arrives. Here the
     * credit posts at the end-of-day cutover.
     */
    private Outcome refund(ISOMsg req, Card card, long amount, boolean international) throws ISOException {
        if (international) {
            return decline(req, "12", "this practice host takes refunds in INR at Indian merchants only");
        }
        currentBilled = amount;
        String authCode = authCode();
        approved.put(req.getMTI() + req.getString(11) + req.getString(7), new Transaction(req, authCode, false, amount, 0));
        ISOMsg resp = respond(req, "00");
        resp.set(38, authCode);
        resp.set(54, balances(card));
        return new Outcome(resp, "refund approved: INR " + Iso.inr(amount) + " is a pending credit; it posts when the clearing "
                + "record arrives (at the cutover here), so available stays INR " + Iso.inr(card.available())
                + ". Refunds are never answered 51 or 10.", 0);
    }

    /**
     * 0220 completion advice: fixes the final amount of a preauthorization or a
     * final authorization before clearing. DE 90 points to the original.
     */
    private Outcome completion(ISOMsg req) throws ISOException {
        if (!req.hasField(90) || req.getString(90).length() < 20 || !req.hasField(4)) {
            return decline(req, "30", "format error: a completion needs DE 4 (final amount) and DE 90 (original data elements)");
        }
        Transaction txn = approved.get(req.getString(90).substring(0, 20));
        if (txn == null || txn.posted || txn.refund) {
            return decline(req, "25", "no approved preauthorization or final authorization matches DE 90");
        }
        if (txn.reversed || txn.settled || txn.completed) {
            return decline(req, "12", "the original is already reversed, completed or settled");
        }
        if (!Iso.INR.equals(txn.txnCurrency) || txn.fee != 0) {
            return decline(req, "12", "this practice host completes INR domestic transactions only");
        }
        long finalAmount = Long.parseLong(req.getString(4));
        Card card = cards.find(txn.pan);
        if (txn.preauth) {
            if (finalAmount > txn.txnAmount) {
                return decline(req, "13", "completion INR " + Iso.inr(finalAmount) + " is more than the total authorized INR "
                        + Iso.inr(txn.txnAmount) + "; ask for an incremental preauthorization first");
            }
        } else if (finalAmount != txn.txnAmount) {
            return decline(req, "13", "a final authorization must be completed for exactly the authorized amount (INR "
                    + Iso.inr(txn.txnAmount) + "), not INR " + Iso.inr(finalAmount));
        }
        long release = txn.txnAmount - finalAmount;
        card.holds -= release;
        txn.txnAmount = finalAmount;
        txn.authorized = finalAmount;
        txn.billed = finalAmount;
        txn.completed = true;
        currentBilled = finalAmount;
        return new Outcome(respond(req, "00"), "completion: final amount INR " + Iso.inr(finalAmount)
                + (release > 0 ? ", excess hold of INR " + Iso.inr(release) + " released" : ", same as authorized")
                + "; it clears at the cutover; available now INR " + Iso.inr(card.available()), 0);
    }

    /**
     * 0120 / 0121 stand-in advice. The network approved (or declined) this
     * transaction on the issuer's behalf while the issuer was unavailable. The
     * issuer cannot decline an advice: it acknowledges with 0130 and, if the
     * network approved, posts it even when that overdraws the account, because
     * the issuer is liable for stand-in approvals. A repeat (0121) or a
     * duplicate must not be posted twice.
     */
    private Outcome standInAdvice(ISOMsg req) throws ISOException {
        for (int field : new int[] {2, 3, 4, 7, 11, 37, 39}) {
            if (!req.hasField(field)) {
                return decline(req, "30", "format error: a stand-in advice needs DE " + field);
            }
        }
        String why = adviceReason(req);
        String key = "0120" + req.getString(11) + req.getString(7);
        if (!advices.add(key)) {
            return new Outcome(respond(req, "00"), "repeat or duplicate advice (" + req.getMTI()
                    + "): already recorded, acknowledged again, nothing posted twice; " + why, 0);
        }
        String networkCode = req.getString(39);
        if (!"00".equals(networkCode)) {
            return new Outcome(respond(req, "00"), "stand-in declined this transaction with " + networkCode
                    + ": advice acknowledged, nothing to post; " + why, 0);
        }
        Card card = cards.find(req.getString(2));
        if (card == null) {
            return new Outcome(respond(req, "00"), "advice acknowledged, but no card has this PAN: logged as an exception for the back office", 0);
        }
        boolean cash = req.getString(3).startsWith("01");
        long billed = req.hasField(6) ? Long.parseLong(req.getString(6)) : Long.parseLong(req.getString(4));
        if (cash) {
            card.ledger -= billed;
            card.rollCashDay(LocalDate.now());
            card.cashToday += billed;
            card.cashCountToday++;
        } else {
            card.holds += billed;
        }
        currentBilled = billed;
        String authCode = req.hasField(38) ? req.getString(38) : authCode();
        approved.put(key, new Transaction(req, authCode, cash, billed, 0));
        ISOMsg resp = respond(req, "00");
        resp.set(38, authCode);
        resp.set(54, balances(card));
        StringBuilder reason = new StringBuilder("stand-in advice: the network approved INR " + Iso.inr(billed)
                + " (auth code " + authCode + ") while the issuer was unavailable; " + (cash ? "ledger debited" : "hold placed")
                + " because the issuer is liable for stand-in approvals; available now INR " + Iso.inr(card.available()));
        if (card.available() < 0) {
            reason.append("; account overdrawn by INR ").append(Iso.inr(-card.available())).append(": collections or stand-in limit review");
        }
        if (card.status != Card.Status.ACTIVE) {
            reason.append("; card status is ").append(card.status).append(": refer to the fraud team and review the stand-in parameters");
        }
        reason.append("; ").append(why);
        return new Outcome(resp, reason.toString(), 0);
    }

    /** RuPay DE 60 advice reason codes; Mastercard uses 101, 102 and 103 in DE 60 subfield 1. */
    private static final Map<String, String> ADVICE_REASONS = Map.of(
            "1001", "issuer signed off", "1002", "issuer timed out / not responding", "1003", "small ticket STIP",
            "101", "issuer signed out", "102", "issuer timed out", "103", "issuer unavailable");

    /** Explains DE 60 of a stand-in advice. A missing or unknown reason is a compliance exception, but the advice is still posted. */
    private static String adviceReason(ISOMsg req) {
        String code = req.hasField(60) ? req.getString(60) : "";
        String meaning = ADVICE_REASONS.get(code);
        if (meaning == null) {
            return "compliance exception: DE 60 advice reason " + (code.isEmpty() ? "is missing" : code + " is not a stand-in reason")
                    + " (RuPay needs 1001, 1002 or 1003; Mastercard 101, 102 or 103), report it to the network";
        }
        return "advice reason DE 60 = " + code + " (" + meaning + ")";
    }

    /**
     * DE 90 (original data elements) = original MTI (4) + original STAN (6) +
     * original DE 7 (10) + acquirer ID (11) + forwarding ID (11).
     * DE 95 (replacement amounts), when present, holds the amount in the
     * transaction currency that should stay charged; everything above it is
     * released, including the same share of the issuer's fee.
     */
    private Outcome reversal(ISOMsg req) throws ISOException {
        if (!req.hasField(90) || req.getString(90).length() < 20) {
            return decline(req, "30", "format error: DE 90 (original data elements) is missing or short");
        }
        String de90 = req.getString(90);
        boolean visa = req.hasField(2) && Scheme.fromPan(req.getString(2)) == Scheme.VISA;
        if (visa) {
            for (int field : new int[] {35, 45, 52}) {
                if (req.hasField(field)) {
                    return decline(req, "30", "format error: a Visa reversal must not carry DE " + field
                            + (field == 52 ? " (PIN data; VisaNet reject code 0752)" : " (track data; VisaNet reject code 0699)"));
                }
            }
        }
        Transaction txn = approved.get(de90.substring(0, 20));
        if (txn == null) {
            String where = "no approved original matches DE 90 (MTI " + de90.substring(0, 4)
                    + ", STAN " + de90.substring(4, 10) + ", DE 7 " + de90.substring(10, 20) + ")";
            if (visa) {
                return decline(req, "76", "unsolicited reversal: " + where + ". On Visa this is 76, which only VisaNet sends "
                        + "(an issuer must not use it)");
            }
            return decline(req, "25", where);
        }
        String visaNotes = "";
        if (visa && !txn.reversed) {
            Outcome bad = visaReversalEdits(req, txn);
            if (bad != null) {
                return bad;
            }
            visaNotes = visaAtmReason(req, txn);
        }
        if (txn.reversed) {
            if (txn.scheme == Scheme.RUPAY) {
                return decline(req, "98", "duplicate reversal: the original is already reversed, nothing changed (RuPay code 98)");
            }
            return new Outcome(respond(req, "00"), "original is already reversed, nothing changed (duplicate reversal)", 0);
        }
        String late = "";
        if (txn.settled) {
            int since = cutovers - txn.settledAtCutover;
            if (txn.scheme != Scheme.RUPAY || since >= RUPAY_REVERSAL_CUTOVERS) {
                return decline(req, "12", "original was settled at the end-of-day cutover"
                        + (txn.scheme == Scheme.RUPAY ? " and more than " + RUPAY_REVERSAL_CUTOVERS + " cutovers have passed" : "")
                        + "; a reversal is no longer possible, use a refund or a chargeback");
            }
            late = "late reversal: " + (since + 1) + " cutover(s) have passed since the transaction, RuPay allows up to "
                    + RUPAY_REVERSAL_CUTOVERS + "; the adjustment goes into the next NTSL settlement; ";
        }
        long keep = req.hasField(95) ? Long.parseLong(req.getString(95).substring(0, 12)) : 0;
        if (keep > txn.txnAmount) {
            return decline(req, "13", "replacement amount in DE 95 is more than the original amount");
        }

        Card card = cards.find(txn.pan);
        if (txn.refund) {
            txn.txnAmount = keep;
            txn.billed = keep;
            txn.reversed = keep == 0;
            return new Outcome(respond(req, "00"), (keep == 0 ? "refund reversed: the pending credit is cancelled"
                    : "refund reduced to INR " + Iso.inr(keep)) + "; balances do not change because the credit had not posted", 0);
        }
        long before = txn.total();
        long newBilled = scale(txn.billed, keep, txn.txnAmount);
        long newFee = scale(txn.fee, keep, txn.txnAmount);
        long release = before - (newBilled + newFee);
        if (txn.posted) {
            card.ledger += release;
        } else {
            card.holds -= release;
        }
        if (txn.posted && "6011".equals(txn.mcc) && txn.approvedAt.toLocalDate().equals(card.cashDay)) {
            card.cashToday -= txn.billed - newBilled; // the reversed cash no longer counts towards today's limit
            if (keep == 0) {
                card.cashCountToday--;
            }
        }
        txn.txnAmount = keep;
        txn.billed = newBilled;
        txn.fee = newFee;
        txn.reversed = keep == 0;
        String reason = late + (keep == 0 ? "full reversal" : "partial reversal, " + Iso.inr(keep) + " in the transaction currency stays charged")
                + "; " + (txn.posted ? "credited back" : "hold released") + " INR " + Iso.inr(release)
                + "; available now INR " + Iso.inr(card.available()) + visaNotes;
        return new Outcome(respond(req, "00"), reason, 0);
    }

    /**
     * Visa reversal edits: DE 4 must be the authorized amount (the approved
     * amount after a partial approval), and a partial reversal's DE 95 must be
     * more than zero and less than DE 4. VisaNet rejects these with reject code
     * 0115; this host answers 30 (format error) so the test sees it.
     */
    private Outcome visaReversalEdits(ISOMsg req, Transaction txn) throws ISOException {
        if (!req.hasField(4)) {
            return decline(req, "30", "format error: a Visa reversal needs DE 4");
        }
        long de4 = Long.parseLong(req.getString(4));
        if (de4 != txn.authorized) {
            return decline(req, "30", "format error: a Visa reversal must carry DE 4 = the authorized amount INR " + Iso.inr(txn.authorized)
                    + ", not INR " + Iso.inr(de4) + (txn.authorized < de4 ? " (after a partial approval, send the approved amount, not the requested one)" : ""));
        }
        if ("6011".equals(txn.mcc) && req.hasField(63) && !VISA_ATM_REVERSAL_REASONS.containsKey(req.getString(63))) {
            return decline(req, "30", "format error: Visa ATM reversal reason DE 63 = " + req.getString(63)
                    + " is not one of 2501-2504 (VisaNet reject code 0114)");
        }
        if (req.hasField(95)) {
            long keep = Long.parseLong(req.getString(95).substring(0, 12));
            if (keep == 0 || keep == de4) {
                return decline(req, "30", "format error: in a Visa partial reversal DE 95 must be more than zero and less than DE 4 (got INR "
                        + Iso.inr(keep) + "); for a full reversal leave DE 95 out. VisaNet reject code 0115");
            }
        }
        return null;
    }

    /** Visa ATM reversal reasons in DE 63 (field 63.3). */
    private static final Map<String, String> VISA_ATM_REVERSAL_REASONS = Map.of(
            "2501", "transaction voided by customer", "2502", "transaction not completed",
            "2503", "no confirmation from the point of service", "2504", "partial dispense (misdispense)");

    /** Explains DE 63 of a Visa ATM reversal; not an error when missing, because VisaNet then sends 2501 to the issuer. */
    private static String visaAtmReason(ISOMsg req, Transaction txn) {
        if (!"6011".equals(txn.mcc)) {
            return "";
        }
        boolean partial = req.hasField(95);
        String code = req.hasField(63) ? req.getString(63) : "";
        String meaning = VISA_ATM_REVERSAL_REASONS.get(code);
        if (code.isEmpty()) {
            return "; Visa ATM reversal with no reason in DE 63: VisaNet would send the issuer 2501";
        }
        if (partial != "2504".equals(code)) {
            return "; Visa ATM reversal reason DE 63 = " + code + " (" + meaning + ") does not fit a "
                    + (partial ? "partial reversal: use 2504" : "full reversal: use 2501, 2502 or 2503");
        }
        return "; Visa ATM reversal reason DE 63 = " + code + " (" + meaning + ")";
    }

    /**
     * End-of-day cutover (0800, DE 70 = 201): closes the business day and
     * writes the authorization log plus a clearing file and a settlement
     * report for each scheme. Transactions in those files are settled, so
     * they can no longer be reversed.
     */
    private Outcome cutover(ISOMsg req) throws ISOException {
        LocalDate date = LocalDate.now();
        cutovers++;
        int sequence = cutoversByDate.merge(date, 1, Integer::sum);
        List<Transaction> open = new ArrayList<>();
        for (Transaction t : approved.values()) {
            if (!t.settled && !t.reversed && t.txnAmount > 0 && !(t.preauth && !t.completed)) {
                open.add(t); // an open preauthorization waits for its completion
            }
        }
        List<Path> files;
        try {
            files = SchemeFiles.write(outputDir, date, sequence, open, log);
        } catch (IOException e) {
            return decline(req, "96", "could not write the end-of-day files: " + e.getMessage());
        }
        for (Transaction t : open) {
            t.settled = true;
            t.settledAtCutover = cutovers;
            if (t.refund) {
                cards.find(t.pan).ledger += t.billed; // the refund's clearing record has arrived: post the credit
            }
        }
        log.clear();
        StringBuilder reason = new StringBuilder("end-of-day cutover: business date " + date + " closed, "
                + open.size() + " transactions settled, files written to " + outputDir.toAbsolutePath() + ":");
        files.forEach(f -> reason.append("\n        ").append(f.getFileName()));
        return new Outcome(respond(req, "00"), reason.toString(), 0);
    }

    private Outcome decline(ISOMsg req, String code, String reason) throws ISOException {
        return new Outcome(respond(req, code), reason, 0);
    }

    /** Builds the response from the request: response MTI, sensitive fields removed, DE 39 set. */
    private static ISOMsg respond(ISOMsg req, String code) throws ISOException {
        ISOMsg resp = (ISOMsg) req.clone();
        resp.setMTI(Iso.responseMti(req.getMTI()));
        resp.unset(new int[] {14, 18, 22, 25, 35, 45, 52, 55, 61, 63});
        resp.set(39, code);
        return resp;
    }

    /**
     * DE 54 additional amounts, one 20-character entry per balance:
     * account type (2) + amount type (2: 01 ledger, 02 available) + currency (3) + C/D + amount (12).
     */
    private static String balances(Card card) {
        return entry("01", card.ledger) + entry("02", card.available());
    }

    private static String entry(String amountType, long amount) {
        return String.format("00%s%s%s%012d", amountType, Iso.INR, amount < 0 ? "D" : "C", Math.abs(amount));
    }

    /** value x part / whole, rounding half up. */
    private static long scale(long value, long part, long whole) {
        if (whole == 0) {
            return 0;
        }
        return BigDecimal.valueOf(value).multiply(BigDecimal.valueOf(part))
                .divide(BigDecimal.valueOf(whole), 0, RoundingMode.HALF_UP).longValueExact();
    }

    private static String bpsText(int bps) {
        return BigDecimal.valueOf(bps).movePointLeft(2).stripTrailingZeros().toPlainString() + "%";
    }

    private String authCode() {
        return String.format("%06d", random.nextInt(1_000_000));
    }
}
