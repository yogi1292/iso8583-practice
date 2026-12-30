package practice.iso;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/**
 * Builds the requests a terminal or acquirer sends. Each message gets the next STAN (DE 11).
 *
 * Every 0100 carries DE 60 in a 2-character practice layout, modelled on the
 * Mastercard flags in DE 48 subelement 61:
 *   position 1  partial approval supported by the terminal (0 / 1)
 *   position 2  final authorization (0 / 1)
 * A preauthorization is marked with DE 25 = 06 instead (ISO 8583:1987 POS
 * condition code "preauthorization request").
 */
final class MessageFactory {

    static final String ACQUIRER_ID = "400001";
    static final String TERMINAL_ID = "TERM0001";
    static final String MERCHANT_ID = "MERCHANT0000001";
    static final String MERCHANT_NAME_LOCATION = String.format("%-25s%-13s%2s", "PRACTICE MART", "MUMBAI", "IN");

    private static final DateTimeFormatter TRANSMISSION = DateTimeFormatter.ofPattern("MMddHHmmss");
    private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("HHmmss");
    private static final DateTimeFormatter LOCAL_DATE = DateTimeFormatter.ofPattern("MMdd");

    private int stan;

    /** 0800 network management. DE 70: 001 sign-on, 002 sign-off, 301 echo test, 201 cutover, 184/185 key exchange. */
    ISOMsg network(String code) throws ISOException {
        ISOMsg m = base("0800");
        m.set(70, code);
        return m;
    }

    /** 0100 purchase authorization (dual message: places a hold, money moves at clearing). */
    ISOMsg purchase(String pan, String expiry, long amount, String pin) throws ISOException {
        return cardTransaction("0100", "000000", "5411", pan, expiry, amount, pin);
    }

    /** 0100 purchase from a terminal that can take a partial approval (DE 60 position 1 = 1). */
    ISOMsg purchaseWithPartialApproval(String pan, String expiry, long amount, String pin) throws ISOException {
        ISOMsg m = purchase(pan, expiry, amount, pin);
        m.set(60, "11");
        return m;
    }

    /** 0100 preauthorization for an estimated amount, e.g. a hotel check-in: DE 25 = 06, MCC 7011. */
    ISOMsg preauthorization(String pan, String expiry, long amount, String pin) throws ISOException {
        ISOMsg m = cardTransaction("0100", "000000", "7011", pan, expiry, amount, pin);
        m.set(25, "06");
        m.set(60, "00");
        return m;
    }

    /**
     * 0100 incremental preauthorization: adds to an approved preauthorization,
     * which DE 90 points to. Zero amount only extends the chargeback protection period.
     * (Mastercard links these with the Trace ID in DE 48 SE 63; this practice host uses DE 90.)
     */
    ISOMsg incrementalPreauthorization(ISOMsg original, long amount) throws ISOException {
        ISOMsg m = cardTransaction("0100", "000000", original.getString(18), original.getString(2),
                original.hasField(14) ? original.getString(14) : null, amount, null);
        m.set(25, "06");
        m.set(60, "00");
        m.set(37, original.getString(37)); // same RRN for the whole life of the transaction, so recon can link them
        m.set(90, originalData(original));
        return m;
    }

    /**
     * 0120 stand-in advice: the network (Mastercard STIP, Visa STIP, NFS
     * stand-in) approved this request while the issuer was unavailable, and
     * now tells the issuer. DE 38 = the network's auth code, DE 39 = the
     * network's decision. The PIN block is never forwarded in an advice.
     */
    ISOMsg standInAdvice(ISOMsg original, String authCode, String networkResponse) throws ISOException {
        return standInAdvice(original, authCode, networkResponse, StandInReason.TIMED_OUT);
    }

    /** Why the network stood in. DE 60 carries it: RuPay uses 1001-1003, Mastercard 101-103 (DE 60 subfield 1). */
    enum StandInReason {
        SIGNED_OFF("1001", "101"), TIMED_OUT("1002", "102"), SMALL_TICKET("1003", null);

        final String rupay;
        final String mastercardStyle;

        StandInReason(String rupay, String mastercardStyle) {
            this.rupay = rupay;
            this.mastercardStyle = mastercardStyle;
        }
    }

