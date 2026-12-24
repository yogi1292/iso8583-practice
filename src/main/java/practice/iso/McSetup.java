package practice.iso;

import java.sql.SQLException;

/**
 * Creates the tables and loads the reference data and test cards.
 *
 * Run: setup-db.cmd          create everything if it is not there yet
 *      setup-db.cmd reset    drop this project's tables first, losing all transactions
 */
public final class McSetup {

    private McSetup() {
    }

    static void create(Db db) throws Exception {
        db.runScript("/db/V1__phase1.sql");
        McCards.load(db);
        update(db);
    }

    /** Adds whatever a newer version needs. Existing data is kept. Returns true when something was added. */
    static boolean update(Db db) throws Exception {
        boolean changed = false;
        if (!db.hasTable("test_run")) {
            db.runScript("/db/V2__simulator.sql");
            loadCards(db, Scheme.MASTERCARD);
            changed = true;
        }
        if (!db.hasTable("app_user")) {
            db.runScript("/db/V3__networks_and_users.sql");
            loadCards(db, Scheme.VISA);
            loadCards(db, Scheme.RUPAY);
            changed = true;
        }
        if (!db.hasTable("card_chip")) {
            db.runScript("/db/V4__contactless_chip.sql");
            changed = true;
        }
        if (addMissingCards(db, Scheme.VISA)) {
            changed = true;
        }
        return changed;
    }

    /** Test cards that joined a network's list after the database was made. */
    private static boolean addMissingCards(Db db, Scheme scheme) throws SQLException {
        SimCases cases = SimCases.of(scheme);
        boolean added = false;
        for (int i = 0; i < cases.cards.size(); i++) {
            if (db.first("SELECT card_id FROM card WHERE pan = ?", cases.cards.get(i).pan()) == null) {
                McCards.load(db, cases.cards.subList(i, i + 1), cases.firstCardId + i);
                added = true;
            }
        }
        return added;
    }

    private static void loadCards(Db db, Scheme scheme) throws SQLException {
        SimCases cases = SimCases.of(scheme);
        McCards.load(db, cases.cards, cases.firstCardId);
    }

    public static void main(String[] args) throws Exception {
        try (Db db = Db.open()) {
            System.out.println("Connected to " + db.description());
            if (args.length > 0 && "reset".equalsIgnoreCase(args[0])) {
                System.out.println("Dropped " + db.dropTables() + " tables.");
            }
            if (db.hasTables()) {
                if (update(db)) {
                    System.out.println("Updated the existing tables for the web simulator. Your data was kept.");
                }
                System.out.println("The tables already exist. Use \"setup-db reset\" to start again with a clean set.");
            } else {
                create(db);
                System.out.println("Tables created, reference data and test cards loaded.");
            }
            for (String table : new String[] {"currency", "fx_rate", "bin_range", "card", "card_limit", "network_txn", "auth_txn"}) {
                System.out.printf("  %-12s %d rows%n", table, db.first("SELECT COUNT(*) AS n FROM " + table).num("n"));
            }
        } catch (SQLException e) {
            System.out.println("Database problem: " + e.getMessage());
            System.out.println("If a previous setup stopped halfway, run \"setup-db reset\".");
        }
    }
}
