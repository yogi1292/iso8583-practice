package practice.iso;

import static practice.iso.Channel.ATM;
import static practice.iso.Channel.ECOM;
import static practice.iso.Channel.NET;
import static practice.iso.Channel.POS;
import static practice.iso.Channel.TAP;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The web simulator's test cases, and the cards only it uses. */
final class SimCases {

    /** What happens around the message under test. */
    enum Scenario {
        SINGLE, BALANCE, DUPLICATE, PIN_LOCK, DAILY_LIMIT, TAMPERED, REVERSAL, PARTIAL_REVERSAL, UNKNOWN_REVERSAL,
        ISSUER_DOWN, ISSUER_SLOW, BAD_CRYPTOGRAM, NO_CRYPTOGRAM, REPLAY
    }

    /** Who should answer. It decides which data elements come back. */
    enum By { ISSUER, NETWORK, STAND_IN }

    private static final long OPENING = 50_000_00;
    private static final Map<Scheme, SimCases> BY_SCHEME = Map.of(Scheme.MASTERCARD, new SimCases(Scheme.MASTERCARD, 101, "550000"),
            Scheme.VISA, new SimCases(Scheme.VISA, 201, "400000"), Scheme.RUPAY, new SimCases(Scheme.RUPAY, 301, "652100"));

    final Scheme scheme;
    final long firstCardId;
    final List<McCards.TestCard> cards;
    final List<Case> all;
    private final String bin;
    private final McCards.TestCard active;
    private final McCards.TestCard low;
    private final McCards.TestCard intlOff;
    private final McCards.TestCard ecomOff;
    private final McCards.TestCard blocked;
    private final McCards.TestCard lost;
    private final McCards.TestCard expired;

    private SimCases(Scheme scheme, long firstCardId, String bin) {
        this.scheme = scheme;
        this.firstCardId = firstCardId;
        this.bin = bin;
        active = card("Sim: active", 1, "ACTIVE", true, true, OPENING);
        low = card("Sim: low balance", 2, "ACTIVE", true, true, 500_00);
        intlOff = card("Sim: international off", 3, "ACTIVE", false, true, OPENING);
        ecomOff = card("Sim: ECOM off", 4, "ACTIVE", true, false, OPENING);
        blocked = card("Sim: blocked", 5, "BLOCKED", true, true, OPENING);
        lost = card("Sim: lost", 6, "LOST", true, true, OPENING);
        expired = new McCards.TestCard("Sim: expired", pan(7), "2401", "1234", "ACTIVE", true, true, OPENING);
        cards = List.of(active, low, intlOff, ecomOff, blocked, lost, expired);
        all = build();
    }

    static SimCases of(Scheme scheme) {
        SimCases cases = BY_SCHEME.get(scheme);
        if (cases == null) {
            throw new IllegalArgumentException("No test cases for " + scheme + ".");
        }
        return cases;
    }

    Case byId(String id) {
        return all.stream().filter(c -> c.id.equals(id)).findFirst().orElse(null);
    }

    McCards.TestCard blockedCard() {
        return blocked;
    }

    /** Visa acquirers send reversals as 0400 requests; the other two are sent here as 0420 advices. */
    static String reversalMti(Scheme scheme) {
        return scheme == Scheme.VISA ? "0400" : "0420";
    }

    /** What this network calls the 3 digits on the back of the card. */
    static String securityCodeName(Scheme scheme) {
        return switch (scheme) {
            case VISA -> "CVV2";
            case RUPAY -> "CVD2";
            default -> "CVC2";
        };
    }

    /** One test case. Amounts are in minor units; ledger and hold are the INR balances expected afterwards. */
    static final class Case {
        final String id;
        final Channel channel;
        final String title;
        final String description;
        McCards.TestCard card;
        String pan;
        String expiry;
        String cvc2;
        String pin;
        long amount;
        String currency = "INR";
        boolean authenticated = true;
        Scenario scenario = Scenario.SINGLE;
        By by = By.ISSUER;
        String code = "00";
        String cvc2Result;
        long keep;
        Long ledger;
        Long hold;
        int outgoing;
        boolean custom;
        /** For network management tests: the 0800 messages sent first, then the DE 70 under test (null = a purchase, "" = DE 70 left out). */
        List<String> firstSend = List.of();
        String networkCode;