    /**
     * 0120 with DE 60 = the stand-in reason for the card's network. Small
     * ticket STIP is a RuPay option; other networks get no DE 60 for it.
     */
    ISOMsg standInAdvice(ISOMsg original, String authCode, String networkResponse, StandInReason why) throws ISOException {
        ISOMsg m = (ISOMsg) original.clone();
        m.setMTI("0120");
        m.unset(52);
        m.set(38, authCode);
        m.set(39, networkResponse);
        String code = Scheme.fromPan(original.getString(2)) == Scheme.RUPAY ? why.rupay : why.mastercardStyle;
        if (code == null) {
            m.unset(60);
        } else {
            m.set(60, code);
        }
        return m;
    }

    /**
     * 0800 dynamic key exchange from the network: DE 70 = 184 (new ZPK) or 185
     * (new ZAK), DE 48 = the key under the ZMK + its check value. With
     * badCheckValue the check value is damaged, to see the issuer refuse it.
     */
    ISOMsg keyExchange(Keys keys, String kind, byte[] newKey, boolean badCheckValue) throws ISOException {
        ISOMsg m = network("ZPK".equals(kind) ? "184" : "185");
        String kcv = Keys.kcv(newKey);
        if (badCheckValue) {
            kcv = (kcv.charAt(0) == '0' ? "1" : "0") + kcv.substring(1);
        }
        m.set(48, keys.underZmk(newKey) + kcv);
        return m;
    }

    /** The same advice sent again as a repeat (0121), as store-and-forward does until it gets a response. */
    ISOMsg repeat(ISOMsg advice) throws ISOException {
        // also works for a Visa repeat authorization: 0100 -> 0101
        ISOMsg m = (ISOMsg) advice.clone();
        m.setMTI(advice.getMTI().substring(0, 3) + "1");
        return m;
    }

    /**
     * 0220 completion advice with the final amount, for a preauthorization or a
     * final authorization. Here it stands in for the clearing record.
     */
    ISOMsg completion(ISOMsg original, long finalAmount) throws ISOException {
        ISOMsg m = base("0220");
        for (int field : new int[] {2, 3, 18, 22, 25, 32, 37, 41, 42, 43, 49}) {
            if (original.hasField(field)) {
                m.set(field, original.getString(field));
            }
        }
        m.set(4, String.format("%012d", finalAmount));
        m.set(90, originalData(original));
        return m;
    }

    /** 0100 refund authorization (DE 3 = 20). Refunds are final authorizations and need no PIN. */
    ISOMsg refund(String pan, String expiry, long amount) throws ISOException {
        return cardTransaction("0100", "200000", "5411", pan, expiry, amount, null);
    }

    /**
     * 0200 purchase with cash back: DE 3 = 09, DE 4 = purchase + cash,
     * DE 54 = the cash part (account type 00, amount type 40 = cash back).
     */
    ISOMsg purchaseWithCashback(String pan, String expiry, long purchase, long cash, String pin) throws ISOException {
        ISOMsg m = cardTransaction("0200", "090000", "5411", pan, expiry, purchase + cash, pin);
        m.set(54, String.format("0040%sC%012d", Iso.INR, cash));
        return m;
    }

    /**
     * 0200 ATM cash withdrawal (single message: authorizes and posts in one go).
     * A Visa withdrawal always carries DE 28 (access fee), zeros when there is no fee.
     */
    ISOMsg cashWithdrawal(String pan, String expiry, long amount, String pin) throws ISOException {
        return cardTransaction("0200", "010000", "6011", pan, expiry, amount, pin);
    }

    /**
     * 0200 ATM cash withdrawal with an access fee charged by the ATM owner
     * (Visa DE 28 = D + fee). DE 4 = cash + fee: for INR 2,000 with a fee of
     * INR 20, DE 4 = 2,020, the ATM dispenses 2,000 and the account is debited 2,020.
     */
    ISOMsg cashWithdrawalWithAccessFee(String pan, String expiry, long cash, long fee, String pin) throws ISOException {
        ISOMsg m = cardTransaction("0200", "010000", "6011", pan, expiry, cash + fee, pin);
        m.set(28, String.format("D%08d", fee));
        return m;
    }

