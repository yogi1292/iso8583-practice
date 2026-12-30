package practice.iso;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Scanner;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/**
 * Interactive terminal / acquirer. Pick a transaction from the menu, and it
 * prints every message it sends and receives, field by field.
 *
 * Run: run-terminal.cmd [host] [port]   (default localhost 8583)
 */
public final class Terminal {

    private static final long RESPONSE_TIMEOUT_MS = 3_000;
    private static final long REVERSAL_TIMEOUT_MS = 8_000;

    private final TerminalClient client;
    private final MessageFactory factory = new MessageFactory();
    private final Scanner in = new Scanner(System.in);
    private final List<Card> cards = CardStore.withTestCards().all();
    /** The ATM's electronic journal goes to the same output folder the host writes its files to. */
    private final Path output = Paths.get("output");
    private final Atm atm = new Atm(factory, output);

    private ISOMsg lastRequest;
    private ISOMsg lastApproved;
    /** The response to lastApproved: after a partial approval (10) or 87, its DE 4 is the amount to reverse. */
    private ISOMsg lastApprovedResponse;
    /** The last approved preauthorization, for options 16 and 17. */
    private ISOMsg lastPreauth;

    private Terminal(TerminalClient client) {
        this.client = client;
    }

    public static void main(String[] args) throws Exception {
        String host = args.length > 0 ? args[0] : "localhost";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : Iso.DEFAULT_PORT;
        TerminalClient client = new TerminalClient(host, port, true);
        try {
            client.connect();
        } catch (ConnectException e) {
            System.out.println("Could not connect to " + host + ":" + port + ". Start the issuer host first (run-host.cmd).");
            return;
        }
        System.out.println("Connected to the issuer host at " + host + ":" + port + ".");
        new Terminal(client).run();
        client.close();
    }

    private void run() throws Exception {
        System.out.println("Start with 1 (sign-on). Until then the host answers 91 to every transaction.");
        while (true) {
            printMenu();
            String choice = ask("Choose", "").toUpperCase();
            try {
                switch (choice) {
                    case "1" -> send(factory.network("001"));
                    case "2" -> send(factory.network("301"));
                    case "3" -> send(factory.network("002"));
                    case "4" -> purchase();
                    case "5" -> cashWithdrawal();
                    case "6" -> balanceInquiry();
                    case "7" -> reverseLast(false);
                    case "8" -> reverseLast(true);
                    case "9" -> resendLast();
                    case "10" -> reverseMissing();
                    case "11" -> international(false);
                    case "12" -> international(true);
                    case "13" -> dccPurchase();
                    case "14" -> send(factory.network("201"));
                    case "15" -> preauthorization();
                    case "16" -> incremental();
                    case "17" -> completion();
                    case "18" -> refund();
                    case "19" -> cashback();
                    case "20" -> partialApprovalPurchase();
                    case "21" -> standInAdvice();
                    case "22" -> rupayMac();
                    case "23" -> keyExchange();
                    case "24" -> repeatAuthorization();
                    case "25" -> visaRules();
                    case "T" -> loadRates();
                    case "R" -> reconcile();
                    case "C" -> System.out.print("\n" + CardStore.sheet(cards));
                    case "0" -> {
                        return;
                    }
                    default -> System.out.println("Pick one of the options in the menu.");
                }
            } catch (ISOException e) {
                System.out.println("Could not build or send the message: " + e.getMessage());
            } catch (IOException e) {
                System.out.println("Connection problem: " + e.getMessage() + ". Restart the terminal.");
                return;
            }
        }
    }

