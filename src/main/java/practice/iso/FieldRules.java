package practice.iso;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/** Works out what each data element of a response should be, and compares it with what arrived. */
final class FieldRules {

    /** One line of the comparison. result is PASS, FAIL, INFO (no rule) or PENDING (not sent yet). */
    record Check(String field, String name, String sent, String expected, String actual, String result, String note) {

        Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("field", field);
            m.put("name", name);
            m.put("sent", sent);
            m.put("expected", expected);
            m.put("actual", actual);
            m.put("result", result);
            m.put("note", note);
            return m;
        }
    }

    private enum Kind { EQUALS, PATTERN, ABSENT }

    private record Rule(Kind kind, String value, String shown, String why) {
    }

    private static final Map<Integer, String> NAMES = Map.ofEntries(Map.entry(2, "Card number (PAN)"), Map.entry(3, "Processing code"),
            Map.entry(4, "Transaction amount"), Map.entry(6, "Cardholder billing amount"), Map.entry(7, "Transmission date and time"),
            Map.entry(10, "Conversion rate, billing"), Map.entry(11, "STAN"), Map.entry(12, "Local time"), Map.entry(13, "Local date"),
            Map.entry(14, "Expiry date"), Map.entry(15, "Settlement date"), Map.entry(18, "Merchant category code"),
            Map.entry(19, "Acquirer country"), Map.entry(22, "POS entry mode"), Map.entry(23, "Card sequence number"), Map.entry(35, "Track 2 data"), Map.entry(55, "Chip data"), Map.entry(25, "POS condition code"),
            Map.entry(32, "Acquirer ID"), Map.entry(37, "Retrieval reference (RRN)"), Map.entry(38, "Authorization code"),
            Map.entry(39, "Response code"), Map.entry(41, "Terminal ID"), Map.entry(42, "Merchant ID"),
            Map.entry(43, "Merchant name and location"), Map.entry(44, "Security code result"), Map.entry(48, "Additional data"), Map.entry(49, "Transaction currency"),
            Map.entry(51, "Billing currency"), Map.entry(52, "PIN block"), Map.entry(54, "Balances"), Map.entry(60, "Additional POS data"), Map.entry(62, "Network reference"), Map.entry(63, "Network reference"),
            Map.entry(70, "Network management code"), Map.entry(90, "Original data elements"), Map.entry(95, "Replacement amounts"), Map.entry(126, "Online security data"));

    /** These differ on every send, so a preview cannot show them. */
    private static final List<Integer> SET_WHEN_SENT = List.of(7, 11, 12, 37, 90);

    /** With these answers the issuer has not accepted the chip data, so it sends no proof back. */
    private static final List<String> NO_CHIP_ANSWER = List.of("14", "30", "63", "94", "96");

    private FieldRules() {
    }

    static String name(int field) {
        return NAMES.getOrDefault(field, "Data element " + field);
    }

    /** Pass preview = true to list what is expected before anything is sent. */
    static List<Check> compare(ISOMsg sent, ISOMsg received, Scheme scheme, SimCases.By by, String code, String cvc2Result, boolean preview)
            throws ISOException {
        Map<Integer, Rule> rules = rules(sent, scheme, by, code, cvc2Result);
        List<Check> checks = new ArrayList<>();
        String wantMti = Iso.responseMti(sent.getMTI());
        checks.add(check("MTI", "Message type", sent.getMTI(), new Rule(Kind.EQUALS, wantMti, wantMti, "response to " + sent.getMTI()),
                received == null ? null : received.getMTI(), received == null ? null : received.getMTI(), received == null, preview));
        TreeSet<Integer> fields = new TreeSet<>(rules.keySet());
        for (int f = 2; f <= 128; f++) {
            if (received != null && received.hasField(f)) {
                fields.add(f);
            }
        }
        for (int f : fields) {
            boolean varies = preview && sent.hasField(f) && (SET_WHEN_SENT.contains(f) || f == 38);
            String sentText = !sent.hasField(f) ? null : varies ? "set when sent" : show(sent, f);
            Rule rule = rules.get(f);
            if (preview && f == 55 && rule.kind() == Kind.EQUALS) {
                rule = new Rule(rule.kind(), rule.value(), "issuer proof (ARPC)" + (code.equals("41") || code.equals("43") ? " + block script" : ""), rule.why());
            }
            if (varies) {
                rule = new Rule(rule.kind(), rule.value(), "same as sent", rule.why());
            }
            String raw = received != null && received.hasField(f) ? received.getString(f) : null;
            checks.add(check(String.valueOf(f), name(f), sentText, rule, raw, raw == null ? null : show(received, f), received == null, preview));
        }
        return checks;
    }

    private static Map<Integer, Rule> rules(ISOMsg sent, Scheme scheme, SimCases.By by, String code, String cvc2Result) throws ISOException {
        Map<Integer, Rule> r = new TreeMap<>();
        for (int f = 2; f <= 128; f++) {
            if (sent.hasField(f)) {
                r.put(f, new Rule(Kind.EQUALS, sent.getString(f), show(sent, f), "sent back unchanged"));
            }
        }
        for (int f : new int[] {14, 35, 52}) {
            if (sent.hasField(f)) {
                r.put(f, absent("sensitive, so it must not be sent back"));
            }
        }
        r.put(39, new Rule(Kind.EQUALS, code, code + " " + Iso.describeCode(code), "the decision this test expects"));
        if (sent.getMTI().equals("0800")) {
            return r;
        }

        boolean followUp = McMessages.isFollowUp(sent);
        boolean reversal = sent.getMTI().startsWith("04") || followUp;
        boolean refund = McMessages.isRefund(sent);
        boolean approved = code.equals("00") && !reversal && !refund;
        r.put(38, followUp || refund ? new Rule(Kind.EQUALS, sent.getString(38), sent.getString(38), "the original's authorization code, sent back unchanged")
                : approved ? new Rule(Kind.PATTERN, "\\d{6}", "6 digits", "an approval carries an authorization code")
                : absent(reversal ? "a reversal has no authorization code" : "a decline has no authorization code"));
        r.put(54, approved && by == SimCases.By.ISSUER
                ? new Rule(Kind.PATTERN, "0001356[CD]\\d{12}0002356[CD]\\d{12}", "ledger and available balance", "the issuer returns balances when it approves")
                : absent(refund ? "a refund moves no money until clearing" : approved ? "the network does not know the balances" : "balances come only with an issuer approval"));
        boolean passedOn = by != SimCases.By.NETWORK;
        r.put(15, passedOn ? equal(LocalDate.now().format(DateTimeFormatter.ofPattern("MMdd")), "added by the network")
                : absent("the network declined before routing"));
        Rule reference = switch (scheme) {
            case VISA -> new Rule(Kind.PATTERN, "3\\d{14}", "15 digits", "transaction identifier, added by the network");
            case RUPAY -> new Rule(Kind.PATTERN, "RUP\\d{9}", "RUP + 9 digits", "added by the network");
            default -> new Rule(Kind.PATTERN, "MCC\\d{9}", "MCC + 9 digits", "added by the network");
        };
        r.put(Ecom.referenceField(scheme), passedOn ? reference : absent("the network declined before routing"));
        Iso.Currency ccy = reversal || sent.getString(49).equals(Iso.INR) ? null : Iso.currency(sent.getString(49));
        if (ccy != null && passedOn) {
            r.put(6, equal(String.format("%012d", Iso.toInr(Long.parseLong(sent.getString(4)), ccy.rate4())), "DE 4 x the exchange rate"));
            r.put(10, new Rule(Kind.EQUALS, Iso.rateField(ccy.rate4()), Iso.rateField(ccy.rate4()) + " (" + Iso.rateText(Iso.rateField(ccy.rate4()))
                    + ")", "today's practice rate"));
            r.put(51, equal(Iso.INR, "the card is billed in INR"));
        }
        if (sent.hasField(55)) {
            String arqc = Emv.decode(sent.getString(55)).get(Emv.CRYPTOGRAM);
            if (by == SimCases.By.ISSUER && arqc != null && !NO_CHIP_ANSWER.contains(code)) {
                String answer = Emv.answer(arqc, code);
                r.put(55, new Rule(Kind.EQUALS, answer, Emv.describe(answer), "tag 91 proves to the card that its issuer decided " + code));
            } else {
                r.put(55, absent(by != SimCases.By.ISSUER ? "only the issuer can answer the card" : "the issuer does not answer chip data it cannot trust"));
            }
        }
        ISOMsg want = (ISOMsg) sent.clone();
        Ecom.hideSecurityCode(want, null);
        if (cvc2Result != null) {
            Ecom.setResult(want, cvc2Result);
        }
        for (int f : Ecom.FIELDS) {
            if (want.hasField(f)) {
                boolean changed = !want.getString(f).equals(sent.hasField(f) ? sent.getString(f) : null);
                r.put(f, new Rule(Kind.EQUALS, want.getString(f), Ecom.describe(want, f), !changed ? "sent back unchanged"
                        : cvc2Result == null || f == 126 ? "the security code must not come back" : "security code result " + cvc2Result + ", never the code itself"));
            } else if (sent.hasField(f)) {
                r.put(f, absent("it held only the security code"));
            }
        }
        return r;
    }

    private static Rule equal(String value, String why) {
        return new Rule(Kind.EQUALS, value, value, why);
    }

    private static Rule absent(String why) {
        return new Rule(Kind.ABSENT, null, "not present", why);
    }

    private static Check check(String field, String name, String sent, Rule rule, String raw, String shown, boolean noResponse, boolean preview) {
        if (rule == null) {
            return new Check(field, name, sent, "no rule", shown, "INFO", "Received, but this test has no expectation for it.");
        }
        if (preview) {
            return new Check(field, name, sent, rule.shown(), null, "PENDING", rule.why());
        }
        if (noResponse) {
            return new Check(field, name, sent, rule.shown(), "no response", "FAIL", "Nothing came back before the time limit.");
        }
        boolean ok = switch (rule.kind()) {
            case EQUALS -> rule.value().equals(raw);
            case PATTERN -> raw != null && raw.matches(rule.value());
            case ABSENT -> raw == null;
        };
        String actual = raw == null ? "not present" : shown;
        String note = ok ? rule.why() : switch (rule.kind()) {
            case ABSENT -> "Should not be in the response: " + rule.why() + ".";
            case PATTERN -> raw == null ? "Missing from the response: " + rule.why() + "." : "Wrong format. Expected " + rule.shown() + ".";
            case EQUALS -> raw == null ? "Missing from the response. Expected " + rule.shown() + "."
                    : "Expected " + rule.shown() + " but received " + shown + ".";
        };
        return new Check(field, name, sent, rule.shown(), actual, ok ? "PASS" : "FAIL", note);
    }

    /** A value as shown on screen, in logs and in the database: never a full PAN, a PIN block or a CVC2. */
    static String show(ISOMsg m, int f) {
        String v = m.getString(f);
        return switch (f) {
            case 2 -> Iso.maskPan(v);
            case 10 -> v + " (" + Iso.rateText(v) + ")";
            case 35 -> Emv.maskTrack2(v);
            case 55 -> Emv.describe(v);
            case 39 -> v + " " + Iso.describeCode(v);
            case 43 -> v.replaceAll(" +", " ").trim();
            case 44, 48, 60, 126 -> Ecom.describe(m, f);
            case 52 -> "PIN block (hidden)";
            default -> v;
        };
    }
}
