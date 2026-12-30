package practice.iso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.jpos.iso.ISOMsg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Visa field rules from the VisaNet authorization-only specification, chapter 4
 * (data field descriptions), simplified for practice: account verification,
 * partial approval with the original amount in DE 54, the ATM access fee in
 * DE 28, and the reversal edits (DE 4, DE 95, no track or PIN data, ATM reason
 * in DE 63, 76 for a reversal with no original).
 */
class VisaRulesTest {

    private static final String VISA = "4111111111111111";     // PIN 1234, INR 25,000.00
    private static final String VISA_LOW = "4000000000000002"; // PIN 4321, INR 500.00
    private static final String MC = "5200828282828210";       // PIN 7777, INR 20,000.00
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

    // ------------------------------------------------ account verification

    @Test
    @DisplayName("Account verification (DE 25 = 51, DE 4 = 0) gets 85 with an auth code and no hold")
    void accountVerification() throws Exception {
        ISOMsg resp = client.send(factory.accountVerification(VISA, EXPIRY), TIMEOUT_MS);
        assertEquals("85", code(resp));
        assertNotNull(resp.getString(38));
        assertEquals(25_000_00, balance(VISA, "1234", "02"), "nothing is held");
    }

    @Test
    @DisplayName("Verification with an amount is a format error; a verification with the wrong expiry is still declined (54)")
    void accountVerificationEdits() throws Exception {
        ISOMsg withAmount = factory.accountVerification(VISA, EXPIRY);
        withAmount.set(4, "000000010000");
        assertEquals("30", code(client.send(withAmount, TIMEOUT_MS)), "VisaNet reject code 0018");
        ISOMsg wrongExpiry = factory.accountVerification(VISA, "2701");
        assertEquals("54", code(client.send(wrongExpiry, TIMEOUT_MS)), "the usual card checks run first");
    }

    // ------------------------------------------------ partial approval

    @Test
    @DisplayName("Visa partial approval: 10, DE 4 = approved amount, DE 54 carries the original amount as type 57")
    void partialApprovalCarriesOriginalAmount() throws Exception {
        ISOMsg req = factory.purchaseWithPartialApproval(VISA_LOW, EXPIRY, 1_000_00, null);
        ISOMsg resp = client.send(req, TIMEOUT_MS);
        assertEquals("10", code(resp));
        assertEquals("000000050000", resp.getString(4));
        assertEquals(1_000_00, amountOfType(resp.getString(54), "57"));
    }

    @Test
    @DisplayName("Reversing a Visa partial approval with the requested amount in DE 4 is a format error; the approved amount works")
    void reversalOfPartialApprovalUsesApprovedAmount() throws Exception {
        ISOMsg req = factory.purchaseWithPartialApproval(VISA_LOW, EXPIRY, 1_000_00, null);
        ISOMsg resp = client.send(req, TIMEOUT_MS);
        assertEquals("10", code(resp));
        assertEquals("30", code(client.send(factory.reversal(req, null, "17"), TIMEOUT_MS)), "DE 4 = INR 1,000.00 was never approved");
        assertEquals("00", code(client.send(factory.reversalOfPartialApproval(req, resp, null, "17"), TIMEOUT_MS)));
        assertEquals(500_00, balance(VISA_LOW, "4321", "02"));
    }

    // ------------------------------------------------ DE 28 ATM access fee

    @Test
    @DisplayName("Visa ATM: DE 4 includes the DE 28 access fee; the account is debited cash + fee")
    void atmAccessFee() throws Exception {
        ISOMsg cash = factory.cashWithdrawalWithAccessFee(VISA, EXPIRY, 2_000_00, 20_00, "1234");
        assertEquals("D00002000", cash.getString(28));
        assertEquals("000000202000", cash.getString(4));
        assertEquals("00", code(client.send(cash, TIMEOUT_MS)));
        assertEquals(25_000_00 - 2_020_00, balance(VISA, "1234", "01"));
    }

    @Test
    @DisplayName("Visa ATM withdrawal without DE 28 is a format error (VisaNet reject code 0308); other schemes do not need it")
    void atmAccessFeeMissing() throws Exception {
        ISOMsg cash = factory.cashWithdrawal(VISA, EXPIRY, 1_000_00, "1234");
        assertEquals("D00000000", cash.getString(28), "zeros when there is no fee");
        cash.unset(28);
        assertEquals("30", code(client.send(cash, TIMEOUT_MS)));
        ISOMsg mc = factory.cashWithdrawal(MC, EXPIRY, 1_000_00, "7777");
        assertFalse(mc.hasField(28));
        assertEquals("00", code(client.send(mc, TIMEOUT_MS)));
    }

    // ------------------------------------------------ reversal edits

