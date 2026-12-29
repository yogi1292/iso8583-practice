package practice.iso;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/**
 * The acquirer side of an ATM withdrawal after the issuer has answered: what
 * the dispenser did, which reversal (if any) the acquirer must send, and the
 * lines the ATM writes to its electronic journal (EJ).
 *
 * The EJ file is EJ_&lt;terminal&gt;_&lt;yyyymmdd&gt;.txt, one event per line:
 *   time|terminal|stan|rrn|masked pan|event|amount|detail
 * Events: REQUEST, RESPONSE, TIMEOUT, DISPENSED, TAKEN, RETRACTED, FAULT, REVERSAL_QUEUED.
 * The reconciliation job reads it to prove what the customer actually got.
 */
final class Atm {

    /** What happened at the dispenser after an approval. */
    enum Dispense {
        /** Notes presented and taken. No reversal. */
        TAKEN,
        /**
         * Notes presented but the cardholder did not take them; the ATM
         * retracted them. Mastercard TPR 2.11.1: the acquirer must NOT send an
         * automatic reversal. The debit stands; a claim goes to disputes.
         */
        NOT_TAKEN,
        /** Some notes jammed: partial reversal, DE 95 = the amount actually dispensed. */
        PARTIAL,
        /** Dispenser fault before any note came out: full reversal. */
        NOTHING
    }

    /** ISO 8583:1987 response code 22, "suspected malfunction", used as the reversal reason for a device fault. */
    static final String DEVICE_FAULT = "22";

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final MessageFactory factory;
    private final Path folder;

    Atm(MessageFactory factory, Path folder) {
        this.factory = factory;
        this.folder = folder;
    }

    Path ejFile() {
        return folder.resolve("EJ_" + MessageFactory.TERMINAL_ID + "_" + LocalDate.now().format(DATE) + ".txt");
    }

    void requestSent(ISOMsg req) {
        ej(req, "REQUEST", amount(req), "processing code " + req.getString(3));
    }

    void responseReceived(ISOMsg req, ISOMsg resp) {
        ej(req, "RESPONSE", 0, "DE 39 = " + resp.getString(39) + (resp.hasField(38) ? ", auth code " + resp.getString(38) : ""));
    }

    /** No response in time: nothing is dispensed and the acquirer reverses with reason 68. */
    ISOMsg timedOut(ISOMsg req) throws ISOException {
        ej(req, "TIMEOUT", 0, "no response from the issuer, no cash dispensed");
        ej(req, "REVERSAL_QUEUED", 0, "full reversal, reason 68 (response received too late)");
        return factory.reversal(req, null, "68");
    }

    /**
     * Records what the dispenser did after an approval and returns the
     * reversal the acquirer must send, or null when none is allowed.
     *
     * @param dispensed for PARTIAL, the amount that actually came out
     */
    ISOMsg dispense(ISOMsg req, Dispense what, long dispensed) throws ISOException {
        long amount = amount(req);
        switch (what) {
            case TAKEN -> {
                ej(req, "DISPENSED", amount, "notes presented");
                ej(req, "TAKEN", amount, "cardholder took the cash");
                return null;
            }
            case NOT_TAKEN -> {
                ej(req, "DISPENSED", amount, "notes presented");
                ej(req, "RETRACTED", amount, "not taken within the timeout, notes moved to the retract bin;"
                        + " no automatic reversal (Mastercard TPR 2.11.1)");
                return null;
            }
            case PARTIAL -> {
                if (dispensed <= 0 || dispensed >= amount) {
                    throw new IllegalArgumentException("a partial dispense must be more than zero and less than the amount");
                }
                ej(req, "FAULT", dispensed, "dispenser jam, only part of the cash came out");
                ej(req, "DISPENSED", dispensed, "notes presented");
                ej(req, "TAKEN", dispensed, "cardholder took the cash");
                ej(req, "REVERSAL_QUEUED", dispensed, "partial reversal, DE 95 = amount dispensed, reason 22");
                return factory.reversal(req, dispensed, DEVICE_FAULT);
            }
            default -> {
                ej(req, "FAULT", 0, "dispenser fault, no notes came out");
                ej(req, "REVERSAL_QUEUED", 0, "full reversal, reason 22 (suspected malfunction)");
                return factory.reversal(req, null, DEVICE_FAULT);
            }
        }
    }

    private static long amount(ISOMsg req) {
        return Long.parseLong(req.getString(4));
    }

    private void ej(ISOMsg req, String event, long amount, String detail) {
        String line = String.join("|", LocalDateTime.now().format(TIME), MessageFactory.TERMINAL_ID, req.getString(11),
                req.getString(37), Iso.maskPan(req.getString(2)), event, Iso.inr(amount).replace(",", ""), detail);
        try {
            Files.createDirectories(folder);
            Files.write(ejFile(), List.of(line), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("could not write the EJ file " + ejFile(), e);
        }
    }
}
