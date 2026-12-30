package practice.iso;

import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;
import org.jpos.iso.channel.NACChannel;

/**
 * The terminal's connection to the issuer host.
 *
 * A background thread reads every message that arrives. send() then waits
 * for the response that matches the request (response MTI and the same STAN)
 * and discards anything else, such as a response that arrives after the
 * terminal has already timed out and reversed.
 */
final class TerminalClient implements AutoCloseable {

    private final NACChannel channel;
    private final BlockingQueue<ISOMsg> inbox = new LinkedBlockingQueue<>();
    private final boolean verbose;
    /** The acquirer side's ZMK, ZPK and ZAK. */
    private final Keys keys = Keys.practice();
    /** When false, RuPay messages go without a MAC (to see the issuer answer 89). */
    private boolean macEnabled = true;
    /** Result of checking the MAC on the last response. */
    private Mac.Check lastMacCheck = Mac.Check.NOT_APPLICABLE;

    TerminalClient(String host, int port, boolean verbose) {
        this.channel = Iso.clientChannel(host, port);
        this.verbose = verbose;
    }

    void connect() throws IOException {
        channel.connect();
        Thread reader = new Thread(this::readLoop, "terminal-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void readLoop() {
        try {
            while (true) {
                inbox.put(channel.receive());
            }
        } catch (IOException | ISOException e) {
            // the connection closed
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    Keys keys() {
        return keys;
    }

    void setMacEnabled(boolean enabled) {
        this.macEnabled = enabled;
    }

    Mac.Check lastMacCheck() {
        return lastMacCheck;
    }

    /**
     * Sends a request and waits up to timeoutMs for its response. Returns null on timeout.
     *
     * Like an acquirer switch, it works on a copy of the request: the clear
     * PIN block in DE 52 is encrypted under the ZPK, and RuPay messages get a
     * MAC in DE 48 tag 099 (unless one is already there, or MAC is switched
     * off). The MAC on the response is checked and kept in lastMacCheck().
     */
    ISOMsg send(ISOMsg original, long timeoutMs) throws IOException, ISOException, InterruptedException {
        ISOMsg req = (ISOMsg) original.clone();
        if (req.hasField(52)) {
            req.set(52, keys.pinBlock(req.getBytes(52), true));
        }
        if (macEnabled && Mac.read(req) == null) {
            Mac.sign(req, keys.zak());
        }
        lastMacCheck = Mac.Check.NOT_APPLICABLE;
        if (verbose) {
            MessagePrinter.print(">>> SENT", req, true);
        }
        channel.send(req);
        String wantMti = Iso.responseMti(req.getMTI());
        String wantStan = req.getString(11);
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            long left = deadline - System.currentTimeMillis();
            ISOMsg m = left > 0 ? inbox.poll(left, TimeUnit.MILLISECONDS) : null;
            if (m == null) {
                if (verbose) {
                    System.out.println("\n!!! No response within " + timeoutMs + " ms");
                }
                return null;
            }
            if (wantMti.equals(m.getMTI()) && wantStan.equals(m.getString(11))) {
                lastMacCheck = Mac.verify(m, keys.zak());
                if (verbose) {
                    MessagePrinter.print("<<< RECEIVED", m, true);
                    if (lastMacCheck != Mac.Check.NOT_APPLICABLE) {
                        System.out.println("    MAC on the response (DE 48 tag 099): " + lastMacCheck
                                + (lastMacCheck == Mac.Check.OK ? "" : ": an acquirer reverses an approved financial transaction with response code 89"));
                    }
                }
                return m;
            }
            if (verbose) {
                MessagePrinter.print("<<< LATE OR UNMATCHED response, discarded (expected " + wantMti
                        + " for STAN " + wantStan + ")", m, false);
            }
        }
    }

    /**
     * Sends a new ZPK or ZAK to the issuer (0800, DE 70 = 184 / 185) and, if
     * the issuer answers 00, starts using it on this side too.
     */
    ISOMsg exchangeKey(MessageFactory factory, String kind, boolean badCheckValue, long timeoutMs)
            throws IOException, ISOException, InterruptedException {
        byte[] key = Keys.newKey();
        ISOMsg resp = send(factory.keyExchange(keys, kind, key, badCheckValue), timeoutMs);
        if (resp != null && "00".equals(resp.getString(39))) {
            keys.install(kind, key);
        }
        return resp;
    }

    @Override
    public void close() throws IOException {
        channel.disconnect();
    }
}
