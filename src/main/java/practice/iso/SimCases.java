package practice.iso;

import static practice.iso.Channel.ATM;
import static practice.iso.Channel.CNP;
import static practice.iso.Channel.DCC;
import static practice.iso.Channel.ECOM;
import static practice.iso.Channel.NET;
import static practice.iso.Channel.POS;
import static practice.iso.Channel.PRE;
import static practice.iso.Channel.TAP;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** The web simulator's test cases, and the cards only it uses. */
final class SimCases {

    /** What happens around the message under test. */
    enum Scenario {
        SINGLE, BALANCE, DUPLICATE, PIN_LOCK, DAILY_LIMIT, TAMPERED, REVERSAL, PARTIAL_REVERSAL, UNKNOWN_REVERSAL,
        ISSUER_DOWN, ISSUER_SLOW, BAD_CRYPTOGRAM, NO_CRYPTOGRAM, REPLAY,
        UNKNOWN_VERSION, NO_SEQUENCE_NUMBER, LONG_ISSUER_DATA, MAGSTRIPE_TAP,
        COMPLETE, COMPLETE_TWICE, COMPLETE_UNKNOWN, ISSUER_DOWN_COMPLETE,
        VOID, VOID_TWICE, VOID_UNKNOWN, VOID_WRONG_CODE, VOID_NEXT_DAY, VOID_COMPLETED, ISSUER_DOWN_VOID, MANDATE,
        REVERSAL_NO_ANSWER, REVERSAL_TWICE, ISSUER_DOWN_REVERSAL,
        REFUND, REFUND_PARTS, REFUND_TWICE, REFUND_UNKNOWN, REFUND_OTHER_CARD, REFUND_BLOCKED, REFUND_CANCELLED, REFUND_REVERSED, ISSUER_DOWN_REFUND;

        /** The purchase is given yesterday's business date before the next message. */
        final boolean nextDay = name().equals("VOID_NEXT_DAY") || (name().contains("REFUND") && !name().equals("REFUND_REVERSED"));
    }

    /** The headings under each device on the web page, in the order they are shown. */
    enum Section {
        PURCHASE("Purchase"), TAP("Tap"), WITHDRAWAL("Withdrawal and balance"), SECURE("3-D Secure purchase"),
        NO_3DS("Phone order and subscription"), PRE_AUTH("Pre-auth"), VOID("Void"), REFUND("Refund"), REVERSAL("Reversal"), DCC("DCC"),
        SESSION("Sign-on, sign-off and echo"), OWN("Your own transaction");

        final String label;

        Section(String label) {
            this.label = label;
        }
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
    /** Only Visa: its card numbers can have 19 digits. Null for the others. */
    private final McCards.TestCard longNumber;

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
        longNumber = scheme != Scheme.VISA ? null
                : new McCards.TestCard("Sim: 19-digit number", withCheckDigit(bin + String.format("%012d", 8)), "2912", "1234", "ACTIVE", true, true, OPENING);
        List<McCards.TestCard> own = new ArrayList<>(List.of(active, low, intlOff, ecomOff, blocked, lost, expired));
        if (longNumber != null) {
            own.add(longNumber);
        }
        cards = List.copyOf(own);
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

