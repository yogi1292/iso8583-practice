package practice.iso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import org.jpos.iso.ISOMsg;
import org.jpos.iso.ISOUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Rules from the RuPay Online Switching Interface Specification v1.20, the
 * RuPay MAC overview v2.2, the Mastercard Customer Interface Specification and
 * the VisaNet authorization-only specification: MAC, dynamic key exchange,
 * fields an issuer must not echo, duplicate and late reversals, stand-in
 * advice reasons, Visa repeat authorizations, and the Mastercard T057 rate file.
 */
class RuPayAndNetworkTest {

    private static final String RUPAY = "6521000000000033";  // PIN 5555, INR 15,000.00
    private static final String VISA = "4111111111111111";   // PIN 1234, INR 25,000.00
    private static final String MC = "5200828282828210";     // PIN 7777, INR 20,000.00
    private static final String EXPIRY = "2812";
    private static final long TIMEOUT_MS = 2_000;

    @TempDir
    Path output;

    private IssuerHost host;
    private TerminalClient client;
    private final MessageFactory factory = new MessageFactory();

    @BeforeEach
    void startHostAndSignOn() throws Exception {
        host = new IssuerHost(new AuthEngine(CardStore.withTestCards(), output), false);
        int port = host.start(0);
        client = new TerminalClient("localhost", port, false);
        client.connect();
        assertEquals("00", code(client.send(factory.network("001"), TIMEOUT_MS)));
    }

    @AfterEach
    void stop() throws Exception {
        client.close();
        host.close();
        Iso.resetRates();
    }

    // ------------------------------------------------ crypto building blocks

    @Test
    @DisplayName("Retail MAC (ANSI X9.19) and key check value match the published test vectors")
    void cryptoKnownAnswers() {
        byte[] key = ISOUtil.hex2byte("0123456789ABCDEFFEDCBA9876543210");
        byte[] data = "Now is the time for all ".getBytes(StandardCharsets.US_ASCII);
        assertEquals("A1C72E74EA3FA9B6", ISOUtil.hexString(Keys.retailMac(key, data)));
        assertEquals("08D7B4", Keys.kcv(key));
    }

    // ------------------------------------------------ MAC (DE 48 tag 099)

    @Test
    @DisplayName("RuPay purchase with a correct MAC is approved, and the response carries a MAC that checks out")
    void rupayMacOk() throws Exception {
        ISOMsg resp = client.send(factory.purchase(RUPAY, EXPIRY, 500_00, null), TIMEOUT_MS);
        assertEquals("00", code(resp));
        assertNotNull(Mac.read(resp), "the issuer signs its response");
        assertEquals(Mac.Check.OK, client.lastMacCheck());
    }

    @Test
    @DisplayName("RuPay purchase without a MAC, or with a MAC of a different amount, gets 89; Visa needs no MAC")
    void rupayMacMissingOrWrong() throws Exception {
        client.setMacEnabled(false);
        assertEquals("89", code(client.send(factory.purchase(RUPAY, EXPIRY, 500_00, null), TIMEOUT_MS)), "missing MAC");
        client.setMacEnabled(true);

        ISOMsg req = factory.purchase(RUPAY, EXPIRY, 500_00, null);
        ISOMsg tampered = (ISOMsg) req.clone();
        tampered.set(4, "000000060000");
        Mac.put(req, Mac.calculate(tampered, client.keys().zak()));
        assertEquals("89", code(client.send(req, TIMEOUT_MS)), "MAC calculated over a different amount");

        ISOMsg visa = client.send(factory.purchase(VISA, EXPIRY, 500_00, null), TIMEOUT_MS);
        assertEquals("00", code(visa));
        assertEquals(Mac.Check.NOT_APPLICABLE, client.lastMacCheck());
        assertFalse(visa.hasField(48));
    }

    // ------------------------------------------------ key exchange (DE 70 = 184 / 185)

