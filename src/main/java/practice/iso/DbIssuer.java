package practice.iso;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Random;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

import practice.iso.AuthEngine.Outcome;

/**
 * The issuer for the Mastercard-style flow. Cards, accounts, limits, holds and
 * every decision live in the database, so they survive a restart and can be
 * checked with SQL.
 *
 * Each message is one database transaction. The account row is locked while a
 * decision is made, so two requests can never spend the same money.
 */
final class DbIssuer implements Issuer {

    private static final DateTimeFormatter YYMM = DateTimeFormatter.ofPattern("yyMM");

    /** A decision before it becomes a response: DE 39, the reason, and what to record. */
    private static final class Decision {
        String code;
        String reason;
        Db.Row card;
        long billed;
        long fee;
        String cvc2Result;
        boolean balanceInquiry;
        /** The card's cryptogram once it has been checked, or null. */
        String arqc;

        Decision with(String code, String reason) {
            this.code = code;
            this.reason = reason;
            return this;
        }
    }

    /** Above this a contactless tap needs a PIN. */
    static final long NO_PIN_LIMIT = 5_000_00;

    private final Db db;
    private final Random random = new Random();

    /** A purchase of exactly this amount is answered late, so the network has to stand in. */
    private long slowAmount = 777_00;
    private long slowDelayMs = 9_000;

    DbIssuer(Db db) {
        this.db = db;
    }

    synchronized void setSlowResponse(long amount, long delayMs) {
        this.slowAmount = amount;
        this.slowDelayMs = delayMs;
    }

    @Override
    public synchronized Outcome reject(ISOMsg req, String code, String reason) throws ISOException {
        return new Outcome(AuthEngine.respond(req, code), reason, 0);
    }

    @Override
    public synchronized Outcome handle(ISOMsg req) throws ISOException {
        try {
            db.ready();
            Outcome out = McMessages.isRefund(req) ? refund(req) : McMessages.isFollowUp(req) ? followUp(req) : switch (req.getMTI()) {
                case "0800" -> networkManagement(req);
                case "0100", "0200" -> financial(req);
                case "0120", "0220" -> advice(req);
                case "0400", "0420" -> reversal(req);
                default -> null;
            };
            db.commit();
            return out;
        } catch (SQLException e) {
            db.rollback();
            return reject(req, "96", "database problem: " + e.getMessage().trim());
        } catch (RuntimeException e) { // a field we needed was missing or not a number
            db.rollback();
            return reject(req, "30", "format error: " + e);
        }
    }

    private Outcome networkManagement(ISOMsg req) throws ISOException {
        String code = req.hasField(70) ? req.getString(70) : "";
        return switch (code) {
            case "001" -> reject(req, "00", "sign-on");
            case "002" -> reject(req, "00", "sign-off");
            case "301" -> reject(req, "00", "echo test");
            default -> reject(req, "12", "unknown network management code DE 70 = " + code);
        };
    }

    // ---------------------------------------------------------------- 0100 / 0200

    private Outcome financial(ISOMsg req) throws ISOException, SQLException {
        for (int field : new int[] {2, 3, 4, 7, 11, 41, 49}) {
            if (!req.hasField(field)) {
                return reject(req, "30", "format error: DE " + field + " is missing");
            }
        }
        if (networkRef(req) == null) {
            return reject(req, "30", "format error: the network reference is missing");
        }
        Decision d = decide(req);
        String authCode = "00".equals(d.code) ? String.format("%06d", random.nextInt(1_000_000)) : null;
        String status = !"00".equals(d.code) ? "DECLINED" : d.balanceInquiry ? "INQUIRY" : "APPROVED";
        long authId = record(req, req.getMTI(), d, authCode, "ISSUER", status);

        ISOMsg resp = AuthEngine.respond(req, d.code);
        if (d.cvc2Result != null) {
            Ecom.setResult(resp, d.cvc2Result);
        }
        if (d.arqc != null) {
            resp.set(55, Emv.answer(d.arqc, d.code));
        }
        if (!"00".equals(d.code)) {
            return new Outcome(resp, d.reason, 0);
        }

        if (!d.balanceInquiry) {
            place(authId, d.card.num("account_id"), d.billed + d.fee, req.getMTI().startsWith("02"));
        }
        long available = available(d.card.num("account_id"));
        resp.set(38, authCode);
        resp.set(54, balances(d.card.num("account_id")));
        long delay = Long.parseLong(req.getString(4)) == slowAmount ? slowDelayMs : 0;
        return new Outcome(resp, d.reason + "; available now INR " + Iso.inr(available)
                + (delay > 0 ? "; replying " + delay + " ms late (timeout test)" : ""), delay);
    }