        Case(String id, Channel channel, String title, String description, McCards.TestCard active) {
            this.id = id;
            this.channel = channel;
            this.title = title;
            this.description = description;
            use(active);
        }

        Case use(McCards.TestCard c) {
            card = c;
            pan = c.pan();
            expiry = c.expiry();
            cvc2 = channel == ECOM ? c.cvc2() : "";
            pin = channel == ATM ? c.pin() : "";
            ledger = c.balance();
            hold = 0L;
            return this;
        }

        Case amount(long minor, String ccy) {
            amount = minor;
            currency = ccy;
            return this;
        }

        Case pin(String value) {
            pin = value;
            return this;
        }

        Case expect(By who, String responseCode) {
            by = who;
            code = responseCode;
            return this;
        }

        Case cvc2Result(String value) {
            cvc2Result = value;
            return this;
        }

        Case scenario(Scenario s) {
            scenario = s;
            return this;
        }

        Case network(List<String> first, String codeUnderTest) {
            firstSend = first;
            networkCode = codeUnderTest;
            return this;
        }

        /** Approved 0100: this much is on hold afterwards, and one record goes to the outgoing file. */
        Case holds(long minor) {
            hold = minor;
            outgoing = 1;
            return this;
        }

        Case debits(long minor) {
            ledger = card.balance() - minor;
            return this;
        }
    }

    private McCards.TestCard card(String label, int number, String status, boolean intl, boolean ecom, long balance) {
        return new McCards.TestCard(label, pan(number), "2912", "1234", status, intl, ecom, balance);
    }

    private String pan(int number) {
        String first15 = bin + String.format("%09d", number);
        for (int d = 0; d < 10; d++) {
            if (McNetwork.luhnValid(first15 + d)) {
                return first15 + d;
            }
        }
        throw new IllegalStateException();
    }

    private Case add(List<Case> list, String id, Channel channel, String title, String description) {
        Case c = new Case(id, channel, title, description, active);
        list.add(c);
        return c;
    }

    /** Taps with chip data in DE 55. Our own practice cases, built on public EMV tags; not NPCI's test plan. */
    private void contactless(List<Case> t) {
        By iss = By.ISSUER;
        add(t, "TAP-01", TAP, "Tap approved without a PIN", "INR 250.00. DE 55 carries the chip data with the card's cryptogram. The issuer checks it, approves, and answers the card with its own proof in tag 91.")
                .amount(250_00, "INR").holds(250_00);
        add(t, "TAP-02", TAP, "Tap at the no-PIN limit", "Exactly INR 5,000.00, the most this issuer accepts for a tap without a PIN.")
                .amount(5_000_00, "INR").holds(5_000_00);
        add(t, "TAP-03", TAP, "Tap just over the no-PIN limit", "INR 5,000.01 without a PIN. One paisa over, so the issuer declines with 61.")
                .amount(5_000_01, "INR").expect(iss, "61");
        add(t, "TAP-04", TAP, "Larger tap with a PIN", "INR 6,000.00. The customer taps and then enters the PIN. DE 22 is still 071, and DE 52 is sent.")
                .pin("1234").amount(6_000_00, "INR").holds(6_000_00);
        add(t, "TAP-05", TAP, "Tap with a wrong PIN", "The cryptogram is right but the PIN is not. The issuer declines with 55 and still sends its proof in tag 91.")
                .pin("9999").amount(6_000_00, "INR").expect(iss, "55");
        add(t, "TAP-06", TAP, "Wrong cryptogram", "Tag 9F26 does not fit the card, as with a copied chip. The issuer declines with 63 and sends no chip data back.")
                .amount(250_00, "INR").expect(iss, "63").scenario(Scenario.BAD_CRYPTOGRAM);
        add(t, "TAP-07", TAP, "Amount changed after the tap", "The card approved INR 100.00, but DE 4 says INR 9,000.00. It no longer matches tag 9F02, so the issuer declines with 63.")
                .amount(100_00, "INR").expect(iss, "63").scenario(Scenario.TAMPERED);
        add(t, "TAP-08", TAP, "Same chip data used twice", "An approved tap's DE 55 is copied into a new purchase with a new STAN. The chip counter (9F36) was already used, so the issuer declines with 63. Only the first hold exists.")
                .amount(300_00, "INR").expect(iss, "63").scenario(Scenario.REPLAY).holds(300_00);
        add(t, "TAP-09", TAP, "Cryptogram missing", "Tag 9F26 is left out of DE 55. The issuer declines with 30, format error.")
                .amount(250_00, "INR").expect(iss, "30").scenario(Scenario.NO_CRYPTOGRAM);
        add(t, "TAP-10", TAP, "Insufficient funds", "INR 501.00 on a card with INR 500.00. The issuer declines with 51, and its proof in tag 91 covers the decline too.")
                .use(low).amount(501_00, "INR").expect(iss, "51");
        add(t, "TAP-11", TAP, "Lost card: issuer blocks the chip", "The issuer declines with 41 and adds a script in tag 72 that tells the card to block itself.")
                .use(lost).amount(250_00, "INR").expect(iss, "41");
        add(t, "TAP-12", TAP, "Foreign tap in USD", "USD 20.00 in New York is INR 1,680.00, plus 3.5% markup. The cryptogram covers the USD amount; the no-PIN limit is checked in INR.")
                .amount(20_00, "USD").holds(1_738_80);
        add(t, "TAP-13", TAP, "Tap reversed", "The terminal fails after the approval and sends a 0420. The hold is released and nothing goes to the outgoing file.")
                .amount(400_00, "INR").scenario(Scenario.REVERSAL);
        add(t, "TAP-14", TAP, "Issuer down: stand-in approves", "The network approves INR 900.00 for the issuer. It cannot answer the card, so there is no DE 55 in the response.")
                .amount(900_00, "INR").expect(By.STAND_IN, "00").scenario(Scenario.ISSUER_DOWN).holds(900_00);
    }

