package practice.iso;

/** One test card held by the issuer. Amounts are in paise (INR 1 = 100 paise). */
final class Card {

    enum Status { ACTIVE, BLOCKED, LOST, STOLEN }

    final String label;
    final String pan;
    final String expiry; // YYMM, as sent in DE 14
    final String pin;
    final Status status;
    final long perTxnLimit;
    /** False means the cardholder has turned off use abroad and in foreign currency. */
    final boolean internationalEnabled;
    /** False for cards that may not get cash at a POS terminal (purchase with cash back is debit only). */
    final boolean cashbackAllowed;

    /** Posted balance. Changes only when money actually moves. */
    long ledger;
    /** Money blocked by approved authorizations that are not yet cleared. */
    long holds;
    int wrongPinTries;

    /** Daily ATM cash limits, as most Indian debit cards have. Practice values. */
    final long dailyCashLimit = 20_000_00;
    final int dailyCashCount = 5;
    /** Cash withdrawn today (amount and count). Reset when the calendar day changes. */
    java.time.LocalDate cashDay;
    long cashToday;
    int cashCountToday;

    Card(String label, String pan, String expiry, String pin, Status status, long ledger, long perTxnLimit,
            boolean internationalEnabled) {
        this(label, pan, expiry, pin, status, ledger, perTxnLimit, internationalEnabled, true);
    }

    Card(String label, String pan, String expiry, String pin, Status status, long ledger, long perTxnLimit,
            boolean internationalEnabled, boolean cashbackAllowed) {
        this.label = label;
        this.pan = pan;
        this.expiry = expiry;
        this.pin = pin;
        this.status = status;
        this.ledger = ledger;
        this.perTxnLimit = perTxnLimit;
        this.internationalEnabled = internationalEnabled;
        this.cashbackAllowed = cashbackAllowed;
    }

    long available() {
        return ledger - holds;
    }

    /** Starts a fresh daily cash count when the day has changed. */
    void rollCashDay(java.time.LocalDate today) {
        if (!today.equals(cashDay)) {
            cashDay = today;
            cashToday = 0;
            cashCountToday = 0;
        }
    }
}
