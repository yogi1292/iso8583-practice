package practice.iso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.jpos.iso.ISOMsg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ATM and back-office scenarios: balance inquiry codes, daily ATM limits,
 * what the dispenser did (EJ and reversals), stand-in advices, and the
 * end-of-day reconciliation job.
 */
class AtmAndBackOfficeTest {

    private static final String VISA = "4111111111111111";      // PIN 1234, INR 25,000.00, limit 10,000.00
    private static final String VISA_LOW = "4000000000000002";  // PIN 4321, INR 500.00
    private static final String MC = "5200828282828210";        // PIN 7777, INR 20,000.00 (international off)
    private static final String EXPIRY = "2812";
    private static final long TIMEOUT_MS = 2_000;

    @TempDir
    Path output;

    private IssuerHost host;
    private TerminalClient client;
    private final MessageFactory factory = new MessageFactory();
    private Atm atm;

    @BeforeEach
    void startHostAndSignOn() throws Exception {
        host = new IssuerHost(new AuthEngine(CardStore.withTestCards(), output), false);
        int port = host.start(0);
        client = new TerminalClient("localhost", port, false);
        client.connect();
        atm = new Atm(factory, output);
        assertEquals("00", code(client.send(factory.network("001"), TIMEOUT_MS)));
    }

    @AfterEach
    void stop() throws Exception {
        client.close();
        host.close();
    }

    // ------------------------------------------------ 1. balance inquiry 30 / 31

    @Test
    @DisplayName("Balance inquiry works with DE 3 = 31 (Visa) and 30 (Mastercard)")
    void balanceInquiryBothCodes() throws Exception {
        ISOMsg visa = client.send(factory.balanceInquiry(VISA, EXPIRY, "1234", "310000"), TIMEOUT_MS);
        assertEquals("00", code(visa));
        assertNotNull(visa.getString(54));
        ISOMsg mc = client.send(factory.balanceInquiry(MC, EXPIRY, "7777", "300000"), TIMEOUT_MS);
        assertEquals("00", code(mc));
        assertTrue(mc.getString(54).contains("C000002000000"), mc.getString(54));
    }

    // ------------------------------------------------ 3. daily ATM limits

    @Test
    @DisplayName("Daily ATM cash limit: the 3rd INR 8,000 withdrawal gets 61; a reversal frees the limit again")
    void dailyCashAmountLimit() throws Exception {
        ISOMsg first = factory.cashWithdrawal(VISA, EXPIRY, 8_000_00, "1234");
        assertEquals("00", code(client.send(first, TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.cashWithdrawal(VISA, EXPIRY, 8_000_00, "1234"), TIMEOUT_MS)));
        assertEquals("61", code(client.send(factory.cashWithdrawal(VISA, EXPIRY, 8_000_00, "1234"), TIMEOUT_MS)),
                "INR 24,000 would be over the INR 20,000 daily limit");

        assertEquals("00", code(client.send(factory.reversal(first, null, Atm.DEVICE_FAULT), TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.cashWithdrawal(VISA, EXPIRY, 8_000_00, "1234"), TIMEOUT_MS)),
                "the reversed INR 8,000 no longer counts");
    }

    @Test
    @DisplayName("Daily ATM count limit: the 6th withdrawal of the day gets 65; purchases do not count")
    void dailyCashCountLimit() throws Exception {
        for (int i = 0; i < 5; i++) {
            assertEquals("00", code(client.send(factory.cashWithdrawal(VISA, EXPIRY, 100_00, "1234"), TIMEOUT_MS)));
        }
        assertEquals("00", code(client.send(factory.purchase(VISA, EXPIRY, 100_00, null), TIMEOUT_MS)));
        assertEquals("65", code(client.send(factory.cashWithdrawal(VISA, EXPIRY, 100_00, "1234"), TIMEOUT_MS)));
    }

    // ------------------------------------------------ 2. what the dispenser did

    @Test
    @DisplayName("Cash not taken: the ATM retracts it, no reversal is sent, the debit stands, the EJ shows RETRACTED")
    void cashNotTakenNoAutoReversal() throws Exception {
        ISOMsg req = withdraw(VISA, 2_000_00, "1234");
        assertNull(atm.dispense(req, Atm.Dispense.NOT_TAKEN, 0), "Mastercard TPR 2.11.1: no automatic reversal");
        assertEquals(23_000_00, ledger(VISA, "1234"));
        assertTrue(Files.readString(atm.ejFile()).contains("|RETRACTED|2000.00|"));
    }

