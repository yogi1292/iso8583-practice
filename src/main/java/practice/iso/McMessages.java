package practice.iso;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/**
 * Builds the POS, ATM and ECOM requests an acquirer sends to the network.
 * A null currency means a merchant in India paid in INR. For a foreign
 * currency only DE 4, 19, 43 and 49 are set: converting is the network's job.
 */
final class McMessages {

    private static final String PRE_AUTH = "06";
    static final String NO_3DS = "210";
    static final String FULL_3DS = "212";

    private final MessageFactory factory = new MessageFactory();
    private int counter;

    ISOMsg network(String code) throws ISOException {
        return factory.network(code);
    }

    /** 0100. Chip with a PIN (DE 22 = 051), or contactless without one (071). */
    ISOMsg pos(String pan, String expiry, long amount, Iso.Currency ccy, String pin) throws ISOException {
        return at(factory.purchase(pan, expiry, amount, pin), ccy);
    }

    /** 0200, single message: approved and posted in one step. */
    ISOMsg atm(String pan, String expiry, long amount, Iso.Currency ccy, String pin) throws ISOException {
        return at(factory.cashWithdrawal(pan, expiry, amount, pin), ccy);
    }

    ISOMsg atmBalance(String pan, String expiry, String pin) throws ISOException {
        return factory.balanceInquiry(pan, expiry, pin);
    }

    /** 0100, card not present (DE 22 = 810). The security code and 3-D Secure data go where the card's network wants them. */
    ISOMsg ecom(String pan, String expiry, long amount, Iso.Currency ccy, String cvc2, boolean authenticated) throws ISOException {
        ISOMsg m = at(factory.purchase(pan, expiry, amount, null), ccy);
        m.set(18, "5732");
        m.set(22, "810");
        m.set(42, "WEBSHOP00000001");
        m.set(43, ccy == null ? String.format("%-25s%-13s%2s", "PRACTICE WEBSHOP", "MUMBAI", "IN")
                : String.format("%-25s%-13s%2s", "PRACTICE WEBSHOP", ccy.city(), ccy.countryAlpha()));
        Ecom.write(m, authenticated, cvc2);
        return m;
    }

    /** 0100, contactless chip card. With a PIN the customer typed it after the tap; DE 22 stays 071. */
    ISOMsg tap(String pan, String expiry, long amount, Iso.Currency ccy, String pin) throws ISOException {
        ISOMsg m = pos(pan, expiry, amount, ccy, pin);
        Emv.tap(m, ++counter);
        return m;
    }

    ISOMsg magstripeTap(String pan, String expiry, long amount, Iso.Currency ccy) throws ISOException {
        ISOMsg m = pos(pan, expiry, amount, ccy, null);
        Emv.magstripeTap(m);
        return m;
    }

    /** The card's transaction counter (ATC): the next tap uses the number after this one. */
    void lastCounter(int value) {
        counter = value;
    }

    /** 0100 pre-authorization at a hotel: DE 25 = 06. The money is only blocked until a completion says how much is due. */
    ISOMsg preAuth(String pan, String expiry, long amount, Iso.Currency ccy, String pin) throws ISOException {
        ISOMsg m = pos(pan, expiry, amount, ccy, pin);
        m.set(18, "7011");
        m.set(25, PRE_AUTH);
        m.set(43, "PRACTICE HOTEL " + m.getString(43).substring(15));
        return m;
    }

    ISOMsg completion(ISOMsg preAuth, long finalAmount) throws ISOException {
        return factory.followUp("0220", preAuth, "000000", finalAmount);
    }

    ISOMsg voidOf(ISOMsg purchase, long amount) throws ISOException {
        return factory.followUp("0200", purchase, "020000", amount);
    }

    /** 0100, the customer read the card details out by phone or wrote them on a form. DE 22 = 012, DE 25 = 08, no 3-D Secure. */
    ISOMsg mailPhone(String pan, String expiry, long amount, Iso.Currency ccy, String cvc2) throws ISOException {
        ISOMsg m = ecom(pan, expiry, amount, ccy, cvc2, false);
        m.set(18, "4722");
        m.set(22, Channel.MAIL_PHONE + "2");
        m.set(25, "08");
        m.set(42, "TRAVELDESK00001");
        m.set(43, "PRACTICE TRAVEL " + m.getString(43).substring(16));
        Ecom.setIndicator(m, "01");
        return m;
    }

    /** 0100, a later subscription payment with the card on file. The customer is not there and the merchant may not keep the security code. */
    ISOMsg recurring(String pan, String expiry, long amount, Iso.Currency ccy) throws ISOException {
        ISOMsg m = ecom(pan, expiry, amount, ccy, "", false);
        m.set(22, Channel.STORED_CARD + "2");
        Ecom.setIndicator(m, "02");
        return m;
    }

    /** The customer abroad chose to pay in INR. "amount" is in the local currency; DE 4 holds the converted INR amount. */
    ISOMsg dcc(String pan, String expiry, long amount, Iso.Currency ccy, String pin, boolean cash) throws ISOException {
        return cash ? factory.dccCashWithdrawal(pan, expiry, ccy, amount, pin) : factory.dccPurchase(pan, expiry, ccy, amount, pin);
    }

    /** The customer returned the goods. The credit is a transaction of its own, with its own network reference. */
    ISOMsg refundOf(ISOMsg purchase, long amount) throws ISOException {
        return factory.followUp("0100", purchase, "200000", amount);
    }

    static boolean isRefund(ISOMsg m) throws ISOException {
        return m.getMTI().equals("0100") && m.hasField(3) && m.getString(3).startsWith("20") && m.hasField(90);
    }

    static boolean isPreAuth(ISOMsg m) {
        return m.hasField(25) && PRE_AUTH.equals(m.getString(25));
    }

    /** A completion or a void: it changes an earlier transaction instead of starting a new one. */
    static boolean isFollowUp(ISOMsg m) throws ISOException {
        return m.hasField(90) && (m.getMTI().equals("0220") || (m.getMTI().equals("0200") && m.getString(3).startsWith("02")));
    }

    ISOMsg reversal(ISOMsg original, Long keepAmount, String reason) throws ISOException {
        return factory.reversal(original, keepAmount, reason);
    }

    private static ISOMsg at(ISOMsg m, Iso.Currency ccy) throws ISOException {
        if (ccy != null) {
            MessageFactory.abroad(m, ccy);
            m.set(49, ccy.code());
        }
        return m;
    }
}
