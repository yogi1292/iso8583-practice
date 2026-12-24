package practice.iso;

import java.awt.Desktop;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Serves the simulator pages and their API. It listens on this computer only.
 * Everything except signing in needs a login, and the server checks the role
 * on every request; hiding a button on the page is never the only protection.
 *
 * Run: run-simulator.cmd [port]   (default 8090)
 */
public final class SimWeb implements AutoCloseable {

    static final List<Scheme> NETWORKS = List.of(Scheme.VISA, Scheme.MASTERCARD, Scheme.RUPAY);
    private static final List<String> CURRENCIES = List.of("INR", "USD", "EUR", "GBP", "AED", "SGD", "JPY");
    private static final String COOKIE = "simulator_session";

    /** Starts the simulator for one network. */
    interface Starter {
        Simulator start(Scheme scheme) throws Exception;
    }

    private final Db db;
    private final Users users;
    private final Starter starter;
    private final Map<Scheme, Simulator> simulators = new EnumMap<>(Scheme.class);
    private final HttpServer server;

    SimWeb(Callable<Db> databases, Starter starter, int port) throws Exception {
        this.db = databases.call();
        McSetup.update(db);
        this.users = new Users(databases.call());
        this.starter = starter;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.setExecutor(Executors.newFixedThreadPool(8, r -> {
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

    /** Each network starts the first time somebody opens it. */
    private Simulator simulator(Map<String, String> form) throws Exception {
        String name = form.getOrDefault("network", "");
        Scheme scheme = NETWORKS.stream().filter(n -> n.name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown network."));
        synchronized (simulators) {
            if (!simulators.containsKey(scheme)) {
                simulators.put(scheme, starter.start(scheme));
            }
            return simulators.get(scheme);
        }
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
                if (path.equals("/") && !post) {
                    try (InputStream in = SimWeb.class.getResourceAsStream("/web/index.html")) {
                        send(x, 200, "text/html; charset=utf-8", new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                    return;
                }
                Map<String, String> form = parse(post ? new String(x.getRequestBody().readNBytes(10_000), StandardCharsets.UTF_8)
                        : x.getRequestURI().getRawQuery());
                if (signIn(x, path, post, form)) {
                    return;
                }
                String token = token(x);
                Users.User me = users.current(token);
                if (me == null) {
                    throw new Users.Refused(401, "Please sign in.");
                }
                if (path.equals("/api/password") && post) {
                    users.changeOwnPassword(me, token, form.getOrDefault("current", ""), form.getOrDefault("password", ""));
                    json(x, 200, Map.of("done", true));
                    return;
                }
                if (me.mustChange()) {
                    throw new Users.Refused(403, "Change your temporary password first.");
                }
                if (path.equals("/api/file") && !post) {
                    Path file = simulator(form).file(form.getOrDefault("folder", ""), form.getOrDefault("name", ""));
                    send(x, file == null ? 404 : 200, "text/plain; charset=utf-8", file == null ? "No such file" : Files.readString(file));
                    return;
                }
                json(x, 200, post ? action(path, form, me) : read(path, form, me));
            } catch (Users.Refused e) {
                json(x, e.status, Map.of("error", e.getMessage()));
            } catch (IllegalArgumentException e) {
                json(x, 400, Map.of("error", String.valueOf(e.getMessage())));
            } catch (Exception e) {
                e.printStackTrace();
                json(x, 500, Map.of("error", "The simulator had a problem. The details are in its window."));
            }
        }
    }

    /** The only requests that work without a login. */
    private boolean signIn(HttpExchange x, String path, boolean post, Map<String, String> form) throws Exception {
        String email = form.getOrDefault("email", "");
        String password = form.getOrDefault("password", "");
        switch ((post ? "POST " : "GET ") + path) {
            case "GET /api/session":
                Users.User me = users.current(token(x));
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("setupNeeded", me == null && users.setupNeeded());
                m.put("user", me == null ? null : Users.json(me));
                json(x, 200, m);
                return true;
            case "POST /api/setup":
                users.setup(form.getOrDefault("name", ""), email, password);
                break;
            case "POST /api/login":
                break;
            case "POST /api/logout":
                users.logout(token(x));
                x.getResponseHeaders().add("Set-Cookie", COOKIE + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0");
                json(x, 200, Map.of("done", true));
                return true;
            default:
                return false;
        }
        String token = users.login(email, password);
        x.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + token + "; Path=/; HttpOnly; SameSite=Strict");
        json(x, 200, Map.of("user", Users.json(users.current(token))));
        return true;
    }

    private static String token(HttpExchange x) {
        for (String header : x.getRequestHeaders().getOrDefault("Cookie", List.of())) {
            for (String part : header.split(";")) {
                if (part.trim().startsWith(COOKIE + "=")) {
                    return part.trim().substring(COOKIE.length() + 1);
                }
            }
        }
        return null;
    }

    private Object read(String path, Map<String, String> form, Users.User me) throws Exception {
        return switch (path) {
            case "/api/home" -> home();
            case "/api/state" -> simulator(form).state();
            case "/api/users" -> users.list(me);
            default -> throw new Users.Refused(404, "Not found.");
        };
    }

    private Object action(String path, Map<String, String> form, Users.User me) throws Exception {
        switch (path) {
            case "/api/users":
                users.create(me, form.getOrDefault("name", ""), form.getOrDefault("email", ""), form.getOrDefault("role", ""), form.getOrDefault("password", ""));
                return users.list(me);
            case "/api/users/active":
                users.setActive(me, Long.parseLong(form.getOrDefault("id", "0")), "true".equals(form.get("active")));
                return users.list(me);
            case "/api/users/password":
                users.resetPassword(me, Long.parseLong(form.getOrDefault("id", "0")), form.getOrDefault("password", ""));
                return users.list(me);
            case "/api/network":
                String code = form.getOrDefault("code", "");
                if (!List.of("001", "002", "301").contains(code)) {
                    throw new IllegalArgumentException("Unknown network message.");
                }
                return simulator(form).networkMessage(code);
            case "/api/issuer":
                return simulator(form).issuer("true".equals(form.get("up")));
            case "/api/preview":
            case "/api/run":
                Simulator simulator = simulator(form);
                SimCases.Case c = SimCases.of(simulator.scheme).byId(form.getOrDefault("id", ""));
                if (c == null) {
                    throw new IllegalArgumentException("Unknown test case.");
                }
                Simulator.Inputs in = inputs(form);
                String expected = c.custom ? check(form, "expectedCode", "[0-9A-Z]{2}", "Expected response code: 2 characters, such as 00.") : c.code;
                if (path.equals("/api/run")) {
                    return simulator.run(c, in, expected, me.email());
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("checks", simulator.preview(c, in, expected).stream().map(FieldRules.Check::json).toList());
                return m;
            default:
                throw new Users.Refused(404, "Not found.");
        }
    }

    /** The dashboard cards: the latest result of every test, for each network. */
    private Object home() throws Exception {
        List<Object> cards = new ArrayList<>();
        synchronized (db) {
            db.ready();
            for (Scheme scheme : NETWORKS) {
                Db.Row r = db.first("SELECT COALESCE(SUM(CASE WHEN result = 'PASS' THEN 1 ELSE 0 END), 0) AS passed, COUNT(*) AS run_count FROM test_run"
                        + " WHERE test_id NOT LIKE '%-ANY' AND run_id IN (SELECT MAX(run_id) FROM test_run WHERE scheme = ? GROUP BY test_id)", scheme.name());
                Db.Row last = db.first("SELECT TO_CHAR(started_at, 'YYYY-MM-DD HH24:MI') AS last_run, run_by FROM test_run WHERE scheme = ? ORDER BY run_id DESC", scheme.name());
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("network", scheme.name());
                m.put("name", scheme.displayName);
                m.put("tests", SimCases.of(scheme).all.stream().filter(c -> !c.custom).count());
                m.put("passed", r.num("passed"));
                m.put("failed", r.num("run_count") - r.num("passed"));
                m.put("lastRun", last == null ? null : last.str("last_run"));
                m.put("lastBy", last == null ? null : last.str("run_by"));
                cards.add(m);
            }
            db.commit();
        }
        return Map.of("networks", cards);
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
        synchronized (simulators) {
            for (Simulator s : simulators.values()) {
                s.close();
            }
        }
        db.close();
    }

    public static void main(String[] args) throws Exception {
        try (Db db = Db.open()) {
            if (!db.hasTables()) {
                System.out.println("First run: creating the tables in " + db.description());
                McSetup.create(db);
            }
        }
        int port = args.length > 0 && !args[0].isBlank() ? Integer.parseInt(args[0]) : 8090;
        SimWeb web;
        try {
            web = new SimWeb(Db::open, scheme -> new Simulator(scheme, Db::open, Path.of("output", "simulator"), McNetwork.ISSUER_TIMEOUT_MS, 9_000), port);
        } catch (BindException e) {
            System.out.println("Port " + port + " is already in use, most likely by a simulator running in another window.");
            System.out.println("Press Ctrl+C in that window and start again, or use another port: run-simulator.cmd " + (port + 1));
            System.exit(1);
            return;
        }
        String url = "http://localhost:" + web.port();
        System.out.println("=== Card simulator ===");
        System.out.println("Open " + url + "   (press Ctrl+C here to stop)");
        if (web.users.setupNeeded()) {
            System.out.println("Nobody can sign in yet: the page will ask you to create the super admin.");
        }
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