    private void printMenu() {
        System.out.println();
        System.out.println("------------------------------------------------------------------");
        System.out.println(" 1  Sign-on                        0800  DE 70 = 001");
        System.out.println(" 2  Echo test                      0800  DE 70 = 301");
        System.out.println(" 3  Sign-off                       0800  DE 70 = 002");
        System.out.println(" 4  Purchase                       0100  DE 3 = 000000");
        System.out.println(" 5  ATM cash withdrawal (needs PIN) 0200  DE 3 = 010000, then choose what the dispenser did");
        System.out.println(" 6  Balance inquiry (needs PIN)    0200  DE 3 = 310000 (Visa) or 300000 (Mastercard)");
        System.out.println(" 7  Full reversal of the last approved transaction      0420");
        System.out.println(" 8  Partial reversal of the last approved transaction   0420 + DE 95");
        System.out.println(" 9  Resend the last request unchanged (duplicate test)");
        System.out.println("10  Reverse a transaction that never happened (25; Visa 76)");
        System.out.println("11  International purchase in foreign currency   0100  DE 49, 6, 10, 51, 19");
        System.out.println("12  International ATM withdrawal (needs PIN)     0200  DE 49, 6, 10, 51, 19");
        System.out.println("13  DCC purchase abroad (cardholder picks currency)  0100  DE 49 = 356, DE 48");
        System.out.println("14  End-of-day cutover: write scheme files        0800  DE 70 = 201");
        System.out.println("--- Mastercard rules practice (Transaction Processing Rules, June 2025) ---");
        System.out.println("15  Preauthorization (hotel, estimated amount)    0100  DE 25 = 06");
        System.out.println("16  Incremental preauthorization of the last one  0100  DE 25 = 06 + DE 90");
        System.out.println("17  Completion of the last preauth / final auth   0220  DE 4 = final amount");
        System.out.println("18  Refund authorization                          0100  DE 3 = 200000");
        System.out.println("19  Purchase with cash back (needs PIN)           0200  DE 3 = 090000, DE 54");
        System.out.println("20  Purchase that allows a partial approval       0100  DE 60 = 11");
        System.out.println("--- Network and back office ---");
        System.out.println("21  Stand-in advice from the network, then a repeat   0120, then 0121");
        System.out.println("--- RuPay and network operations ---");
        System.out.println("22  RuPay purchase with a good, missing or wrong MAC  0100  DE 48 tag 099");
        System.out.println("23  Key exchange from the network: new ZPK or ZAK      0800  DE 70 = 184 / 185, DE 48");
        System.out.println("24  Repeat authorization of the last request (Visa)   0101");
        System.out.println("--- Visa field rules (VisaNet chapter 4) ---");
        System.out.println("25  Visa: account verification, ATM access fee, partial approval, reversal edits");
        System.out.println(" T  Load exchange rates from a Mastercard T057 file");
        System.out.println(" R  Reconciliation for today (run after 14 cutover)  EJ + AUTHLOG + clearing -> RECON file");
        System.out.println(" C  Show the test cards");
        System.out.println(" 0  Exit");
        System.out.println("Tip: a purchase or withdrawal of exactly INR 777.00 is answered late (timeout test).");
    }

    private void purchase() throws Exception {
        Card card = askCard();
        String pan = card.pan;
        String expiry = ask("Expiry YYMM", card.expiry);
        long amount = askAmount();
        String pin = ask("PIN (leave blank for no PIN)", "");
        sendFinancial(factory.purchase(pan, expiry, amount, pin.isEmpty() ? null : pin));
    }

    private void preauthorization() throws Exception {
        Card card = askCard();
        String expiry = ask("Expiry YYMM", card.expiry);
        long amount = askAmount("Estimated amount in INR");
        String pin = ask("PIN (leave blank for no PIN)", "");
        ISOMsg req = factory.preauthorization(card.pan, expiry, amount, pin.isEmpty() ? null : pin);
        sendFinancial(req);
        if (lastApproved == req) {
            lastPreauth = req;
        }
    }

    private void incremental() throws Exception {
        if (lastPreauth == null) {
            System.out.println("Send a preauthorization (15) first.");
            return;
        }
        long amount = askAmount("Amount to add in INR (0 only extends the 30-day period)");
        send(factory.incrementalPreauthorization(lastPreauth, amount));
    }

    private void completion() throws Exception {
        ISOMsg original = lastPreauth != null ? lastPreauth : lastApproved;
        if (original == null || !"0100".equals(original.getMTI())) {
            System.out.println("Send a preauthorization (15) or a purchase (4) first.");
            return;
        }
        System.out.println("Completing STAN " + original.getString(11) + (lastPreauth != null ? " (preauthorization: final amount may be lower)"
                : " (final authorization: final amount must be the same)"));
        send(factory.completion(original, askAmount("Final amount in INR")));
        lastPreauth = null;
    }