    /**
     * 0100 Visa account verification: DE 4 = 0 and DE 25 = 51 (verification
     * without authorization). The issuer answers 85 when there is no reason to decline.
     */
    ISOMsg accountVerification(String pan, String expiry) throws ISOException {
        ISOMsg m = cardTransaction("0100", "000000", "5411", pan, expiry, 0, null);
        m.set(25, "51");
        return m;
    }

    /** 0200 balance inquiry with DE 3 = 310000. The balances come back in DE 54. */
    ISOMsg balanceInquiry(String pan, String expiry, String pin) throws ISOException {
        return balanceInquiry(pan, expiry, pin, "310000");
    }

    /**
     * 0200 balance inquiry with the given processing code: 310000 in Visa and
     * many host specs, 300000 in Mastercard's spec (30 = balance inquiry).
     */
    ISOMsg balanceInquiry(String pan, String expiry, String pin, String processingCode) throws ISOException {
        return cardTransaction("0200", processingCode, "6011", pan, expiry, 0, pin);
    }

    /**
     * 0100 purchase at a foreign merchant in the merchant's currency.
     * DE 4 and DE 49 are in that currency; the network converts and adds
     * DE 6 (cardholder billing amount, INR), DE 10 (conversion rate) and
     * DE 51 (billing currency). Here the terminal fills those in, playing
     * the network's part.
     */
    ISOMsg internationalPurchase(String pan, String expiry, Iso.Currency ccy, long foreignAmount, String pin)
            throws ISOException {
        return foreignCurrency(cardTransaction("0100", "000000", "5411", pan, expiry, foreignAmount, pin), ccy, foreignAmount);
    }

    /** 0200 ATM cash withdrawal abroad, in the local currency. */
    ISOMsg internationalCashWithdrawal(String pan, String expiry, Iso.Currency ccy, long foreignAmount, String pin)
            throws ISOException {
        return foreignCurrency(cardTransaction("0200", "010000", "6011", pan, expiry, foreignAmount, pin), ccy, foreignAmount);
    }

    /**
     * 0100 DCC purchase: the cardholder is abroad but chose to pay in INR at
     * the terminal. The merchant's DCC provider converted at its own rate, so
     * DE 4 is in INR and DE 49 = 356, while DE 19 and DE 43 still show a
     * foreign merchant.
     *
     * DE 48 carries the DCC details in this practice layout:
     * "DCC" + original currency (3) + original amount (12) + DCC rate (8, DE 10 format) + margin in bps (4).
     * Real networks carry DCC indicators in their own network-specific fields.
     */
    ISOMsg dccPurchase(String pan, String expiry, Iso.Currency ccy, long foreignAmount, String pin) throws ISOException {
        long dccRate = Iso.dccRate4(ccy);
        ISOMsg m = cardTransaction("0100", "000000", "5411", pan, expiry, Iso.toInr(foreignAmount, dccRate), pin);
        abroad(m, ccy);
        m.set(48, "DCC" + ccy.code() + String.format("%012d", foreignAmount) + Iso.rateField(dccRate)
                + String.format("%04d", Iso.DCC_MARGIN_BPS));
        return m;
    }

    private static ISOMsg foreignCurrency(ISOMsg m, Iso.Currency ccy, long foreignAmount) throws ISOException {
        abroad(m, ccy);
        m.set(49, ccy.code());
        m.set(6, String.format("%012d", Iso.toInr(foreignAmount, ccy.rate4())));
        m.set(10, Iso.rateField(ccy.rate4()));
        m.set(51, Iso.INR);
        return m;
    }

    /** DE 19 acquiring institution country and DE 43 merchant location for a merchant abroad. */
    private static void abroad(ISOMsg m, Iso.Currency ccy) throws ISOException {
        m.set(19, ccy.country());
        m.set(43, String.format("%-25s%-13s%2s", "PRACTICE STORE", ccy.city(), ccy.countryAlpha()));
    }

