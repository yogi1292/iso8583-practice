package practice.iso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

import org.jpos.iso.ISOMsg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Scenarios based on the Mastercard Transaction Processing Rules (June 2025),
 * simplified for practice: preauthorization and final authorization,
 * incremental preauthorization, completion, refunds, purchase with cash back
 * and partial approval.
 */
class MastercardRulesTest {

    private static final String VISA = "4111111111111111";     // PIN 1234, INR 25,000.00, limit 10,000.00
    private static final String VISA_LOW = "4000000000000002"; // PIN 4321, INR 500.00
    private static final String AMEX = "378282246310005";      // PIN 6666, INR 50,000.00, no cash back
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
    }

    @Test
    @DisplayName("An 0100 that is neither a preauthorization nor a final authorization gets 30 (Asia/Pacific rule)")
    void authorizationMustBePreauthOrFinal() throws Exception {
        ISOMsg undefined = factory.purchase(VISA, EXPIRY, 100_00, null);
        undefined.set(60, "00");
        assertEquals("30", code(client.send(undefined, TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.purchase(VISA, EXPIRY, 100_00, null), TIMEOUT_MS)), "DE 60 = 01 is a final authorization");
    }

    @Test
    @DisplayName("Preauthorization, incremental, zero-amount incremental, then completion for less releases the excess")
    void preauthIncrementalCompletion() throws Exception {
        ISOMsg preauth = factory.preauthorization(VISA, EXPIRY, 5_000_00, null);
        assertEquals("00", code(client.send(preauth, TIMEOUT_MS)));
        assertEquals(20_000_00, balance(VISA, "1234", "02"));

        assertEquals("00", code(client.send(factory.incrementalPreauthorization(preauth, 2_000_00), TIMEOUT_MS)));
        assertEquals(18_000_00, balance(VISA, "1234", "02"));
        assertEquals("00", code(client.send(factory.incrementalPreauthorization(preauth, 0), TIMEOUT_MS)), "zero amount only extends the period");
        assertEquals(18_000_00, balance(VISA, "1234", "02"));

        ISOMsg done = client.send(factory.completion(preauth, 6_500_00), TIMEOUT_MS);
        assertEquals("0230", done.getMTI());
        assertEquals("00", code(done));
        assertEquals(18_500_00, balance(VISA, "1234", "02"), "INR 500.00 of the INR 7,000.00 hold is released");
        assertEquals("12", code(client.send(factory.completion(preauth, 6_500_00), TIMEOUT_MS)), "already completed");
    }

    @Test
    @DisplayName("A preauthorization cannot be completed for more than the total authorized")
    void completionAboveAuthorized() throws Exception {
        ISOMsg preauth = factory.preauthorization(VISA, EXPIRY, 3_000_00, null);
        assertEquals("00", code(client.send(preauth, TIMEOUT_MS)));
        assertEquals("13", code(client.send(factory.completion(preauth, 3_000_01), TIMEOUT_MS)));
    }

    @Test
    @DisplayName("A final authorization must be completed for exactly the authorized amount")
    void finalAuthorizationAmountMustMatch() throws Exception {
        ISOMsg finalAuth = factory.purchase(VISA, EXPIRY, 1_000_00, null);
        assertEquals("00", code(client.send(finalAuth, TIMEOUT_MS)));
        assertEquals("13", code(client.send(factory.completion(finalAuth, 900_00), TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.completion(finalAuth, 1_000_00), TIMEOUT_MS)));
    }

    @Test
    @DisplayName("Incremental preauthorization only works on a preauthorization")
    void incrementalNeedsPreauth() throws Exception {
        ISOMsg finalAuth = factory.purchase(VISA, EXPIRY, 1_000_00, null);
        assertEquals("00", code(client.send(finalAuth, TIMEOUT_MS)));
        assertEquals("25", code(client.send(factory.incrementalPreauthorization(finalAuth, 100_00), TIMEOUT_MS)));
    }

    @Test
    @DisplayName("Refund on a low-balance card is approved (never 51), is pending until clearing, then posts at cutover as TC06")
    void refundPendingUntilClearing() throws Exception {
        ISOMsg refund = factory.refund(VISA_LOW, EXPIRY, 2_000_00);
        assertEquals(null, refund.getString(52), "a refund carries no PIN");
        assertEquals("00", code(client.send(refund, TIMEOUT_MS)));
        assertEquals(500_00, balance(VISA_LOW, "4321", "02"), "pending credit: not available yet");

        assertEquals("00", code(client.send(factory.network("201"), TIMEOUT_MS)));
        assertEquals(2_500_00, balance(VISA_LOW, "4321", "01"), "the credit posts when the clearing record arrives");

        String d = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        String clearing = Files.readString(output.resolve("VISA_BASEII_CLEARING_" + d + "_01.txt"));
        assertTrue(clearing.contains("D|TC06|"), clearing);
        assertTrue(clearing.contains("TOTAL_BILLING_AMOUNT=-2000.00"), clearing);
        String settlement = Files.readString(output.resolve("VISA_VSS_SETTLEMENT_" + d + "_01.txt"));
        assertTrue(settlement.contains("Refunds cleared"), settlement);
    }

    @Test
    @DisplayName("Reversing a refund cancels the pending credit without touching the balance")
    void reverseRefund() throws Exception {
        ISOMsg refund = factory.refund(VISA, EXPIRY, 1_000_00);
        assertEquals("00", code(client.send(refund, TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.reversal(refund, null, "17"), TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.network("201"), TIMEOUT_MS)));
        assertEquals(25_000_00, balance(VISA, "1234", "01"), "a reversed refund never posts");
    }

    @Test
    @DisplayName("Purchase with cash back posts the total; it needs a PIN; cash over the limit gets 61")
    void cashback() throws Exception {
        ISOMsg req = factory.purchaseWithCashback(VISA, EXPIRY, 1_000_00, 500_00, "1234");
        assertEquals("000000150000", req.getString(4), "DE 4 = purchase + cash");
        assertEquals("00", code(client.send(req, TIMEOUT_MS)));
        assertEquals(23_500_00, balance(VISA, "1234", "01"));

        assertEquals("55", code(client.send(factory.purchaseWithCashback(VISA, EXPIRY, 1_000_00, 500_00, null), TIMEOUT_MS)));
        assertEquals("61", code(client.send(factory.purchaseWithCashback(VISA, EXPIRY, 100_00, 2_500_00, "1234"), TIMEOUT_MS)));

        ISOMsg noDe54 = factory.purchaseWithCashback(VISA, EXPIRY, 1_000_00, 500_00, "1234");
        noDe54.unset(54);
        assertEquals("30", code(client.send(noDe54, TIMEOUT_MS)));
    }

    @Test
    @DisplayName("Card without cash back: 87 approves and posts the purchase part only")
    void cashbackNotAllowed() throws Exception {
        ISOMsg resp = client.send(factory.purchaseWithCashback(AMEX, EXPIRY, 1_000_00, 500_00, "6666"), TIMEOUT_MS);
        assertEquals("87", code(resp));
        assertEquals("000000100000", resp.getString(4), "approved amount = purchase only");
        assertEquals(49_000_00, balance(AMEX, "6666", "01"));
        assertEquals("57", code(client.send(factory.purchaseWithCashback(AMEX, EXPIRY, 0, 500_00, "6666"), TIMEOUT_MS)));
    }

    @Test
    @DisplayName("Partial approval: 10 for a purchase when the terminal supports it; 51 without support and always for cash")
    void partialApproval() throws Exception {
        ISOMsg resp = client.send(factory.purchaseWithPartialApproval(VISA_LOW, EXPIRY, 1_000_00, null), TIMEOUT_MS);
        assertEquals("10", code(resp));
        assertEquals("000000050000", resp.getString(4), "approved amount = what the card can cover");
        assertEquals(0, balance(VISA_LOW, "4321", "02"));
    }

    @Test
    @DisplayName("No partial approval without terminal support, and never for a cash withdrawal")
    void noPartialApproval() throws Exception {
        assertEquals("51", code(client.send(factory.purchase(VISA_LOW, EXPIRY, 1_000_00, null), TIMEOUT_MS)));
        ISOMsg cash = factory.cashWithdrawal(VISA_LOW, EXPIRY, 1_000_00, "4321");
        cash.set(60, "10");
        assertEquals("51", code(client.send(cash, TIMEOUT_MS)), "cash is approved or declined for the full amount");
    }

    @Test
    @DisplayName("A partially approved purchase cannot keep more than the approved amount in a partial reversal")
    void partialReversalOfPartialApproval() throws Exception {
        ISOMsg req = factory.purchaseWithPartialApproval(VISA_LOW, EXPIRY, 1_000_00, null);
        ISOMsg resp = client.send(req, TIMEOUT_MS);
        assertEquals("10", code(resp));
        // On Visa the reversal's DE 4 is the approved amount (INR 500.00), so DE 95 = 600 is more than DE 4
        assertEquals("13", code(client.send(factory.reversalOfPartialApproval(req, resp, 600_00L, "17"), TIMEOUT_MS)), "only INR 500.00 was approved");
        assertEquals("00", code(client.send(factory.reversalOfPartialApproval(req, resp, 300_00L, "17"), TIMEOUT_MS)));
        assertEquals(200_00, balance(VISA_LOW, "4321", "02"));
    }

    private static String code(ISOMsg resp) {
        assertNotNull(resp, "no response from the host");
        return resp.getString(39);
    }

    /** Reads one balance from DE 54 of a balance inquiry: "01" ledger, "02" available. */
    private long balance(String pan, String pin, String amountType) throws Exception {
        ISOMsg resp = client.send(factory.balanceInquiry(pan, EXPIRY, pin), TIMEOUT_MS);
        assertEquals("00", code(resp));
        String de54 = resp.getString(54);
        for (int i = 0; i + 20 <= de54.length(); i += 20) {
            if (de54.substring(i + 2, i + 4).equals(amountType)) {
                return Long.parseLong(de54.substring(i + 8, i + 20));
            }
        }
        throw new AssertionError("DE 54 has no amount type " + amountType + ": " + de54);
    }
}