    private Decision decide(ISOMsg req) throws SQLException, ISOException {
        Decision d = new Decision();
        Channel channel = Channel.of(req);
        if (findOriginal(req.getMTI(), req.getString(11), req.getString(7), req.getString(41)) != null) {
            return d.with("94", "duplicate: STAN " + req.getString(11) + " with the same DE 7 was already handled");
        }

        String pan = req.getString(2);
        Db.Row card = db.first("SELECT * FROM card WHERE pan = ? FOR UPDATE", pan);
        if (card == null) {
            return d.with("14", "no card with this PAN");
        }
        d.card = card;
        Decision chip = req.hasField(55) ? checkChip(req, d, card) : null;
        if (chip != null) {
            return chip;
        }
        switch (card.str("status")) {
            case "LOST":
                return d.with("41", "card is reported lost");
            case "STOLEN":
                return d.with("43", "card is reported stolen");
            case "BLOCKED":
                return d.with("62", "card is blocked");
            default:
                break;
        }
        String expiry = card.str("expiry_yymm");
        if (expiry.compareTo(LocalDate.now().format(YYMM)) < 0) {
            return d.with("54", "card expired at the end of " + expiry + " (YYMM)");
        }
        if (req.hasField(14) && !req.getString(14).equals(expiry)) {
            return d.with("54", "expiry in DE 14 does not match the card");
        }

        String type = req.getString(3).substring(0, 2);
        if (!type.equals("00") && !type.equals("01") && !type.equals("31")) {
            return d.with("12", "processing code " + type + " is not supported yet");
        }
        Db.Row limit = db.first("SELECT * FROM card_limit WHERE card_id = ? AND channel = ?", card.num("card_id"), channel.name());
        if (limit == null || !limit.yes("enabled")) {
            return d.with("57", channel + " use is turned off for this card");
        }

        if (Emv.isMagstripeTap(req)) {
            return d.with("57", "magnetic stripe data from a contactless card is not accepted: it has no cryptogram and is easy to copy");
        }

        Decision security = channel == Channel.ECOM ? checkEcom(req, d, card) : checkPin(req, d, card, channel);
        if (security != null) {
            return security;
        }

        String currency = req.getString(49);
        boolean foreignCurrency = !Iso.INR.equals(currency);
        boolean crossBorder = req.hasField(19) && !Iso.INDIA.equals(req.getString(19));
        if ((foreignCurrency || crossBorder) && !card.yes("intl_enabled")) {
            return d.with("57", "international use is turned off for this card");
        }

        db.first("SELECT account_id FROM account WHERE account_id = ? FOR UPDATE", card.num("account_id"));
        if (type.equals("31")) {
            d.balanceInquiry = true;
            return d.with("00", "balance inquiry");
        }

        long amount = Long.parseLong(req.getString(4));
        if (amount <= 0) {
            return d.with("13", "amount must be more than zero");
        }
        if (foreignCurrency && (!req.hasField(6) || !req.hasField(10))) {
            return d.with("30", "format error: a foreign currency transaction needs DE 6 and DE 10 from the network");
        }
        price(req, d, amount, foreignCurrency, crossBorder);
        if (d.billed > limit.minor("per_txn_limit")) {
            return d.with("61", "INR " + Iso.inr(d.billed) + " is over the " + channel + " per-transaction limit of INR "
                    + Iso.inr(limit.minor("per_txn_limit")));
        }
        if (d.arqc != null && !req.hasField(52) && d.billed > NO_PIN_LIMIT) {
            return d.with("61", "INR " + Iso.inr(d.billed) + " is over the INR " + Iso.inr(NO_PIN_LIMIT) + " limit for a tap without a PIN");
        }
        long usedToday = db.first("SELECT COALESCE(SUM(a.billing_amount), 0) AS used FROM auth_txn a WHERE a.card_id = ?"
                + " AND a.channel = ? AND a.business_date = ? AND a.status = 'APPROVED' AND a.mti IN ('0100', '0200') AND a.processing_code NOT LIKE '20%'"
                + " AND a.recorded_at >= (SELECT COALESCE(c.limits_reset_at, a.recorded_at) FROM card c WHERE c.card_id = a.card_id)",
                card.num("card_id"), channel.name(), LocalDate.now()).minor("used");
        if (usedToday + d.billed > limit.minor("daily_limit")) {
            return d.with("61", "over the " + channel + " daily limit of INR " + Iso.inr(limit.minor("daily_limit"))
                    + " (already used INR " + Iso.inr(usedToday) + ")");
        }
        long available = available(card.num("account_id"));
        if (d.billed + d.fee > available) {
            return d.with("51", "insufficient funds: needs INR " + Iso.inr(d.billed + d.fee) + ", available INR " + Iso.inr(available));
        }
        return d.with("00", channel + (req.getMTI().startsWith("02") ? " approved, ledger debited INR " : " approved, hold placed INR ")
                + Iso.inr(d.billed + d.fee) + (d.fee > 0 ? " (includes fee INR " + Iso.inr(d.fee) + ")" : ""));
    }

