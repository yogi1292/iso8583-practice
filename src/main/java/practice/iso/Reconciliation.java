package practice.iso;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * End-of-day reconciliation for one business date, the way a bank's recon
 * team runs it. It reads the files in the output folder:
 *
 *   EJ_*_&lt;date&gt;.txt         what each ATM did (the electronic journal)
 *   AUTHLOG_&lt;date&gt;_*.csv    what the issuer host approved, declined and reversed
 *   *_CLEARING_ / AMEX_SUBMISSION_ &lt;date&gt;_*.txt   what the schemes cleared
 *
 * and writes RECON_&lt;date&gt;.txt with two sections, both matched by RRN (DE 37):
 *
 *   A. ATM: EJ against the issuer log. Compares the cash the customer took
 *      with the amount the issuer finally debited (after reversals).
 *   B. Dual message: approved authorizations against clearing records.
 *      Compares auth code and amount, and lists approvals that were not cleared.
 *
 * Each line gets one result: MATCHED, WATCH (no error yet, but someone must
 * follow it up) or EXCEPTION (money is wrong, an adjustment is needed).
 *
 * Run it after a cutover: java practice.iso.Reconciliation [output folder] [yyyymmdd]
 */
final class Reconciliation {

    /** The report file and its counts. */
    record Result(Path report, int matched, int watch, int exceptions, String text) {
    }

    private static final DateTimeFormatter DATE = DateTimeFormatter.BASIC_ISO_DATE;

    private Reconciliation() {
    }

    public static void main(String[] args) throws IOException {
        Path dir = Paths.get(args.length > 0 ? args[0] : "output");
        LocalDate date = args.length > 1 ? LocalDate.parse(args[1], DATE) : LocalDate.now();
        Result r = run(dir, date);
        System.out.println(r.text());
        System.out.println("Report written to " + r.report().toAbsolutePath());
    }

    /** One approved, declined or reversed message from the issuer's auth log. */
    private record AuthRow(String mti, String rrn, String pan, String processingCode, long approvedAmount,
            Long replacementAmount, String responseCode, String authCode) {

        boolean approved() {
            return "00".equals(responseCode) || "10".equals(responseCode) || "87".equals(responseCode);
        }

        boolean cash() {
            return processingCode.startsWith("01");
        }
    }

    /** One detail record from a clearing file. */
    private record ClearingRow(String file, String code, String rrn, String authCode, long amount) {
    }

    /** What one ATM transaction looks like in the EJ. */
    private static final class EjTxn {
        String pan = "";
        long requested;
        long taken;
        long retracted;
        boolean fault;
        boolean timeout;
        boolean reversalQueued;
        String response = "";
    }

    static Result run(Path dir, LocalDate date) throws IOException {
        String d = date.format(DATE);
        List<Path> ejFiles = files(dir, "EJ_*_" + d + ".txt");
        List<Path> authFiles = files(dir, "AUTHLOG_" + d + "_*.csv");
        List<Path> clearingFiles = new ArrayList<>();
        for (Scheme s : Scheme.values()) {
            clearingFiles.addAll(files(dir, s.clearingPrefix + "_" + d + "_*.txt"));
        }

        Map<String, EjTxn> ej = readEj(ejFiles);
        List<AuthRow> auth = readAuthLogs(authFiles);
        List<ClearingRow> clearing = readClearing(clearingFiles);

        List<String> out = new ArrayList<>();
        int[] counts = new int[3]; // matched, watch, exceptions
        out.add("RECONCILIATION REPORT  business date " + date + "  (practice layout)");
        out.add("Inputs: " + names(ejFiles) + "; " + names(authFiles) + "; " + names(clearingFiles));
        out.add("");
        atm(ej, auth, out, counts);
        out.add("");
        dualMessage(auth, clearing, out, counts);
        out.add("");
        out.add("SUMMARY  matched " + counts[0] + "  |  watch " + counts[1] + "  |  exceptions " + counts[2]);

        Path report = dir.resolve("RECON_" + d + ".txt");
        Files.write(report, out, StandardCharsets.UTF_8);
        return new Result(report, counts[0], counts[1], counts[2], String.join("\n", out));
    }