    @Test
    @DisplayName("Partial dispense: partial reversal with DE 95 = the cash that came out; the rest is credited back")
    void partialDispense() throws Exception {
        ISOMsg req = withdraw(VISA, 2_000_00, "1234");
        ISOMsg reversal = atm.dispense(req, Atm.Dispense.PARTIAL, 500_00);
        assertEquals("0420", reversal.getMTI());
        assertEquals("22", reversal.getString(39), "reason 22: suspected malfunction");
        assertTrue(reversal.getString(95).startsWith("000000050000"));
        assertEquals("00", code(client.send(reversal, TIMEOUT_MS)));
        assertEquals(24_500_00, ledger(VISA, "1234"));
        assertThrows(IllegalArgumentException.class, () -> atm.dispense(req, Atm.Dispense.PARTIAL, 2_000_00));
    }

    @Test
    @DisplayName("Dispenser fault: full reversal; normal dispense: no reversal")
    void faultAndNormalDispense() throws Exception {
        ISOMsg faulty = withdraw(VISA, 1_000_00, "1234");
        ISOMsg reversal = atm.dispense(faulty, Atm.Dispense.NOTHING, 0);
        assertNull(reversal.getString(95));
        assertEquals("00", code(client.send(reversal, TIMEOUT_MS)));
        assertEquals(25_000_00, ledger(VISA, "1234"));

        ISOMsg normal = withdraw(VISA, 1_000_00, "1234");
        assertNull(atm.dispense(normal, Atm.Dispense.TAKEN, 0));
        assertEquals(24_000_00, ledger(VISA, "1234"));
    }

    // ------------------------------------------------ 4. stand-in advice

    @Test
    @DisplayName("Stand-in advice 0120 is posted even when it overdraws the account; the 0121 repeat is not posted twice")
    void standInAdviceAlwaysPosted() throws Exception {
        ISOMsg advice = factory.standInAdvice(factory.cashWithdrawal(VISA_LOW, EXPIRY, 2_000_00, "4321"), "654321", "00");
        assertNull(advice.getString(52), "the PIN block is never forwarded in an advice");
        ISOMsg resp = client.send(advice, TIMEOUT_MS);
        assertEquals("0130", resp.getMTI());
        assertEquals("00", code(resp));
        assertEquals(-1_500_00, ledger(VISA_LOW, "4321"), "INR 500 - INR 2,000: the issuer is liable");

        ISOMsg repeat = client.send(factory.repeat(advice), TIMEOUT_MS);
        assertEquals("0130", repeat.getMTI(), "the response to a repeat 0121 is 0130");
        assertEquals("00", code(repeat));
        assertEquals(-1_500_00, ledger(VISA_LOW, "4321"), "not posted twice");
    }

    @Test
    @DisplayName("Stand-in decline is acknowledged with nothing posted; a stand-in purchase places a hold")
    void standInDeclineAndPurchase() throws Exception {
        ISOMsg declined = factory.standInAdvice(factory.cashWithdrawal(VISA, EXPIRY, 1_000_00, "1234"), "000000", "05");
        assertEquals("00", code(client.send(declined, TIMEOUT_MS)));
        assertEquals(25_000_00, ledger(VISA, "1234"));

        ISOMsg purchase = factory.standInAdvice(factory.purchase(VISA, EXPIRY, 3_000_00, null), "111222", "00");
        assertEquals("00", code(client.send(purchase, TIMEOUT_MS)));
        assertEquals(22_000_00, balance(VISA, "1234", "02"), "a hold, like any purchase authorization");
        assertEquals(25_000_00, ledger(VISA, "1234"));
    }

    // ------------------------------------------------ 5. reconciliation

