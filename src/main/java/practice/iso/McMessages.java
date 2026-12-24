package practice.iso;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/**
 * Builds the POS, ATM and ECOM requests an acquirer sends to the network.
 * A null currency means a merchant in India paid in INR. For a foreign
 * currency only DE 4, 19, 43 and 49 are set: converting is the network's job.
 */
final class McMessages {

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

    /** The card's transaction counter (ATC): the next tap uses the number after this one. */
    void lastCounter(int value) {
        counter = value;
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