    @Test
    @DisplayName("Visa partial reversal: DE 95 equal to DE 4, or zero, is a format error (VisaNet reject code 0115)")
    void partialReversalEdits() throws Exception {
        ISOMsg req = factory.purchase(VISA, EXPIRY, 1_000_00, null);
        assertEquals("00", code(client.send(req, TIMEOUT_MS)));
        assertEquals("30", code(client.send(factory.reversal(req, 1_000_00L, "17"), TIMEOUT_MS)), "DE 95 = DE 4");
        assertEquals("30", code(client.send(factory.reversal(req, 0L, "17"), TIMEOUT_MS)), "DE 95 = 0: leave DE 95 out instead");
        assertEquals("00", code(client.send(factory.reversal(req, 400_00L, "17"), TIMEOUT_MS)));
        assertEquals(25_000_00 - 400_00, balance(VISA, "1234", "02"));
    }

    @Test
    @DisplayName("A Visa reversal must not carry track data or a PIN block")
    void reversalWithoutTrackOrPin() throws Exception {
        ISOMsg req = factory.purchase(VISA, EXPIRY, 300_00, null);
        assertEquals("00", code(client.send(req, TIMEOUT_MS)));
        ISOMsg withTrack = factory.reversal(req, null, "17");
        withTrack.set(35, VISA + "D28121010000000000");
        assertEquals("30", code(client.send(withTrack, TIMEOUT_MS)), "VisaNet reject code 0699");
        assertEquals("00", code(client.send(factory.reversal(req, null, "17"), TIMEOUT_MS)));
    }

    @Test
    @DisplayName("Visa ATM reversals carry a reason in DE 63: 2504 for a partial dispense, 2501-2503 for a full reversal")
    void atmReversalReasons() throws Exception {
        ISOMsg jam = factory.cashWithdrawal(VISA, EXPIRY, 2_000_00, "1234");
        assertEquals("00", code(client.send(jam, TIMEOUT_MS)));
        ISOMsg partial = factory.reversal(jam, 1_500_00L, Atm.DEVICE_FAULT);
        assertEquals("2504", partial.getString(63));
        assertEquals("00", code(client.send(partial, TIMEOUT_MS)));

        ISOMsg fault = factory.cashWithdrawal(VISA, EXPIRY, 1_000_00, "1234");
        assertEquals("00", code(client.send(fault, TIMEOUT_MS)));
        ISOMsg wrongReason = factory.reversal(fault, null, Atm.DEVICE_FAULT);
        assertEquals("2502", wrongReason.getString(63));
        wrongReason.set(63, "9999");
        assertEquals("30", code(client.send(wrongReason, TIMEOUT_MS)), "not one of 2501-2504 (reject code 0114)");
        assertEquals("00", code(client.send(factory.reversal(fault, null, Atm.DEVICE_FAULT), TIMEOUT_MS)));
        assertEquals(25_000_00 - 1_500_00, balance(VISA, "1234", "01"));
        assertEquals("2503", MessageFactory.visaAtmReversalReason(false, "68"), "timeout: no confirmation from the ATM");
    }

    @Test
    @DisplayName("Visa reversal with no original gets 76; a duplicate full reversal is acknowledged with 00")
    void unmatchedAndDuplicateReversal() throws Exception {
        ISOMsg ghost = factory.purchase(VISA, EXPIRY, 100_00, null);
        ghost.set(11, "999990");
        ISOMsg resp = client.send(factory.reversal(ghost, null, "17"), TIMEOUT_MS);
        assertEquals("76", code(resp));
        assertTrue(resp.getMTI().equals("0430"));

        ISOMsg req = factory.purchase(VISA, EXPIRY, 100_00, null);
        assertEquals("00", code(client.send(req, TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.reversal(req, null, "17"), TIMEOUT_MS)));
        assertEquals("00", code(client.send(factory.reversal(req, null, "17"), TIMEOUT_MS)));
    }

    private static String code(ISOMsg resp) {
        assertNotNull(resp, "no response from the host");
        return resp.getString(39);
    }

    /** Reads one balance from DE 54 of a balance inquiry: "01" ledger, "02" available. */
    private long balance(String pan, String pin, String amountType) throws Exception {
        ISOMsg resp = client.send(factory.balanceInquiry(pan, EXPIRY, pin), TIMEOUT_MS);
        assertEquals("00", code(resp));
        return amountOfType(resp.getString(54), amountType);
    }

    private static long amountOfType(String de54, String amountType) {
        for (int i = 0; i + 20 <= de54.length(); i += 20) {
            if (de54.substring(i + 2, i + 4).equals(amountType)) {
                return Long.parseLong(de54.substring(i + 8, i + 20));
            }
        }
        throw new AssertionError("DE 54 has no amount type " + amountType + ": " + de54);
    }
}
