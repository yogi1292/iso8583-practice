package practice.iso;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ThreadLocalRandom;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/**
 * Chip data for a contactless tap (DE 55). The tags are the public EMV ones,
 * written as tag + length + value in hex. The cryptograms are practice values
 * from PracticeHsm, not real EMV cryptography.
 */
final class Emv {

    static final String CRYPTOGRAM = "9F26";
    static final String COUNTER = "9F36";
    static final String ISSUER_PROOF = "91";
    static final String SCRIPT = "72";
    static final String ISSUER_DATA = "9F10";

    /** The longest issuer application data EMV allows, in bytes. */
    private static final int MAX_ISSUER_DATA = 32;
    /** Cryptogram versions the practice issuer can check. The version tells it how the card made the cryptogram. */
    private static final List<String> VISA_VERSIONS = List.of("0A", "11", "12");
    private static final List<String> MASTERCARD_VERSIONS = List.of("10", "11", "14");
    private static final String UNKNOWN_VERSION = "7F";

    /** The values the cryptogram protects, in this order. Change one of them and it no longer fits. */
    private static final List<String> PROTECTED = List.of("9F02", "9F03", "9F1A", "95", "5F2A", "9A", "9C", "9F37", "82", COUNTER);
    private static final List<String> MANDATORY = List.of("9F02", "9F1A", "95", "5F2A", "9A", "9C", "9F37", "82", COUNTER, CRYPTOGRAM);

    /** DE 22, first two digits. */
    private static final String MAGSTRIPE_TAP = "91";

    private static final Map<String, String> NAMES = Map.ofEntries(Map.entry("9F26", "Application cryptogram (ARQC)"), Map.entry("9F27", "Cryptogram type, 80 = go online"),
            Map.entry("9F10", "Issuer application data"), Map.entry("9F37", "Unpredictable number"), Map.entry("9F36", "Transaction counter (ATC)"),
            Map.entry("95", "Terminal verification results"), Map.entry("9A", "Transaction date"), Map.entry("9C", "Transaction type"),
            Map.entry("9F02", "Amount"), Map.entry("9F03", "Other amount"), Map.entry("5F2A", "Transaction currency"), Map.entry("82", "Application profile (AIP)"),
            Map.entry("9F1A", "Terminal country"), Map.entry("9F33", "Terminal capabilities"), Map.entry("9F34", "Cardholder verification result"),
            Map.entry("84", "Application name (AID)"), Map.entry("91", "Issuer authentication (ARPC + code)"), Map.entry("72", "Issuer script: block the card"));

    private Emv() {
    }

    /** Adds what a contactless chip card gives the terminal: DE 22, 23, 35 and 55. */
    static void tap(ISOMsg m, int counter) throws ISOException {
        Scheme scheme = Scheme.fromPan(m.getString(2));
        boolean pin = m.hasField(52);
        m.set(22, "071");
        m.set(23, "001");
        m.set(35, track2(m));
        Map<String, String> t = new LinkedHashMap<>();
        t.put("9F27", "80");
        t.put(ISSUER_DATA, issuerData(scheme));
        t.put("9F37", String.format("%08X", ThreadLocalRandom.current().nextInt()));
        t.put(COUNTER, String.format("%04X", counter));
        t.put("95", pin ? "0000040000" : "0000000000");
        t.put("9A", LocalDate.now().format(DateTimeFormatter.ofPattern("yyMMdd")));
        t.put("9C", "00");
        t.put("9F02", m.getString(4));
        t.put("9F03", "000000000000");
        t.put("5F2A", "0" + m.getString(49));
        t.put("82", "1980");
        t.put("9F1A", "0" + (m.hasField(19) ? m.getString(19) : Iso.INDIA));
        t.put("9F33", "E0F0C8");
        t.put("9F34", pin ? "020300" : "1F0000");
        t.put("84", applicationName(scheme));
        t.put(CRYPTOGRAM, cryptogram(m, t));
        m.set(55, encode(t));
    }

    /** An old contactless card that only gives its magnetic stripe data: DE 22 = 911 and track 2, but no chip data. */
    static void magstripeTap(ISOMsg m) throws ISOException {
        m.set(22, MAGSTRIPE_TAP + "1");
        m.set(35, track2(m));
    }

    static boolean isMagstripeTap(ISOMsg m) {
        return m.hasField(22) && m.getString(22).startsWith(MAGSTRIPE_TAP);
    }

    /** A card personalised without a sequence number, so its cryptogram is made without one too. */
    static void withoutSequenceNumber(ISOMsg m) throws ISOException {
        m.unset(23);
        replace(m, CRYPTOGRAM, cryptogram(m, decode(m.getString(55))));
    }

    static void unknownVersion(ISOMsg m) throws ISOException {
        String data = decode(m.getString(55)).get(ISSUER_DATA);
        int at = versionAt(Scheme.fromPan(m.getString(2)));
        replace(m, ISSUER_DATA, data.substring(0, at) + UNKNOWN_VERSION + data.substring(at + 2));
    }

    /** Fills the issuer application data up to the longest length allowed. The issuer's own extra data goes there. */
    static void longIssuerData(ISOMsg m) throws ISOException {
        StringBuilder data = new StringBuilder(decode(m.getString(55)).get(ISSUER_DATA));
        if (Scheme.fromPan(m.getString(2)) != Scheme.MASTERCARD) {
            data.append(String.format("%02X", MAX_ISSUER_DATA - data.length() / 2 - 1)); // length of the extra data
        }
        while (data.length() < MAX_ISSUER_DATA * 2) {
            data.append("5A");
        }
        replace(m, ISSUER_DATA, data.toString());
    }

