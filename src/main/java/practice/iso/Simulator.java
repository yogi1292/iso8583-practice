package practice.iso;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

import practice.iso.FieldRules.Check;
import practice.iso.SimCases.Case;
import practice.iso.SimCases.Scenario;

/**
 * Runs test cases for the web simulator. It starts its own network and issuer
 * inside this program, so no other window is needed, and it can stop the
 * issuer for the stand-in tests.
 *
 * Before each test the simulator's own cards go back to their opening
 * balances. Other cards and accounts in the database are never changed.
 */
final class Simulator implements AutoCloseable {

    /** What the person typed on the screen. */
    record Inputs(String pan, String expiry, String cvc2, String pin, long amount, String currency) {
    }

    private record Messages(List<ISOMsg> before, ISOMsg main) {
    }

    private static final long TERMINAL_TIMEOUT_MS = 12_000;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    final Scheme scheme;
    private final SimCases cases;
    private final String terminalId;
    private final Callable<Db> databases;
    private final Path output;
    private final long slowDelayMs;
    private final Db db;
    private final Db networkDb;
    private final McNetwork network;
    private final TerminalClient terminal;
    private final McMessages messages = new McMessages();
    private final McMessages previews = new McMessages();

    private Db issuerDb;
    private IssuerHost issuer;
    private int issuerPort;
    private boolean signedOn;

    Simulator(Scheme scheme, Callable<Db> databases, Path output, long issuerTimeoutMs, long slowDelayMs) throws Exception {
        this.scheme = scheme;
        this.cases = SimCases.of(scheme);
        this.terminalId = "WEBSIM" + scheme.name().substring(0, 2);
        this.databases = databases;
        this.output = output;
        this.slowDelayMs = slowDelayMs;
        db = databases.call();
        McSetup.update(db);
        networkDb = databases.call();
        startIssuer();
        network = new McNetwork(networkDb, scheme, "localhost", issuerPort, issuerTimeoutMs, 400, false);
        terminal = new TerminalClient("localhost", network.start(0), false);
        terminal.connect();
    }

    // ---------------------------------------------------------------- controls

