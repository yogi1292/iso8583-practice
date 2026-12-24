package practice.iso;

import org.jpos.iso.ISOMsg;

/** Where the transaction happened, worked out from DE 3 (processing code) and DE 22 (entry mode). NET groups the 0800 test cases and TAP the contactless ones, which are POS transactions. */
enum Channel {
    POS, ATM, ECOM, NET, TAP;

    static Channel of(ISOMsg m) {
        String type = m.hasField(3) ? m.getString(3).substring(0, 2) : "";
        if (type.equals("01") || type.equals("31")) {
            return ATM;
        }
        return m.hasField(22) && m.getString(22).startsWith("81") ? ECOM : POS;
    }
}
