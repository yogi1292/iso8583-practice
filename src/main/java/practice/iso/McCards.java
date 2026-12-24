package practice.iso;

import java.sql.SQLException;
import java.util.List;

/** The practice cards for the Mastercard-style flow, and the code that loads them into the database. */
final class McCards {

    record TestCard(String label, String pan, String expiry, String pin, String status, boolean intl, boolean ecom,
            long balance) {

        String cvc2() {
            return PracticeHsm.cvc2(pan, expiry);
        }
    }

    static final List<TestCard> ALL = List.of(
            new TestCard("Active", "5555555555554444", "2812", "1234", "ACTIVE", true, true, 50_000_00),
            new TestCard("Active, low balance", "5105105105105100", "2812", "4321", "ACTIVE", true, true, 500_00),
            new TestCard("International off", "5200828282828210", "2812", "1111", "ACTIVE", false, true, 20_000_00),
            new TestCard("ECOM off", "2223003122003222", "2812", "2222", "ACTIVE", true, false, 20_000_00),
            new TestCard("Blocked", "5454545454545454", "2812", "3333", "BLOCKED", true, true, 10_000_00),
            new TestCard("Lost", "5425233430109903", "2812", "4444", "LOST", true, true, 10_000_00),
            new TestCard("Expired", "5555341244441115", "2401", "5555", "ACTIVE", true, true, 10_000_00));

    private McCards() {
    }

    static void load(Db db) throws SQLException {
        load(db, ALL, 1);
    }

    static void load(Db db, List<TestCard> cards, long firstId) throws SQLException {
        long id = firstId;
        for (TestCard c : cards) {
            db.insert("customer", null, "customer_id", id, "customer_name", "Test Customer " + id);
            db.insert("account", null, "account_id", id, "customer_id", id, "account_no", String.format("SB%010d", id),
                    "currency_code", Iso.INR, "ledger_balance", Db.amount(c.balance()));
            db.insert("card", null, "card_id", id, "account_id", id, "pan", c.pan(), "pan_masked", Iso.maskPan(c.pan()),
                    "expiry_yymm", c.expiry(), "status", c.status(), "intl_enabled", c.intl() ? "Y" : "N",
                    "pin_verifier", PracticeHsm.pinVerifier(c.pan(), c.pin()));
            limit(db, id, Channel.POS, true, 20_000_00, 40_000_00);
            limit(db, id, Channel.ATM, true, 10_000_00, 20_000_00);
            limit(db, id, Channel.ECOM, c.ecom(), 15_000_00, 30_000_00);
            id++;
        }
        db.commit();
    }

    private static void limit(Db db, long cardId, Channel channel, boolean enabled, long perTxn, long daily) throws SQLException {
        db.insert("card_limit", null, "card_id", cardId, "channel", channel.name(), "enabled", enabled ? "Y" : "N",
                "per_txn_limit", Db.amount(perTxn), "daily_limit", Db.amount(daily));
    }

    static String sheet() {
        StringBuilder sb = new StringBuilder(String.format("  #  %-20s %-17s %-6s %-5s %-5s %-8s %-5s %-5s %14s%n",
                "Card", "PAN", "Expiry", "CVC2", "PIN", "Status", "Intl", "ECOM", "Opening INR"));
        int i = 1;
        for (TestCard c : ALL) {
            sb.append(String.format("  %d  %-20s %-17s %-6s %-5s %-5s %-8s %-5s %-5s %14s%n", i++, c.label(), c.pan(), c.expiry(),
                    c.cvc2(), c.pin(), c.status(), c.intl() ? "Yes" : "No", c.ecom() ? "Yes" : "No", Iso.inr(c.balance())));
        }
        return sb.toString();
    }
}