    synchronized Map<String, Object> state() throws SQLException {
        db.ready();
        Map<String, Object> last = new LinkedHashMap<>();
        for (Db.Row r : db.query("SELECT test_id, result FROM test_run WHERE run_id IN (SELECT MAX(run_id) FROM test_run WHERE scheme = ? GROUP BY test_id)", scheme.name())) {
            last.put(r.str("test_id"), r.str("result"));
        }
        db.commit();
        List<Object> tests = new ArrayList<>();
        for (Case c : cases.all) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", c.id);
            t.put("channel", c.device().name());
            t.put("section", c.section().label);
            t.put("title", c.title);
            t.put("description", c.description);
            t.put("pan", c.pan);
            t.put("expiry", c.expiry);
            t.put("cvc2", c.cvc2);
            t.put("pin", c.pin);
            t.put("amount", Db.amount(c.amount).toPlainString());
            t.put("currency", c.currency);
            t.put("expectedCode", c.code);
            t.put("custom", c.custom);
            t.put("noInputs", c.channel == Channel.NET);
            t.put("last", last.get(c.id));
            tests.add(t);
        }
        Map<String, Object> state = status();
        state.put("database", db.description().replaceAll(" \\(.*", ""));
        state.put("network", scheme.name());
        state.put("networkName", scheme.displayName);
        state.put("securityCode", SimCases.securityCodeName(scheme));
        state.put("tests", tests);
        return state;
    }

    private Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("signedOn", signedOn);
        m.put("issuerUp", issuer != null);
        return m;
    }

    /** Sign-on 001, sign-off 002, echo test 301. */
    synchronized Map<String, Object> networkMessage(String code) throws Exception {
        ISOMsg req = messages.network(code);
        LocalDateTime started = LocalDateTime.now();
        StringBuilder log = new StringBuilder();
        ISOMsg resp = exchange(req, "", log);
        List<Check> checks = FieldRules.compare(req, resp, scheme, SimCases.By.NETWORK, "00", null, false);
        Map<String, Object> result = result(checks, resp, started, log);
        result.put("title", code.equals("001") ? "Sign-on" : code.equals("002") ? "Sign-off" : "Echo test");
        return result;
    }

    synchronized Map<String, Object> issuer(boolean up) throws Exception {
        if (up && issuer == null) {
            startIssuer();
            waitForLink();
        } else if (!up && issuer != null) {
            stopIssuer();
        }
        return status();
    }

    private void startIssuer() throws Exception {
        issuerDb = databases.call();
        DbIssuer engine = new DbIssuer(issuerDb);
        engine.setSlowResponse(777_00, slowDelayMs);
        issuer = new IssuerHost(engine, false);
        issuerPort = issuer.start(issuerPort);
    }

    private void stopIssuer() throws Exception {
        issuer.close();
        issuer = null;
        issuerDb.close();
        long deadline = System.currentTimeMillis() + 3_000;
        while (network.issuerUp() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
    }

    private void waitForLink() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!network.issuerUp() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
    }

    // ---------------------------------------------------------------- test cases

    /** The message that would be sent and what is expected back, without sending anything. */
    List<Check> preview(Case c, Inputs in, String expectedCode) throws ISOException {
        return FieldRules.compare(build(c, in, previews).main(), null, scheme, c.by, expectedCode, c.cvc2Result, true);
    }

    synchronized Map<String, Object> run(Case c, Inputs in, String expectedCode, String runBy) throws Exception {
        db.ready();
        resetCards();
        long lastNetworkId = maxId("network_txn", "network_txn_id");
        long lastAuthId = maxId("auth_txn", "auth_id");
        boolean wasSignedOn = signedOn;
        LocalDateTime started = LocalDateTime.now();
        StringBuilder log = new StringBuilder(scheme.displayName + "  " + c.id + "  " + c.title + "\n" + c.description + "\nStarted " + started.format(TIME) + " by " + runBy + "\n");
        Db.Row chip = db.first("SELECT k.last_atc FROM card_chip k JOIN card c ON c.card_id = k.card_id WHERE c.pan = ?", in.pan());
        db.commit();
        messages.lastCounter(chip == null ? 0 : (int) chip.num("last_atc"));
        Messages m = build(c, in, messages);

        boolean later = Set.of(Scenario.ISSUER_DOWN_COMPLETE, Scenario.ISSUER_DOWN_VOID, Scenario.ISSUER_DOWN_REVERSAL, Scenario.ISSUER_DOWN_REFUND)
                .contains(c.scenario); // the original is approved first
        boolean issuerDown = later || c.scenario == Scenario.ISSUER_DOWN;
        boolean stopped = issuerDown && issuer != null;
        ISOMsg resp;
        String cardStatus = null;
        try {
            if (stopped && !later) {
                stopIssuer();
                log.append("\nIssuer stopped for this test.\n");
            }
            int step = 1;
            String authCode = null;
            for (ISOMsg before : m.before()) {
                quoteCode(before, authCode);
                ISOMsg r = exchange(before, " (step " + step++ + ", before the test message)", log);
                authCode = r != null && r.hasField(38) ? r.getString(38) : authCode;
                if (step == 2 && c.scenario.nextDay) {
                    db.update("UPDATE network_txn SET settlement_date = ? WHERE network_txn_id > ? AND terminal_id = ?",
                            LocalDate.now().minusDays(1), lastNetworkId, terminalId);
                    db.commit();
                    log.append("\nThe purchase was moved to yesterday's business date for this test.\n");
                }
            }
            if (c.scenario == Scenario.REVERSAL_NO_ANSWER) {
                log.append("\nThe terminal ignores that answer, as if the line had failed, so it sends a reversal.\n");
            }
            if (c.scenario == Scenario.REFUND_BLOCKED) {
                Db.Row card = db.first("SELECT status FROM card WHERE pan = ?", in.pan());
                cardStatus = card == null ? null : card.str("status");
                db.update("UPDATE card SET status = 'BLOCKED' WHERE pan = ?", in.pan());
                db.commit();
                log.append("\nThe card was blocked after the purchase.\n");
            }
            quoteCode(m.main(), authCode);
            if (stopped && later) {
                stopIssuer();
                log.append("\nIssuer stopped before the test message.\n");
            }
            resp = exchange(m.main(), "", log);
        } finally {
            if (cardStatus != null) {
                db.update("UPDATE card SET status = ? WHERE pan = ?", cardStatus, in.pan());
                db.commit();
            }
            if (stopped && issuer == null) {
                startIssuer();
                waitForLink();
                log.append("\nIssuer started again.\n");
            }
        }
        if (c.channel == Channel.NET && signedOn != wasSignedOn) {
            exchange(messages.network(wasSignedOn ? "001" : "002"), " (after the test, to put the session back)", log);
        }

        List<Check> checks = new ArrayList<>(FieldRules.compare(m.main(), resp, scheme, c.by, expectedCode, c.cvc2Result, false));
        boolean standIn = c.channel != Channel.NET && (issuerDown || c.scenario == Scenario.ISSUER_SLOW);
        if (standIn) {
            boolean delivered = waitForAdvice(lastNetworkId);
            checks.add(value("Advice", "Message the network owed the issuer", "delivered", delivered ? "delivered" : "still waiting or never sent"));
        }
        List<Db.Row> networkRows = db.query("SELECT * FROM network_txn WHERE network_txn_id > ? AND terminal_id = ? ORDER BY network_txn_id",
                lastNetworkId, terminalId);
        List<Db.Row> authRows = db.query("SELECT * FROM auth_txn WHERE auth_id > ? AND terminal_id = ? ORDER BY auth_id", lastAuthId, terminalId);
        Set<Long> today = new HashSet<>(); // an older sale went out with its own day's file
        for (Db.Row r : db.query("SELECT network_txn_id FROM network_txn WHERE network_txn_id > ? AND terminal_id = ? AND settlement_date = ?",
                lastNetworkId, terminalId, LocalDate.now())) {
            today.add(r.num("network_txn_id"));
        }
        List<Db.Row> outgoing = networkRows.stream().filter(r -> today.contains(r.num("network_txn_id")) && r.str("mti").equals("0100") && "APPROVED".equals(r.str("status"))
                && r.minor("txn_amount") > r.minor("reversed_amount")).toList();
        if (!c.custom && c.networkCode == null) {
            databaseChecks(c, in, checks, networkRows, outgoing);
        }
        appendReasons(log, networkRows, authRows);

        Map<String, Object> result = result(checks, resp, started, log);
        result.put("id", c.id);
        result.put("title", c.title);
        writeFiles(c, started, checks, networkRows, authRows, outgoing, log, result);
        save(c, started, checks, resp, result, runBy);
        result.put("log", log.toString());
        result.putAll(status());
        return result;
    }

    private Messages build(Case c, Inputs in, McMessages from) throws ISOException {
        List<ISOMsg> before = new ArrayList<>();
        for (String code : c.firstSend) {
            before.add(from.network(code));
        }
        if (c.networkCode != null) {
            ISOMsg m = from.network(c.networkCode);
            if (c.networkCode.isEmpty()) {
                m.unset(70);
            }
            return new Messages(before, m);
        }
        ISOMsg main = switch (c.scenario) {
            case BALANCE -> from.atmBalance(in.pan(), in.expiry(), in.pin().isEmpty() ? null : in.pin());
            case PIN_LOCK -> {
                before.add(request(c, in, from, in.amount()));
                before.add(request(c, in, from, in.amount()));
                yield request(c, in, from, in.amount());
            }
            case DAILY_LIMIT -> {
                before.add(request(c, in, from, 10_000_00));
                before.add(request(c, in, from, 10_000_00));
                yield request(c, in, from, in.amount());
            }
            case DUPLICATE -> {
                ISOMsg original = request(c, in, from, in.amount());
                before.add(original);
                yield (ISOMsg) original.clone();
            }
            case REVERSAL, PARTIAL_REVERSAL -> {
                ISOMsg original = request(c, in, from, in.amount());
                before.add(original);
                yield reversal(from, original, c.scenario == Scenario.REVERSAL ? null : (Long) c.keep, "17");
            }
            case REVERSAL_NO_ANSWER, REVERSAL_TWICE, ISSUER_DOWN_REVERSAL -> {
                ISOMsg original = request(c, in, from, in.amount());
                before.add(original);
                String reason = c.scenario == Scenario.REVERSAL_NO_ANSWER ? "68" : "17";
                if (c.scenario == Scenario.REVERSAL_TWICE) {
                    before.add(reversal(from, original, null, reason));
                }
                yield reversal(from, original, null, reason);
            }
            case REFUND, REFUND_PARTS, REFUND_TWICE, REFUND_UNKNOWN, REFUND_OTHER_CARD, REFUND_BLOCKED, REFUND_CANCELLED, REFUND_REVERSED, ISSUER_DOWN_REFUND -> {
                ISOMsg original = request(c, in, from, in.amount());
                if (c.scenario != Scenario.REFUND_UNKNOWN) {
                    before.add(original);
                }
                if (c.scenario == Scenario.REFUND_REVERSED) {
                    before.add(reversal(from, original, null, "17"));
                }
                if (c.scenario == Scenario.REFUND_TWICE) {
                    before.add(from.refundOf(original, in.amount()));
                }
                if (c.scenario == Scenario.REFUND_PARTS) {
                    before.add(from.refundOf(original, in.amount() - c.keep));
                }
                ISOMsg refund = from.refundOf(original, c.keep > 0 ? c.keep : in.amount());
                if (c.scenario == Scenario.REFUND_OTHER_CARD) {
                    refund.set(2, cases.lowBalanceCard().pan());
                }
                if (c.scenario == Scenario.REFUND_CANCELLED) {
                    before.add(refund);
                    yield reversal(from, refund, null, "17");
                }
                yield refund;
            }
            case UNKNOWN_REVERSAL -> reversal(from, request(c, in, from, in.amount()), null, "17");
            case COMPLETE, COMPLETE_TWICE, COMPLETE_UNKNOWN, ISSUER_DOWN_COMPLETE -> {
                ISOMsg original = request(c, in, from, in.amount());
                if (c.scenario != Scenario.COMPLETE_UNKNOWN) {
                    before.add(original);
                }
                if (c.scenario == Scenario.COMPLETE_TWICE) {
                    before.add(from.completion(original, c.keep));
                }
                yield from.completion(original, c.keep);
            }
            case VOID, VOID_TWICE, VOID_UNKNOWN, VOID_WRONG_CODE, VOID_NEXT_DAY, VOID_COMPLETED, ISSUER_DOWN_VOID -> {
                ISOMsg original = c.scenario == Scenario.VOID_COMPLETED
                        ? from.preAuth(in.pan(), in.expiry(), in.amount(), Iso.currency(in.currency()), in.pin().isEmpty() ? null : in.pin())
                        : request(c, in, from, in.amount());
                original.set(41, terminalId);
                long amount = c.keep > 0 ? c.keep : in.amount();
                if (c.scenario != Scenario.VOID_UNKNOWN) {
                    before.add(original);
                }
                if (c.scenario == Scenario.VOID_COMPLETED) {
                    before.add(from.completion(original, c.keep));
                }
                if (c.scenario == Scenario.VOID_TWICE) {
                    before.add(from.voidOf(original, amount));
                }
                ISOMsg m = from.voidOf(original, amount);
                if (c.scenario == Scenario.VOID_WRONG_CODE) {
                    m.set(38, "WRONG1");
                }
                yield m;
            }
            case MANDATE -> {
                ISOMsg first = from.ecom(in.pan(), in.expiry(), 499_00, Iso.currency(in.currency()), c.card.cvc2(), true);
                first.set(41, terminalId);
                before.add(first);
                yield request(c, in, from, in.amount());
            }
            case BAD_CRYPTOGRAM, NO_CRYPTOGRAM -> {
                ISOMsg m = request(c, in, from, in.amount());
                Emv.replace(m, Emv.CRYPTOGRAM, c.scenario == Scenario.NO_CRYPTOGRAM ? null : "0123456789ABCDEF");
                yield m;
            }
            case UNKNOWN_VERSION, NO_SEQUENCE_NUMBER, LONG_ISSUER_DATA -> {
                ISOMsg m = request(c, in, from, in.amount());
                switch (c.scenario) {
                    case UNKNOWN_VERSION -> Emv.unknownVersion(m);
                    case NO_SEQUENCE_NUMBER -> Emv.withoutSequenceNumber(m);
                    default -> Emv.longIssuerData(m);
                }
                yield m;
            }
            case MAGSTRIPE_TAP -> from.magstripeTap(in.pan(), in.expiry(), in.amount(), Iso.currency(in.currency()));
            case REPLAY -> {
                ISOMsg original = request(c, in, from, in.amount());
                before.add(original);
                ISOMsg copy = request(c, in, from, in.amount());
                copy.set(55, original.getString(55));
                yield copy;
            }
            case TAMPERED -> {
                ISOMsg m = request(c, in, from, in.amount());
                m.set(4, String.format("%012d", 9_000_00));
                yield m;
            }
            default -> request(c, in, from, in.amount());
        };
        main.set(41, terminalId);
        return new Messages(before, main);
    }

    /** Puts the real authorization code of the original into a completion or void. */
    private static void quoteCode(ISOMsg m, String authCode) {
        if (authCode != null && MessageFactory.CODE_NOT_KNOWN_YET.equals(m.getString(38))) {
            m.set(38, authCode);
        }
    }

    private ISOMsg reversal(McMessages from, ISOMsg original, Long keep, String reason) throws ISOException {
        ISOMsg m = from.reversal(original, keep, reason);
        m.setMTI(SimCases.reversalMti(scheme));
        return m;
    }

    private ISOMsg request(Case c, Inputs in, McMessages from, long amount) throws ISOException {
        Iso.Currency ccy = Iso.currency(in.currency());
        String pin = in.pin().isEmpty() ? null : in.pin();
        ISOMsg m = switch (c.channel) {
            case POS, NET, VOID -> from.pos(in.pan(), in.expiry(), amount, ccy, pin);
            case PRE -> from.preAuth(in.pan(), in.expiry(), amount, ccy, pin);
            case CNP -> c.recurring ? from.recurring(in.pan(), in.expiry(), amount, ccy)
                    : from.mailPhone(in.pan(), in.expiry(), amount, ccy, in.cvc2());
            case DCC -> ccy == null || c.localCurrency ? from.pos(in.pan(), in.expiry(), amount, ccy, pin)
                    : from.dcc(in.pan(), in.expiry(), amount, ccy, pin, c.cash);
            case TAP -> from.tap(in.pan(), in.expiry(), amount, ccy, pin);
            case ATM -> from.atm(in.pan(), in.expiry(), amount, ccy, pin);
            case ECOM -> from.ecom(in.pan(), in.expiry(), amount, ccy, in.cvc2(), c.authenticated);
        };
        if (in.currency().equals("JPY")) {
            m.set(49, "392"); // on purpose not in the currency table
        }
        m.set(41, terminalId);
        return m;
    }

    private ISOMsg exchange(ISOMsg req, String label, StringBuilder log) throws IOException, ISOException, InterruptedException {
        long start = System.nanoTime();
        log.append(MessagePrinter.format(LocalDateTime.now().format(TIME) + "  >>> SENT" + label, req, false));
        ISOMsg resp = terminal.send(req, TERMINAL_TIMEOUT_MS);
        long ms = (System.nanoTime() - start) / 1_000_000;
        if (req.getMTI().equals("0800") && resp != null && "00".equals(resp.getString(39))) {
            String code = req.getString(70);
            signedOn = code.equals("001") || (signedOn && !code.equals("002"));
        }
        log.append(resp == null ? "\nNo response within " + TERMINAL_TIMEOUT_MS + " ms\n"
                : MessagePrinter.format(LocalDateTime.now().format(TIME) + "  <<< RECEIVED after " + ms + " ms", resp, false));
        return resp;
    }

    // ---------------------------------------------------------------- database

    private void resetCards() throws SQLException {
        long id = cases.firstCardId;
        for (McCards.TestCard c : cases.cards) {
            db.update("UPDATE account SET ledger_balance = ?, hold_balance = 0 WHERE account_id = ?", Db.amount(c.balance()), id);
            db.update("UPDATE auth_hold SET status = 'RELEASED', released_at = ? WHERE account_id = ? AND status = 'OPEN'", LocalDateTime.now(), id);
            db.update("UPDATE card SET wrong_pin_tries = 0, limits_reset_at = ? WHERE card_id = ?", LocalDateTime.now(), id);
            id++;
        }
        db.commit();
    }

    private long maxId(String table, String column) throws SQLException {
        long id = db.first("SELECT COALESCE(MAX(" + column + "), 0) AS n FROM " + table).num("n");
        db.commit();
        return id;
    }

    private boolean waitForAdvice(long lastNetworkId) throws Exception {
        long deadline = System.currentTimeMillis() + slowDelayMs + 6_000;
        while (System.currentTimeMillis() < deadline) {
            Db.Row r = db.first("SELECT COUNT(*) AS total, COALESCE(SUM(CASE WHEN s.status = 'DELIVERED' THEN 1 ELSE 0 END), 0) AS done"
                    + " FROM saf_queue s JOIN network_txn n ON n.network_txn_id = s.network_txn_id WHERE n.network_txn_id > ? AND n.terminal_id = ?",
                    lastNetworkId, terminalId);
            db.commit();
            if (r.num("total") == 0) {
                return false;
            }
            if (r.num("done") == r.num("total")) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }

    private void databaseChecks(Case c, Inputs in, List<Check> checks, List<Db.Row> networkRows, List<Db.Row> outgoing) throws SQLException {
        String by = networkRows.isEmpty() ? "refused before logging" : networkRows.get(networkRows.size() - 1).str("responded_by");
        checks.add(value("Answered by", "Who made the decision", c.code.equals("91") && c.channel == Channel.NET ? "refused before logging"
                : c.by == SimCases.By.STAND_IN ? "STIP" : c.by.name(), by));
        if (c.ledger != null) {
            Db.Row a = db.first("SELECT a.ledger_balance, a.hold_balance FROM account a JOIN card c ON c.account_id = a.account_id WHERE c.pan = ?", in.pan());
            checks.add(value("Ledger", "Account ledger balance (INR)", Iso.inr(c.ledger), a == null ? "no such account" : Iso.inr(a.minor("ledger_balance"))));
            checks.add(value("Hold", "Amount on hold (INR)", Iso.inr(c.hold), a == null ? "no such account" : Iso.inr(a.minor("hold_balance"))));
        }
        checks.add(value("Outgoing", "Records for the outgoing file", String.valueOf(c.outgoing), String.valueOf(outgoing.size())));
        if (c.section() == SimCases.Section.REFUND) {
            long credit = outgoing.stream().filter(Simulator::isCredit).mapToLong(r -> r.minor("txn_amount") - r.minor("reversed_amount")).sum();
            checks.add(value("Credit", "Refunded in the outgoing file (" + in.currency() + ")", Iso.inr(c.credit), Iso.inr(credit)));
        }
        db.commit();
    }

    private static boolean isCredit(Db.Row r) {
        return r.str("processing_code").startsWith("20");
    }

    private static Check value(String field, String name, String expected, String actual) {
        boolean ok = expected.equals(actual);
        return new Check(field, name, null, expected, actual, ok ? "PASS" : "FAIL",
                ok ? "checked in the database" : "Expected " + expected + " but found " + actual + ".");
    }

    private void save(Case c, LocalDateTime started, List<Check> checks, ISOMsg resp, Map<String, Object> result, String runBy) throws SQLException {
        long runId = db.insert("test_run", "run_id", "scheme", scheme.name(), "run_by", runBy, "test_id", c.id, "channel", c.device().name(), "title", c.title, "started_at", started,
                "result", result.get("result"), "checks_passed", result.get("passed"), "checks_total", result.get("total"),
                "response_code", resp == null ? null : resp.getString(39), "output_folder", result.get("folder"));
        int n = 1;
        for (Check k : checks) {
            db.insert("test_check", null, "run_id", runId, "check_no", n++, "field_name", k.field() + " " + k.name(),
                    "expected", cut(k.expected()), "actual", cut(k.actual()), "result", k.result());
        }
        db.commit();
    }

    private static String cut(String s) {
        return s == null || s.length() <= 400 ? s : s.substring(0, 400);
    }

    // ---------------------------------------------------------------- results and files

    private static Map<String, Object> result(List<Check> checks, ISOMsg resp, LocalDateTime started, StringBuilder log) {
        long failed = checks.stream().filter(k -> k.result().equals("FAIL")).count();
        long passed = checks.stream().filter(k -> k.result().equals("PASS")).count();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("result", failed == 0 ? "PASS" : "FAIL");
        m.put("passed", passed);
        m.put("total", passed + failed);
        m.put("responseCode", resp == null ? null : resp.getString(39) + " " + Iso.describeCode(resp.getString(39)));
        m.put("ms", java.time.Duration.between(started, LocalDateTime.now()).toMillis());
        m.put("checks", checks.stream().map(Check::json).toList());
        m.put("log", log.toString());
        return m;
    }

    private static void appendReasons(StringBuilder log, List<Db.Row> networkRows, List<Db.Row> authRows) {
        log.append("\nWhat the network recorded\n");
        if (networkRows.isEmpty()) {
            log.append("    no transaction\n");
        }
        for (Db.Row r : networkRows) {
            log.append("    ").append(r.str("mti")).append(" STAN ").append(r.str("stan")).append(": ").append(r.str("response_code"))
                    .append(" by ").append(r.str("responded_by")).append(" - ").append(r.str("reason")).append('\n');
        }
        log.append("What the issuer recorded\n");
        if (authRows.isEmpty()) {
            log.append("    nothing: the request never reached it\n");
        }
        for (Db.Row r : authRows) {
            log.append("    ").append(r.str("mti")).append(" STAN ").append(r.str("stan")).append(": ").append(r.str("response_code"))
                    .append(" by ").append(r.str("responded_by")).append(" - ").append(r.str("reason")).append('\n');
        }
    }

    private void writeFiles(Case c, LocalDateTime started, List<Check> checks, List<Db.Row> networkRows, List<Db.Row> authRows,
            List<Db.Row> outgoing, StringBuilder log, Map<String, Object> result) throws IOException {
        String folder = started.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + "_" + scheme.name() + "_" + c.id;
        Path dir = Files.createDirectories(output.resolve(folder));
        List<String> files = new ArrayList<>();

        String date = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        if (outgoing.isEmpty()) {
            result.put("outgoingNote", c.channel == Channel.ATM || c.cash ? "No outgoing file: ATM is a single message, so it is never presented."
                    : c.networkCode != null ? "No outgoing file: network management messages carry no money."
                    : networkRows.stream().anyMatch(r -> "PREAUTH".equals(r.str("status"))) ? "No outgoing file: a pre-authorization is presented only after its completion."
                    : c.scenario == Scenario.VOID_NEXT_DAY ? "No outgoing file today: the sale went out with yesterday's."
                    : "No outgoing file: there is no approved amount left to present.");
        } else {
            String name = scheme.name() + "_OUTGOING_" + date + ".txt";
            Files.write(dir.resolve(name), outgoingFile(outgoing), StandardCharsets.UTF_8);
            files.add(name);
        }
        Files.write(dir.resolve("AUTHLOG_" + date + ".csv"), authLog(networkRows, authRows), StandardCharsets.UTF_8);
        files.add("AUTHLOG_" + date + ".csv");

        List<String> compared = new ArrayList<>(List.of("field,name,sent,expected,actual,result,note"));
        for (Check k : checks) {
            compared.add(csv(k.field(), k.name(), k.sent(), k.expected(), k.actual(), k.result(), k.note()));
        }
        Files.write(dir.resolve("comparison.csv"), compared, StandardCharsets.UTF_8);
        files.add("comparison.csv");

        log.append("\nResult: ").append(result.get("result")).append(", ").append(result.get("passed")).append(" of ").append(result.get("total"))
                .append(" checks passed\n");
        for (Check k : checks) {
            if (k.result().equals("FAIL")) {
                log.append("    FAIL ").append(k.field()).append(" ").append(k.name()).append(": ").append(k.note()).append('\n');
            }
        }
        Files.writeString(dir.resolve("messages.log"), log.toString(), StandardCharsets.UTF_8);
        files.add("messages.log");
        result.put("folder", folder);
        result.put("path", dir.toAbsolutePath().normalize().toString());
        result.put("files", files);
        System.out.println(log);
        System.out.println("Files: " + dir.toAbsolutePath().normalize());
    }

    /** What the acquirer would present to the network: amounts in the transaction currency only. A practice layout, not the network's own. */
    private List<String> outgoingFile(List<Db.Row> rows) {
        List<String> lines = new ArrayList<>();
        lines.add("H|" + scheme.name() + "-STYLE OUTGOING (practice layout)|ACQUIRER=" + MessageFactory.ACQUIRER_ID + "|BUSINESS_DATE=" + LocalDate.now());
        lines.add("# D|TXN_CODE|ARN|PAN|AUTH_CODE|RRN|NETWORK_REF|CHANNEL|MCC|MERCHANT|ACQ_COUNTRY|TXN_CCY|TXN_AMOUNT|DEBIT_CREDIT");
        long total = 0;
        for (Db.Row r : rows) {
            long amount = r.minor("txn_amount") - r.minor("reversed_amount");
            total += amount;
            lines.add(String.join("|", "D", isCredit(r) ? scheme.refundCode() : scheme.purchaseCode, SchemeFiles.arn(LocalDate.now(), r.num("network_txn_id")), r.str("pan_masked"), r.str("auth_code"),
                    r.str("rrn"), r.str("network_ref"), r.str("channel"), r.str("mcc"), r.str("merchant_name"), r.str("acquirer_country"),
                    r.str("txn_currency"), Db.amount(amount).toPlainString(), isCredit(r) ? "C" : "D"));
        }
        lines.add("T|DETAIL_RECORDS=" + rows.size() + "|HASH_TOTAL=" + Db.amount(total).toPlainString());
        return lines;
    }

    private static List<String> authLog(List<Db.Row> networkRows, List<Db.Row> authRows) {
        List<String> lines = new ArrayList<>(List.of("log,mti,channel,stan,rrn,network_ref,pan,txn_currency,txn_amount,billing_amount,"
                + "response_code,auth_code,responded_by,status,reason"));
        for (Db.Row r : networkRows) {
            lines.add(authLine("NETWORK", r));
        }
        for (Db.Row r : authRows) {
            lines.add(authLine("ISSUER", r));
        }
        return lines;
    }

    private static String authLine(String source, Db.Row r) {
        return csv(source, r.str("mti"), r.str("channel"), r.str("stan"), r.str("rrn"), r.str("network_ref"), r.str("pan_masked"), r.str("txn_currency"),
                Db.amount(r.minor("txn_amount")).toPlainString(), Db.amount(r.minor("billing_amount")).toPlainString(), r.str("response_code"),
                r.str("auth_code"), r.str("responded_by"), r.str("status"), r.str("reason"));
    }

    private static String csv(String... values) {
        List<String> out = new ArrayList<>();
        for (String v : values) {
            out.add(v == null ? "" : v.matches("[^\",\\n]*") ? v : "\"" + v.replace("\"", "\"\"") + "\"");
        }
        return String.join(",", out);
    }

    /** One of the files a run wrote, or null when there is no such file. */
    Path file(String folder, String name) {
        if (!folder.matches("[0-9]{8}-[0-9]{6}-[0-9]{3}_[A-Z]+_[A-Z]+-[A-Z0-9]+") || !name.matches("[A-Za-z0-9_]+\\.(txt|csv|log)")) {
            return null;
        }
        Path p = output.resolve(folder).resolve(name);
        return Files.isRegularFile(p) ? p : null;
    }

    @Override
    public void close() throws Exception {
        terminal.close();
        network.close();
        if (issuer != null) {
            issuer.close();
            issuerDb.close();
        }
        networkDb.close();
        db.close();
    }
}
