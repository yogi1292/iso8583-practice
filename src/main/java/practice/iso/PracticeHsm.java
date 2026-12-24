package practice.iso;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.jpos.iso.ISOUtil;

/**
 * Stands in for the issuer's HSM. A real HSM derives these values from keys
 * that never leave it (PVK, CVK, ACS keys). Here a fixed practice key and
 * HMAC-SHA256 give the same behaviour: the value can be recalculated and
 * compared, so neither the PIN nor the CVC2 is ever stored.
 */
final class PracticeHsm {

    private static final byte[] PRACTICE_KEY = "practice-key-not-a-secret".getBytes(StandardCharsets.UTF_8);

    private PracticeHsm() {
    }

    static String pinVerifier(String pan, String pin) {
        return hex("PIN|" + pan + "|" + pin).substring(0, 16);
    }

    /** The 3-digit code printed on the back of the card. */
    static String cvc2(String pan, String expiry) {
        return String.format("%03d", Long.parseLong(hex("CVC2|" + pan + "|" + expiry).substring(0, 12), 16) % 1000);
    }

    /** Proof of 3-D Secure authentication (AAV), tied to the card, merchant and amount. */
    static String aav(String pan, String merchantId, String amount, String currency) {
        return hex("AAV|" + pan + "|" + merchantId.trim() + "|" + amount + "|" + currency).substring(0, 28);
    }

    private static String hex(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(PRACTICE_KEY, "HmacSHA256"));
            return ISOUtil.hexString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
