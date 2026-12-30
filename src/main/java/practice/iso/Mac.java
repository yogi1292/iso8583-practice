package practice.iso;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;
import org.jpos.iso.ISOUtil;

/**
 * RuPay message authentication code (MAC), from NPCI's "MAC Functionality
 * Overview" v2.2.
 *
 * The sender calculates a MAC over selected fields with the ZAK and puts it in
 * DE 48 tag 099. The receiver recalculates it; a missing or different MAC is
 * answered with response code 89 (invalid MAC). This stops a "man in the
 * middle" from changing, say, the amount on the line.
 *
 * Applies to RuPay 0100/0110, 0120/0121/0130, 0200/0210 and 0220/0221/0230.
 * Not to 0800 network management, 04xx reversals, or QR OCT (DE 3 = 26).
 *
 * MAC data, concatenated in this order:
 *   requests:  MTI, DE 2, DE 3, DE 4, DE 11, DE 12, DE 37
 *   responses: the same, then DE 38 (if present) and DE 39
 *
 * Practice layout: DE 48 ends with "099" + "16" + 16 hex characters (tag,
 * 2-digit length, value). The spec defines tag 099 as an16 and says bits 1
 * to 32 are the MAC and 33 to 64 the residue; the exact TLV coding and how
 * many characters to compare are confirmed during NPCI certification.
 */
final class Mac {

    enum Check { OK, MISSING, INVALID, NOT_APPLICABLE }

    static final String TAG = "099";
    private static final Set<String> MTIS = Set.of(
            "0100", "0110", "0120", "0121", "0130", "0200", "0210", "0220", "0221", "0230");
    private static final int TLV_LENGTH = 3 + 2 + 16;

    private Mac() {
    }

    static boolean applies(ISOMsg m) throws ISOException {
        return m.hasField(2) && Scheme.fromPan(m.getString(2)) == Scheme.RUPAY && MTIS.contains(m.getMTI())
                && !(m.hasField(3) && m.getString(3).startsWith("26"));
    }

    /** The fields the MAC covers, as one string. */
    static String data(ISOMsg m) throws ISOException {
        boolean response = Character.digit(m.getMTI().charAt(2), 10) % 2 == 1;
        StringBuilder sb = new StringBuilder(m.getMTI());
        for (int field : new int[] {2, 3, 4, 11, 12, 37}) {
            sb.append(m.hasField(field) ? m.getString(field) : "");
        }
        if (response) {
            sb.append(m.hasField(38) ? m.getString(38) : "").append(m.hasField(39) ? m.getString(39) : "");
        }
        return sb.toString();
    }

    static String calculate(ISOMsg m, byte[] zak) throws ISOException {
        return ISOUtil.hexString(Keys.retailMac(zak, data(m).getBytes(StandardCharsets.US_ASCII)));
    }

    /** Puts a fresh MAC in DE 48 tag 099, replacing any MAC already there. Does nothing if MAC does not apply. */
    static void sign(ISOMsg m, byte[] zak) throws ISOException {
        if (!applies(m)) {
            return;
        }
        put(m, calculate(m, zak));
    }

    /** Puts the given value in tag 099 (used by tests to send a wrong MAC). */
    static void put(ISOMsg m, String mac16) throws ISOException {
        m.set(48, strip(m.hasField(48) ? m.getString(48) : "") + TAG + "16" + mac16);
    }

    /** The MAC in DE 48 tag 099, or null if there is none. */
    static String read(ISOMsg m) throws ISOException {
        if (!m.hasField(48)) {
            return null;
        }
        String de48 = m.getString(48);
        int at = de48.length() - TLV_LENGTH;
        if (at < 0 || !de48.startsWith(TAG + "16", at)) {
            return null;
        }
        return de48.substring(at + 5);
    }

    /** DE 48 without the MAC tag. */
    static String strip(String de48) {
        int at = de48.length() - TLV_LENGTH;
        return at >= 0 && de48.startsWith(TAG + "16", at) ? de48.substring(0, at) : de48;
    }

    /** Removes the MAC tag; unsets DE 48 if nothing else was in it. */
    static void remove(ISOMsg m) throws ISOException {
        if (m.hasField(48)) {
            String rest = strip(m.getString(48));
            if (rest.isEmpty()) {
                m.unset(48);
            } else {
                m.set(48, rest);
            }
        }
    }

    static Check verify(ISOMsg m, byte[] zak) throws ISOException {
        if (!applies(m)) {
            return Check.NOT_APPLICABLE;
        }
        String mac = read(m);
        if (mac == null) {
            return Check.MISSING;
        }
        return mac.equalsIgnoreCase(calculate(m, zak)) ? Check.OK : Check.INVALID;
    }
}
