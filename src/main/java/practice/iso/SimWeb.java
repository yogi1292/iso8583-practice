package practice.iso;

import java.awt.Desktop;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Serves the simulator page and its API. It listens on this computer only.
 *
 * Run: run-simulator.cmd [port]   (default 8090)
 */
public final class SimWeb implements AutoCloseable {

    private static final List<String> CURRENCIES = List.of("INR", "USD", "EUR", "GBP", "AED", "SGD", "JPY");

    private final Simulator simulator;
    private final HttpServer server;

    SimWeb(Simulator simulator, int port) throws IOException {
        this.simulator = simulator;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.setExecutor(Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "simulator-web");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", this::serve);
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    private void serve(HttpExchange x) throws IOException {
        try (x) {
            // Only this page may call the API: refuse other host names, and other sites' form posts.
            String host = String.valueOf(x.getRequestHeaders().getFirst("Host"));
            boolean post = x.getRequestMethod().equals("POST");
            if (!host.matches("(localhost|127\\.0\\.0\\.1)(:\\d+)?") || (post && x.getRequestHeaders().getFirst("X-Simulator") == null)) {
                send(x, 403, "text/plain", "Forbidden");
                return;
            }
            String path = x.getRequestURI().getPath();
            try {
                if (post) {
                    Map<String, String> form = parse(new String(x.getRequestBody().readNBytes(10_000), StandardCharsets.UTF_8));
                    json(x, 200, action(path, form));
                } else if (path.equals("/")) {
                    try (InputStream in = SimWeb.class.getResourceAsStream("/web/index.html")) {
                        send(x, 200, "text/html; charset=utf-8", new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                } else if (path.equals("/api/state")) {
                    json(x, 200, simulator.state());
                } else if (path.equals("/api/file")) {
                    Map<String, String> q = parse(x.getRequestURI().getRawQuery());
                    Path file = simulator.file(q.getOrDefault("folder", ""), q.getOrDefault("name", ""));
                    if (file == null) {
                        send(x, 404, "text/plain", "No such file");
                    } else {
                        send(x, 200, "text/plain; charset=utf-8", Files.readString(file));
                    }
                } else {
                    send(x, 404, "text/plain", "Not found");
                }
            } catch (IllegalArgumentException e) {
                json(x, 400, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                e.printStackTrace();
                json(x, 500, Map.of("error", "The simulator had a problem: " + e.getMessage()));
            }
        }
    }

    private Object action(String path, Map<String, String> form) throws Exception {
        switch (path) {
            case "/api/network":
                String code = form.getOrDefault("code", "");
                if (!List.of("001", "002", "301").contains(code)) {
                    throw new IllegalArgumentException("Unknown network message.");
                }
                return simulator.networkMessage(code);
            case "/api/issuer":
                return simulator.issuer("true".equals(form.get("up")));
            case "/api/preview":
            case "/api/run":
                SimCases.Case c = SimCases.byId(form.getOrDefault("id", ""));
                if (c == null) {
                    throw new IllegalArgumentException("Unknown test case.");
                }
                Simulator.Inputs in = inputs(form);
                String expected = c.custom ? check(form, "expectedCode", "[0-9A-Z]{2}", "Expected response code: 2 characters, such as 00.") : c.code;
                if (path.equals("/api/run")) {
                    return simulator.run(c, in, expected);
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("checks", simulator.preview(c, in, expected).stream().map(FieldRules.Check::json).toList());
                return m;
            default:
                throw new IllegalArgumentException("Unknown request.");
        }
    }

    private static Simulator.Inputs inputs(Map<String, String> form) {
        String pan = check(form, "pan", "\\d{13,19}", "Card number: 13 to 19 digits.");
        String expiry = check(form, "expiry", "\\d{2}(0[1-9]|1[0-2])", "Expiry date: YYMM, such as 2912.");
        String cvc2 = check(form, "cvc2", "(\\d{3})?", "CVC2: 3 digits, or empty.");
        String pin = check(form, "pin", "(\\d{4,6})?", "PIN: 4 to 6 digits, or empty for no PIN.");
        String amount = check(form, "amount", "\\d{1,9}(\\.\\d{1,2})?", "Amount: a number such as 1500 or 249.50.");
        String currency = form.getOrDefault("currency", "");
        if (!CURRENCIES.contains(currency)) {
            throw new IllegalArgumentException("Choose a currency from the list.");
        }
        return new Simulator.Inputs(pan, expiry, cvc2, pin, new BigDecimal(amount).movePointRight(2).longValueExact(), currency);
    }

    private static String check(Map<String, String> form, String name, String pattern, String message) {
        String value = form.getOrDefault(name, "").replace(" ", "");
        if (!value.matches(pattern)) {
            throw new IllegalArgumentException(message);
        }
        return value;
    }

    private static Map<String, String> parse(String s) {
        Map<String, String> m = new HashMap<>();
        for (String pair : (s == null ? "" : s).split("&")) {
            int i = pair.indexOf('=');
            if (i > 0) {
                m.put(URLDecoder.decode(pair.substring(0, i), StandardCharsets.UTF_8), URLDecoder.decode(pair.substring(i + 1), StandardCharsets.UTF_8));
            }
        }
        return m;
    }

    private static void json(HttpExchange x, int status, Object body) throws IOException {
        send(x, status, "application/json; charset=utf-8", Json.of(body));
    }

    private static void send(HttpExchange x, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type);
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
    }

    @Override
    public void close() throws Exception {
        server.stop(0);
        simulator.close();
    }

    public static void main(String[] args) throws Exception {
        try (Db db = Db.open()) {
            if (!db.hasTables()) {
                System.out.println("First run: creating the tables in " + db.description());
                McSetup.create(db);
            }
        }
        Simulator simulator = new Simulator(Db::open, Path.of("output", "simulator"), McNetwork.ISSUER_TIMEOUT_MS, 9_000);
        SimWeb web = new SimWeb(simulator, args.length > 0 && !args[0].isBlank() ? Integer.parseInt(args[0]) : 8090);
        String url = "http://localhost:" + web.port();
        System.out.println("=== Card simulator ===");
        System.out.println("Open " + url + "   (press Ctrl+C here to stop)");
        if (Desktop.isDesktopSupported() && System.getProperty("simulator.quiet") == null) {
            try {
                Desktop.getDesktop().browse(URI.create(url));
            } catch (IOException | UnsupportedOperationException e) {
                // open it by hand
            }
        }
        Thread.currentThread().join();
    }
}
