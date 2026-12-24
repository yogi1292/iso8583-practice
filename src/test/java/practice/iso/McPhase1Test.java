package practice.iso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;

import org.jpos.iso.ISOMsg;
import org.jpos.iso.ISOUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Phase 1 end to end: terminal, network and issuer over real TCP connections,
 * with a fresh in-memory database for every test. Results are checked in the
 * response and in the database.
 */
class McPhase1Test {

    private static final McCards.TestCard ACTIVE = McCards.ALL.get(0);   // INR 50,000.00
    private static final McCards.TestCard LOW = McCards.ALL.get(1);      // INR 500.00
    private static final McCards.TestCard INTL_OFF = McCards.ALL.get(2);
    private static final McCards.TestCard ECOM_OFF = McCards.ALL.get(3);
    private static final McCards.TestCard BLOCKED = McCards.ALL.get(4);
    private static final McCards.TestCard LOST = McCards.ALL.get(5);
    private static final McCards.TestCard EXPIRED = McCards.ALL.get(6);
    private static final long OPENING = 50_000_00;
    private static final long ISSUER_TIMEOUT = 700;
    private static final long WAIT = 6_000;

    private String url;
    private Db issuerDb;
    private Db networkDb;
    private Db check;
    private IssuerHost issuer;
    private int issuerPort;
    private McNetwork network;
    private TerminalClient terminal;
    private final McMessages messages = new McMessages();

    @BeforeEach
    void start() throws Exception {
        url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=Oracle;DB_CLOSE_DELAY=-1";
        check = Db.open(url, "sa", "");
        McSetup.create(check);
        networkDb = Db.open(url, "sa", "");
        startIssuer(0);
        network = new McNetwork(networkDb, "localhost", issuerPort, ISSUER_TIMEOUT, 150, false);
        terminal = new TerminalClient("localhost", network.start(0), false);
        terminal.connect();
        assertEquals("00", code(messages.network("001")));
    }

    private void startIssuer(int port) throws Exception {
        issuerDb = Db.open(url, "sa", "");
        DbIssuer engine = new DbIssuer(issuerDb);
        engine.setSlowResponse(777_00, 1_500);
        issuer = new IssuerHost(engine, false);
        issuerPort = issuer.start(port);
    }

    private void stopIssuer() throws Exception {
        issuer.close();
        issuerDb.close();
        Thread.sleep(300); // let the network notice
    }

    @AfterEach
    void stop() throws Exception {
        terminal.close();
        network.close();
        issuer.close();
        check.update("SHUTDOWN");
    }

    // ------------------------------------------------------------ POS

    @Test
    @DisplayName("POS chip and PIN: 00, hold placed, ledger unchanged, both logs share the network reference")
    void posApproved() throws Exception {
        ISOMsg resp = send(messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 1_500_00, null, ACTIVE.pin()));
        assertEquals("00", resp.getString(39));
        assertEquals(6, resp.getString(38).length());
        assertTrue(resp.getString(63).startsWith("MCC"));
        assertEquals(4, resp.getString(15).length());
        assertBalances(1, OPENING, 1_500_00);

