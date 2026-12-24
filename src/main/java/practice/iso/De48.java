package practice.iso;

import java.util.Map;
import java.util.TreeMap;

import org.jpos.iso.ISOMsg;

/**
 * Reads and writes DE 48 as subelements: ID (2) + length (2) + data.
 * The subelement numbers follow common Mastercard usage, but this is a
 * simplified practice layout; the network specification is the authority.
 */
final class De48 {

    /** Security level: 210 no 3-D Secure, 212 fully authenticated. */
    static final int SECURITY_LEVEL = 42;
    /** Authentication value (AAV) from 3-D Secure. */
    static final int AAV = 43;
    /** CVC2 result in the response: M match, N no match. */
    static final int CVC2_RESULT = 87;
    /** CVC2 typed by the customer. Never stored or logged. */
    static final int CVC2 = 92;

    private final Map<Integer, String> subelements = new TreeMap<>();

    static De48 of(ISOMsg m) {
        return of(m, 48);
    }

    /** Other data elements can use the same layout. */
    static De48 of(ISOMsg m, int field) {
        De48 d = new De48();
        String s = m.hasField(field) ? m.getString(field) : "";
        int i = 0;
        try {
            while (i + 4 <= s.length()) {
                int id = Integer.parseInt(s.substring(i, i + 2));
                int length = Integer.parseInt(s.substring(i + 2, i + 4));
                d.subelements.put(id, s.substring(i + 4, i + 4 + length));
                i += 4 + length;
            }
        } catch (NumberFormatException | StringIndexOutOfBoundsException e) {
            d.subelements.clear(); // another DE 48 layout, such as the DCC one
        }
        return d;
    }

    String get(int id) {
        return subelements.get(id);
    }

    De48 set(int id, String value) {
        subelements.put(id, value);
        return this;
    }

    De48 remove(int id) {
        subelements.remove(id);
        return this;
    }

    /** Writes the subelements into DE 48, or removes DE 48 when there are none. */
    void writeTo(ISOMsg m) {
        writeTo(m, 48);
    }

    void writeTo(ISOMsg m, int field) {
        if (subelements.isEmpty()) {
            m.unset(field);
        } else {
            m.set(field, toString());
        }
    }

    /** Readable form, such as "42=212  87=M". */
    String describe() {
        StringBuilder sb = new StringBuilder();
        subelements.forEach((id, v) -> sb.append(sb.length() == 0 ? "" : "  ").append(String.format("%02d=%s", id, v)));
        return sb.toString();
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        subelements.forEach((id, v) -> sb.append(String.format("%02d%02d%s", id, v.length(), v)));
        return sb.toString();
    }
}