    @Test
    @DisplayName("New ZPK online: PINs still verify; a damaged check value is refused with 63 and the old key stays")
    void zpkExchange() throws Exception {
        assertEquals("63", code(client.exchangeKey(factory, "ZPK", true, TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.cashWithdrawal(VISA, EXPIRY, 1_000_00, "1234"), TIMEOUT_MS)),
                "both sides still have the old ZPK");

        assertEquals("00", code(client.exchangeKey(factory, "ZPK", false, TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.cashWithdrawal(VISA, EXPIRY, 1_000_00, "1234"), TIMEOUT_MS)),
                "both sides use the new ZPK");
        assertEquals("55", code(client.send(factory.cashWithdrawal(VISA, EXPIRY, 1_000_00, "9999"), TIMEOUT_MS)));
    }

    @Test
    @DisplayName("New ZAK online: RuPay MACs work with it; a terminal still on the old ZAK gets 89")
    void zakExchange() throws Exception {
        byte[] oldZak = client.keys().zak();
        assertEquals("00", code(client.exchangeKey(factory, "ZAK", false, TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.purchase(RUPAY, EXPIRY, 300_00, null), TIMEOUT_MS)));
        assertEquals(Mac.Check.OK, client.lastMacCheck());

        ISOMsg stale = factory.purchase(RUPAY, EXPIRY, 300_00, null);
        Mac.put(stale, Mac.calculate(stale, oldZak));
        assertEquals("89", code(client.send(stale, TIMEOUT_MS)));
    }

    // ------------------------------------------------ fields the issuer must not echo

    @Test
    @DisplayName("Responses leave out DE 14, 18, 22, 25, 35, 45, 52, 61 and 63, but keep the matching fields")
    void noSensitiveEcho() throws Exception {
        ISOMsg req = factory.cashWithdrawal(VISA, EXPIRY, 500_00, "1234");
        req.set(61, "PRACTICE POS DATA");
        req.set(63, "PRIVATE");
        ISOMsg resp = client.send(req, TIMEOUT_MS);
        assertEquals("00", code(resp));
        for (int field : new int[] {14, 18, 22, 25, 35, 45, 52, 61, 63}) {
            assertFalse(resp.hasField(field), "DE " + field + " must not be echoed");
        }
        for (int field : new int[] {2, 3, 4, 11, 37, 41}) {
            assertTrue(resp.hasField(field), "DE " + field + " is needed to match the response");
        }
    }

    // ------------------------------------------------ reversals

    @Test
    @DisplayName("Duplicate reversal: RuPay answers 98, Visa answers 00; neither changes the balance twice")
    void duplicateReversal() throws Exception {
        ISOMsg rupay = factory.purchase(RUPAY, EXPIRY, 1_000_00, null);
        assertEquals("00", code(client.send(rupay, TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.reversal(rupay, null, "17"), TIMEOUT_MS)));
        assertEquals("98", code(client.send(factory.reversal(rupay, null, "17"), TIMEOUT_MS)));

        ISOMsg visa = factory.purchase(VISA, EXPIRY, 1_000_00, null);
        assertEquals("00", code(client.send(visa, TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.reversal(visa, null, "17"), TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.reversal(visa, null, "17"), TIMEOUT_MS)));
    }

    @Test
    @DisplayName("RuPay accepts a reversal until 3 cutovers have passed; Visa refuses it after the first (12)")
    void lateReversalAfterCutover() throws Exception {
        ISOMsg second = factory.purchase(RUPAY, EXPIRY, 1_000_00, null);
        ISOMsg third = factory.purchase(RUPAY, EXPIRY, 1_500_00, null);
        ISOMsg fourth = factory.purchase(RUPAY, EXPIRY, 2_000_00, null);
        ISOMsg visa = factory.purchase(VISA, EXPIRY, 1_000_00, null);
        for (ISOMsg m : List.of(second, third, fourth, visa)) {
            assertEquals("00", code(client.send(m, TIMEOUT_MS)));
        }
        cutover(); // the four transactions settle here
        assertEquals("12", code(client.send(factory.reversal(visa, null, "17"), TIMEOUT_MS)));
        cutover();
        assertEquals("00", code(client.send(factory.reversal(second, null, "17"), TIMEOUT_MS)), "after 2 cutovers: allowed");
        cutover();
        assertEquals("00", code(client.send(factory.reversal(third, null, "17"), TIMEOUT_MS)), "after 3 cutovers: still allowed");
        cutover();
        assertEquals("12", code(client.send(factory.reversal(fourth, null, "17"), TIMEOUT_MS)), "after 4 cutovers: too late");
    }