        Db.Row net = check.first("SELECT * FROM network_txn WHERE channel = 'POS'");
        Db.Row auth = check.first("SELECT * FROM auth_txn WHERE channel = 'POS'");
        assertEquals(net.str("network_ref"), auth.str("network_ref"));
        assertEquals(net.str("auth_code"), auth.str("auth_code"));
        assertEquals("ISSUER", net.str("responded_by"));
        assertEquals("OPEN", check.first("SELECT status FROM auth_hold").str("status"));
    }

    @Test
    @DisplayName("Contactless POS works without a PIN; a wrong PIN gets 55, 55, 75 and then locks")
    void posPin() throws Exception {
        assertEquals("00", code(messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 100_00, null, null)));
        assertEquals("55", code(messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 100_00, null, "9999")));
        assertEquals("55", code(messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 100_00, null, "9999")));
        assertEquals("75", code(messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 100_00, null, "9999")));
        assertEquals("75", code(messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 100_00, null, ACTIVE.pin())));
    }

    @Test
    @DisplayName("Foreign POS: the network, not the terminal, adds DE 6, 10 and 51; the issuer adds 3.5%")
    void posForeign() throws Exception {
        ISOMsg req = messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 100_00, Iso.currency("USD"), ACTIVE.pin());
        assertFalse(req.hasField(6));
        ISOMsg resp = send(req);
        assertEquals("00", resp.getString(39));
        assertEquals("000000840000", resp.getString(6));
        assertEquals("40840000", resp.getString(10));
        assertEquals("356", resp.getString(51));
        assertBalances(1, OPENING, 8_694_00);
        assertEquals("57", code(messages.pos(INTL_OFF.pan(), INTL_OFF.expiry(), 10_00, Iso.currency("USD"), null)));
    }

    // ------------------------------------------------------------ ATM

    @Test
    @DisplayName("ATM: 0200 debits the ledger at once with no hold; balance inquiry reads it back")
    void atmApproved() throws Exception {
        ISOMsg resp = send(messages.atm(ACTIVE.pan(), ACTIVE.expiry(), 2_000_00, null, ACTIVE.pin()));
        assertEquals("0210", resp.getMTI());
        assertEquals("00", resp.getString(39));
        assertBalances(1, OPENING - 2_000_00, 0);
        assertEquals(0, count("auth_hold", "1 = 1"));

        ISOMsg inquiry = send(messages.atmBalance(ACTIVE.pan(), ACTIVE.expiry(), ACTIVE.pin()));
        assertEquals("0001356C0000048000000002356C000004800000", inquiry.getString(54));
    }

    @Test
    @DisplayName("ATM: no PIN gets 55; per-transaction and daily limits get 61")
    void atmLimits() throws Exception {
        assertEquals("55", code(messages.atm(ACTIVE.pan(), ACTIVE.expiry(), 100_00, null, null)));
        assertEquals("61", code(messages.atm(ACTIVE.pan(), ACTIVE.expiry(), 10_000_01, null, ACTIVE.pin())));
        assertEquals("00", code(messages.atm(ACTIVE.pan(), ACTIVE.expiry(), 10_000_00, null, ACTIVE.pin())));
        assertEquals("00", code(messages.atm(ACTIVE.pan(), ACTIVE.expiry(), 10_000_00, null, ACTIVE.pin())));
        assertEquals("61", code(messages.atm(ACTIVE.pan(), ACTIVE.expiry(), 100_00, null, ACTIVE.pin())), "daily limit used up");
    }

    // ------------------------------------------------------------ ECOM

    @Test
    @DisplayName("ECOM with CVC2 and 3-D Secure: 00, CVC2 result M, and CVC2 is never sent back or stored")
    void ecomApproved() throws Exception {
        ISOMsg resp = send(ecom(ACTIVE, 1_200_00, ACTIVE.cvc2(), true));
        assertEquals("00", resp.getString(39));
        assertEquals("M", De48.of(resp).get(De48.CVC2_RESULT));
        assertEquals(null, De48.of(resp).get(De48.CVC2));
        Db.Row auth = check.first("SELECT * FROM auth_txn WHERE channel = 'ECOM'");
        assertEquals("M", auth.str("cvc2_result"));
        assertEquals("212", auth.str("security_level"));
        assertBalances(1, OPENING, 1_200_00);
    }

    @Test
    @DisplayName("ECOM declines: wrong CVC2 05/N, no 3-D Secure 05, tampered amount 63, channel off 57")
    void ecomDeclines() throws Exception {
        String wrong = ACTIVE.cvc2().equals("000") ? "001" : "000";
        ISOMsg resp = send(ecom(ACTIVE, 100_00, wrong, true));
        assertEquals("05", resp.getString(39));
        assertEquals("N", De48.of(resp).get(De48.CVC2_RESULT));
        assertEquals("05", code(ecom(ACTIVE, 100_00, ACTIVE.cvc2(), false)));

        ISOMsg tampered = ecom(ACTIVE, 100_00, ACTIVE.cvc2(), true);
        tampered.set(4, "000000900000"); // authenticated for 100.00, submitted for 9,000.00
        assertEquals("63", code(tampered));
        assertEquals("57", code(ecom(ECOM_OFF, 100_00, ECOM_OFF.cvc2(), true)));
        assertBalances(1, OPENING, 0);
    }

    // ------------------------------------------------------------ declines and routing

    @Test
    @DisplayName("Card and routing declines: 51, 62, 41, 54, 14, 15, 12, 94")
    void declines() throws Exception {
        assertEquals("51", code(tap(LOW, 501_00)));
        assertEquals("62", code(tap(BLOCKED, 100_00)));
        assertEquals("41", code(tap(LOST, 100_00)));
        assertEquals("54", code(tap(EXPIRED, 100_00)));
        assertEquals("14", code(messages.pos("5555555555554445", "2812", 100_00, null, null)), "fails Luhn");
        assertEquals("14", code(messages.pos("5555555555554477", "2812", 100_00, null, null)), "valid number, no such card");
        assertEquals("15", code(messages.pos("4111111111111111", "2812", 100_00, null, null)), "Visa card on this network");

        ISOMsg yen = tap(ACTIVE, 100_00);
        yen.set(49, "392");
        assertEquals("12", code(yen), "no exchange rate");

        ISOMsg once = tap(ACTIVE, 100_00);
        assertEquals("00", code(once));
        assertEquals("94", code(once));
        assertBalances(1, OPENING, 100_00);
    }

    @Test
    @DisplayName("An acquirer that has not signed on gets 91")
    void notSignedOn() throws Exception {
        assertEquals("00", code(messages.network("002")));
        assertEquals("91", code(tap(ACTIVE, 100_00)));
    }

    // ------------------------------------------------------------ reversals

    @Test
    @DisplayName("Partial then full reversal of a foreign purchase, including the fee; a repeat changes nothing")
    void reversals() throws Exception {
        ISOMsg req = messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 100_00, Iso.currency("USD"), null);
        assertEquals("00", code(req));
        assertEquals("00", code(messages.reversal(req, 60_00L, "17")));
        assertBalances(1, OPENING, 5_040_00 + 176_40);
        assertEquals("13", code(messages.reversal(req, 80_00L, "17")), "cannot raise the amount again");
        assertEquals("00", code(messages.reversal(req, null, "17")));
        assertBalances(1, OPENING, 0);
        assertEquals("00", code(messages.reversal(req, null, "17")));
        assertBalances(1, OPENING, 0);
        assertEquals("RELEASED", check.first("SELECT status FROM auth_hold").str("status"));
        assertEquals("REVERSED", check.first("SELECT status FROM network_txn WHERE mti = '0100'").str("status"));
    }

    @Test
    @DisplayName("ATM reversal credits the ledger; ECOM reversal carries no CVC2; unknown original gets 25")
    void otherReversals() throws Exception {
        ISOMsg cash = messages.atm(ACTIVE.pan(), ACTIVE.expiry(), 2_000_00, null, ACTIVE.pin());
        assertEquals("00", code(cash));
        assertEquals("00", code(messages.reversal(cash, null, "68")));
        assertBalances(1, OPENING, 0);

        ISOMsg shop = ecom(ACTIVE, 300_00, ACTIVE.cvc2(), true);
        assertEquals("00", code(shop));
        ISOMsg reversal = messages.reversal(shop, null, "17");
        assertEquals(null, De48.of(reversal).get(De48.CVC2));
        assertEquals("00", code(reversal));

        ISOMsg ghost = tap(ACTIVE, 100_00);
        assertEquals("25", code(messages.reversal(ghost, null, "17")));
    }

    // ------------------------------------------------------------ stand-in

    @Test
    @DisplayName("Issuer down: small tap approved by stand-in, then the advice places the hold when the issuer returns")
    void standInApproval() throws Exception {
        stopIssuer();
        ISOMsg resp = send(tap(ACTIVE, 900_00));
        assertEquals("00", resp.getString(39));
        assertEquals("STIP", check.first("SELECT responded_by FROM network_txn").str("responded_by"));
        assertBalances(1, OPENING, 0);
        assertEquals(1, count("saf_queue", "status = 'PENDING'"));

        startIssuer(issuerPort);
        waitForDelivery(1);
        assertBalances(1, OPENING, 900_00);
        Db.Row auth = check.first("SELECT * FROM auth_txn");
        assertEquals("STIP", auth.str("responded_by"));
        assertEquals(resp.getString(38), auth.str("auth_code"));
    }

    @Test
    @DisplayName("Stand-in refuses what it cannot judge: over the limit, PIN, ATM, no 3-D Secure, expired")
    void standInDeclines() throws Exception {
        stopIssuer();
        assertEquals("91", code(tap(ACTIVE, 5_000_01)));
        assertEquals("91", code(messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 100_00, null, ACTIVE.pin())));
        assertEquals("91", code(messages.atm(ACTIVE.pan(), ACTIVE.expiry(), 100_00, null, ACTIVE.pin())));
        assertEquals("05", code(ecom(ACTIVE, 100_00, ACTIVE.cvc2(), false)));
        assertEquals("54", code(tap(EXPIRED, 100_00)));
        assertEquals("00", code(ecom(ACTIVE, 2_000_00, ACTIVE.cvc2(), true)));

        startIssuer(issuerPort);
        waitForDelivery(6);
        assertBalances(1, OPENING, 2_000_00);
        assertEquals(5, count("auth_txn", "status = 'DECLINED' AND responded_by = 'STIP'"));
    }

    @Test
    @DisplayName("Risk of stand-in: it approves a blocked card and an account without funds, and the issuer must post it")
    void standInRisk() throws Exception {
        stopIssuer();
        assertEquals("00", code(tap(BLOCKED, 100_00)));
        assertEquals("00", code(tap(LOW, 3_000_00)));
        startIssuer(issuerPort);
        waitForDelivery(2);
        assertBalances(2, 500_00, 3_000_00); // available is now minus INR 2,500.00
    }

    @Test
    @DisplayName("Issuer slow: stand-in answers, the issuer's late approval is matched, and only one hold exists")
    void slowIssuer() throws Exception {
        ISOMsg resp = send(tap(ACTIVE, 777_00));
        assertEquals("00", resp.getString(39));
        waitForDelivery(1);
        assertBalances(1, OPENING, 777_00);
        assertEquals(1, count("auth_hold", "1 = 1"));
        assertEquals(resp.getString(38), check.first("SELECT auth_code FROM auth_txn WHERE status = 'APPROVED'").str("auth_code"));
        assertEquals("00", code(tap(ACTIVE, 100_00)), "the next transaction is not confused by the late answer");
    }

    @Test
    @DisplayName("Issuer slow and stand-in declines: the issuer's late approval is undone by the advice")
    void slowIssuerDeclinedByStandIn() throws Exception {
        assertEquals("91", code(messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 777_00, null, ACTIVE.pin())));
        waitForDelivery(1);
        assertBalances(1, OPENING, 0);
        assertEquals("91", code(messages.atm(ACTIVE.pan(), ACTIVE.expiry(), 777_00, null, ACTIVE.pin())));
        waitForDelivery(2);
        assertBalances(1, OPENING, 0);
    }

    @Test
    @DisplayName("Reversal while the issuer is down is accepted, and delivered after the advice it belongs to")
    void reversalWhileDown() throws Exception {
        stopIssuer();
        ISOMsg req = tap(ACTIVE, 900_00);
        assertEquals("00", code(req));
        assertEquals("00", code(messages.reversal(req, null, "17")));
        startIssuer(issuerPort);
        waitForDelivery(2);
        assertBalances(1, OPENING, 0);
        assertEquals("REVERSED", check.first("SELECT status FROM auth_txn WHERE mti = '0100'").str("status"));
    }

    @Test
    @DisplayName("Balances and approvals survive an issuer restart")
    void survivesRestart() throws Exception {
        ISOMsg req = tap(ACTIVE, 1_000_00);
        assertEquals("00", code(req));
        stopIssuer();
        startIssuer(issuerPort);
        Thread.sleep(500);
        assertEquals("00", code(messages.reversal(req, null, "17")));
        assertBalances(1, OPENING, 0);
    }

    @Test
    @DisplayName("No full PAN, PIN block or CVC2 in either log, and none of the sensitive fields in the advice queue")
    void nothingSensitiveStored() throws Exception {
        ISOMsg withPin = messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 100_00, null, ACTIVE.pin());
        assertEquals("00", code(withPin));
        stopIssuer();
        code(messages.pos(ACTIVE.pan(), ACTIVE.expiry(), 100_00, null, ACTIVE.pin()));
        code(ecom(ACTIVE, 100_00, ACTIVE.cvc2(), true));
        for (String table : List.of("network_txn", "auth_txn")) {
            for (Db.Row row : check.query("SELECT * FROM " + table)) {
                assertEquals(Iso.maskPan(ACTIVE.pan()), row.str("pan_masked"));
            }
            assertEquals(0, check.query("SELECT 1 FROM information_schema.columns WHERE LOWER(table_name) = ?"
                    + " AND LOWER(column_name) IN ('pan', 'pin', 'pin_block', 'cvc2', 'track2')", table).size());
        }
        for (Db.Row row : check.query("SELECT message_hex FROM saf_queue")) {
            ISOMsg m = new ISOMsg();
            m.setPackager(Iso.PACKAGER);
            m.unpack(ISOUtil.hex2byte(row.str("message_hex")));
            assertFalse(m.hasField(52));
            assertFalse(m.hasField(35));
            assertEquals(null, De48.of(m).get(De48.CVC2));
        }
    }

    // ------------------------------------------------------------ helpers

    private ISOMsg tap(McCards.TestCard card, long amount) throws Exception {
        return messages.pos(card.pan(), card.expiry(), amount, null, null);
    }

    private ISOMsg ecom(McCards.TestCard card, long amount, String cvc2, boolean authenticated) throws Exception {
        return messages.ecom(card.pan(), card.expiry(), amount, null, cvc2, authenticated);
    }

    private ISOMsg send(ISOMsg req) throws Exception {
        ISOMsg resp = terminal.send(req, WAIT);
        assertNotNull(resp, "no response from the network");
        return resp;
    }

    private String code(ISOMsg req) throws Exception {
        return send(req).getString(39);
    }

    private long count(String table, String where) throws Exception {
        check.commit();
        return check.first("SELECT COUNT(*) AS n FROM " + table + " WHERE " + where).num("n");
    }

    private void waitForDelivery(int expected) throws Exception {
        long deadline = System.currentTimeMillis() + 8_000;
        while (count("saf_queue", "status = 'DELIVERED'") < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(expected, count("saf_queue", "status = 'DELIVERED'"), "delivered messages");
        assertEquals(0, count("saf_queue", "status = 'PENDING'"), "waiting messages");
    }

    private void assertBalances(long accountId, long ledger, long holds) throws Exception {
        check.commit();
        Db.Row a = check.first("SELECT * FROM account WHERE account_id = ?", accountId);
        assertEquals(ledger, a.minor("ledger_balance"), "ledger balance");
        assertEquals(holds, a.minor("hold_balance"), "hold balance");
        assertEquals(holds, check.first("SELECT COALESCE(SUM(amount), 0) AS total FROM auth_hold WHERE account_id = ? AND status = 'OPEN'",
                accountId).minor("total"), "open holds must add up to the hold balance");
    }
}
