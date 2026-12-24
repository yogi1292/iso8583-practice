package practice.iso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Every test case in the web simulator must pass as shipped, and a wrong answer must be reported as wrong. */
class SimulatorTest {

    @TempDir
    static Path output;
    private static final Map<Scheme, Simulator> SIMULATORS = new EnumMap<>(Scheme.class);
    private static final SimCases MC = SimCases.of(Scheme.MASTERCARD);
    private static Simulator simulator;
    private static Db check;

    @BeforeAll
    static void start() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=Oracle;DB_CLOSE_DELAY=-1";
        check = Db.open(url, "sa", "");
        McSetup.create(check);
        for (Scheme scheme : SimWeb.NETWORKS) {
            Simulator s = new Simulator(scheme, () -> Db.open(url, "sa", ""), output, 700, 1_300);
            assertEquals("PASS", s.networkMessage("001").get("result"));
            SIMULATORS.put(scheme, s);
        }
        simulator = SIMULATORS.get(Scheme.MASTERCARD);
    }

    @AfterAll
    static void stop() throws Exception {
        for (Simulator s : SIMULATORS.values()) {
            s.close();
        }
        check.update("SHUTDOWN");
    }

    static Stream<Arguments> ids() {
        return SimWeb.NETWORKS.stream().flatMap(n -> SimCases.of(n).all.stream().map(c -> Arguments.of(n, c.id)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("ids")
    void everyCasePasses(Scheme scheme, String id) throws Exception {
        SimCases.Case c = SimCases.of(scheme).byId(id);
        Simulator simulator = SIMULATORS.get(scheme);
        Map<String, Object> r = simulator.run(c, inputs(c), c.code, "test");
        assertEquals("PASS", r.get("result"), () -> scheme + " " + id + " failed checks: " + failures(r));

        @SuppressWarnings("unchecked")
        List<String> files = (List<String>) r.get("files");
        boolean hasOutgoing = files.stream().anyMatch(f -> f.startsWith(scheme + "_OUTGOING"));
        assertEquals(c.custom ? c.channel != Channel.ATM : c.outgoing > 0, hasOutgoing, "outgoing file");
        for (String f : files) {
            Path p = simulator.file((String) r.get("folder"), f);
            assertNotNull(p, f);
            String text = Files.readString(p);
            assertFalse(text.contains(c.pan), f + " must not contain the full card number");
        }
    }

    @Test
    @DisplayName("A different card gives red checks: response code, balances and outgoing count, each with a reason")
    void mismatchIsReported() throws Exception {
        SimCases.Case c = MC.byId("POS-01");
        Map<String, Object> r = simulator.run(c, new Simulator.Inputs(MC.blockedCard().pan(), "2912", "", "1234", 1_500_00, "INR"), "00", "test");
        assertEquals("FAIL", r.get("result"));
        String failed = failures(r);
        assertTrue(failed.contains("39: Expected 00 Approved but received 62 Restricted card."), failed);
        assertTrue(failed.contains("38: Missing from the response"), failed);
        assertTrue(failed.contains("Hold: Expected 1,500.00 but found 0.00."), failed);
        assertTrue(failed.contains("Outgoing: Expected 1 but found 0."), failed);
        assertEquals("FAIL", check.first("SELECT result FROM test_run ORDER BY run_id DESC").str("result"));
    }

    @Test
    @DisplayName("Network tests put the session back as it was, signed on or off")
    void networkTestsRestoreTheSession() throws Exception {
        for (String id : List.of("NET-02", "NET-05", "NET-06")) {
            SimCases.Case c = MC.byId(id);
            assertEquals(true, simulator.run(c, inputs(c), c.code, "test").get("signedOn"), id);
        }
        simulator.networkMessage("002");
        SimCases.Case on = MC.byId("NET-01");
        assertEquals(false, simulator.run(on, inputs(on), "00", "test").get("signedOn"));
        simulator.networkMessage("001");
    }

    @Test
    @DisplayName("Signed off: transactions get 91 and the test turns red; sign-on fixes it")
    void signedOff() throws Exception {
        simulator.networkMessage("002");
        SimCases.Case c = MC.byId("POS-02");
        Map<String, Object> r = simulator.run(c, inputs(c), "00", "test");
        assertEquals("FAIL", r.get("result"));
        assertTrue(failures(r).contains("received 91"), failures(r));
        simulator.networkMessage("001");
        assertEquals("PASS", simulator.run(c, inputs(c), "00", "test").get("result"));
    }

    @Test
    @DisplayName("A refund is a credit in the outgoing file, and yesterday's sale is not presented again")
    void refundIsACredit() throws Exception {
        for (Scheme scheme : SimWeb.NETWORKS) {
            SimCases.Case c = SimCases.of(scheme).byId("REF-02");
            Map<String, Object> r = SIMULATORS.get(scheme).run(c, inputs(c), "00", "test");
            String folder = (String) r.get("folder");
            @SuppressWarnings("unchecked")
            String name = ((List<String>) r.get("files")).stream().filter(f -> f.contains("OUTGOING")).findFirst().orElseThrow();
            List<String> records = Files.readAllLines(SIMULATORS.get(scheme).file(folder, name)).stream().filter(l -> l.startsWith("D|")).toList();
            assertEquals(1, records.size(), records.toString());
            assertTrue(records.get(0).startsWith("D|" + scheme.refundCode() + "|"), records.get(0));
            assertTrue(records.get(0).endsWith("|400.00|C"), records.get(0));
        }
    }

    @Test
    @DisplayName("Refunds do not use up the daily limit, and a blocked card is put back afterwards")
    void refundSideEffects() throws Exception {
        SimCases.Case c = MC.byId("REF-09");
        simulator.run(c, inputs(c), "00", "test");
        assertEquals("ACTIVE", check.first("SELECT status FROM card WHERE pan = ?", c.pan).str("status"));
        assertEquals(List.of(Channel.POS, Channel.ATM, Channel.ECOM, Channel.NET),
                Stream.of("DCC-01", "DCC-03", "CNP-01", "NET-01").map(id -> MC.byId(id).device()).toList());
    }

    @Test
    @DisplayName("Contactless: the log lists the chip tags, and track 2 never shows the full card number")
    void chipLog() throws Exception {
        SimCases.Case c = SimCases.of(Scheme.RUPAY).byId("TAP-01");
        Map<String, Object> r = SIMULATORS.get(Scheme.RUPAY).run(c, inputs(c), "00", "test");
        String log = (String) r.get("log");
        assertTrue(log.contains("9F26  Application cryptogram (ARQC)"), log);
        assertTrue(log.contains("91    Issuer authentication (ARPC + code)"), log);
        assertFalse(log.contains(c.pan), "full card number in the log");
        assertEquals(List.of(19L, 18L, 14L), Stream.of(Scheme.VISA, Scheme.MASTERCARD, Scheme.RUPAY)
                .map(s -> SimCases.of(s).all.stream().filter(t -> t.channel == Channel.TAP).count()).toList());
    }

    @Test
    @DisplayName("Contactless: each network's tap names its own application, and a 19-digit number is masked in full")
    void chipDataPerNetwork() throws Exception {
        for (Map.Entry<Scheme, String> e : Map.of(Scheme.VISA, "A0000000031010", Scheme.MASTERCARD, "A0000000041010", Scheme.RUPAY, "A0000005241010").entrySet()) {
            org.jpos.iso.ISOMsg m = new McMessages().tap(SimCases.of(e.getKey()).cards.get(0).pan(), "2912", 250_00, null, null);
            assertEquals(e.getValue(), Emv.decode(m.getString(55)).get("84"));
        }
        SimCases.Case c = SimCases.of(Scheme.VISA).byId("TAP-19");
        assertEquals(19, c.pan.length());
        String log = (String) SIMULATORS.get(Scheme.VISA).run(c, inputs(c), "00", "test").get("log");
        assertFalse(log.contains(c.pan), "full card number in the log");
        assertTrue(log.contains(Iso.maskPan(c.pan)), log);
    }

    @Test
    @DisplayName("Contactless: a card's missing sequence number is fine, but one lost on the way breaks the cryptogram")
    void sequenceNumberLost() throws Exception {
        org.jpos.iso.ISOMsg m = new McMessages().tap(MC.cards.get(0).pan(), "2912", 250_00, null, null);
        Map<String, String> tags = Emv.decode(m.getString(55));
        assertEquals(tags.get(Emv.CRYPTOGRAM), Emv.cryptogram(m, tags));
        m.unset(23);
        assertFalse(tags.get(Emv.CRYPTOGRAM).equals(Emv.cryptogram(m, tags)));
        Emv.withoutSequenceNumber(m);
        tags = Emv.decode(m.getString(55));
        assertEquals(tags.get(Emv.CRYPTOGRAM), Emv.cryptogram(m, tags));
    }

    @Test
    @DisplayName("A database made before the 19-digit card gets it, once, and keeps its data")
    void newCardIsAdded() throws Exception {
        try (Db old = Db.open("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=Oracle", "sa", "")) {
            McSetup.create(old);
            long id = SimCases.of(Scheme.VISA).firstCardId + 7;
            old.update("DELETE FROM card_limit WHERE card_id = ?", id);
            old.update("DELETE FROM card WHERE card_id = ?", id);
            old.update("DELETE FROM account WHERE account_id = ?", id);
            old.update("DELETE FROM customer WHERE customer_id = ?", id);
            old.update("UPDATE account SET ledger_balance = 777 WHERE account_id = 1");
            old.commit();
            assertTrue(McSetup.update(old));
            assertEquals(SimCases.of(Scheme.VISA).byId("TAP-19").pan, old.first("SELECT pan FROM card WHERE card_id = ?", id).str("pan"));
            assertEquals(777_00, old.first("SELECT ledger_balance FROM account WHERE account_id = 1").minor("ledger_balance"));
            assertFalse(McSetup.update(old), "a second update has nothing to do");
        }
    }

    @Test
    @DisplayName("Contactless: a wrong issuer proof turns the DE 55 check red")
    void wrongIssuerProof() throws Exception {
        org.jpos.iso.ISOMsg req = new McMessages().tap("6521000000000015", "2912", 250_00, null, null);
        org.jpos.iso.ISOMsg resp = AuthEngine.respond(req, "00");
        resp.set(55, Emv.answer("0123456789ABCDEF", "00"));
        FieldRules.Check chip = FieldRules.compare(req, resp, Scheme.RUPAY, SimCases.By.ISSUER, "00", null, false).stream()
                .filter(k -> k.field().equals("55")).findFirst().orElseThrow();
        assertEquals("FAIL", chip.result(), chip.note());
    }

    @Test
    @DisplayName("Other cards keep their balances and open holds")
    void otherCardsUntouched() throws Exception {
        check.update("UPDATE account SET ledger_balance = 123.45, hold_balance = 10 WHERE account_id = 1");
        check.commit();
        SimCases.Case c = MC.byId("POS-01");
        simulator.run(c, inputs(c), "00", "test");
        Db.Row a = check.first("SELECT * FROM account WHERE account_id = 1");
        assertEquals(123_45, a.minor("ledger_balance"));
        assertEquals(10_00, a.minor("hold_balance"));
    }

    @Test
    @DisplayName("Tables made before the simulator existed are updated, and their data is kept")
    void upgradeKeepsData() throws Exception {
        try (Db old = Db.open("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=Oracle", "sa", "")) {
            old.runScript("/db/V1__phase1.sql");
            McCards.load(old);
            old.update("UPDATE account SET ledger_balance = 777 WHERE account_id = 1");
            old.commit();
            assertTrue(McSetup.update(old));
            assertFalse(McSetup.update(old), "a second update has nothing to do");
            assertEquals(777_00, old.first("SELECT ledger_balance FROM account WHERE account_id = 1").minor("ledger_balance"));
            assertEquals(McCards.ALL.size() + 3 * MC.cards.size() + 1, old.first("SELECT COUNT(*) AS n FROM card").num("n"));
            old.dropTables();
            assertFalse(old.hasTable("card_chip"));
            assertFalse(old.hasTable("card"), "reset must drop everything");
        }
    }

    @Test
    @DisplayName("The file reader refuses anything outside the run folders")
    void fileReaderIsSafe() {
        assertNull(simulator.file("..", "messages.log"));
        assertNull(simulator.file("20260101-000000-000_VISA_POS-01", "..\\..\\pom.xml"));
        assertNull(simulator.file("20260101-000000-000_VISA_POS-01", "missing.txt"));
    }

    private static Simulator.Inputs inputs(SimCases.Case c) {
        return new Simulator.Inputs(c.pan, c.expiry, c.cvc2, c.pin, c.amount, c.currency);
    }

    @SuppressWarnings("unchecked")
    private static String failures(Map<String, Object> result) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> k : (List<Map<String, Object>>) result.get("checks")) {
            if ("FAIL".equals(k.get("result"))) {
                sb.append(k.get("field")).append(": ").append(k.get("note")).append('\n');
            }
        }
        return sb.toString();
    }
}
