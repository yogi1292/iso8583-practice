package practice.iso;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/**
 * Online purchase data: the card security code, the 3-D Secure result and its
 * proof. Each network carries them in different data elements:
 *
 *   Mastercard  DE 48: 42 security level, 43 proof (AAV), 92 CVC2, 87 CVC2 result
 *   Visa        DE 60: 08 e-commerce indicator   DE 126: 09 proof (CAVV), 10 CVV2   DE 44: 10 CVV2 result
 *   RuPay       DE 48, in the same shape as Mastercard. The real layout is in NPCI's member documents.
 *
 * Subfields are written as ID (2) + length (2) + data, a simplified practice
 * layout. The networks' own specifications are the authority.
 */
final class Ecom {

    /** Every data element used above, for comparing and masking. */
    static final int[] FIELDS = {44, 48, 60, 126};

    private Ecom() {
    }

    private static boolean visa(ISOMsg m) {
        return m.hasField(2) && Scheme.fromPan(m.getString(2)) == Scheme.VISA;
    }

    static void write(ISOMsg m, boolean authenticated, String securityCode) throws ISOException {
        String proof = authenticated ? PracticeHsm.aav(m.getString(2), m.getString(42), m.getString(4), m.getString(49)) : null;
        if (visa(m)) {
            new De48().set(8, authenticated ? "05" : "07").writeTo(m, 60);
            De48 d = new De48();
            if (proof != null) {
                d.set(9, proof);
            }
            if (!securityCode.isEmpty()) {
                d.set(10, securityCode);
            }
            d.writeTo(m, 126);
            return;
        }
        De48 d = new De48().set(De48.SECURITY_LEVEL, authenticated ? McMessages.FULL_3DS : McMessages.NO_3DS);
        if (proof != null) {
            d.set(De48.AAV, proof);
        }
        if (!securityCode.isEmpty()) {
            d.set(De48.CVC2, securityCode);
        }
        d.writeTo(m, 48);
    }

    /** Visa says how the order was taken in the e-commerce indicator: 01 mail or phone, 02 recurring. The others show it in DE 22 only. */
    static void setIndicator(ISOMsg m, String indicator) {
        if (visa(m)) {
            De48.of(m, 60).set(8, indicator).writeTo(m, 60);
        }
    }

    static String securityCode(ISOMsg m) {
        return visa(m) ? De48.of(m, 126).get(10) : De48.of(m, 48).get(De48.CVC2);
    }

    static String securityLevel(ISOMsg m) {
        return visa(m) ? De48.of(m, 60).get(8) : De48.of(m, 48).get(De48.SECURITY_LEVEL);
    }

    static boolean authenticated(ISOMsg m) {
        return (visa(m) ? "05" : McMessages.FULL_3DS).equals(securityLevel(m));
    }

    static String proof(ISOMsg m) {
        return visa(m) ? De48.of(m, 126).get(9) : De48.of(m, 48).get(De48.AAV);
    }

    /** Replaces the security code, or removes it when the replacement is null. It must never be sent back, stored or shown. */
    static void hideSecurityCode(ISOMsg m, String replacement) {
        if (securityCode(m) == null) {
            return;
        }
        int field = visa(m) ? 126 : 48;
        int id = visa(m) ? 10 : De48.CVC2;
        De48 d = De48.of(m, field);
        (replacement == null ? d.remove(id) : d.set(id, replacement)).writeTo(m, field);
    }

    /** M match, N no match. */
    static void setResult(ISOMsg m, String result) {
        int field = visa(m) ? 44 : 48;
        De48.of(m, field).set(visa(m) ? 10 : De48.CVC2_RESULT, result).writeTo(m, field);
    }

    /** Where the network puts its own transaction reference. */
    static int referenceField(Scheme scheme) {
        return scheme == Scheme.VISA ? 62 : 63;
    }

    static String describe(ISOMsg m, int field) {
        String v = m.getString(field);
        if (field == 48 && v != null && v.startsWith("DCC") && v.length() == 30) { // the layout in MessageFactory.dccDetails
            Iso.Currency ccy = Iso.currency(v.substring(3, 6));
            return "DCC: " + (ccy == null ? v.substring(3, 6) : ccy.alpha()) + " " + Iso.inr(Long.parseLong(v.substring(6, 18)))
                    + " at " + Iso.rateText(v.substring(18, 26)) + ", margin " + Integer.parseInt(v.substring(26)) / 100 + "%";
        }
        ISOMsg copy = (ISOMsg) m.clone();
        hideSecurityCode(copy, "***");
        return De48.of(copy, field).describe();
    }
}
