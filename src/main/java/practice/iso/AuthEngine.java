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
        Outcome out = dispatch(req);
        if (out != null) {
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
            default:
                return decline(req, "12", "unknown network management code DE 70 = " + code);
        }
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
            String pin = PinBlock.decode(req.getBytes(52), card.pan);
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
            pricing += "; cash today INR " + Iso.inr(card.cashToday) + " in " + card.cashCountToday + " withdrawal(s)";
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
        approved.put(req.getMTI() + req.getString(11) + req.getString(7), txn);
        ISOMsg resp = respond(req, "10");
        resp.set(4, String.format("%012d", approvedAmount));
        resp.set(38, authCode);
        resp.set(54, balances(card));
        return new Outcome(resp, "partial approval: INR " + Iso.inr(approvedAmount) + " of INR " + Iso.inr(requested)
                + " approved and held (DE 4 in the response); the cardholder pays the remaining INR "
                + Iso.inr(requested - approvedAmount) + " another way" + (preauth ? "" : "; a later reversal may not keep more than the approved amount"), 0);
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
        String key = "0120" + req.getString(11) + req.getString(7);
        if (!advices.add(key)) {
            return new Outcome(respond(req, "00"), "repeat or duplicate advice (" + req.getMTI()
                    + "): already recorded, acknowledged again, nothing posted twice", 0);
        }
        String networkCode = req.getString(39);
        if (!"00".equals(networkCode)) {
            return new Outcome(respond(req, "00"), "stand-in declined this transaction with " + networkCode
                    + ": advice acknowledged, nothing to post", 0);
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
        return new Outcome(resp, reason.toString(), 0);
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
        Transaction txn = approved.get(de90.substring(0, 20));
        if (txn == null) {
            return decline(req, "25", "no approved original matches DE 90 (MTI " + de90.substring(0, 4)
                    + ", STAN " + de90.substring(4, 10) + ", DE 7 " + de90.substring(10, 20) + ")");
        }
        if (txn.reversed) {
            return new Outcome(respond(req, "00"), "original is already reversed, nothing changed (duplicate reversal)", 0);
        }
        if (txn.settled) {
            return decline(req, "12", "original was settled at the end-of-day cutover; a reversal is no longer possible, use a refund or a chargeback");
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
        String reason = (keep == 0 ? "full reversal" : "partial reversal, " + Iso.inr(keep) + " in the transaction currency stays charged")
                + "; " + (txn.posted ? "credited back" : "hold released") + " INR " + Iso.inr(release)
                + "; available now INR " + Iso.inr(card.available());
        return new Outcome(respond(req, "00"), reason, 0);
    }

    /**
     * End-of-day cutover (0800, DE 70 = 201): closes the business day and
     * writes the authorization log plus a clearing file and a settlement
     * report for each scheme. Transactions in those files are settled, so
     * they can no longer be reversed.
     */
    private Outcome cutover(ISOMsg req) throws ISOException {
        LocalDate date = LocalDate.now();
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
        resp.setResponseMTI();
        resp.unset(new int[] {14, 35, 52, 55});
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