    private void refund() throws Exception {
        Card card = askCard();
        String expiry = ask("Expiry YYMM", card.expiry);
        sendFinancial(factory.refund(card.pan, expiry, askAmount("Refund amount in INR")));
    }

    private void cashback() throws Exception {
        Card card = askCard();
        String expiry = ask("Expiry YYMM", card.expiry);
        long purchase = askAmount("Purchase amount in INR");
        long cash = askAmount("Cash back amount in INR (practice limit " + Iso.inr(AuthEngine.MAX_CASHBACK) + ")");
        String pin = ask("PIN", card.pin);
        sendFinancial(factory.purchaseWithCashback(card.pan, expiry, purchase, cash, pin.isEmpty() ? null : pin));
    }

    private void partialApprovalPurchase() throws Exception {
        Card card = askCard();
        String expiry = ask("Expiry YYMM", card.expiry);
        long amount = askAmount();
        String pin = ask("PIN (leave blank for no PIN)", "");
        sendFinancial(factory.purchaseWithPartialApproval(card.pan, expiry, amount, pin.isEmpty() ? null : pin));
    }

    private void cashWithdrawal() throws Exception {
        Card card = askCard();
        String expiry = ask("Expiry YYMM", card.expiry);
        long amount = askAmount();
        String pin = ask("PIN", card.pin);
        atmWithdrawal(factory.cashWithdrawal(card.pan, expiry, amount, pin.isEmpty() ? null : pin));
    }

    /**
     * Sends an ATM withdrawal and, once it is approved, asks what the
     * dispenser did. The acquirer's rules decide whether a reversal goes out.
     * Every step is written to the ATM's EJ file for reconciliation.
     */
    private void atmWithdrawal(ISOMsg req) throws Exception {
        atm.requestSent(req);
        ISOMsg resp = send(req);
        if (resp == null) {
            System.out.println("    No response in time: the ATM dispenses nothing and the acquirer reverses with reason 68.");
            client.send(atm.timedOut(req), REVERSAL_TIMEOUT_MS);
            return;
        }
        atm.responseReceived(req, resp);
        if (!"00".equals(resp.getString(39))) {
            System.out.println("    Declined: no cash. The EJ records the decline.");
            return;
        }
        lastApproved = req;
        lastApprovedResponse = null;
        System.out.println();
        System.out.println("    What does the dispenser do?");
        System.out.println("    1  Dispenses all notes, the cardholder takes them (normal)");
        System.out.println("    2  Presents the notes, the cardholder does NOT take them: the ATM retracts them");
        System.out.println("    3  Jams: only part of the cash comes out");
        System.out.println("    4  Fault: no notes come out");
        System.out.println("    5  Fault: no notes come out, AND the reversal is lost on the way (recon must catch it)");
        String choice = ask("Choose", "1");
        long amount = Long.parseLong(req.getString(4));
        ISOMsg reversal;
        switch (choice) {
            case "2" -> {
                reversal = atm.dispense(req, Atm.Dispense.NOT_TAKEN, 0);
                System.out.println("    Cash retracted. Mastercard TPR 2.11.1: the acquirer must NOT reverse automatically.");
                System.out.println("    The debit stands. If the customer complains, it is a dispute: EJ + cash count at balancing.");
            }
            case "3" -> {
                long dispensed;
                while (true) {
                    dispensed = askAmount("Amount that actually came out (less than INR " + Iso.inr(amount) + ")");
                    if (dispensed > 0 && dispensed < amount) {
                        break;
                    }
                    System.out.println("Enter an amount above zero and below the requested amount.");
                }
                reversal = atm.dispense(req, Atm.Dispense.PARTIAL, dispensed);
                System.out.println("    Partial dispense: partial reversal with DE 95 = INR " + Iso.inr(dispensed) + " (the amount the customer got).");
            }
            case "4", "5" -> {
                reversal = atm.dispense(req, Atm.Dispense.NOTHING, 0);
                System.out.println("    Dispenser fault: full reversal with reason 22 (suspected malfunction).");
            }
            default -> {
                reversal = atm.dispense(req, Atm.Dispense.TAKEN, 0);
                System.out.println("    Cash taken. Transaction complete.");
            }
        }
        if (reversal == null) {
            return;
        }
        if ("5".equals(choice)) {
            System.out.println("    The reversal was queued but never reached the issuer: the customer is debited with no cash.");
            System.out.println("    Run the cutover (14) and reconciliation (R): it shows up as an EXCEPTION needing a credit adjustment.");
            return;
        }
        send(reversal);
    }