    /** POS may be PIN or contactless without PIN; ATM always needs a PIN. Returns null when the check passes. */
    private Decision checkPin(ISOMsg req, Decision d, Db.Row card, Channel channel)
            throws SQLException, ISOException {
        long tries = card.num("wrong_pin_tries");
        if (tries >= 3) {
            return d.with("75", "PIN is locked after 3 wrong tries");
        }
        if (!req.hasField(52)) {
            return channel == Channel.ATM ? d.with("55", "ATM transactions need a PIN but DE 52 is missing") : null;
        }
        String pan = card.str("pan");
        if (!PracticeHsm.pinVerifier(pan, PinBlock.decode(req.getBytes(52), pan)).equals(card.str("pin_verifier"))) {
            tries++;
            db.update("UPDATE card SET wrong_pin_tries = ? WHERE card_id = ?", tries, card.num("card_id"));
            return tries >= 3 ? d.with("75", "wrong PIN, 3rd try: PIN is now locked") : d.with("55", "wrong PIN (try " + tries + " of 3)");
        }
        db.update("UPDATE card SET wrong_pin_tries = 0 WHERE card_id = ?", card.num("card_id"));
        return null;
    }

    /** The card's cryptogram proves the card is real and nobody changed the transaction. The counter stops it being used twice. */
    private Decision checkChip(ISOMsg req, Decision d, Db.Row card) throws SQLException {
        Map<String, String> tags = Emv.decode(req.getString(55));
        String missing = Emv.missing(tags);
        if (missing != null) {
            return d.with("30", "format error: tag " + missing + " is missing from DE 55");
        }
        Scheme scheme = Scheme.fromPan(req.getString(2));
        String version = Emv.version(scheme, tags);
        if (!Emv.knows(scheme, version)) {
            return d.with("63", "cryptogram version " + version + " in tag 9F10 is not known, so the cryptogram cannot be checked");
        }
        if (!Emv.cryptogram(req, tags).equals(tags.get(Emv.CRYPTOGRAM))) {
            return d.with("63", "the chip cryptogram is not valid for this card and transaction");
        }
        if (!tags.get("9F02").equals(req.getString(4)) || !tags.get("5F2A").equals("0" + req.getString(49))) {
            return d.with("63", "the amount or currency is not the one the card approved in DE 55");
        }
        long counter = Long.parseLong(tags.get(Emv.COUNTER), 16);
        Db.Row seen = db.first("SELECT last_atc FROM card_chip WHERE card_id = ?", card.num("card_id"));
        if (seen != null && counter <= seen.num("last_atc")) {
            return d.with("63", "chip counter " + counter + " was already used (last seen " + seen.num("last_atc") + "): possible replay");
        }
        if (seen == null) {
            db.insert("card_chip", null, "card_id", card.num("card_id"), "last_atc", counter, "seen_at", LocalDateTime.now());
        } else {
            db.update("UPDATE card_chip SET last_atc = ?, seen_at = ? WHERE card_id = ?", counter, LocalDateTime.now(), card.num("card_id"));
        }
        d.arqc = tags.get(Emv.CRYPTOGRAM);
        return null;
    }

