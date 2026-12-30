package practice.iso;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

import org.jpos.iso.ISOUtil;

/**
 * The working keys one side of the link holds, and the crypto that uses them.
 *
 * ZMK  zone master key: exchanged once, by hand, in key components. Only used
 *      to protect other keys while they travel (key exchange, DE 48).
 * ZPK  zone PIN key: encrypts PIN blocks (DE 52) between the acquirer side and the issuer.
 * ZAK  zone authentication key: calculates the MAC (RuPay DE 48 tag 099).
 *
 * All keys are double-length triple DES (32 hex characters). The values
 * below are made up for this simulator. They are not NPCI's test keys or
 * any bank's keys. Real keys live inside an HSM and never appear in clear.
 */
final class Keys {

    static final String PRACTICE_ZMK = "0123456789ABCDEFFEDCBA9876543210";
    static final String PRACTICE_ZPK = "1C2D3E4F5A6B7C8D8D7C6B5A4F3E2D1C";
    static final String PRACTICE_ZAK = "A1B2C3D4E5F60718293A4B5C6D7E8F90";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] zmk;
    private byte[] zpk;
    private byte[] zak;

    private Keys(String zmk, String zpk, String zak) {
        this.zmk = ISOUtil.hex2byte(zmk);
        this.zpk = ISOUtil.hex2byte(zpk);
        this.zak = ISOUtil.hex2byte(zak);
    }

    /** The keys both sides start with, as if the bank had loaded them at onboarding. */
    static Keys practice() {
        return new Keys(PRACTICE_ZMK, PRACTICE_ZPK, PRACTICE_ZAK);
    }

    synchronized byte[] zpk() {
        return zpk.clone();
    }

    synchronized byte[] zak() {
        return zak.clone();
    }

    /** Installs a new working key. kind is "ZPK" or "ZAK". */
    synchronized void install(String kind, byte[] clearKey) {
        if ("ZPK".equals(kind)) {
            zpk = clearKey.clone();
        } else if ("ZAK".equals(kind)) {
            zak = clearKey.clone();
        } else {
            throw new IllegalArgumentException("unknown key kind " + kind);
        }
    }

    /** A random double-length key. */
    static byte[] newKey() {
        byte[] key = new byte[16];
        RANDOM.nextBytes(key);
        return key;
    }

    /** The key encrypted under the ZMK, as 32 hex characters: what travels in DE 48. */
    String underZmk(byte[] clearKey) {
        return ISOUtil.hexString(tdes(zmk, clearKey, true));
    }

    /** Decrypts a key that arrived encrypted under the ZMK. */
    byte[] fromZmk(String hex) {
        return tdes(zmk, ISOUtil.hex2byte(hex), false);
    }

    /** Key check value: the key encrypts 8 zero bytes; the first 6 hex digits are compared, never the key itself. */
    static String kcv(byte[] clearKey) {
        return ISOUtil.hexString(tdes(clearKey, new byte[8], true)).substring(0, 6);
    }

    /** PIN block (DE 52) encrypted or decrypted under the current ZPK. */
    byte[] pinBlock(byte[] block, boolean encrypt) {
        return tdes(zpk(), block, encrypt);
    }

    /**
     * ANSI X9.19 retail MAC (ISO 9797-1 algorithm 3): single DES CBC with the
     * left key half over every 8-byte block, then the last result is decrypted
     * with the right half and encrypted again with the left half. The data is
     * padded with zero bytes to a multiple of 8. Returns 8 bytes.
     */
    static byte[] retailMac(byte[] key16, byte[] data) {
        byte[] left = Arrays.copyOfRange(key16, 0, 8);
        byte[] right = Arrays.copyOfRange(key16, 8, 16);
        byte[] padded = Arrays.copyOf(data, ((data.length + 7) / 8) * 8);
        if (padded.length == 0) {
            padded = new byte[8];
        }
        byte[] chain = new byte[8];
        for (int i = 0; i < padded.length; i += 8) {
            for (int j = 0; j < 8; j++) {
                chain[j] ^= padded[i + j];
            }
            chain = des(left, chain, true);
        }
        return des(left, des(right, chain, false), true);
    }

    /** Triple DES ECB with a double-length key (K1, K2, K1). */
    static byte[] tdes(byte[] key16, byte[] data, boolean encrypt) {
        byte[] key24 = Arrays.copyOf(key16, 24);
        System.arraycopy(key16, 0, key24, 16, 8);
        return run("DESede", key24, data, encrypt);
    }

    private static byte[] des(byte[] key8, byte[] data, boolean encrypt) {
        return run("DES", key8, data, encrypt);
    }

    private static byte[] run(String algorithm, byte[] key, byte[] data, boolean encrypt) {
        try {
            Cipher cipher = Cipher.getInstance(algorithm + "/ECB/NoPadding");
            cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, algorithm));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(algorithm + " is not available in this Java runtime", e);
        }
    }
}