    /** The network approved while the issuer was down; now it sends the advice, and a repeat. */
    private void standInAdvice() throws Exception {
        Card card = askCard();
        String kind = ask("Stand-in approved: 1 ATM cash withdrawal, 2 purchase", "1");
        long amount = askAmount();
        ISOMsg original = "2".equals(kind) ? factory.purchase(card.pan, card.expiry, amount, null)
                : factory.cashWithdrawal(card.pan, card.expiry, amount, card.pin);
        String networkCode = ask("Stand-in decision in DE 39 (00 approved, 05 declined)", "00");
        String authCode = String.format("%06d", (int) (Math.random() * 1_000_000));
        String why = ask("Why did the network stand in: 1 issuer signed off, 2 issuer timed out, 3 small ticket STIP (RuPay), 4 leave DE 60 out", "2");
        System.out.println("    The issuer was unavailable, so the network decided using the issuer's stand-in limits.");
        System.out.println("    Now the issuer is back and the network sends the advice (0120).");
        ISOMsg advice = factory.standInAdvice(original, authCode, networkCode, switch (why) {
            case "1" -> MessageFactory.StandInReason.SIGNED_OFF;
            case "3" -> MessageFactory.StandInReason.SMALL_TICKET;
            default -> MessageFactory.StandInReason.TIMED_OUT;
        });
        if ("4".equals(why)) {
            advice.unset(60);
        }
        System.out.println("    DE 60 (advice reason) = " + (advice.hasField(60) ? advice.getString(60) : "absent"));
        send(advice);
        if ("y".equalsIgnoreCase(ask("Send it again as a repeat (0121), as store-and-forward does when no 0130 arrives? y/n", "y"))) {
            send(factory.repeat(advice));
        }
    }

    /** Option 22: the MAC protects the amount and other key fields between the bank and NPCI. */
    private void rupayMac() throws Exception {
        Card card = cards.stream().filter(c -> Scheme.fromPan(c.pan) == Scheme.RUPAY && c.status == Card.Status.ACTIVE)
                .findFirst().orElse(cards.get(0));
        System.out.println("    Using the RuPay card " + Iso.maskPan(card.pan) + ".");
        long amount = askAmount();
        String how = ask("MAC: 1 correct, 2 missing, 3 wrong (as if someone changed the amount on the line)", "1");
        ISOMsg req = factory.purchase(card.pan, card.expiry, amount, null);
        if ("2".equals(how)) {
            client.setMacEnabled(false);
        } else if ("3".equals(how)) {
            ISOMsg other = (ISOMsg) req.clone();
            other.set(4, String.format("%012d", amount + 100_00));
            Mac.put(req, Mac.calculate(other, client.keys().zak())); // MAC of a different amount
        }
        try {
            System.out.println("    MAC data: " + Mac.data(req).replace(card.pan, Iso.maskPan(card.pan)));
            send(req);
        } finally {
            client.setMacEnabled(true);
        }
    }

    /** Option 23: the network replaces a working key online; the bank checks the KCV before using it. */
    private void keyExchange() throws Exception {
        String kind = "2".equals(ask("Which key: 1 ZPK (PIN key), 2 ZAK (MAC key)", "1")) ? "ZAK" : "ZPK";
        boolean bad = "y".equalsIgnoreCase(ask("Damage the key check value? y/n", "n"));
        ISOMsg resp = client.exchangeKey(factory, kind, bad, RESPONSE_TIMEOUT_MS);
        if (resp != null && "00".equals(resp.getString(39))) {
            System.out.println("    Both sides now use the new " + kind + ". Try a purchase with a PIN"
                    + (kind.equals("ZAK") ? " on the RuPay card (option 22)" : "") + ": it still works.");
        } else {
            System.out.println("    The issuer refused the key, so both sides keep the old " + kind + ".");
        }
    }