    /**
     * 0420 reversal advice for an earlier request.
     *
     * @param keepAmount null for a full reversal, or the amount that should stay
     *                   charged (sent in DE 95) for a partial reversal
     * @param reason     sent in DE 39, e.g. 68 (response too late) or 17 (customer cancelled)
     */
    ISOMsg reversal(ISOMsg original, Long keepAmount, String reason) throws ISOException {
        ISOMsg m = base("0420");
        for (int field : new int[] {2, 3, 4, 6, 10, 12, 13, 18, 19, 22, 25, 28, 32, 37, 41, 42, 43, 48, 49, 51}) {
            if (original.hasField(field)) {
                m.set(field, original.getString(field));
            }
        }
        m.set(39, reason);
        m.set(90, originalData(original));
        if (keepAmount != null) {
            m.set(95, String.format("%012d%012dC%08dC%08d", keepAmount, keepAmount, 0, 0));
        }
        if (Scheme.fromPan(original.getString(2)) == Scheme.VISA && "6011".equals(original.getString(18))) {
            m.set(63, visaAtmReversalReason(keepAmount != null, reason));
        }
        return m;
    }

    /**
     * Reversal of a partially approved Visa purchase: DE 4 must be the approved
     * amount from the 0110 (its DE 4), not the amount first requested.
     */
    ISOMsg reversalOfPartialApproval(ISOMsg original, ISOMsg partialResponse, Long keepAmount, String reason) throws ISOException {
        ISOMsg m = reversal(original, keepAmount, reason);
        m.set(4, partialResponse.getString(4));
        return m;
    }

    /**
     * Visa ATM reversal reason (DE 63, field 63.3 in VisaNet): 2504 for a
     * partial dispense; for a full reversal 2501 (customer cancelled, 17),
     * 2503 (no confirmation from the ATM, 68 response too late), else 2502 (not completed).
     */
    static String visaAtmReversalReason(boolean partial, String reason) {
        if (partial) {
            return "2504";
        }
        return switch (reason) {
            case "17" -> "2501";
            case "68" -> "2503";
            default -> "2502";
        };
    }

    /** DE 90: original MTI (4) + STAN (6) + DE 7 (10) + acquirer ID (11) + forwarding ID (11). */
    private static String originalData(ISOMsg original) throws ISOException {
        return original.getMTI() + original.getString(11) + original.getString(7)
                + String.format("%011d", Long.parseLong(original.getString(32))) + "00000000000";
    }

    private ISOMsg cardTransaction(String mti, String processingCode, String mcc, String pan, String expiry,
            long amount, String pin) throws ISOException {
        ISOMsg m = base(mti);
        LocalDateTime local = LocalDateTime.now();
        m.set(2, pan);
        m.set(3, processingCode);
        m.set(4, String.format("%012d", amount));
        m.set(12, local.format(LOCAL_TIME));
        m.set(13, local.format(LOCAL_DATE));
        if (expiry != null && !expiry.isEmpty()) {
            m.set(14, expiry);
        }
        m.set(18, mcc);
        m.set(22, pin != null ? "051" : "071"); // 05x chip, 07x contactless; third digit 1 = terminal can take a PIN
        m.set(25, "00");
        m.set(32, ACQUIRER_ID);
        m.set(37, rrn(local, m.getString(11)));
        m.set(41, TERMINAL_ID);
        m.set(42, MERCHANT_ID);
        m.set(43, MERCHANT_NAME_LOCATION);
        m.set(49, Iso.INR);
        if (pin != null) {
            m.set(52, PinBlock.encode(pin, pan));
        }
        if ("0100".equals(mti)) {
            m.set(60, "01"); // final authorization, no partial approval support
        }
        if (Scheme.fromPan(pan) == Scheme.VISA && processingCode.startsWith("01") && "6011".equals(mcc)) {
            m.set(28, "D00000000"); // Visa: DE 28 on every ATM withdrawal, zeros when there is no access fee
        }
        return m;
    }

    private ISOMsg base(String mti) throws ISOException {
        ISOMsg m = new ISOMsg(mti);
        m.setPackager(Iso.PACKAGER);
        m.set(7, ZonedDateTime.now(ZoneOffset.UTC).format(TRANSMISSION)); // DE 7 is always GMT
        m.set(11, nextStan());
        return m;
    }

    private synchronized String nextStan() {
        stan = stan % 999_999 + 1;
        return String.format("%06d", stan);
    }

    /** RRN (DE 37), 12 characters: last digit of the year + day of year (3) + hour (2) + STAN (6). */
    private static String rrn(LocalDateTime local, String stan) {
        return String.format("%d%03d%02d%s", local.getYear() % 10, local.getDayOfYear(), local.getHour(), stan);
    }
}