    /** ECOM has no chip or PIN, so CVC2 and 3-D Secure take their place. */
    private Decision checkEcom(ISOMsg req, Decision d, Db.Row card) throws SQLException {
        String entry = req.getString(22).substring(0, 2);
        if (entry.equals(Channel.STORED_CARD)) {
            return hasMandate(req, card) ? null : d.with("05", "recurring payment, but the customer never authenticated a first payment to this merchant");
        }
        String cvc2 = Ecom.securityCode(req);
        if (cvc2 == null) {
            return d.with("30", "format error: ECOM needs the card security code");
        }
        d.cvc2Result = cvc2.equals(PracticeHsm.cvc2(card.str("pan"), card.str("expiry_yymm"))) ? "M" : "N";
        if ("N".equals(d.cvc2Result)) {
            return d.with(Scheme.fromPan(card.str("pan")) == Scheme.VISA ? "N7" : "05", "card security code does not match");
        }
        if (entry.equals(Channel.MAIL_PHONE)) {
            boolean domestic = !req.hasField(19) || Iso.INDIA.equals(req.getString(19));
            return domestic ? d.with("05", "mail or phone order in India without a second factor") : null;
        }
        if (!Ecom.authenticated(req)) {
            return d.with("05", "customer was not authenticated with 3-D Secure");
        }
        String expected = PracticeHsm.aav(card.str("pan"), req.getString(42), req.getString(4), req.getString(49));
        return expected.equals(Ecom.proof(req)) ? null
                : d.with("63", "3-D Secure proof is not valid for this card, merchant and amount");
    }

    /** A subscription starts with a payment the customer approved with 3-D Secure. Later ones lean on it. */
    private boolean hasMandate(ISOMsg req, Db.Row card) throws SQLException {
        return db.first("SELECT a.auth_id FROM auth_txn a WHERE a.card_id = ? AND a.merchant_name = ? AND a.status = 'APPROVED' AND a.mti = '0100'"
                + " AND a.pos_entry_mode LIKE '81%' AND a.recorded_at >= (SELECT COALESCE(c.limits_reset_at, a.recorded_at) FROM card c WHERE c.card_id = a.card_id)",
                card.num("card_id"), req.hasField(43) ? req.getString(43).replaceAll(" +", " ").trim() : "") != null;
    }

    /** Works out the INR billing amount and the issuer's fee. */
    private void price(ISOMsg req, Decision d, long amount, boolean foreignCurrency, boolean crossBorder) throws SQLException {
        d.billed = foreignCurrency ? Long.parseLong(req.getString(6)) : amount;
        String rule = foreignCurrency ? "FOREX_MARKUP" : crossBorder ? "CROSS_BORDER" : null;
        d.fee = rule == null ? 0
                : Iso.percent(d.billed, (int) db.first("SELECT bps FROM fee_rule WHERE fee_code = ?", rule).num("bps"));
    }

    // ---------------------------------------------------------------- 0120 / 0220 stand-in advice

