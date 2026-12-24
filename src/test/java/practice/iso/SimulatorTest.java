package practice.iso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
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
import org.junit.jupiter.params.provider.MethodSource;

/** Every test case in the web simulator must pass as shipped, and a wrong answer must be reported as wrong. */
class SimulatorTest {

    @TempDir
    static Path output;
    private static Simulator simulator;
    private static Db check;

    @BeforeAll
    static void start() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=Oracle;DB_CLOSE_DELAY=-1";
        check = Db.open(url, "sa", "");
        McSetup.create(check);
        simulator = new Simulator(() -> Db.open(url, "sa", ""), output, 700, 1_300);
        assertEquals("PASS", simulator.networkMessage("001").get("result"));
    }

    @AfterAll
    static void stop() throws Exception {
        simulator.close();
        check.update("SHUTDOWN");
    }

    static Stream<String> ids() {
        return SimCases.ALL.stream().map(c -> c.id);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ids")
    void everyCasePasses(String id) throws Exception {
        SimCases.Case c = SimCases.byId(id);
        Map<String, Object> r = simulator.run(c, inputs(c), c.code);
        assertEquals("PASS", r.get("result"), () -> id + " failed checks: " + failures(r));

        @SuppressWarnings("unchecked")
        List<String> files = (List<String>) r.get("files");
        boolean hasOutgoing = files.stream().anyMatch(f -> f.startsWith("MC_OUTGOING"));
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
        SimCases.Case c = SimCases.byId("POS-01");
        Map<String, Object> r = simulator.run(c, new Simulator.Inputs(SimCases.BLOCKED.pan(), "2912", "", "1234", 1_500_00, "INR"), "00");
        assertEquals("FAIL", r.get("result"));
        String failed = failures(r);
        assertTrue(failed.contains("39: Expected 00 Approved but received 62 Restricted card."), failed);
        assertTrue(failed.contains("38: Missing from the response"), failed);
        assertTrue(failed.contains("Hold: Expected 1,500.00 but found 0.00."), failed);
        assertTrue(failed.contains("Outgoing: Expected 1 but found 0."), failed);
        assertEquals("FAIL", check.first("SELECT result FROM test_run ORDER BY run_id DESC").str("result"));
    }

    @Test
    @DisplayName("Signed off: transactions get 91 and the test turns red; sign-on fixes it")
    void signedOff() throws Exception {
        simulator.networkMessage("002");
        SimCases.Case c = SimCases.byId("POS-02");
        Map<String, Object> r = simulator.run(c, inputs(c), "00");
        assertEquals("FAIL", r.get("result"));
        assertTrue(failures(r).contains("received 91"), failures(r));
        simulator.networkMessage("001");
        assertEquals("PASS", simulator.run(c, inputs(c), "00").get("result"));
    }

    @Test
    @DisplayName("Other cards keep their balances and open holds")
    void otherCardsUntouched() throws Exception {
        check.update("UPDATE account SET ledger_balance = 123.45, hold_balance = 10 WHERE account_id = 1");
        check.commit();
        SimCases.Case c = SimCases.byId("POS-01");
        simulator.run(c, inputs(c), "00");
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
            assertEquals(McCards.ALL.size() + SimCases.CARDS.size(), old.first("SELECT COUNT(*) AS n FROM card").num("n"));
        }
    }

    @Test
    @DisplayName("The file reader refuses anything outside the run folders")
    void fileReaderIsSafe() {
        assertNull(simulator.file("..", "messages.log"));
        assertNull(simulator.file("20260101-000000-000_POS-01", "..\\..\\pom.xml"));
        assertNull(simulator.file("20260101-000000-000_POS-01", "missing.txt"));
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