    McCards.TestCard lowBalanceCard() {
        return low;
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
        /** Refunds: how much the outgoing file gives back, in the transaction currency. */
        long credit;
        boolean custom;
        /** CNP: a later payment with the stored card. DCC: at an ATM, or the customer chose the local currency. */
        boolean recurring;
        boolean cash;
        boolean localCurrency;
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

        /** Where the transaction happens: POS, ATM, ECOM, or NET for messages without one. */
        Channel device() {
            return switch (channel) {
                case TAP, PRE, VOID -> POS;
                case DCC -> cash ? ATM : POS;
                case CNP -> ECOM;
                default -> channel;
            };
        }

        Section section() {
            if (custom) {
                return Section.OWN;
            }
            return switch (channel) {
                case TAP -> Section.TAP;
                case PRE -> Section.PRE_AUTH;
                case VOID -> Section.VOID;
                case DCC -> Section.DCC;
                case CNP -> Section.NO_3DS;
                case NET -> Section.SESSION;
                default -> scenario.name().contains("REFUND") ? Section.REFUND : scenario.name().contains("REVERSAL") ? Section.REVERSAL
                        : channel == ATM ? Section.WITHDRAWAL : channel == ECOM ? Section.SECURE : Section.PURCHASE;
            };
        }

        Case use(McCards.TestCard c) {
            card = c;
            pan = c.pan();
            expiry = c.expiry();
            cvc2 = channel == ECOM || channel == CNP ? c.cvc2() : "";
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

        /** Money is blocked, but there is nothing to present yet. */
        Case blocks(long minor) {
            hold = minor;
            return this;
        }

        /** The amount in the message under test, when it differs from the original's. */
        Case then(Scenario s, long minor) {
            scenario = s;
            keep = minor;
            return this;
        }

        /** The purchase's hold stays until clearing; "records" refunds worth "minor" go to today's outgoing file. */
        Case refunds(long held, int records, long minor) {
            hold = held;
            outgoing = records;
            credit = minor;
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
        return withCheckDigit(bin + String.format("%09d", number));
    }

    private static String withCheckDigit(String digits) {
        for (int d = 0; d < 10; d++) {
            if (McNetwork.luhnValid(digits + d)) {
                return digits + d;
            }
        }
        throw new IllegalStateException();
    }

    private Case add(List<Case> list, String id, Channel channel, String title, String description) {
        Case c = new Case(id, channel, title, description, active);
        list.add(c);
        return c;
    }

    /** Taps with chip data in DE 55. Our own practice cases, built on public EMV tags; not any network's test plan. */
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
        add(t, "TAP-13", TAP, "Tap reversed", "The terminal fails after the approval and sends a " + reversalMti(scheme) + ". The hold is released and nothing goes to the outgoing file.")
                .amount(400_00, "INR").scenario(Scenario.REVERSAL);
        add(t, "TAP-14", TAP, "Issuer down: stand-in approves", "The network approves INR 900.00 for the issuer. It cannot answer the card, so there is no DE 55 in the response.")
                .amount(900_00, "INR").expect(By.STAND_IN, "00").scenario(Scenario.ISSUER_DOWN).holds(900_00);
        if (scheme == Scheme.RUPAY) {
            return;
        }
        add(t, "TAP-15", TAP, "Unknown cryptogram version", "The version inside tag 9F10 is one this issuer does not know, so it cannot check the cryptogram. It declines with 63 and sends no chip data back.")
                .amount(250_00, "INR").expect(iss, "63").scenario(Scenario.UNKNOWN_VERSION);
        add(t, "TAP-16", TAP, "Card without a sequence number", "Some cards have no sequence number, so DE 23 is not sent. That is valid: the issuer must still check the cryptogram and approve.")
                .amount(250_00, "INR").scenario(Scenario.NO_SEQUENCE_NUMBER).holds(250_00);
        add(t, "TAP-17", TAP, "Longest issuer data", "Tag 9F10 has 32 bytes, the most EMV allows. It must reach the issuer uncut, and the tap is approved.")
                .amount(250_00, "INR").scenario(Scenario.LONG_ISSUER_DATA).holds(250_00);
        add(t, "TAP-18", TAP, "Old magnetic stripe tap refused", "DE 22 is 911: the card gave stripe data over the air, with no chip data in DE 55. It is easy to copy, so the issuer declines with 57.")
                .amount(250_00, "INR").expect(iss, "57").scenario(Scenario.MAGSTRIPE_TAP);
        if (longNumber != null) {
            add(t, "TAP-19", TAP, "Card number with 19 digits", "Most cards have 16 digits, but Visa allows 19. DE 2, DE 35 and the logs must carry the whole length, and the tap is approved.")
                    .use(longNumber).amount(250_00, "INR").holds(250_00);
        }
    }

    private void preAuth(List<Case> t) {
        By iss = By.ISSUER;
        By net = By.NETWORK;
        add(t, "PRE-01", PRE, "Hotel pre-authorization approved", "At check-in the hotel blocks INR 5,000.00 with DE 25 = 06. The money is on hold, but nothing goes to the outgoing file until the hotel completes it.")
                .pin("1234").amount(5_000_00, "INR").blocks(5_000_00);
        add(t, "PRE-02", PRE, "Completed for the full amount", "At check-out the hotel sends a 0220 with DE 90 and the authorization code. The hold stays at INR 5,000.00 and one record is ready to present.")
                .pin("1234").amount(5_000_00, "INR").then(Scenario.COMPLETE, 5_000_00).holds(5_000_00);
        add(t, "PRE-03", PRE, "Completed for less", "INR 5,000.00 was blocked, but the final bill is INR 3,500.00. The issuer releases INR 1,500.00 and only INR 3,500.00 is presented.")
                .pin("1234").amount(5_000_00, "INR").then(Scenario.COMPLETE, 3_500_00).holds(3_500_00);
        add(t, "PRE-04", PRE, "Completed for more", "The bill is INR 6,000.00 but only INR 5,000.00 was approved. The network declines with 13, and the original hold stays.")
                .pin("1234").amount(5_000_00, "INR").expect(net, "13").then(Scenario.COMPLETE, 6_000_00).blocks(5_000_00);
        add(t, "PRE-05", PRE, "Completion without a pre-authorization", "DE 90 points at a message that was never sent. The network declines with 25.")
                .pin("1234").amount(5_000_00, "INR").expect(net, "25").then(Scenario.COMPLETE_UNKNOWN, 5_000_00);
        add(t, "PRE-06", PRE, "Completed twice", "The first completion for INR 3,500.00 is accepted. The second gets 25, so the guest is not charged twice.")
                .pin("1234").amount(5_000_00, "INR").expect(net, "25").then(Scenario.COMPLETE_TWICE, 3_500_00).holds(3_500_00);
        add(t, "PRE-07", PRE, "Booking cancelled", "The guest cancels, so the hotel reverses the pre-authorization (" + reversalMti(scheme) + "). The whole hold is released.")
                .pin("1234").amount(5_000_00, "INR").scenario(Scenario.REVERSAL);
        add(t, "PRE-08", PRE, "Insufficient funds", "INR 501.00 on a card with INR 500.00. A pre-authorization needs the money to be there, so the issuer declines with 51.")
                .use(low).pin("1234").amount(501_00, "INR").expect(iss, "51");
        add(t, "PRE-09", PRE, "Wrong PIN", "The issuer declines with 55 and nothing is blocked.")
                .pin("9999").amount(5_000_00, "INR").expect(iss, "55");
        add(t, "PRE-10", PRE, "Foreign hotel in USD, completed for less", "USD 200.00 blocks INR 17,388.00 with the 3.5% markup. The final bill of USD 150.00 brings the hold, markup included, down to INR 13,041.00.")
                .pin("1234").amount(200_00, "USD").then(Scenario.COMPLETE, 150_00).holds(13_041_00);
        add(t, "PRE-11", PRE, "Issuer down at completion", "The issuer approves the pre-authorization and is then stopped. The network accepts the completion and delivers it when the issuer is back.")
                .pin("1234").amount(5_000_00, "INR").expect(By.STAND_IN, "00").then(Scenario.ISSUER_DOWN_COMPLETE, 3_500_00).holds(3_500_00);
    }

    /** Goods returned after the sale went to clearing. ATM has none: cash problems are reversals or disputes. */
    private void refunds(List<Case> t) {
        By net = By.NETWORK;
        add(t, "REF-01", POS, "Goods returned, full refund", "INR 1,000.00 was bought yesterday. Today the customer brings the goods back. The refund is a new 0100 with processing code 200000, and one credit record goes to the outgoing file.")
                .amount(1_000_00, "INR").scenario(Scenario.REFUND).refunds(1_000_00, 1, 1_000_00);
        add(t, "REF-02", POS, "Partial refund", "One item is returned: INR 400.00 of an INR 1,000.00 purchase. The credit is for INR 400.00 only.")
                .amount(1_000_00, "INR").then(Scenario.REFUND, 400_00).refunds(1_000_00, 1, 400_00);
        add(t, "REF-03", POS, "Refunded in two parts", "INR 600.00 is refunded first, then the remaining INR 400.00. Both are approved because together they equal the purchase.")
                .amount(1_000_00, "INR").then(Scenario.REFUND_PARTS, 400_00).refunds(1_000_00, 2, 1_000_00);
        add(t, "REF-04", POS, "Refund for more than the purchase", "The merchant tries to refund INR 1,000.01 of an INR 1,000.00 purchase. One paisa over, so the network declines with 13.")
                .amount(1_000_00, "INR").expect(net, "13").then(Scenario.REFUND, 1_000_01).refunds(1_000_00, 0, 0);
        add(t, "REF-05", POS, "Refunded twice", "The first full refund is approved. Nothing is left for the second, so it gets 13 and the customer is credited only once.")
                .amount(1_000_00, "INR").expect(net, "13").scenario(Scenario.REFUND_TWICE).refunds(1_000_00, 1, 1_000_00);
        add(t, "REF-06", POS, "Refund without a purchase", "DE 90 points at a purchase that was never sent. The network declines with 25.")
                .amount(1_000_00, "INR").expect(net, "25").scenario(Scenario.REFUND_UNKNOWN);
        add(t, "REF-07", POS, "Refund to a different card", "The purchase was made with one card and the refund names another, a common fraud pattern. The network declines with 25.")
                .amount(1_000_00, "INR").expect(net, "25").scenario(Scenario.REFUND_OTHER_CARD).refunds(1_000_00, 0, 0);
        add(t, "REF-08", POS, "Foreign purchase refunded", "USD 100.00 was bought in New York. The refund is converted at the refund day's rate, so DE 6 is INR 8,400.00. This issuer keeps its 3.5% markup.")
                .pin("1234").amount(100_00, "USD").scenario(Scenario.REFUND).refunds(8_694_00, 1, 100_00);
        add(t, "REF-09", POS, "Card blocked since the purchase", "The customer blocked the card after buying. A purchase would get 62, but money coming back is accepted.")
                .amount(1_000_00, "INR").scenario(Scenario.REFUND_BLOCKED).refunds(1_000_00, 1, 1_000_00);
        add(t, "REF-10", POS, "Refund cancelled", "The cashier refunds the wrong sale and reverses the refund at once (" + reversalMti(scheme) + "). The purchase stands and no credit goes out.")
                .amount(1_000_00, "INR").scenario(Scenario.REFUND_CANCELLED).refunds(1_000_00, 0, 0);
        add(t, "REF-11", POS, "Issuer down at the refund", "The issuer is stopped after the purchase. The network accepts the refund and delivers it when the issuer is back.")
                .amount(1_000_00, "INR").expect(By.STAND_IN, "00").scenario(Scenario.ISSUER_DOWN_REFUND).refunds(1_000_00, 1, 1_000_00);
        add(t, "REF-12", ECOM, "Online order returned", "An INR 1,200.00 online purchase is refunded in full. The customer is not there, so the refund has no security code and no 3-D Secure.")
                .amount(1_200_00, "INR").scenario(Scenario.REFUND).refunds(1_200_00, 1, 1_200_00);
        add(t, "REF-13", ECOM, "One item of an online order returned", "INR 450.00 of an INR 1,200.00 order is refunded.")
                .amount(1_200_00, "INR").then(Scenario.REFUND, 450_00).refunds(1_200_00, 1, 450_00);
        add(t, "REF-14", ECOM, "Refund after a cancellation", "The order was already cancelled with a reversal, so there is nothing to refund. The network declines with 25.")
                .amount(1_200_00, "INR").expect(net, "25").scenario(Scenario.REFUND_REVERSED);
    }

    private void reversals(List<Case> t) {
        String mti = reversalMti(scheme);
        add(t, "REV-01", POS, "No answer: the terminal reverses", "The purchase is approved, but the answer never reaches the terminal. It cannot know the result, so it sends a reversal (" + mti + ") with DE 39 = 68. The hold is released.")
                .amount(1_000_00, "INR").scenario(Scenario.REVERSAL_NO_ANSWER);
        add(t, "REV-02", POS, "Reversal sent twice", "The terminal repeats the reversal in case the first was lost. Both get 00, but the money is given back only once.")
                .amount(1_000_00, "INR").scenario(Scenario.REVERSAL_TWICE);
        add(t, "REV-03", POS, "Partial reversal for more than the purchase", "DE 95 says INR 1,500.00 should stay charged, but only INR 1,000.00 was approved. The network declines with 13 and the hold stays.")
                .amount(1_000_00, "INR").expect(By.NETWORK, "13").then(Scenario.PARTIAL_REVERSAL, 1_500_00).holds(1_000_00);
        add(t, "REV-04", POS, "Issuer down at the reversal", "The purchase is approved and then the issuer is stopped. The network accepts the reversal and delivers it when the issuer is back.")
                .amount(1_000_00, "INR").expect(By.STAND_IN, "00").scenario(Scenario.ISSUER_DOWN_REVERSAL);
        add(t, "REV-05", ATM, "Only part of the cash dispensed", "INR 5,000.00 is approved, but the machine pays out INR 3,000.00. DE 95 says INR 3,000.00 stays charged, and INR 2,000.00 goes back to the ledger.")
                .amount(5_000_00, "INR").then(Scenario.PARTIAL_REVERSAL, 3_000_00).debits(3_000_00);
        add(t, "REV-06", ATM, "No answer: the ATM reverses", "The withdrawal is approved, but the answer never reaches the ATM. It pays out nothing and sends a reversal with DE 39 = 68. The full amount goes back to the ledger.")
                .amount(2_000_00, "INR").scenario(Scenario.REVERSAL_NO_ANSWER);
        add(t, "REV-07", ECOM, "One item out of stock", "An INR 3,000.00 order is approved, but the shop can send only INR 2,000.00 of it. A partial reversal before clearing releases INR 1,000.00.")
                .amount(3_000_00, "INR").then(Scenario.PARTIAL_REVERSAL, 2_000_00).holds(2_000_00);
    }

    private void voids(List<Case> t) {
        By net = By.NETWORK;
        add(t, "VOID-01", Channel.VOID, "Purchase voided the same day", "The cashier cancels an INR 1,500.00 sale with processing code 020000, DE 90 and the authorization code. The hold is released and nothing is presented.")
                .pin("1234").amount(1_500_00, "INR").scenario(Scenario.VOID);
        add(t, "VOID-02", Channel.VOID, "Foreign purchase voided", "A USD 100.00 purchase blocked INR 8,694.00. The void releases all of it, including the 3.5% markup.")
                .pin("1234").amount(100_00, "USD").scenario(Scenario.VOID);
        add(t, "VOID-03", Channel.VOID, "Void without an original", "DE 90 points at a purchase that was never sent. The network declines with 25.")
                .amount(100_00, "INR").expect(net, "25").scenario(Scenario.VOID_UNKNOWN);
        add(t, "VOID-04", Channel.VOID, "Voided twice", "The first void is accepted. The second gets 25, so the money is given back only once.")
                .amount(1_000_00, "INR").expect(net, "25").scenario(Scenario.VOID_TWICE);
        add(t, "VOID-05", Channel.VOID, "Void for part of the amount", "A void is all or nothing. INR 400.00 of an INR 1,000.00 sale gets 13, and the sale stands. A partial reversal is the right message for that.")
                .amount(1_000_00, "INR").expect(net, "13").then(Scenario.VOID, 400_00).holds(1_000_00);
        add(t, "VOID-06", Channel.VOID, "Wrong authorization code", "DE 38 is not the code of the original, so the network declines with 25 and the sale stands.")
                .amount(1_000_00, "INR").expect(net, "25").scenario(Scenario.VOID_WRONG_CODE).holds(1_000_00);
        add(t, "VOID-07", Channel.VOID, "Void after the business day closed", "The sale belongs to yesterday, so it may already have gone to clearing. The network declines with 12; the merchant has to make a refund.")
                .amount(1_000_00, "INR").expect(net, "12").scenario(Scenario.VOID_NEXT_DAY).blocks(1_000_00);
        add(t, "VOID-08", Channel.VOID, "Completed pre-authorization voided", "INR 5,000.00 was pre-authorized and completed for INR 3,500.00. A void for INR 3,500.00 releases the rest.")
                .pin("1234").amount(5_000_00, "INR").then(Scenario.VOID_COMPLETED, 3_500_00);
        add(t, "VOID-09", Channel.VOID, "Issuer down at the void", "The purchase is approved and then the issuer is stopped. The network accepts the void and delivers it when the issuer is back.")
                .amount(1_000_00, "INR").expect(By.STAND_IN, "00").scenario(Scenario.ISSUER_DOWN_VOID);
    }

    /** Mail and phone orders, and later payments with a stored card. Browser purchases with 3-D Secure are the ECOM cases. */
    private void cardNotPresent(List<Case> t, String code) {
        By iss = By.ISSUER;
        add(t, "CNP-01", CNP, "Phone order abroad approved", "The customer reads the card details to a travel desk in London: GBP 40.00, INR 4,328.00 plus 3.5% markup. DE 22 = 012, DE 25 = 08, and there is no 3-D Secure.")
                .amount(40_00, "GBP").cvc2Result("M").holds(4_328_00 + 151_48);
        add(t, "CNP-02", CNP, "Phone order in India", "Payments in India need a second factor, which a phone order cannot give. The " + code + " is right, but the issuer declines with 05.")
                .amount(500_00, "INR").expect(iss, "05").cvc2Result("M");
        add(t, "CNP-03", CNP, "Phone order with a wrong " + code, "The issuer declines with " + (scheme == Scheme.VISA ? "N7" : "05") + " and returns N as the " + code + " result.")
                .amount(40_00, "GBP").expect(iss, scheme == Scheme.VISA ? "N7" : "05").cvc2Result("N").cvc2 = active.cvc2().equals("000") ? "001" : "000";
        add(t, "CNP-04", CNP, "Phone order without the " + code, "The " + code + " is the only proof in a phone order, so without it the issuer answers 30, format error.")
                .amount(40_00, "GBP").expect(iss, "30").cvc2 = "";
        add(t, "CNP-05", CNP, "Phone order, international use off", "The merchant is in London and the card has international use off. The issuer declines with 57.")
                .use(intlOff).amount(40_00, "GBP").expect(iss, "57").cvc2Result("M");
        add(t, "CNP-06", CNP, "Phone order, online use off", "The ECOM switch covers every payment without the card, so the issuer declines with 57 before it looks at the " + code + ".")
                .use(ecomOff).amount(40_00, "GBP").expect(iss, "57");
        add(t, "CNP-07", CNP, "Issuer down: phone order declined", "The network never stands in for a payment without 3-D Secure, so it declines with 05.")
                .amount(10_00, "GBP").expect(By.STAND_IN, "05").scenario(Scenario.ISSUER_DOWN);
        Case first = add(t, "CNP-08", CNP, "Subscription payment approved", "The customer starts a subscription with 3-D Secure (INR 499.00). The next INR 499.00 uses the stored card: DE 22 = 102, no " + code + ", no 3-D Secure. Both are approved.")
                .amount(499_00, "INR").scenario(Scenario.MANDATE).holds(998_00);
        first.outgoing = 2;
        Case noMandate = add(t, "CNP-09", CNP, "Subscription without a first payment", "The merchant charges a stored card, but the customer never approved a first payment there. The issuer declines with 05.")
                .amount(499_00, "INR").expect(iss, "05");
        Case overLimit = add(t, "CNP-10", CNP, "Subscription over the limit", "The first INR 499.00 is approved. The next charge is INR 15,000.01, one paisa over the limit, so the issuer declines with 61.")
                .amount(15_000_01, "INR").expect(iss, "61").scenario(Scenario.MANDATE).holds(499_00);
        for (Case c : List.of(first, noMandate, overLimit)) {
            c.recurring = true;
            c.cvc2 = "";
        }
    }

    /** The customer abroad pays in INR, at the merchant's rate: 4% above the network's. The issuer adds a 1% cross-border fee. */
    private void dcc(List<Case> t) {
        By iss = By.ISSUER;
        add(t, "DCC-01", DCC, "Customer chooses INR", "USD 100.00 in New York, and the customer picks INR on the terminal. At the DCC rate of 87.3600, DE 4 is INR 8,736.00 and DE 49 is 356, so the network converts nothing. The issuer adds a 1% cross-border fee.")
                .pin("1234").amount(100_00, "USD").holds(8_736_00 + 87_36);
        Case local = add(t, "DCC-02", DCC, "Customer chooses USD", "The same USD 100.00, but the customer declines DCC. The network converts at 84.0000 and the issuer adds 3.5%. The total is INR 8,694.00, which is INR 129.36 less than DCC-01.")
                .pin("1234").amount(100_00, "USD").holds(8_694_00);
        local.localCurrency = true;
        Case atm = add(t, "DCC-03", DCC, "ATM withdrawal in INR", "AED 200.00 in Dubai at the DCC rate of 23.7848 is INR 4,756.96, plus the 1% fee. The ledger is debited at once.")
                .pin("1234").amount(200_00, "AED").debits(4_756_96 + 47_57);
        atm.cash = true;
        add(t, "DCC-04", DCC, "International use turned off", "The currency is INR, but DE 19 shows a merchant in the USA. It is still an international transaction, so the issuer declines with 57.")
                .use(intlOff).pin("1234").amount(10_00, "USD").expect(iss, "57");
        add(t, "DCC-05", DCC, "DCC rate pushes it over the limit", "USD 230.00 would be INR 19,320.00 at the network's rate. At the DCC rate it is INR 20,092.80, over the POS limit of INR 20,000.00, so the issuer declines with 61.")
                .pin("1234").amount(230_00, "USD").expect(iss, "61");
        add(t, "DCC-06", DCC, "Insufficient funds", "USD 10.00 is INR 873.60 with DCC, on a card with INR 500.00. The issuer declines with 51.")
                .use(low).pin("1234").amount(10_00, "USD").expect(iss, "51");
        add(t, "DCC-07", DCC, "DCC purchase reversed", "The reversal gives back the INR amount and the cross-border fee, so nothing stays on hold.")
                .pin("1234").amount(100_00, "USD").scenario(Scenario.REVERSAL);
        add(t, "DCC-08", DCC, "Issuer down: stand-in approves", "USD 50.00 is INR 4,368.00 with DCC, within the stand-in limit, and no PIN is used. The issuer adds its 1% fee when the advice arrives.")
                .amount(50_00, "USD").expect(By.STAND_IN, "00").scenario(Scenario.ISSUER_DOWN).holds(4_368_00 + 43_68);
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

        contactless(t);
        preAuth(t);
        voids(t);
        cardNotPresent(t, code);
        dcc(t);
        refunds(t);
        reversals(t);

        for (Channel channel : List.of(POS, ATM, ECOM)) {
            Case c = add(t, channel + "-ANY", channel, "Your own " + channel + " transaction", "Type any card details and amount, choose the response code you expect, and submit. The account balances are not checked.")
                    .amount(100_00, "INR").cvc2Result(channel == ECOM ? "M" : null);
            c.custom = true;
        }
        t.sort(Comparator.comparing(Case::section)); // keeps the order inside each section
        return List.copyOf(t);
    }
}