    /**
     * The network decided while this issuer was down or slow. The merchant has
     * already been told, so the issuer cannot refuse: it brings its own books
     * into line, even when the account goes short.
     */
    private Outcome advice(ISOMsg req) throws ISOException, SQLException {
        String originalMti = req.getMTI().substring(0, 2) + "00";
        boolean approved = "00".equals(req.getString(39));
        String authCode = req.hasField(38) ? req.getString(38) : null;
        Db.Row existing = findOriginal(originalMti, req.getString(11), req.getString(7), req.getString(41));
        String reason;
        if (existing != null && "STIP".equals(existing.str("responded_by"))) {
            reason = "advice already processed, nothing changed";
        } else if (existing != null && "APPROVED".equals(existing.str("status"))) {
            if (approved) {
                reason = "matches our own late approval; hold kept once, auth code replaced with the network's";
            } else {
                release(existing, 0);
                reason = "network declined what we approved late; hold released";
            }
            db.update("UPDATE auth_txn SET responded_by = 'STIP', auth_code = ?, response_code = ?, status = ?, reason = ? WHERE auth_id = ?",
                    authCode, req.getString(39), approved ? "APPROVED" : "DECLINED", "stand-in: " + reason, existing.num("auth_id"));
        } else {
            Decision d = new Decision().with(req.getString(39), "stand-in " + (approved ? "approval" : "decline") + " by the network");
            d.card = db.first("SELECT * FROM card WHERE pan = ? FOR UPDATE", req.getString(2));
            if (approved) {
                boolean foreignCurrency = !Iso.INR.equals(req.getString(49));
                price(req, d, Long.parseLong(req.getString(4)), foreignCurrency,
                        req.hasField(19) && !Iso.INDIA.equals(req.getString(19)));
            }
            if (existing != null) { // we declined it, but the network had already approved
                db.update("UPDATE auth_txn SET status = 'REPLACED' WHERE auth_id = ?", existing.num("auth_id"));
            }
            long authId = record(req, originalMti, d, authCode, "STIP", approved ? "APPROVED" : "DECLINED");
            if (approved && d.card != null) {
                place(authId, d.card.num("account_id"), d.billed + d.fee, false);
                reason = "stand-in approval recorded, hold placed INR " + Iso.inr(d.billed + d.fee)
                        + "; available now INR " + Iso.inr(available(d.card.num("account_id")));
            } else {
                reason = approved ? "stand-in approval for a card we do not know: needs investigation" : "stand-in decline recorded";
            }
        }
        return new Outcome(AuthEngine.respond(req, "00"), reason, 0);
    }

    // ---------------------------------------------------------------- 0400 / 0420

    private Outcome reversal(ISOMsg req) throws ISOException, SQLException {
        if (!req.hasField(90) || req.getString(90).length() < 20) {
            return reject(req, "30", "format error: DE 90 (original data elements) is missing or short");
        }
        String de90 = req.getString(90);
        Db.Row original = findOriginal(de90.substring(0, 4), de90.substring(4, 10), de90.substring(10, 20), req.getString(41));
        Decision d = new Decision();
        if (original == null || !("APPROVED".equals(original.str("status")) || "REVERSED".equals(original.str("status")))) {
            d.with("25", "no approved original matches DE 90");
        } else if ("REVERSED".equals(original.str("status"))) {
            d.with("00", "original is already reversed, nothing changed");
        } else {
            long remaining = original.minor("txn_amount") - original.minor("reversed_amount");
            long keep = req.hasField(95) ? Long.parseLong(req.getString(95).substring(0, 12)) : 0;
            if (keep > remaining) {
                d.with("13", "replacement amount in DE 95 is more than the amount still charged");
            } else {
                boolean refund = original.str("processing_code").startsWith("20"); // its approval moved no money
                long released = refund ? 0 : release(original, keep);
                db.update("UPDATE auth_txn SET reversed_amount = ?, status = ? WHERE auth_id = ?",
                        Db.amount(original.minor("txn_amount") - keep), keep == 0 ? "REVERSED" : "APPROVED", original.num("auth_id"));
                d.with("00", refund ? "refund cancelled, there will be no credit" : (keep == 0 ? "full" : "partial") + " reversal, INR " + Iso.inr(released) + " given back");
            }
        }
        long id = record(req, req.getMTI(), d, null, "ISSUER", "00".equals(d.code) ? "ACCEPTED" : "DECLINED");
        if (original != null) {
            db.update("UPDATE auth_txn SET reversal_of = ? WHERE auth_id = ?", original.num("auth_id"), id);
        }
        return new Outcome(AuthEngine.respond(req, d.code), d.reason, 0);
    }