    @Test
    @DisplayName("Reconciliation: EJ <-> auth log <-> clearing finds the lost reversal, the retract and a tampered amount")
    void reconciliation() throws Exception {
        // A. ATM: normal, not taken, partial with reversal, fault whose reversal is lost.
        ISOMsg normal = withdraw(VISA, 1_000_00, "1234");
        atm.dispense(normal, Atm.Dispense.TAKEN, 0);
        ISOMsg notTaken = withdraw(VISA, 2_000_00, "1234");
        atm.dispense(notTaken, Atm.Dispense.NOT_TAKEN, 0);
        ISOMsg partial = withdraw(VISA, 3_000_00, "1234");
        assertEquals("00", code(client.send(atm.dispense(partial, Atm.Dispense.PARTIAL, 1_000_00), TIMEOUT_MS)));
        ISOMsg lost = withdraw(VISA, 1_500_00, "1234");
        atm.dispense(lost, Atm.Dispense.NOTHING, 0); // the reversal is never sent

        // B. Dual message: a final auth that clears, a preauth never completed, a fully reversed purchase.
        ISOMsg purchase = factory.purchase(VISA, EXPIRY, 700_00, null);
        assertEquals("00", code(client.send(purchase, TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.preauthorization(VISA, EXPIRY, 2_500_00, null), TIMEOUT_MS)));
        ISOMsg cancelled = factory.purchase(VISA, EXPIRY, 400_00, null);
        assertEquals("00", code(client.send(cancelled, TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.reversal(cancelled, null, "17"), TIMEOUT_MS)));

        assertEquals("00", code(client.send(factory.network("201"), TIMEOUT_MS)));
        LocalDate today = LocalDate.now();
        Reconciliation.Result r = Reconciliation.run(output, today);
        String text = r.text();
        // matched: normal, partial, purchase, cancelled; watch: not taken, open preauth; exception: lost reversal
        assertEquals(4, r.matched(), text);
        assertEquals(2, r.watch(), text);
        assertEquals(1, r.exceptions(), text);
        assertTrue(text.contains(lost.getString(37)) && text.contains("raise a credit adjustment"), text);
        assertTrue(text.contains("never reached the issuer"), text);
        assertTrue(text.contains("no automatic reversal (Mastercard TPR 2.11.1)"), text);
        assertTrue(Files.exists(r.report()));

        // Tamper with the cleared amount, as the README exercise suggests: recon must catch it.
        Path clearing = output.resolve("VISA_BASEII_CLEARING_" + today.format(DateTimeFormatter.BASIC_ISO_DATE) + "_01.txt");
        List<String> lines = Files.readAllLines(clearing);
        lines.replaceAll(l -> l.contains(purchase.getString(37)) ? l.replace("|700.00|", "|770.00|") : l);
        Files.write(clearing, lines);
        Reconciliation.Result tampered = Reconciliation.run(output, today);
        assertEquals(2, tampered.exceptions(), tampered.text());
        assertTrue(tampered.text().contains("amount mismatch of 70.00"), tampered.text());
    }

    // ------------------------------------------------ helpers

    /** Sends an approved ATM withdrawal through the ATM, so the EJ has the request and response. */
    private ISOMsg withdraw(String pan, long amount, String pin) throws Exception {
        ISOMsg req = factory.cashWithdrawal(pan, EXPIRY, amount, pin);
        atm.requestSent(req);
        ISOMsg resp = client.send(req, TIMEOUT_MS);
        assertEquals("00", code(resp));
        atm.responseReceived(req, resp);
        return req;
    }

    private static String code(ISOMsg resp) {
        assertNotNull(resp, "no response from the host");
        return resp.getString(39);
    }

    private long ledger(String pan, String pin) throws Exception {
        return balance(pan, pin, "01");
    }

    /** Reads one balance from DE 54 of a balance inquiry: "01" ledger, "02" available. Negative when D. */
    private long balance(String pan, String pin, String amountType) throws Exception {
        ISOMsg resp = client.send(factory.balanceInquiry(pan, EXPIRY, pin), TIMEOUT_MS);
        assertEquals("00", code(resp));
        String de54 = resp.getString(54);
        for (int i = 0; i + 20 <= de54.length(); i += 20) {
            if (de54.substring(i + 2, i + 4).equals(amountType)) {
                long amount = Long.parseLong(de54.substring(i + 8, i + 20));
                return de54.charAt(i + 7) == 'D' ? -amount : amount;
            }
        }
        throw new AssertionError("DE 54 has no amount type " + amountType + ": " + de54);
    }
}