    // ---------------------------------------------------------------- A. ATM

    private static void atm(Map<String, EjTxn> ej, List<AuthRow> auth, List<String> out, int[] counts) {
        out.add("A. ATM THREE-WAY: EJ <-> issuer auth log (matched by RRN)");
        out.add(String.format("%-12s %-16s %10s %12s %10s %10s  %-9s %s", "RRN", "PAN", "REQUESTED", "ISSUER_DEBIT",
                "CASH_TAKEN", "RETRACTED", "RESULT", "ACTION"));
        Map<String, AuthRow> withdrawals = new LinkedHashMap<>();
        Map<String, Long> reversals = new LinkedHashMap<>();
        for (AuthRow r : auth) {
            if ("0200".equals(r.mti()) && r.cash()) {
                withdrawals.put(r.rrn(), r);
            } else if (r.mti().startsWith("04") && r.cash() && "00".equals(r.responseCode())) {
                reversals.put(r.rrn(), r.replacementAmount() == null ? 0 : r.replacementAmount());
            }
        }

        long dispensedTotal = 0;
        long retractedTotal = 0;
        for (Map.Entry<String, EjTxn> e : ej.entrySet()) {
            String rrn = e.getKey();
            EjTxn t = e.getValue();
            dispensedTotal += t.taken + t.retracted;
            retractedTotal += t.retracted;
            AuthRow w = withdrawals.remove(rrn);
            if (w == null) {
                atmLine(out, counts, 2, rrn, t.pan, t.requested, 0, t.taken, t.retracted,
                        "in the EJ but missing from the issuer log: check the switch log and the link to the issuer");
                continue;
            }
            long debit = "00".equals(w.responseCode()) ? w.approvedAmount() : 0;
            boolean reversed = reversals.containsKey(rrn);
            if (reversed && debit > 0) {
                debit = reversals.get(rrn);
            }
            String action;
            int result;
            if (t.retracted > 0 && debit - t.taken == t.retracted) {
                result = 1;
                action = "cash not collected and retracted: the debit stands, no automatic reversal (Mastercard TPR 2.11.1);"
                        + " expect an overage of INR " + Iso.inr(t.retracted) + " at cash balancing; dispute case if the customer complains";
            } else if (debit == t.taken) {
                result = 0;
                action = reversed ? "reversal worked: issuer debit matches the cash dispensed"
                        : debit == 0 ? "declined, nothing dispensed" : "dispensed and debited";
            } else if (debit > t.taken) {
                result = 2;
                action = "customer debited INR " + Iso.inr(debit - t.taken) + " more than the cash taken: raise a credit adjustment"
                        + " (RBI: refund by T+5, then INR 100 a day)"
                        + (t.reversalQueued && !reversed ? "; the ATM queued a reversal that never reached the issuer: check SAF" : "");
            } else {
                result = 2;
                action = "cash dispensed but not debited (INR " + Iso.inr(t.taken - debit) + "): raise a debit adjustment with the EJ as proof";
            }
            atmLine(out, counts, result, rrn, t.pan, t.requested, debit, t.taken, t.retracted, action);
        }
        for (AuthRow w : withdrawals.values()) {
            if (w.approved()) {
                atmLine(out, counts, 2, w.rrn(), w.pan(), w.approvedAmount(), w.approvedAmount(), 0, 0,
                        "approved by the issuer but no EJ record: get the EJ from the ATM before accepting a customer claim");
            }
        }
        out.add("Cash balancing (" + MessageFactory.TERMINAL_ID + "): notes out of the cassettes INR " + Iso.inr(dispensedTotal)
                + " (taken by customers INR " + Iso.inr(dispensedTotal - retractedTotal) + ", retracted INR " + Iso.inr(retractedTotal) + ")");
        out.add("  -> cassettes should hold opening + loaded - " + Iso.inr(dispensedTotal)
                + "; the retract bin should hold INR " + Iso.inr(retractedTotal)
                + (retractedTotal > 0 ? ", which shows as an overage against the issuer debits" : ""));
    }