    /**
     * Money coming back is accepted even when the card is blocked or expired.
     * The approval moves nothing yet: the credit is posted when the merchant's
     * record arrives in clearing, just as a purchase is.
     */
    private Outcome refund(ISOMsg req) throws ISOException, SQLException {
        String de90 = req.getString(90);
        Db.Row original = findOriginal(de90.substring(0, 4), de90.substring(4, 10), de90.substring(10, 20), req.getString(41));
        Decision d = new Decision();
        d.card = db.first("SELECT * FROM card WHERE pan = ?", req.getString(2));
        if (d.card == null) {
            d.with("14", "no card with this PAN");
        } else if (original == null || !"APPROVED".equals(original.str("status")) || original.num("card_id") != d.card.num("card_id")
                || !req.getString(38).equals(original.str("auth_code"))) {
            d.with("25", "no approved purchase matches DE 90, the card and the authorization code");
        } else {
            d.billed = Long.parseLong(req.getString(req.hasField(6) ? 6 : 4));
            d.with("00", "refund accepted, INR " + Iso.inr(d.billed) + " to be credited after clearing");
        }
        long id = record(req, req.getMTI(), d, req.getString(38), "ISSUER", "00".equals(d.code) ? "APPROVED" : "DECLINED");
        if (original != null) {
            db.update("UPDATE auth_txn SET reversal_of = ? WHERE auth_id = ?", original.num("auth_id"), id);
        }
        return new Outcome(AuthEngine.respond(req, d.code), d.reason, 0);
    }

    /** A completion keeps only the final amount blocked; a void gives everything back. */
    private Outcome followUp(ISOMsg req) throws ISOException, SQLException {
        boolean completion = req.getMTI().equals("0220");
        String de90 = req.getString(90);
        Db.Row original = findOriginal(de90.substring(0, 4), de90.substring(4, 10), de90.substring(10, 20), req.getString(41));
        String status = original == null ? "" : original.str("status");
        long keep = completion ? Long.parseLong(req.getString(4)) : 0;
        Decision d = new Decision();
        if (!completion && status.equals("REVERSED")) {
            d.with("00", "already voided, nothing changed");
        } else if (!status.equals("APPROVED") || !req.getString(38).equals(original.str("auth_code"))) {
            d.with("25", "no approved original matches DE 90 and the authorization code");
        } else if (keep > original.minor("txn_amount") - original.minor("reversed_amount")) {
            d.with("13", "the final amount is more than was pre-authorized");
        } else {
            long released = release(original, keep);
            db.update("UPDATE auth_txn SET reversed_amount = ?, status = ? WHERE auth_id = ?",
                    Db.amount(original.minor("txn_amount") - keep), completion ? "APPROVED" : "REVERSED", original.num("auth_id"));
            d.with("00", (completion ? "pre-authorization completed" : "void") + ", INR " + Iso.inr(released) + " given back");
        }
        long id = record(req, req.getMTI(), d, null, "ISSUER", "00".equals(d.code) ? "ACCEPTED" : "DECLINED");
        if (original != null) {
            db.update("UPDATE auth_txn SET reversal_of = ? WHERE auth_id = ?", original.num("auth_id"), id);
        }
        return new Outcome(AuthEngine.respond(req, d.code), d.reason, 0);
    }

    // ---------------------------------------------------------------- database helpers

    private Db.Row findOriginal(String mti, String stan, String de7, String terminalId) throws SQLException {
        return db.first("SELECT * FROM auth_txn WHERE mti = ? AND stan = ? AND transmission_dt = ? AND terminal_id = ?"
                + " AND status <> 'REPLACED' AND response_code <> '94' ORDER BY auth_id DESC", mti, stan, de7, terminalId);
    }

    private long record(ISOMsg m, String mti, Decision d, String authCode, String respondedBy, String status) throws SQLException {
        String merchant = field(m, 43);
        return db.insert("auth_txn", "auth_id",
                "network_ref", networkRef(m), "business_date", LocalDate.now(), "recorded_at", LocalDateTime.now(), "mti", mti,
                "channel", Channel.of(m).name(), "stan", field(m, 11), "transmission_dt", field(m, 7), "rrn", field(m, 37),
                "acquirer_id", field(m, 32), "acquirer_country", m.hasField(19) ? field(m, 19) : Iso.INDIA,
                "terminal_id", field(m, 41), "merchant_name", merchant == null ? null : merchant.replaceAll(" +", " ").trim(),
                "mcc", field(m, 18), "pos_entry_mode", field(m, 22), "processing_code", field(m, 3),
                "card_id", d.card == null ? null : d.card.num("card_id"), "pan_masked", Iso.maskPan(m.getString(2)),
                "txn_amount", Db.amount(Long.parseLong(m.getString(4))), "txn_currency", field(m, 49),
                "billing_amount", Db.amount(d.billed), "fee_amount", Db.amount(d.fee), "response_code", d.code,
                "auth_code", authCode, "responded_by", respondedBy, "status", status, "cvc2_result", d.cvc2Result,
                "security_level", Ecom.securityLevel(m), "reason", d.reason);
    }