    /** The cryptogram version inside tag 9F10, or null when it is not there. */
    static String version(Scheme scheme, Map<String, String> tags) {
        String data = tags.getOrDefault(ISSUER_DATA, "");
        int at = versionAt(scheme);
        return data.length() < at + 2 ? null : data.substring(at, at + 2);
    }

    static boolean knows(Scheme scheme, String version) {
        return version != null && (scheme == Scheme.MASTERCARD ? MASTERCARD_VERSIONS : VISA_VERSIONS).contains(version);
    }

    /** Mastercard: key index, version, card results. Visa: length, key index, version, card results. RuPay uses the Visa order here. */
    private static int versionAt(Scheme scheme) {
        return scheme == Scheme.MASTERCARD ? 2 : 4;
    }

    private static String issuerData(Scheme scheme) {
        return scheme == Scheme.MASTERCARD ? "0110A50000000000000000000000000000FF" : "06010A03000000";
    }

    private static String applicationName(Scheme scheme) {
        return scheme == Scheme.MASTERCARD ? "A0000000041010" : scheme == Scheme.VISA ? "A0000000031010" : "A0000005241010";
    }

    private static String track2(ISOMsg m) {
        return m.getString(2) + "=" + m.getString(14) + "2260000000000";
    }

    static void replace(ISOMsg m, String tag, String value) throws ISOException {
        Map<String, String> t = decode(m.getString(55));
        if (value == null) {
            t.remove(tag);
        } else {
            t.put(tag, value);
        }
        m.set(55, encode(t));
    }

    /** The first mandatory tag that is not there, or null when all are. */
    static String missing(Map<String, String> tags) {
        return MANDATORY.stream().filter(t -> !tags.containsKey(t)).findFirst().orElse(null);
    }

    /** What the card's cryptogram should be for these values. No sequence number counts as 000. */
    static String cryptogram(ISOMsg m, Map<String, String> tags) {
        StringBuilder data = new StringBuilder();
        for (String tag : PROTECTED) {
            data.append(tags.getOrDefault(tag, "")).append('|');
        }
        return PracticeHsm.arqc(m.getString(2), m.hasField(23) ? m.getString(23) : "000", data.toString());
    }

    /** DE 55 of the response: the issuer's proof for its decision, plus a block command for a lost or stolen card. */
    static String answer(String arqc, String code) {
        Map<String, String> t = new LinkedHashMap<>();
        t.put(ISSUER_PROOF, PracticeHsm.arpc(arqc, code) + hex(code));
        if (code.equals("41") || code.equals("43")) {
            t.put(SCRIPT, encode(Map.of("86", "841E000008" + PracticeHsm.scriptMac(arqc))));
        }
        return encode(t);
    }

    private static String hex(String ascii) {
        StringBuilder sb = new StringBuilder();
        for (char c : ascii.toCharArray()) {
            sb.append(String.format("%02X", (int) c));
        }
        return sb.toString();
    }

    static String encode(Map<String, String> tags) {
        StringBuilder sb = new StringBuilder();
        tags.forEach((tag, value) -> sb.append(tag).append(String.format("%02X", value.length() / 2)).append(value));
        return sb.toString();
    }

    /** Reads tag, length, value. Throws IllegalArgumentException when the data is cut short. */
    static Map<String, String> decode(String hex) {
        Map<String, String> tags = new LinkedHashMap<>();
        int i = 0;
        try {
            while (i < hex.length()) {
                int tagLength = (Integer.parseInt(hex.substring(i, i + 2), 16) & 0x1F) == 0x1F ? 4 : 2;
                String tag = hex.substring(i, i + tagLength);
                i += tagLength;
                int length = Integer.parseInt(hex.substring(i, i + 2), 16) * 2;
                i += 2;
                tags.put(tag, hex.substring(i, i + length));
                i += length;
            }
        } catch (StringIndexOutOfBoundsException | NumberFormatException e) {
            throw new IllegalArgumentException("DE 55 is not valid tag-length-value data", e);
        }
        return tags;
    }

    /** One line for the comparison table. */
    static String describe(String de55) {
        Map<String, String> t = decode(de55);
        if (t.containsKey(ISSUER_PROOF)) {
            return "ARPC " + t.get(ISSUER_PROOF).substring(0, 16) + (t.containsKey(SCRIPT) ? " + block script" : "");
        }
        return t.size() + " tags" + (t.containsKey(CRYPTOGRAM) ? " with cryptogram" : ", no cryptogram")
                + (t.containsKey("9F02") ? ", amount " + Iso.inr(Long.parseLong(t.get("9F02"))) : "");
    }

    /** Every tag on its own line, for the message log. */
    static String lines(String de55, String indent) {
        StringJoiner lines = new StringJoiner("\n");
        decode(de55).forEach((tag, value) -> lines.add(String.format("%s%-5s %-36s %s", indent, tag, NAMES.getOrDefault(tag, ""), value)));
        return lines.toString();
    }

    /** Track 2 holds the full card number, so only a masked form is ever shown. */
    static String maskTrack2(String track2) {
        int split = track2.indexOf('=');
        return split < 0 ? "(hidden)" : Iso.maskPan(track2.substring(0, split)) + "=" + track2.substring(split + 1, Math.min(split + 5, track2.length())) + " (rest hidden)";
    }
}