    /** Option 24: a Visa acquirer that got no response may repeat the request as 0101. */
    private void repeatAuthorization() throws Exception {
        if (lastRequest == null || !lastRequest.getMTI().equals("0100")) {
            System.out.println("Send an 0100 first (option 4). Tip: INR 777.00 is answered late, so the repeat has a reason.");
            return;
        }
        System.out.println("Repeating STAN " + lastRequest.getString(11) + " as 0101 with the same fields.");
        send(factory.repeat(lastRequest));
    }

    /** Option 25: the Visa field rules from the VisaNet spec, one at a time, on the Visa test cards. */
    private void visaRules() throws Exception {
        Card visa = cards.get(0);
        Card visaLow = cards.get(1);
        System.out.println("    1  Account verification: 0100, DE 4 = 0, DE 25 = 51 (expect 85, no hold)");
        System.out.println("    2  ATM withdrawal INR 2,000 with an INR 20 access fee: DE 28 = D00002000, DE 4 = 2,020");
        System.out.println("    3  ATM withdrawal without DE 28 (expect 30: VisaNet reject code 0308)");
        System.out.println("    4  Partial approval on the low-balance card, then reverse it with DE 4 = the approved amount");
        System.out.println("    5  Reversal carrying track 2 data (expect 30: VisaNet reject code 0699)");
        switch (ask("    Which one", "1")) {
            case "1" -> send(factory.accountVerification(visa.pan, visa.expiry));
            case "2" -> {
                ISOMsg req = factory.cashWithdrawalWithAccessFee(visa.pan, visa.expiry, 2_000_00, 20_00, visa.pin);
                sendFinancial(req);
                lastApprovedResponse = null;
                System.out.println("    The ATM dispenses INR 2,000.00; the account is debited INR 2,020.00. Option 7 or 8 reverses it, with DE 63 = 2501-2504.");
            }
            case "3" -> {
                ISOMsg req = factory.cashWithdrawal(visa.pan, visa.expiry, 1_000_00, visa.pin);
                req.unset(28);
                send(req);
            }
            case "4" -> {
                ISOMsg req = factory.purchaseWithPartialApproval(visaLow.pan, visaLow.expiry, 1_000_00, null);
                ISOMsg resp = send(req);
                if (resp != null && "10".equals(resp.getString(39))) {
                    System.out.println("    DE 54 decoded: " + describeBalances(resp.getString(54)) + "   (type 57 = original amount)");
                    System.out.println("    Reversing with DE 4 = the approved INR " + Iso.inr(Long.parseLong(resp.getString(4))) + ".");
                    send(factory.reversalOfPartialApproval(req, resp, null, "17"));
                }
            }
            case "5" -> {
                ISOMsg req = factory.purchase(visa.pan, visa.expiry, 300_00, null);
                if (send(req) != null) {
                    ISOMsg rev = factory.reversal(req, null, "17");
                    rev.set(35, visa.pan + "D" + visa.expiry + "1010000000000");
                    send(rev);
                }
            }
            default -> System.out.println("    Pick 1-5.");
        }
    }

    /** Option T: Mastercard sends the T057 currency conversion rate file every day. */
    private void loadRates() throws IOException {
        Path file = Paths.get(ask("T057 file", "docs/sample-files/T057_PRACTICE_09012027_01.A001"));
        for (String change : Iso.loadT057(file)) {
            System.out.println("    " + change);
        }
        System.out.println("    The terminal's network side now converts with these rates (options 11 and 12).");
        System.out.println("    The issuer bills the cardholder from DE 6 (and shows DE 10), so it follows whatever rate the network used.");
    }

    private void reconcile() throws IOException {
        Reconciliation.Result r = Reconciliation.run(output, java.time.LocalDate.now());
        System.out.println();
        System.out.println(r.text());
        System.out.println("\nReport written to " + r.report().toAbsolutePath());
        System.out.println("Tip: edit an amount in a clearing file by hand and run R again; the recon catches the mismatch.");
    }

