package practice.iso;

import java.io.IOException;
import java.net.ServerSocket;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;
import org.jpos.iso.ISOUtil;
import org.jpos.iso.channel.NACChannel;

/**
 * A practice card network that sits between acquirers and the issuer, in the
 * role Mastercard, Visa or RuPay plays. For every request it:
 *
 *   1. logs the message and looks up the BIN to find the scheme and issuer
 *   2. adds the network reference (DE 63, or DE 62 for Visa) and DE 15 (settlement date), and
 *      converts foreign currency into DE 6, DE 10 and DE 51
 *   3. forwards it to the issuer and waits up to the timeout
 *   4. stands in when the issuer is down or slow, and queues an advice
 *      (0120) that is delivered when the issuer is back
 *
 * It handles one transaction at a time, which keeps the log easy to follow.
 * It is not any network's software and is not suitable for certification.
 *
 * Run: run-mc-network.cmd   (acquirers connect to port 8600, the issuer is on 8583)
 */
public final class McNetwork implements AutoCloseable {

    static final int DEFAULT_PORT = 8600;
    /** Mastercard's published time limit for an issuer processor to answer. */
    static final long ISSUER_TIMEOUT_MS = 7_000;

    private static final DateTimeFormatter MMDD = DateTimeFormatter.ofPattern("MMdd");
    private static final DateTimeFormatter YYMM = DateTimeFormatter.ofPattern("yyMM");

    private final Db db;
    private final Scheme scheme;
    private final String issuerHost;
    private final int issuerPort;
    private final long issuerTimeoutMs;
    private final long retryMs;
    private final boolean verbose;
    private final MessageFactory factory = new MessageFactory();
    private final Random random = new Random();
    private final Set<NACChannel> sessions = ConcurrentHashMap.newKeySet();

    private ServerSocket server;
    private volatile boolean running;
    private TerminalClient issuer;

    McNetwork(Db db, String issuerHost, int issuerPort, long issuerTimeoutMs, long retryMs, boolean verbose) {
        this(db, Scheme.MASTERCARD, issuerHost, issuerPort, issuerTimeoutMs, retryMs, verbose);
    }

    McNetwork(Db db, Scheme scheme, String issuerHost, int issuerPort, long issuerTimeoutMs, long retryMs, boolean verbose) {
        this.db = db;
        this.scheme = scheme;
        this.issuerHost = issuerHost;
        this.issuerPort = issuerPort;
        this.issuerTimeoutMs = issuerTimeoutMs;
        this.retryMs = retryMs;
        this.verbose = verbose;
    }

    int start(int port) throws IOException {
        server = new ServerSocket(port);
        running = true;
        maintain();
        daemon("network-accept", this::acceptLoop);
        daemon("network-saf", this::maintenanceLoop);
        return server.getLocalPort();
    }