    private List<Case> build() {
        String code = securityCodeName(scheme);
        String codeResult = scheme == Scheme.VISA ? "DE 44" : "DE 48";
        List<Case> t = new ArrayList<>();
        By net = By.NETWORK;
        By iss = By.ISSUER;
        By stip = By.STAND_IN;

        // ---------------------------------------------------------------- POS
        add(t, "POS-01", POS, "Chip and PIN purchase approved", "A customer pays INR 1,500.00 with chip and the correct PIN. The issuer approves and blocks the amount; the ledger changes only at clearing.")
                .pin("1234").amount(1_500_00, "INR").holds(1_500_00);
        add(t, "POS-02", POS, "Contactless tap without PIN", "A small INR 250.00 tap. DE 22 is 071 and there is no PIN block, so DE 52 is not sent.")
                .amount(250_00, "INR").holds(250_00);
        add(t, "POS-03", POS, "Foreign purchase in USD", "USD 100.00 in New York. The network adds DE 6, 10 and 51 (INR 8,400.00 at 84.0000). The issuer blocks that plus its 3.5% markup.")
                .pin("1234").amount(100_00, "USD").holds(8_694_00);
        add(t, "POS-04", POS, "Insufficient funds", "INR 501.00 on a card with INR 500.00. The issuer declines with 51 and nothing is blocked.")
                .use(low).amount(501_00, "INR").expect(iss, "51");
        add(t, "POS-05", POS, "Wrong PIN", "The PIN does not match. The issuer declines with 55 and counts one wrong try.")
                .pin("9999").amount(100_00, "INR").expect(iss, "55");
        add(t, "POS-06", POS, "PIN locked on the third wrong try", "Two wrong PINs are sent first. The third, shown here, gets 75 and the PIN is locked.")
                .pin("9999").amount(100_00, "INR").expect(iss, "75").scenario(Scenario.PIN_LOCK);
        add(t, "POS-07", POS, "Expired card", "The card expired in January 2024. The issuer declines with 54.")
                .use(expired).amount(100_00, "INR").expect(iss, "54");
        add(t, "POS-08", POS, "Lost card", "The card is reported lost. The issuer declines with 41.")
                .use(lost).amount(100_00, "INR").expect(iss, "41");
        add(t, "POS-09", POS, "Blocked card", "The card is blocked. The issuer declines with 62.")
                .use(blocked).amount(100_00, "INR").expect(iss, "62");
        Case unknown = add(t, "POS-10", POS, "Card number not known to the issuer", "The number is valid and routes to the issuer, but no such card exists. The issuer declines with 14.")
                .amount(100_00, "INR").expect(iss, "14");
        unknown.pan = pan(9999);
        unknown.ledger = null;
        unknown.hold = null;
        Case luhn = add(t, "POS-11", POS, "Card number fails the check digit", "The last digit is wrong, so the network declines with 14 and never asks the issuer. DE 15 and the network reference do not come back.")
                .amount(100_00, "INR").expect(net, "14");
        char last = active.pan().charAt(15);
        luhn.pan = active.pan().substring(0, 15) + (last == '0' ? '1' : '0');
        luhn.ledger = null;
        luhn.hold = null;
        Case other = add(t, "POS-12", POS, "Card from another scheme", "A " + (scheme == Scheme.VISA ? "Mastercard" : "Visa") + " number reaches this network. The BIN table shows it is not a " + scheme.displayName + " range, so the network declines with 15.")
                .amount(100_00, "INR").expect(net, "15");
        other.pan = scheme == Scheme.VISA ? "5555555555554444" : "4111111111111111";
        other.ledger = null;
        other.hold = null;
        add(t, "POS-13", POS, "Over the per-transaction limit", "INR 20,000.01 against a POS limit of INR 20,000.00. One paisa over, so the issuer declines with 61.")
                .amount(20_000_01, "INR").expect(iss, "61");
        add(t, "POS-14", POS, "International use turned off", "A USD purchase on a card with international use off. The network still converts, then the issuer declines with 57.")
                .use(intlOff).amount(10_00, "USD").expect(iss, "57");
        add(t, "POS-15", POS, "Zero amount", "DE 4 is zero. The issuer declines with 13.")
                .amount(0, "INR").expect(iss, "13");
        add(t, "POS-16", POS, "Currency without an exchange rate", "JPY has no rate in fx_rate, so the network cannot convert and declines with 12.")
                .amount(100_00, "JPY").expect(net, "12");
        add(t, "POS-17", POS, "Duplicate request", "An approved purchase is sent again with the same STAN and DE 7. The network declines the copy with 94, and only one hold exists.")
                .amount(100_00, "INR").expect(net, "94").scenario(Scenario.DUPLICATE).holds(100_00);
        add(t, "POS-18", POS, "Full reversal", "An approved INR 1,000.00 purchase is reversed (" + reversalMti(scheme) + "). The hold is released and nothing goes to the outgoing file.")
                .amount(1_000_00, "INR").scenario(Scenario.REVERSAL);
        Case partial = add(t, "POS-19", POS, "Partial reversal", "INR 1,000.00 is approved, then DE 95 says INR 600.00 should stay. INR 400.00 is released and INR 600.00 is presented.")
                .amount(1_000_00, "INR").scenario(Scenario.PARTIAL_REVERSAL).holds(600_00);
        partial.keep = 600_00;
        add(t, "POS-20", POS, "Reversal without an original", "The reversal points at a purchase that was never sent. The network answers 25.")
                .amount(100_00, "INR").expect(net, "25").scenario(Scenario.UNKNOWN_REVERSAL);
        add(t, "POS-21", POS, "Issuer down: stand-in approves", "The issuer is stopped. INR 900.00 is within the POS stand-in limit, so the network approves. When the issuer returns, a 0120 advice places the hold.")
                .amount(900_00, "INR").expect(stip, "00").scenario(Scenario.ISSUER_DOWN).holds(900_00);
        add(t, "POS-22", POS, "Issuer down: over the stand-in limit", "The issuer is stopped. INR 5,000.01 is over the INR 5,000.00 stand-in limit, so the network declines with 91.")
                .amount(5_000_01, "INR").expect(stip, "91").scenario(Scenario.ISSUER_DOWN);
        add(t, "POS-23", POS, "Issuer slow: answer after the time limit", "INR 777.00 makes the issuer answer in 9 seconds. The network stands in after 7. The late approval must not create a second hold. Takes about 10 seconds.")
                .amount(777_00, "INR").expect(stip, "00").scenario(Scenario.ISSUER_SLOW).holds(777_00);

        // ---------------------------------------------------------------- ATM
        add(t, "ATM-01", ATM, "Cash withdrawal approved", "INR 2,000.00 with the correct PIN. This is a single message (0200), so the ledger is debited at once, there is no hold and no outgoing record.")
                .amount(2_000_00, "INR").debits(2_000_00);
        add(t, "ATM-02", ATM, "Balance inquiry", "Processing code 310000. The balances come back in DE 54 and no money moves.")
                .amount(0, "INR").scenario(Scenario.BALANCE);
        add(t, "ATM-03", ATM, "Foreign withdrawal in AED", "AED 200.00 in Dubai: INR 4,574.00 at 22.8700, plus 3.5% markup. The ledger is debited by both.")
                .amount(200_00, "AED").debits(4_574_00 + 160_09);
        add(t, "ATM-04", ATM, "Wrong PIN", "The issuer declines with 55 and nothing is debited.")
                .pin("9999").amount(100_00, "INR").expect(iss, "55");
        add(t, "ATM-05", ATM, "PIN missing", "DE 52 is not sent. An ATM transaction always needs a PIN, so the issuer declines with 55.")
                .pin("").amount(100_00, "INR").expect(iss, "55");
        add(t, "ATM-06", ATM, "Over the per-withdrawal limit", "INR 10,000.01 against a limit of INR 10,000.00. The issuer declines with 61.")
                .amount(10_000_01, "INR").expect(iss, "61");
        add(t, "ATM-07", ATM, "Daily limit used up", "Two withdrawals of INR 10,000.00 use the INR 20,000.00 daily limit. The third, for INR 100.00, gets 61.")
                .amount(100_00, "INR").expect(iss, "61").scenario(Scenario.DAILY_LIMIT).debits(20_000_00);
        add(t, "ATM-08", ATM, "Insufficient funds", "INR 600.00 on a card with INR 500.00. The issuer declines with 51.")
                .use(low).amount(600_00, "INR").expect(iss, "51");
        add(t, "ATM-09", ATM, "Cash not dispensed: reversal", "The withdrawal is approved, but the machine fails to dispense and sends a reversal. The ledger is credited back in full.")
                .amount(2_000_00, "INR").scenario(Scenario.REVERSAL);
        add(t, "ATM-10", ATM, "Issuer down: no stand-in for ATM", "The issuer is stopped. Stand-in is never allowed for ATM, so the network declines with 91.")
                .amount(100_00, "INR").expect(stip, "91").scenario(Scenario.ISSUER_DOWN);
        add(t, "ATM-11", ATM, "International use turned off", "An AED withdrawal on a card with international use off. The issuer declines with 57.")
                .use(intlOff).amount(100_00, "AED").expect(iss, "57");

        // ---------------------------------------------------------------- ECOM
        add(t, "ECOM-01", ECOM, "Online purchase approved", "INR 1,200.00 with the right " + code + " and 3-D Secure passed. The result M comes back in " + codeResult + ", and never the " + code + " itself.")
                .amount(1_200_00, "INR").cvc2Result("M").holds(1_200_00);
        Case wrongCvc = add(t, "ECOM-02", ECOM, "Wrong " + code, "The " + code + " does not match. The issuer declines with " + (scheme == Scheme.VISA ? "N7, Visa's own code for this," : "05") + " and returns N in " + codeResult + ".")
                .amount(100_00, "INR").expect(iss, scheme == Scheme.VISA ? "N7" : "05").cvc2Result("N");
        wrongCvc.cvc2 = active.cvc2().equals("000") ? "001" : "000";
        Case noCvc = add(t, "ECOM-03", ECOM, code + " missing", "The merchant leaves the " + code + " out of the message. The issuer answers 30, format error.")
                .amount(100_00, "INR").expect(iss, "30");
        noCvc.cvc2 = "";
        Case no3ds = add(t, "ECOM-04", ECOM, "Customer not authenticated", "3-D Secure was not completed (" + (scheme == Scheme.VISA ? "e-commerce indicator 07" : "security level 210") + "). The " + code + " is right, but the issuer declines with 05.")
                .amount(100_00, "INR").expect(iss, "05").cvc2Result("M");
        no3ds.authenticated = false;
        add(t, "ECOM-05", ECOM, "Amount changed after 3-D Secure", "The customer approved INR 100.00, but the merchant submits INR 9,000.00. The 3-D Secure value no longer fits, so the issuer declines with 63.")
                .amount(100_00, "INR").expect(iss, "63").cvc2Result("M").scenario(Scenario.TAMPERED);
        add(t, "ECOM-06", ECOM, "Online use turned off", "The card has ECOM switched off. The issuer declines with 57 before it looks at the " + code + ".")
                .use(ecomOff).amount(100_00, "INR").expect(iss, "57");
        Case expiry = add(t, "ECOM-07", ECOM, "Wrong expiry date", "The customer types 2811 instead of the real expiry date. The issuer declines with 54.")
                .amount(100_00, "INR").expect(iss, "54");
        expiry.expiry = "2811";
        add(t, "ECOM-08", ECOM, "Foreign website in EUR", "EUR 50.00: INR 4,575.00 at 91.5000, plus 3.5% markup.")
                .amount(50_00, "EUR").cvc2Result("M").holds(4_575_00 + 160_13);
        add(t, "ECOM-09", ECOM, "Over the per-transaction limit", "INR 15,000.01 against an ECOM limit of INR 15,000.00. The issuer declines with 61.")
                .amount(15_000_01, "INR").expect(iss, "61").cvc2Result("M");
        add(t, "ECOM-10", ECOM, "Same-day cancellation", "An approved purchase is cancelled the same day with a reversal. The hold is released and nothing is presented.")
                .amount(800_00, "INR").scenario(Scenario.REVERSAL);
        add(t, "ECOM-11", ECOM, "Issuer down: stand-in approves", "The issuer is stopped. INR 1,500.00 with 3-D Secure is within the ECOM stand-in limit. The network cannot check the " + code + ", so no result comes back.")
                .amount(1_500_00, "INR").expect(stip, "00").scenario(Scenario.ISSUER_DOWN).holds(1_500_00);
        Case stip3ds = add(t, "ECOM-12", ECOM, "Issuer down: not authenticated", "The issuer is stopped and 3-D Secure was not completed. The network declines with 05.")
                .amount(100_00, "INR").expect(stip, "05").scenario(Scenario.ISSUER_DOWN);
        stip3ds.authenticated = false;

        // ---------------------------------------------------------------- network management
        String on = "001";
        String off = "002";
        String echo = "301";
        add(t, "NET-01", NET, "Sign-on", "The acquirer opens its session with 0800, DE 70 = 001. The network answers 0810 with 00 and starts accepting transactions.")
                .expect(net, "00").network(List.of(off), on);
        add(t, "NET-02", NET, "Sign-off", "The acquirer closes its session with DE 70 = 002, for example before maintenance.")
                .expect(net, "00").network(List.of(on), off);
        add(t, "NET-03", NET, "Echo while signed on", "DE 70 = 301 asks 'are you there?'. No money moves and nothing changes.")
                .expect(net, "00").network(List.of(on), echo);
        add(t, "NET-04", NET, "Echo while signed off", "The line still works even though the session is closed, so the echo is answered with 00.")
                .expect(net, "00").network(List.of(off), echo);
        add(t, "NET-05", NET, "Purchase while signed off", "The acquirer signs off, then sends an INR 100.00 purchase. The network refuses it with 91 and does not log it as a transaction.")
                .amount(100_00, "INR").expect(net, "91").network(List.of(off), null);
        add(t, "NET-06", NET, "Purchase after signing on again", "Sign-off, sign-on, then the same purchase. It is approved, which proves the new session works.")
                .amount(100_00, "INR").network(List.of(off, on), null).holds(100_00);
        add(t, "NET-07", NET, "Sign-on twice", "A second sign-on is harmless: it is accepted and the session stays open.")
                .expect(net, "00").network(List.of(on), on);
        add(t, "NET-08", NET, "Unknown network code", "DE 70 = 999 means nothing to the network, so it answers 12, invalid transaction.")
                .expect(net, "12").network(List.of(on), "999");
        add(t, "NET-09", NET, "DE 70 missing", "Without DE 70 the network cannot know what is wanted. It answers 30, format error.")
                .expect(net, "30").network(List.of(on), "");
        add(t, "NET-10", NET, "Echo while the issuer is down", "The issuer is stopped, yet the echo is still answered 00. An echo proves only the line to the network, not that the issuer is available.")
                .expect(net, "00").network(List.of(on), echo).scenario(Scenario.ISSUER_DOWN);

        if (scheme == Scheme.RUPAY) {
            contactless(t);
        }

        for (Channel channel : List.of(POS, ATM, ECOM)) {
            Case c = add(t, channel + "-ANY", channel, "Your own " + channel + " transaction", "Type any card details and amount, choose the response code you expect, and submit. The account balances are not checked.")
                    .amount(100_00, "INR").cvc2Result(channel == ECOM ? "M" : null);
            c.custom = true;
        }
        return List.copyOf(t);
    }
}
