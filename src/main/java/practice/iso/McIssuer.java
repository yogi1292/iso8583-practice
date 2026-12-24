package practice.iso;

/** Starts the database-backed issuer host. Run: run-mc-issuer.cmd [port]   (default 8583) */
public final class McIssuer {

    private McIssuer() {
    }

    public static void main(String[] args) throws Exception {
        Db db = Db.open();
        if (!db.hasTables()) {
            System.out.println("The tables are missing in " + db.description() + ". Run setup-db.cmd first.");
            db.close();
            return;
        }
        McSetup.update(db);
        int port = new IssuerHost(new DbIssuer(db), true).start(args.length > 0 ? Integer.parseInt(args[0]) : Iso.DEFAULT_PORT);
        System.out.println("=== Practice issuer host (database backed) ===");
        System.out.println("Database: " + db.description());
        System.out.println("A purchase of exactly 777.00 is answered 9 seconds late, so the network stands in.");
        System.out.println("Listening on port " + port + ". Press Ctrl+C to stop.");
        Thread.currentThread().join();
    }
}