    private void balanceInquiry() throws Exception {
        Card card = askCard();
        String expiry = ask("Expiry YYMM", card.expiry);
        String pin = ask("PIN", card.pin);
        String defaultCode = Scheme.fromPan(card.pan) == Scheme.MASTERCARD ? "30" : "31";
        String code = ask("DE 3 type: 31 (Visa and most hosts) or 30 (Mastercard)", defaultCode);
        ISOMsg resp = send(factory.balanceInquiry(card.pan, expiry, pin.isEmpty() ? null : pin, code + "0000"));
        if (resp != null && resp.hasField(54)) {
            System.out.println("    DE 54 decoded: " + describeBalances(resp.getString(54)));
        }
    }

    private void international(boolean atm) throws Exception {
        Card card = askCard();
        String expiry = ask("Expiry YYMM", card.expiry);
        Iso.Currency ccy = askCurrency();
        long amount = askAmount("Amount in " + ccy.alpha());
        String pin = atm ? ask("PIN", card.pin) : ask("PIN (leave blank for no PIN)", "");
        long inr = Iso.toInr(amount, ccy.rate4());
        System.out.println("    Network converts: " + ccy.alpha() + " " + Iso.inr(amount) + " x " + Iso.rateText(Iso.rateField(ccy.rate4()))
                + " = INR " + Iso.inr(inr) + " (DE 6). The issuer adds its forex markup of about INR "
                + Iso.inr(Iso.percent(inr, Iso.FOREX_MARKUP_BPS)) + ".");
        String p = pin.isEmpty() ? null : pin;
        if (atm) {
            atmWithdrawal(factory.internationalCashWithdrawal(card.pan, expiry, ccy, amount, p));
        } else {
            sendFinancial(factory.internationalPurchase(card.pan, expiry, ccy, amount, p));
        }
    }

    /** The terminal offers DCC; the cardholder picks the merchant's currency or INR. */
    private void dccPurchase() throws Exception {
        Card card = askCard();
        String expiry = ask("Expiry YYMM", card.expiry);
        Iso.Currency ccy = askCurrency();
        long amount = askAmount("Price in " + ccy.alpha());

        long local = Iso.toInr(amount, ccy.rate4());
        long localTotal = local + Iso.percent(local, Iso.FOREX_MARKUP_BPS);
        long dccRate = Iso.dccRate4(ccy);
        long dcc = Iso.toInr(amount, dccRate);
        long dccTotal = dcc + Iso.percent(dcc, Iso.CROSS_BORDER_FEE_BPS);
        System.out.println();
        System.out.println("    The card terminal shows the cardholder a DCC offer:");
        System.out.println("    1  Pay " + ccy.alpha() + " " + Iso.inr(amount) + ". Your bank converts at about "
                + Iso.rateText(Iso.rateField(ccy.rate4())) + " and adds its forex markup: about INR " + Iso.inr(localTotal));
        System.out.println("    2  Pay INR " + Iso.inr(dcc) + " now. Merchant rate " + Iso.rateText(Iso.rateField(dccRate))
                + " (includes a " + Iso.inr(Iso.DCC_MARGIN_BPS) + "% margin); your bank may still add a cross-border fee: about INR "
                + Iso.inr(dccTotal));
        System.out.println("    Option 2 costs INR " + Iso.inr(dccTotal - localTotal) + " more in this example.");
        String choice = ask("Cardholder chooses 1 or 2", "1");
        String pin = ask("PIN (leave blank for no PIN)", "");
        String p = pin.isEmpty() ? null : pin;
        sendFinancial("2".equals(choice) ? factory.dccPurchase(card.pan, expiry, ccy, amount, p)
                : factory.internationalPurchase(card.pan, expiry, ccy, amount, p));
    }

    private Iso.Currency askCurrency() {
        StringBuilder options = new StringBuilder();
        for (Iso.Currency c : Iso.currencies()) {
            options.append(options.length() == 0 ? "" : ", ").append(c.alpha());
        }
        while (true) {
            Iso.Currency c = Iso.currency(ask("Currency (" + options + ")", "USD"));
            if (c != null) {
                return c;
            }
            System.out.println("Pick one of: " + options);
        }
    }

    /** Sends a 0100/0200. If no response arrives in time, sends a 0420 reversal with DE 39 = 68. */
    private void sendFinancial(ISOMsg req) throws Exception {
        ISOMsg resp = send(req);
        if (resp == null) {
            System.out.println("    The terminal does not know whether the issuer approved, so it must reverse.");
            System.out.println("    Sending a 0420 reversal advice with DE 39 = 68 (response received too late).");
            client.send(factory.reversal(req, null, "68"), REVERSAL_TIMEOUT_MS);
        } else if (java.util.Set.of("00", "10", "87").contains(resp.getString(39))) {
            lastApproved = req;
            lastApprovedResponse = resp;
        }
    }

