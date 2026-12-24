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

    /** 0100, card not present (DE 22 = 810). DE 48 carries CVC2, the security level and the 3-D Secure proof. */
    ISOMsg ecom(String pan, String expiry, long amount, Iso.Currency ccy, String cvc2, boolean authenticated) throws ISOException {
        ISOMsg m = at(factory.purchase(pan, expiry, amount, null), ccy);
        m.set(18, "5732");
        m.set(22, "810");
        m.set(42, "WEBSHOP00000001");
        m.set(43, ccy == null ? String.format("%-25s%-13s%2s", "PRACTICE WEBSHOP", "MUMBAI", "IN")
                : String.format("%-25s%-13s%2s", "PRACTICE WEBSHOP", ccy.city(), ccy.countryAlpha()));
        De48 de48 = new De48().set(De48.SECURITY_LEVEL, authenticated ? FULL_3DS : NO_3DS).set(De48.CVC2, cvc2);
        if (authenticated) {
            de48.set(De48.AAV, PracticeHsm.aav(pan, m.getString(42), m.getString(4), m.getString(49)));
        }
        de48.writeTo(m);
        return m;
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