    static String field(ISOMsg m, int f) {
        return m.hasField(f) ? m.getString(f) : null;
    }

    /** The network's own reference: DE 62 for Visa, DE 63 for the others. */
    static String networkRef(ISOMsg m) {
        return field(m, Ecom.referenceField(Scheme.fromPan(m.getString(2))));
    }

    /** 0100 blocks the money with a hold; 0200 takes it straight away. */
    private void place(long authId, long accountId, long total, boolean post) throws SQLException {
        if (post) {
            db.update("UPDATE account SET ledger_balance = ledger_balance - ? WHERE account_id = ?", Db.amount(total), accountId);
        } else {
            db.insert("auth_hold", "hold_id", "auth_id", authId, "account_id", accountId, "amount", Db.amount(total),
                    "status", "OPEN", "created_at", LocalDateTime.now());
            db.update("UPDATE account SET hold_balance = hold_balance + ? WHERE account_id = ?", Db.amount(total), accountId);
        }
    }

    /**
     * Gives money back so that only "keep" (in the transaction currency) stays
     * charged. The billing amount and fee shrink in the same proportion.
     */
    private long release(Db.Row original, long keep) throws SQLException {
        long remaining = original.minor("txn_amount") - original.minor("reversed_amount");
        long billed = original.minor("billing_amount");
        long fee = original.minor("fee_amount");
        long newBilled = share(billed, keep, remaining);
        long newFee = share(fee, keep, remaining);
        long back = billed + fee - newBilled - newFee;
        long accountId = db.first("SELECT account_id FROM card WHERE card_id = ?", original.num("card_id")).num("account_id");
        if (original.str("mti").startsWith("02")) {
            db.update("UPDATE account SET ledger_balance = ledger_balance + ? WHERE account_id = ?", Db.amount(back), accountId);
        } else {
            db.update("UPDATE account SET hold_balance = hold_balance - ? WHERE account_id = ?", Db.amount(back), accountId);
            if (keep == 0) {
                db.update("UPDATE auth_hold SET amount = 0, status = 'RELEASED', released_at = ? WHERE auth_id = ?",
                        LocalDateTime.now(), original.num("auth_id"));
            } else {
                db.update("UPDATE auth_hold SET amount = ? WHERE auth_id = ?", Db.amount(newBilled + newFee), original.num("auth_id"));
            }
        }
        db.update("UPDATE auth_txn SET billing_amount = ?, fee_amount = ? WHERE auth_id = ?",
                Db.amount(newBilled), Db.amount(newFee), original.num("auth_id"));
        return back;
    }

    private static long share(long value, long part, long whole) {
        return whole == 0 ? 0 : BigDecimal.valueOf(value).multiply(BigDecimal.valueOf(part))
                .divide(BigDecimal.valueOf(whole), 0, RoundingMode.HALF_UP).longValueExact();
    }

    private long available(long accountId) throws SQLException {
        Db.Row a = db.first("SELECT ledger_balance, hold_balance FROM account WHERE account_id = ?", accountId);
        return a.minor("ledger_balance") - a.minor("hold_balance");
    }

    private String balances(long accountId) throws SQLException {
        Db.Row a = db.first("SELECT ledger_balance, hold_balance FROM account WHERE account_id = ?", accountId);
        return AuthEngine.balanceEntry("01", a.minor("ledger_balance"))
                + AuthEngine.balanceEntry("02", a.minor("ledger_balance") - a.minor("hold_balance"));
    }
}
