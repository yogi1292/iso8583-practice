package practice.iso;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.util.Scanner;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/**
 * The acquirer side: a menu for POS, ATM and ECOM transactions, sent through
 * the practice network. Signs on by itself.
 *
 * Run: run-mc-terminal.cmd [host] [port]   (default localhost 8600)
 */
public final class McTerminal {

    /** Longer than the network's own limit, so stand-in has time to answer. */
    private static final long TIMEOUT_MS = 12_000;

    private final TerminalClient client;
    private final McMessages messages = new McMessages();
    private final Scanner in = new Scanner(System.in);
    private ISOMsg lastRequest;
    private ISOMsg lastApproved;

    private McTerminal(TerminalClient client) {
        this.client = client;
    }

    public static void main(String[] args) throws Exception {
        String host = args.length > 0 ? args[0] : "localhost";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : McNetwork.DEFAULT_PORT;
        TerminalClient client = new TerminalClient(host, port, true);
        try {
            client.connect();
        } catch (ConnectException e) {
            System.out.println("Could not connect to " + host + ":" + port + ". Start the network first (run-mc-network.cmd).");
            return;
        }
        new McTerminal(client).run();
        client.close();
    }

    private void run() throws Exception {
        send(messages.network("001"));
        while (true) {
            System.out.println();
            System.out.println("------------------------------------------------------------------");
            System.out.println(" 1  POS purchase            0100  chip + PIN, or tap without PIN");
            System.out.println(" 2  ATM cash withdrawal     0200  PIN");
            System.out.println(" 3  ATM balance inquiry     0200  PIN");
            System.out.println(" 4  ECOM purchase           0100  CVC2 + 3-D Secure");
            System.out.println(" 5  Full reversal of the last approved transaction");
            System.out.println(" 6  Partial reversal of the last approved transaction");
            System.out.println(" 7  Resend the last request unchanged (duplicate test)");
            System.out.println(" 8  Echo test");
            System.out.println(" C  Show the test cards");
            System.out.println(" 0  Exit");
            System.out.println("Tip: 777.00 makes the issuer slow. Stop the issuer window to see stand-in.");
            String choice = ask("Choose", "0").toUpperCase();
            try {
                switch (choice) {
                    case "1" -> pos();
                    case "2" -> atm();
                    case "3" -> balance();
                    case "4" -> ecom();
                    case "5" -> reverse(false);
                    case "6" -> reverse(true);
                    case "7" -> resend();
                    case "8" -> send(messages.network("301"));
                    case "C" -> System.out.print("\n" + McCards.sheet());
                    case "0" -> {
                        return;
                    }
                    default -> System.out.println("Pick one of the options in the menu.");
                }
            } catch (ISOException e) {
                System.out.println("Could not build the message: " + e.getMessage());
            } catch (IOException e) {
                System.out.println("Connection problem: " + e.getMessage() + ". Restart the terminal.");
                return;
            }
        }
    }

    private void pos() throws Exception {
        McCards.TestCard card = askCard();
        Iso.Currency ccy = askCurrency();
        long amount = askAmount("Amount");
        String pin = ask("PIN (type - for contactless without PIN)", card.pin());
        financial(messages.pos(card.pan(), card.expiry(), amount, ccy, "-".equals(pin) ? null : pin));
    }

    private void atm() throws Exception {
        McCards.TestCard card = askCard();
        Iso.Currency ccy = askCurrency();
        long amount = askAmount("Amount");
        financial(messages.atm(card.pan(), card.expiry(), amount, ccy, ask("PIN", card.pin())));
    }

    private void balance() throws Exception {
        McCards.TestCard card = askCard();
        send(messages.atmBalance(card.pan(), card.expiry(), ask("PIN", card.pin())));
    }

    private void ecom() throws Exception {
        McCards.TestCard card = askCard();
        Iso.Currency ccy = askCurrency();
        long amount = askAmount("Amount");
        String cvc2 = ask("CVC2", card.cvc2());
        boolean passed = !ask("3-D Secure: 1 = customer passed the OTP, 2 = not authenticated", "1").equals("2");
        financial(messages.ecom(card.pan(), card.expiry(), amount, ccy, cvc2, passed));
    }

    /** Sends a request. With no answer at all, the terminal must reverse because it cannot know the result. */
    private void financial(ISOMsg req) throws Exception {
        ISOMsg resp = send(req);
        if (resp == null) {
            System.out.println("    No answer, so the terminal sends a 0420 reversal with DE 39 = 68.");
            client.send(messages.reversal(req, null, "68"), TIMEOUT_MS);
        } else if ("00".equals(resp.getString(39))) {
            lastApproved = req;
        }
    }

    private void reverse(boolean partial) throws Exception {
        if (lastApproved == null) {
            System.out.println("There is no approved transaction to reverse yet.");
            return;
        }
        System.out.println("Original amount: " + Iso.inr(Long.parseLong(lastApproved.getString(4))));
        Long keep = partial ? askAmount("Amount that should stay charged") : null;
        client.send(messages.reversal(lastApproved, keep, "17"), TIMEOUT_MS);
    }

    private void resend() throws Exception {
        if (lastRequest == null) {
            System.out.println("Nothing has been sent yet.");
            return;
        }
        client.send(lastRequest, TIMEOUT_MS);
    }

    private ISOMsg send(ISOMsg req) throws Exception {
        if (!req.getMTI().equals("0800")) {
            lastRequest = req;
        }
        return client.send(req, TIMEOUT_MS);
    }

    private McCards.TestCard askCard() {
        System.out.print("\n" + McCards.sheet());
        String value = ask("Card number 1-" + McCards.ALL.size() + ", or type any PAN", "1");
        if (value.matches("\\d") && Integer.parseInt(value) >= 1 && Integer.parseInt(value) <= McCards.ALL.size()) {
            return McCards.ALL.get(Integer.parseInt(value) - 1);
        }
        return new McCards.TestCard("Typed PAN", value, "2812", "0000", "ACTIVE", true, true, 0);
    }

    /** Null means INR in India. */
    private Iso.Currency askCurrency() {
        while (true) {
            String value = ask("Currency (INR, USD, EUR, GBP, AED, SGD)", "INR");
            if (value.equalsIgnoreCase("INR")) {
                return null;
            }
            Iso.Currency ccy = Iso.currency(value);
            if (ccy != null) {
                return ccy;
            }
        }
    }

    private long askAmount(String prompt) {
        while (true) {
            try {
                return new BigDecimal(ask(prompt + " (e.g. 1500 or 249.50)", "100")).movePointRight(2).longValueExact();
            } catch (NumberFormatException | ArithmeticException e) {
                System.out.println("Enter an amount like 1500 or 249.50.");
            }
        }
    }

    private String ask(String prompt, String defaultValue) {
        System.out.print(prompt + " [" + defaultValue + "]: ");
        if (!in.hasNextLine()) {
            return "0";
        }
        String line = in.nextLine().trim();
        return line.isEmpty() ? defaultValue : line;
    }
}