    private static void atmLine(List<String> out, int[] counts, int result, String rrn, String pan, long requested,
            long debit, long taken, long retracted, String action) {
        counts[result]++;
        out.add(String.format("%-12s %-16s %10s %12s %10s %10s  %-9s %s", rrn, pan, plain(requested), plain(debit),
                plain(taken), plain(retracted), label(result), action));
    }

    // ------------------------------------------------------- B. Dual message

    private static void dualMessage(List<AuthRow> auth, List<ClearingRow> clearing, List<String> out, int[] counts) {
        out.add("B. DUAL MESSAGE: approved authorizations <-> clearing records (matched by RRN and auth code)");
        out.add(String.format("%-12s %-16s %-24s %12s %12s  %-9s %s", "RRN", "PAN", "CLEARING", "AUTHORIZED",
                "CLEARED", "RESULT", "ACTION"));

        // Fold the auth log into one view per RRN: preauth + incrementals, completion, reversal.
        Map<String, long[]> expected = new LinkedHashMap<>(); // {authorized, expected to clear}
        Map<String, String> authCodes = new LinkedHashMap<>();
        Map<String, String> pans = new LinkedHashMap<>();
        for (AuthRow r : auth) {
            boolean dual = "0100".equals(r.mti()) || ("0120".equals(r.mti()) && !r.cash());
            if (dual && r.approved()) {
                long[] v = expected.computeIfAbsent(r.rrn(), k -> new long[2]);
                v[0] += r.approvedAmount();
                v[1] = v[0];
                authCodes.putIfAbsent(r.rrn(), r.authCode());
                pans.putIfAbsent(r.rrn(), r.pan());
            }
        }
        for (AuthRow r : auth) {
            long[] v = expected.get(r.rrn());
            if (v == null || !"00".equals(r.responseCode())) {
                continue;
            }
            if ("0220".equals(r.mti())) {
                v[1] = r.approvedAmount();
            } else if (r.mti().startsWith("04")) {
                v[1] = r.replacementAmount() == null ? 0 : r.replacementAmount();
            }
        }

        Map<String, ClearingRow> cleared = new LinkedHashMap<>();
        for (ClearingRow c : clearing) {
            cleared.put(c.rrn(), c);
            long[] v = expected.get(c.rrn());
            String where = c.code() + " " + c.file().replaceAll("_\\d{8}_\\d+\\.txt$", "");
            if (v == null) {
                dualLine(out, counts, 2, c.rrn(), "", where, 0, c.amount(),
                        "cleared without an approved authorization: chargeback risk (Mastercard 4808); check with the acquirer");
            } else if (!c.authCode().equals(authCodes.get(c.rrn()))) {
                dualLine(out, counts, 2, c.rrn(), pans.get(c.rrn()), where, v[1], c.amount(),
                        "auth code in clearing (" + c.authCode() + ") differs from the approval (" + authCodes.get(c.rrn()) + ")");
            } else if (c.amount() != v[1]) {
                dualLine(out, counts, 2, c.rrn(), pans.get(c.rrn()), where, v[1], c.amount(),
                        "amount mismatch of " + Iso.inr(Math.abs(c.amount() - v[1])) + ": dispute the difference or raise an adjustment");
            } else {
                dualLine(out, counts, 0, c.rrn(), pans.get(c.rrn()), where, v[1], c.amount(), "cleared as authorized");
            }
        }
        for (Map.Entry<String, long[]> e : expected.entrySet()) {
            if (cleared.containsKey(e.getKey())) {
                continue;
            }
            long[] v = e.getValue();
            if (v[1] == 0) {
                dualLine(out, counts, 0, e.getKey(), pans.get(e.getKey()), "-", 0, 0, "fully reversed, correctly not cleared");
            } else {
                dualLine(out, counts, 1, e.getKey(), pans.get(e.getKey()), "-", v[1], 0,
                        "approved but not cleared yet: an open preauthorization or a late presentment;"
                                + " release the hold if it is not cleared in time (30 days preauth, 4 days final auth in India)");
            }
        }
    }

