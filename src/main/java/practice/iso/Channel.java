package practice.iso;

import org.jpos.iso.ISOMsg;

/** Where the transaction happened, worked out from DE 3 (processing code) and DE 22 (entry mode). The names after ECOM only tell the web simulator which kind of message a test case sends. */
enum Channel {
    POS, ATM, ECOM, NET, TAP, PRE, VOID, CNP, DCC;

    /** DE 22, first two digits: card number typed by the merchant, and card details the merchant has on file. */
    static final String MAIL_PHONE = "01";
    static final String STORED_CARD = "10";

    static Channel of(ISOMsg m) {
        String type = m.hasField(3) ? m.getString(3).substring(0, 2) : "";
        if (type.equals("01") || type.equals("31")) {
            return ATM;
        }
        String entry = m.hasField(22) ? m.getString(22).substring(0, 2) : "";
        return entry.equals("81") || entry.equals(MAIL_PHONE) || entry.equals(STORED_CARD) ? ECOM : POS; // no card present
    }
}