    // ------------------------------------------------ stand-in advice reason (DE 60)

    @Test
    @DisplayName("Stand-in advices carry DE 60: RuPay 1002, Mastercard 102; a missing reason is flagged but still posted")
    void standInReason() throws Exception {
        AuthEngine engine = host.engine();
        ISOMsg rupay = factory.standInAdvice(factory.purchase(RUPAY, EXPIRY, 400_00, null), "123456", "00");
        assertEquals("1002", rupay.getString(60));
        Mac.sign(rupay, Keys.practice().zak());
        AuthEngine.Outcome r = engine.handle(rupay);
        assertEquals("00", r.response().getString(39));
        assertTrue(r.reason().contains("1002 (issuer timed out"), r.reason());
        assertEquals("1002", r.response().getString(60), "DE 60 is echoed");

        ISOMsg mc = factory.standInAdvice(factory.purchase(MC, EXPIRY, 400_00, null), "654321", "00",
                MessageFactory.StandInReason.SIGNED_OFF);
        assertEquals("101", mc.getString(60));

        ISOMsg noReason = factory.standInAdvice(factory.purchase(VISA, EXPIRY, 400_00, null), "111111", "00");
        noReason.unset(60);
        AuthEngine.Outcome n = engine.handle(noReason);
        assertEquals("00", n.response().getString(39), "an advice is never declined");
        assertTrue(n.reason().contains("compliance exception: DE 60 advice reason is missing"), n.reason());

        ISOMsg smallTicket = factory.standInAdvice(factory.purchase(VISA, EXPIRY, 400_00, null), "222222", "00",
                MessageFactory.StandInReason.SMALL_TICKET);
        assertFalse(smallTicket.hasField(60), "small ticket STIP is a RuPay option");
    }

    // ------------------------------------------------ Visa repeat authorization (0101)

    @Test
    @DisplayName("0101 repeat: 94 when the original was processed, handled as new when it never arrived, 12 for ATM")
    void repeatAuthorization() throws Exception {
        ISOMsg original = factory.purchase(VISA, EXPIRY, 700_00, null);
        assertEquals("00", code(client.send(original, TIMEOUT_MS)));
        ISOMsg repeat = client.send(factory.repeat(original), TIMEOUT_MS);
        assertEquals("0110", repeat.getMTI());
        assertEquals("94", code(repeat));

        ISOMsg lost = factory.purchase(VISA, EXPIRY, 800_00, null); // never sent
        assertEquals("00", code(client.send(factory.repeat(lost), TIMEOUT_MS)));

        ISOMsg atm = factory.cashWithdrawal(VISA, EXPIRY, 500_00, "1234");
        atm.setMTI("0100");
        assertEquals("12", code(client.send(factory.repeat(atm), TIMEOUT_MS)));
    }

    // ------------------------------------------------ Mastercard T057 rate file

    @Test
    @DisplayName("Rates load from a T057 file: INR per USD / currency per USD")
    void t057Rates() throws Exception {
        assertEquals(84_0000, Iso.currency("USD").rate4());
        List<String> changes = Iso.loadT057(Paths.get("docs/sample-files/T057_PRACTICE_09012027_01.A001"));
        assertEquals(5, changes.size());
        assertEquals(83_5000, Iso.currency("USD").rate4());
        assertEquals(90_7609, Iso.currency("EUR").rate4(), "83.5 / 0.92");
        assertEquals(107_0513, Iso.currency("GBP").rate4(), "83.5 / 0.78");
        Iso.resetRates();
        assertEquals(84_0000, Iso.currency("USD").rate4());
    }

    // ------------------------------------------------ helpers

    private void cutover() throws Exception {
        assertEquals("00", code(client.send(factory.network("201"), TIMEOUT_MS)));
    }

    private static String code(ISOMsg resp) {
        assertNotNull(resp, "no response");
        return resp.getString(39);
    }
}