    private static void dualLine(List<String> out, int[] counts, int result, String rrn, String pan, String where,
            long authorized, long cleared, String action) {
        counts[result]++;
        out.add(String.format("%-12s %-16s %-24s %12s %12s  %-9s %s", rrn, pan, where, plain(authorized), plain(cleared),
                label(result), action));
    }

    // -------------------------------------------------------------- readers

    private static Map<String, EjTxn> readEj(List<Path> files) throws IOException {
        Map<String, EjTxn> txns = new LinkedHashMap<>();
        for (Path f : files) {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                String[] p = line.split("\\|", 8);
                if (p.length < 7) {
                    continue;
                }
                EjTxn t = txns.computeIfAbsent(p[3], k -> new EjTxn());
                t.pan = p[4];
                long amount = paise(p[6]);
                switch (p[5]) {
                    case "REQUEST" -> t.requested = amount;
                    case "RESPONSE" -> t.response = p.length > 7 ? p[7] : "";
                    case "TAKEN" -> t.taken += amount;
                    case "RETRACTED" -> t.retracted += amount;
                    case "FAULT" -> t.fault = true;
                    case "TIMEOUT" -> t.timeout = true;
                    case "REVERSAL_QUEUED" -> t.reversalQueued = true;
                    default -> {
                    }
                }
            }
        }
        return txns;
    }

    private static List<AuthRow> readAuthLogs(List<Path> files) throws IOException {
        List<AuthRow> rows = new ArrayList<>();
        for (Path f : files) {
            List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            for (String line : lines.subList(Math.min(1, lines.size()), lines.size())) {
                String[] p = line.split(",", 16);
                if (p.length < 16 || p[3].isEmpty() || p[1].startsWith("08")) {
                    continue;
                }
                rows.add(new AuthRow(p[1], p[3], p[4], p[6], paise(p[9]), p[10].isEmpty() ? null : paise(p[10]), p[13], p[14]));
            }
        }
        return rows;
    }

    private static List<ClearingRow> readClearing(List<Path> files) throws IOException {
        List<ClearingRow> rows = new ArrayList<>();
        for (Path f : files) {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (!line.startsWith("D|")) {
                    continue;
                }
                String[] p = line.split("\\|", -1);
                rows.add(new ClearingRow(f.getFileName().toString(), p[1], p[5], p[4], paise(p[11])));
            }
        }
        return rows;
    }

    private static List<Path> files(Path dir, String glob) throws IOException {
        List<Path> found = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return found;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, glob)) {
            stream.forEach(found::add);
        }
        found.sort(null);
        return found;
    }

    private static String names(List<Path> files) {
        if (files.isEmpty()) {
            return "(none)";
        }
        StringBuilder sb = new StringBuilder();
        for (Path f : files) {
            sb.append(sb.length() == 0 ? "" : ", ").append(f.getFileName());
        }
        return sb.toString();
    }

    private static long paise(String amount) {
        return amount.isEmpty() ? 0 : new BigDecimal(amount.trim()).movePointRight(2).longValueExact();
    }

    private static String plain(long paise) {
        return Iso.inr(paise).replace(",", "");
    }

    private static String label(int result) {
        return switch (result) {
            case 0 -> "MATCHED";
            case 1 -> "WATCH";
            default -> "EXCEPTION";
        };
    }
}