    private void reverseLast(boolean partial) throws Exception {
        if (lastApproved == null) {
            System.out.println("There is no approved purchase or withdrawal to reverse yet.");
            return;
        }
        long original = Long.parseLong(lastApproved.getString(4));
        Long keep = null;
        if (partial) {
            System.out.println("Original amount: INR " + Iso.inr(original));
            keep = askAmount("Amount that should stay charged (INR)");
        }
        boolean partlyApproved = lastApprovedResponse != null && java.util.Set.of("10", "87").contains(lastApprovedResponse.getString(39));
        if (partlyApproved) {
            System.out.println("    The last transaction was approved for less (DE 39 = " + lastApprovedResponse.getString(39)
                    + "), so the reversal's DE 4 is the approved INR " + Iso.inr(Long.parseLong(lastApprovedResponse.getString(4))) + ".");
            send(factory.reversalOfPartialApproval(lastApproved, lastApprovedResponse, keep, "17"));
        } else {
            send(factory.reversal(lastApproved, keep, "17"));
        }
    }

    private void resendLast() throws Exception {
        if (lastRequest == null) {
            System.out.println("Nothing has been sent yet.");
            return;
        }
        System.out.println("Resending STAN " + lastRequest.getString(11) + " with the same DE 7. A careful issuer answers 94.");
        send(lastRequest);
    }

    private void reverseMissing() throws Exception {
        ISOMsg ghost = factory.purchase(cards.get(0).pan, cards.get(0).expiry, 100_00, null);
        ghost.set(11, "999999");
        ghost.set(7, "0101000000");
        System.out.println("Building a reversal for STAN 999999, DE 7 0101000000, which the issuer never approved.");
        System.out.println("The first card is a Visa card, so expect 76 (unsolicited reversal); other schemes get 25.");
        send(factory.reversal(ghost, null, "17"));
    }

    private ISOMsg send(ISOMsg req) throws Exception {
        lastRequest = req;
        return client.send(req, req.getMTI().startsWith("04") ? REVERSAL_TIMEOUT_MS : RESPONSE_TIMEOUT_MS);
    }

    private static String describeBalances(String de54) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 20 <= de54.length(); i += 20) {
            String entry = de54.substring(i, i + 20);
            String type = entry.substring(2, 4).equals("01") ? "ledger" : entry.substring(2, 4).equals("02") ? "available" : "type " + entry.substring(2, 4);
            long amount = Long.parseLong(entry.substring(8));
            sb.append(type).append(" INR ").append(entry.charAt(7) == 'D' ? "-" : "").append(Iso.inr(amount)).append("   ");
        }
        return sb.toString().trim();
    }

    private Card askCard() {
        System.out.print("\n" + CardStore.sheet(cards));
        String value = ask("Card number 1-" + cards.size() + ", or type any PAN", "1");
        if (value.matches("\\d") && Integer.parseInt(value) >= 1 && Integer.parseInt(value) <= cards.size()) {
            return cards.get(Integer.parseInt(value) - 1);
        }
        return new Card("Typed PAN", value, "2812", "0000", Card.Status.ACTIVE, 0, 0, true);
    }

    private long askAmount() {
        return askAmount("Amount in INR (e.g. 1500 or 249.50)");
    }

    private long askAmount(String prompt) {
        while (true) {
            String value = ask(prompt, "");
            try {
                return new BigDecimal(value).movePointRight(2).longValueExact();
            } catch (NumberFormatException | ArithmeticException e) {
                System.out.println("Enter an amount like 1500 or 249.50.");
            }
        }
    }

    private String ask(String prompt, String defaultValue) {
        System.out.print(prompt + (defaultValue.isEmpty() ? "" : " [" + defaultValue + "]") + ": ");
        if (!in.hasNextLine()) {
            return "0";
        }
        String line = in.nextLine().trim();
        return line.isEmpty() ? defaultValue : line;
    }
}