    private static void daemon(String name, Runnable body) {
        Thread t = new Thread(body, name);
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- issuer connection and store and forward

    private void maintenanceLoop() {
        while (running) {
            try {
                Thread.sleep(retryMs);
            } catch (InterruptedException e) {
                return;
            }
            maintain();
        }
    }

    /** Reconnects to the issuer when needed and delivers any waiting messages. */
    private synchronized void maintain() {
        if (!issuerUp()) {
            connectIssuer();
        }
        if (issuerUp()) {
            try {
                db.ready();
                deliverWaiting();
            } catch (SQLException e) {
                log("Database not available: " + e.getMessage());
            }
        }
    }

    boolean issuerUp() {
        return issuer != null && issuer.isOpen();
    }

    private void connectIssuer() {
        TerminalClient link = new TerminalClient(issuerHost, issuerPort, false);
        try {
            link.connect();
            ISOMsg resp = link.send(factory.network("001"), issuerTimeoutMs);
            if (resp != null && "00".equals(resp.getString(39))) {
                issuer = link;
                log("Signed on to the issuer at " + issuerHost + ":" + issuerPort);
                return;
            }
            link.close();
        } catch (IOException | ISOException e) {
            // still down; the next round tries again
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Sends queued advices and reversals oldest first. Returns true when nothing is left waiting. */
    private boolean deliverWaiting() {
        try {
            List<Db.Row> waiting = db.query("SELECT * FROM saf_queue WHERE status = 'PENDING' ORDER BY saf_id");
            db.commit();
            for (Db.Row row : waiting) {
                ISOMsg m = new ISOMsg();
                m.setPackager(Iso.PACKAGER);
                m.unpack(ISOUtil.hex2byte(row.str("message_hex")));
                db.update("UPDATE saf_queue SET attempts = attempts + 1 WHERE saf_id = ?", row.num("saf_id"));
                ISOMsg resp = askIssuer(m);
                boolean done = resp != null && "00".equals(resp.getString(39));
                if (done) {
                    db.update("UPDATE saf_queue SET status = 'DELIVERED', delivered_at = ? WHERE saf_id = ?",
                            LocalDateTime.now(), row.num("saf_id"));
                }
                db.commit();
                log("Store and forward: " + row.str("kind") + " " + m.getMTI() + " for STAN " + m.getString(11)
                        + (done ? " delivered" : " not accepted yet, will retry"));
                if (!done) {
                    return false;
                }
            }
            return true;
        } catch (SQLException | ISOException e) {
            db.rollback();
            log("Store and forward problem: " + e.getMessage());
            return false;
        }
    }

    /** Sends to the issuer. Null means no usable answer: the link is down or the time limit passed. */
    private ISOMsg askIssuer(ISOMsg m) throws ISOException {
        if (!issuerUp()) {
            return null;
        }
        try {
            return issuer.send(m, issuerTimeoutMs);
        } catch (IOException e) {
            issuer = null;
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    // ---------------------------------------------------------------- acquirer sessions

    private void acceptLoop() {
        while (running) {
            NACChannel channel;
            try {
                channel = Iso.serverChannel();
                channel.accept(server);
            } catch (IOException e) {
                continue;
            }
            log("\nAcquirer connected from " + channel.getSocket().getRemoteSocketAddress());
            daemon("network-session", () -> serve(channel));
        }
    }

    private void serve(NACChannel channel) {
        boolean signedOn = false;
        sessions.add(channel);
        try {
            while (running) {
                ISOMsg req = channel.receive();
                if (verbose) {
                    MessagePrinter.print("<<< FROM ACQUIRER", req, false);
                }
                ISOMsg resp;
                if (req.getMTI().equals("0800")) {
                    String code = req.hasField(70) ? req.getString(70) : "";
                    boolean known = code.equals("001") || code.equals("002") || code.equals("301");
                    signedOn = code.equals("001") || (signedOn && !code.equals("002"));
                    resp = AuthEngine.respond(req, known ? "00" : req.hasField(70) ? "12" : "30");
                } else if (!signedOn) {
                    resp = AuthEngine.respond(req, "91");
                } else {
                    resp = process(req);
                }
                channel.send(resp);
                if (verbose) {
                    MessagePrinter.print(">>> TO ACQUIRER", resp, false);
                }
            }
        } catch (IOException | ISOException e) {
            if (running) {
                log("\nAcquirer disconnected");
            }
        } finally {
            sessions.remove(channel);
            try {
                channel.disconnect();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }

    private synchronized ISOMsg process(ISOMsg req) throws ISOException {
        try {
            db.ready();
            ISOMsg resp = switch (req.getMTI()) {
                case "0100", "0200" -> financial(req);
                case "0400", "0420" -> reversal(req);
                default -> AuthEngine.respond(req, "12");
            };
            db.commit();
            return resp;
        } catch (SQLException e) {
            db.rollback();
            log("Database problem: " + e.getMessage());
            return AuthEngine.respond(req, "96");
        } catch (RuntimeException e) { // a field was missing or not a number
            db.rollback();
            log("Format problem: " + e);
            return AuthEngine.respond(req, "30");
        }
    }

    // ---------------------------------------------------------------- 0100 / 0200

    private ISOMsg financial(ISOMsg req) throws ISOException, SQLException {
        for (int field : new int[] {2, 3, 4, 7, 11, 22, 32, 37, 41, 42, 49}) {
            if (!req.hasField(field)) {
                log("Declined 30: DE " + field + " is missing");
                return AuthEngine.respond(req, "30");
            }
        }
        Channel channel = Channel.of(req);
        boolean duplicate = findOriginal(req.getMTI(), req.getString(11), req.getString(7), req.getString(41)) != null;
        long id = record(req, channel);
        if (duplicate) {
            return declined(req, id, "94", "duplicate: same terminal, STAN and DE 7 seen before");
        }

        String pan = req.getString(2);
        if (!luhnValid(pan)) {
            return declined(req, id, "14", "PAN fails the Luhn check");
        }
        String bin = pan.substring(0, 8);
        Db.Row range = db.first("SELECT * FROM bin_range WHERE bin_low <= ? AND bin_high >= ?", bin, bin);
        if (range == null || !scheme.name().equals(range.str("scheme"))) {
            return declined(req, id, "15", range == null ? "BIN is not in the BIN table"
                    : "this is a " + range.str("scheme") + " card, which this network does not route");
        }

        ISOMsg out = (ISOMsg) req.clone();
        String ref = switch (scheme) {
            case VISA -> String.format("3%s%010d", LocalDate.now().format(DateTimeFormatter.ofPattern("yDDD")).substring(3), id);
            case RUPAY -> String.format("RUP%09d", id);
            default -> String.format("MCC%09d", id);
        };
        out.set(15, LocalDate.now().format(MMDD));
        out.set(Ecom.referenceField(scheme), ref);
        long billed = Long.parseLong(req.getString(4));
        String billingCurrency = range.str("billing_currency");
        if (!req.getString(49).equals(billingCurrency)) {
            Db.Row fx = db.first("SELECT rate FROM fx_rate WHERE from_currency = ? AND to_currency = ? AND rate_date <= ?"
                    + " ORDER BY rate_date DESC", req.getString(49), billingCurrency, LocalDate.now());
            if (fx == null) {
                return declined(req, id, "12", "no exchange rate from " + req.getString(49) + " to " + billingCurrency);
            }
            long rate4 = fx.dec("rate").movePointRight(4).longValueExact();
            billed = Iso.toInr(billed, rate4);
            out.set(6, String.format("%012d", billed));
            out.set(10, Iso.rateField(rate4));
            out.set(51, billingCurrency);
            db.update("UPDATE network_txn SET conversion_rate = ? WHERE network_txn_id = ?", fx.dec("rate"), id);
        }
        db.update("UPDATE network_txn SET network_ref = ?, scheme = ?, issuer_id = ?, billing_amount = ?, billing_currency = ?"
                + " WHERE network_txn_id = ?", ref, range.str("scheme"), range.str("issuer_id"), Db.amount(billed),
                billingCurrency, id);
        db.commit(); // logged before we wait for the issuer

        boolean wasUp = issuerUp();
        ISOMsg resp = askIssuer(out);
        if (resp == null) {
            return standIn(req, out, id, channel, billed, wasUp ? "no answer in time" : "issuer is not connected");
        }
        finish(id, resp.getString(39), DbIssuer.field(resp, 38), "ISSUER", "answered by the issuer");
        return resp;
    }

    private ISOMsg declined(ISOMsg req, long id, String code, String reason) throws ISOException, SQLException {
        finish(id, code, null, "NETWORK", reason);
        return AuthEngine.respond(req, code);
    }

    /** Decides on the issuer's behalf, using the limits the issuer agreed in stip_rule, and queues an advice. */
    private ISOMsg standIn(ISOMsg req, ISOMsg forwarded, long id, Channel channel, long billed, String why)
            throws ISOException, SQLException {
        Db.Row rule = db.first("SELECT * FROM stip_rule WHERE channel = ?", channel.name());
        String code;
        String reason;
        if (req.hasField(14) && req.getString(14).compareTo(LocalDate.now().format(YYMM)) < 0) {
            code = "54";
            reason = "card has expired";
        } else if (rule == null || !rule.yes("allowed")) {
            code = "91";
            reason = "stand-in is not allowed for " + channel;
        } else if (req.hasField(52)) {
            code = "91";
            reason = "the network cannot check the PIN";
        } else if (channel == Channel.ECOM && !Ecom.authenticated(req)) {
            code = "05";
            reason = "ECOM without 3-D Secure";
        } else if (billed > rule.minor("max_amount")) {
            code = "91";
            reason = "INR " + Iso.inr(billed) + " is over the stand-in limit of INR " + Iso.inr(rule.minor("max_amount"));
        } else {
            code = "00";
            reason = "approved within the stand-in limit of INR " + Iso.inr(rule.minor("max_amount"));
        }
        ISOMsg resp = AuthEngine.respond(forwarded, code);
        String authCode = "00".equals(code) ? String.format("%06d", random.nextInt(1_000_000)) : null;
        if (authCode != null) {
            resp.set(38, authCode);
        }
        finish(id, code, authCode, "STIP", why + "; " + reason);

        ISOMsg advice = (ISOMsg) forwarded.clone();
        advice.setMTI(req.getMTI().substring(0, 2) + "20");
        advice.unset(new int[] {35, 52, 55});
        Ecom.hideSecurityCode(advice, null);
        advice.set(39, code);
        if (authCode != null) {
            advice.set(38, authCode);
        }
        queue(id, "ADVICE", advice);
        return resp;
    }

    // ---------------------------------------------------------------- 0400 / 0420

    private ISOMsg reversal(ISOMsg req) throws ISOException, SQLException {
        if (!req.hasField(90) || req.getString(90).length() < 20) {
            return AuthEngine.respond(req, "30");
        }
        String de90 = req.getString(90);
        Db.Row original = findOriginal(de90.substring(0, 4), de90.substring(4, 10), de90.substring(10, 20), req.getString(41));
        long id = record(req, Channel.of(req));
        String status = original == null ? "" : original.str("status");
        if (!status.equals("APPROVED") && !status.equals("REVERSED")) {
            return declined(req, id, "25", "no approved original matches DE 90");
        }
        db.update("UPDATE network_txn SET reversal_of = ?, network_ref = ? WHERE network_txn_id = ?",
                original.num("network_txn_id"), original.str("network_ref"), id);
        long total = original.minor("txn_amount");
        long keep = req.hasField(95) ? Long.parseLong(req.getString(95).substring(0, 12)) : 0;
        if (keep > total - original.minor("reversed_amount")) {
            return declined(req, id, "13", "DE 95 is more than the amount still charged");
        }
        ISOMsg out = (ISOMsg) req.clone();
        out.set(15, LocalDate.now().format(MMDD));
        out.set(Ecom.referenceField(scheme), original.str("network_ref"));
        db.commit();

        // An advice still waiting must reach the issuer before the reversal of the same transaction.
        ISOMsg resp = issuerUp() && deliverWaiting() ? askIssuer(out) : null;
        String code = resp == null ? "00" : resp.getString(39);
        if (resp == null) {
            queue(id, "REVERSAL", out);
        }
        finish(id, code, null, resp == null ? "NETWORK" : "ISSUER",
                resp == null ? "accepted; the issuer gets it when it is back" : "answered by the issuer");
        if ("00".equals(code) && status.equals("APPROVED")) {
            db.update("UPDATE network_txn SET reversed_amount = ?, status = ? WHERE network_txn_id = ?",
                    Db.amount(total - keep), keep == 0 ? "REVERSED" : "APPROVED", original.num("network_txn_id"));
        }
        return AuthEngine.respond(out, code);
    }

    // ---------------------------------------------------------------- helpers

    private Db.Row findOriginal(String mti, String stan, String de7, String terminalId) throws SQLException {
        return db.first("SELECT * FROM network_txn WHERE mti = ? AND stan = ? AND transmission_dt = ? AND terminal_id = ?"
                + " AND (response_code IS NULL OR response_code <> '94') ORDER BY network_txn_id", mti, stan, de7, terminalId);
    }

    private long record(ISOMsg m, Channel channel) throws SQLException {
        return db.insert("network_txn", "network_txn_id",
                "settlement_date", LocalDate.now(), "recorded_at", LocalDateTime.now(), "mti", mti(m), "channel", channel.name(),
                "stan", m.getString(11), "transmission_dt", m.getString(7), "rrn", DbIssuer.field(m, 37),
                "acquirer_id", DbIssuer.field(m, 32), "acquirer_country", m.hasField(19) ? m.getString(19) : Iso.INDIA,
                "terminal_id", DbIssuer.field(m, 41), "merchant_id", DbIssuer.field(m, 42),
                "merchant_name", m.hasField(43) ? m.getString(43).replaceAll(" +", " ").trim() : null,
                "mcc", DbIssuer.field(m, 18), "pos_entry_mode", DbIssuer.field(m, 22), "processing_code", DbIssuer.field(m, 3),
                "pan_masked", Iso.maskPan(m.getString(2)), "txn_amount", Db.amount(Long.parseLong(m.getString(4))),
                "txn_currency", DbIssuer.field(m, 49), "status", "PENDING");
    }

    private static String mti(ISOMsg m) {
        try {
            return m.getMTI();
        } catch (ISOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private void finish(long id, String code, String authCode, String respondedBy, String reason) throws SQLException {
        db.update("UPDATE network_txn SET response_code = ?, auth_code = ?, responded_by = ?, status = ?, reason = ? WHERE network_txn_id = ?",
                code, authCode, respondedBy, "00".equals(code) ? "APPROVED" : "DECLINED", reason, id);
        log("Network txn " + id + ": " + code + " (" + Iso.describeCode(code) + ") by " + respondedBy + " - " + reason);
    }

    private void queue(long id, String kind, ISOMsg m) throws ISOException, SQLException {
        m.setPackager(Iso.PACKAGER);
        db.insert("saf_queue", "saf_id", "network_txn_id", id, "kind", kind, "message_hex", ISOUtil.hexString(m.pack()),
                "status", "PENDING", "created_at", LocalDateTime.now());
    }

    static boolean luhnValid(String pan) {
        int sum = 0;
        for (int i = 0; i < pan.length(); i++) {
            int n = pan.charAt(pan.length() - 1 - i) - '0';
            if (i % 2 == 1) {
                n = n * 2 > 9 ? n * 2 - 9 : n * 2;
            }
            sum += n;
        }
        return pan.length() >= 12 && sum % 10 == 0;
    }

    private void log(String line) {
        if (verbose) {
            System.out.println(line);
        }
    }

    @Override
    public void close() throws IOException {
        running = false;
        server.close();
        for (NACChannel channel : sessions) {
            channel.disconnect();
        }
        synchronized (this) {
            if (issuer != null) {
                issuer.close();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Db db = Db.open();
        if (!db.hasTables()) {
            System.out.println("The tables are missing in " + db.description() + ". Run setup-db.cmd first.");
            db.close();
            return;
        }
        McSetup.update(db);
        System.out.println("=== Practice card network ===");
        System.out.println("Database: " + db.description());
        McNetwork network = new McNetwork(db, "localhost", Iso.DEFAULT_PORT, ISSUER_TIMEOUT_MS, 3_000, true);
        int port = network.start(DEFAULT_PORT);
        System.out.println("Issuer: " + (network.issuerUp() ? "connected" : "not reachable, standing in until it is"));
        System.out.println("Listening for acquirers on port " + port + ". Press Ctrl+C to stop.");
        Thread.currentThread().join();
    }
}
