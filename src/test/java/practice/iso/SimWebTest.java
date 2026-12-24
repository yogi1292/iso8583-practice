package practice.iso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Sign-in, roles and network selection, tested through the real web server. */
class SimWebTest {

    private static final String PASSWORD = "first-password";

    @TempDir
    Path output;
    private Db check;
    private SimWeb web;
    private final HttpClient http = HttpClient.newHttpClient();

    /** One person's browser: remembers the session cookie. */
    private final class Browser {
        String cookie = "";
        int status;

        String post(String path, String... fields) throws Exception {
            StringBuilder body = new StringBuilder();
            for (int i = 0; i < fields.length; i += 2) {
                body.append(i == 0 ? "" : "&").append(fields[i]).append('=').append(URLEncoder.encode(fields[i + 1], StandardCharsets.UTF_8));
            }
            return send(request(path).header("X-Simulator", "1").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build());
        }

        String get(String path) throws Exception {
            return send(request(path).build());
        }

        private HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + web.port() + path)).header("Cookie", cookie);
        }

        private String send(HttpRequest r) throws Exception {
            HttpResponse<String> resp = http.send(r, HttpResponse.BodyHandlers.ofString());
            status = resp.statusCode();
            resp.headers().firstValue("Set-Cookie").ifPresent(c -> {
                assertTrue(c.contains("HttpOnly") && c.contains("SameSite=Strict"));
                cookie = c.substring(0, c.indexOf(';'));
            });
            return resp.body();
        }
    }

    @BeforeEach
    void start() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=Oracle;DB_CLOSE_DELAY=-1";
        check = Db.open(url, "sa", "");
        McSetup.create(check);
        web = new SimWeb(() -> Db.open(url, "sa", ""), s -> new Simulator(s, () -> Db.open(url, "sa", ""), output, 700, 1_300), 0);
    }

    @AfterEach
    void stop() throws Exception {
        web.close();
        check.update("SHUTDOWN");
    }

    private Browser superAdmin() throws Exception {
        Browser b = new Browser();
        assertTrue(b.get("/api/session").contains("\"setupNeeded\":true"));
        b.post("/api/setup", "name", "Super", "email", "Super@Example.com", "password", PASSWORD);
        assertEquals(200, b.status);
        return b;
    }

    /** Creates a login, signs in with the temporary password and changes it. */
    private Browser create(Browser by, String role, String email) throws Exception {
        by.post("/api/users", "name", role, "email", email, "role", role, "password", "temporary-1");
        assertEquals(200, by.status);
        Browser b = new Browser();
        b.post("/api/login", "email", email, "password", "temporary-1");
        b.get("/api/home");
        assertEquals(403, b.status, "the temporary password must be changed first");
        b.post("/api/password", "current", "temporary-1", "password", PASSWORD);
        b.get("/api/home");
        assertEquals(200, b.status);
        return b;
    }

    private long id(String email) throws Exception {
        long id = check.first("SELECT user_id FROM app_user WHERE email = ?", email).num("user_id");
        check.commit();
        return id;
    }

    @Test
    @DisplayName("Nothing works without signing in, and setup works only once")
    void loginIsRequired() throws Exception {
        Browser stranger = new Browser();
        for (String path : List.of("/api/home", "/api/state?network=VISA", "/api/users", "/api/file?network=VISA&folder=x&name=y")) {
            stranger.get(path);
            assertEquals(401, stranger.status, path);
        }
        stranger.post("/api/run", "network", "VISA", "id", "POS-01");
        assertEquals(401, stranger.status);

        superAdmin();
        stranger.post("/api/setup", "name", "Other", "email", "other@example.com", "password", PASSWORD);
        assertEquals(403, stranger.status);
        assertFalse(check.first("SELECT password_hash FROM app_user").str("password_hash").contains(PASSWORD));
    }

    @Test
    @DisplayName("Super admin > admin > QA: each manages only the levels below")
    void hierarchy() throws Exception {
        Browser boss = superAdmin();
        Browser admin = create(boss, "ADMIN", "admin@example.com");
        Browser qa = create(admin, "QA", "qa@example.com");

        qa.get("/api/users");
        assertEquals(403, qa.status);
        qa.post("/api/users", "name", "X", "email", "x@example.com", "role", "QA", "password", PASSWORD);
        assertEquals(403, qa.status);
        for (String role : List.of("ADMIN", "SUPERADMIN")) {
            admin.post("/api/users", "name", "X", "email", "x@example.com", "role", role, "password", PASSWORD);
            assertEquals(403, admin.status, "admin creating " + role);
        }
        boss.post("/api/users", "name", "X", "email", "x@example.com", "role", "SUPERADMIN", "password", PASSWORD);
        assertEquals(403, boss.status);

        String seenByAdmin = admin.get("/api/users");
        assertTrue(seenByAdmin.contains("qa@example.com") && !seenByAdmin.contains("super@example.com"));
        assertTrue(boss.get("/api/users").contains("admin@example.com"));
        admin.post("/api/users/password", "id", String.valueOf(id("super@example.com")), "password", PASSWORD);
        assertEquals(403, admin.status, "an admin cannot reset the super admin");
        admin.post("/api/users/active", "id", String.valueOf(id("admin@example.com")), "active", "false");
        assertEquals(403, admin.status, "nobody can turn off their own login");
    }

    @Test
    @DisplayName("Turning a login off, or resetting its password, ends its session at once")
    void turnOffAndReset() throws Exception {
        Browser boss = superAdmin();
        Browser qa = create(boss, "QA", "qa@example.com");
        String id = String.valueOf(id("qa@example.com"));
        boss.post("/api/users/active", "id", id, "active", "false");
        qa.get("/api/home");
        assertEquals(401, qa.status);
        assertTrue(qa.post("/api/login", "email", "qa@example.com", "password", PASSWORD).contains("turned off"));
        boss.post("/api/users/active", "id", id, "active", "true");
        qa.post("/api/login", "email", "qa@example.com", "password", PASSWORD);
        assertEquals(200, qa.status);
        boss.post("/api/users/password", "id", id, "password", "temporary-2");
        qa.get("/api/home");
        assertEquals(401, qa.status);
    }

    @Test
    @DisplayName("Five wrong passwords lock the login, and unknown emails get the same answer as wrong passwords")
    void lockout() throws Exception {
        superAdmin();
        Browser b = new Browser();
        String unknown = b.post("/api/login", "email", "nobody@example.com", "password", "wrong-password");
        for (int i = 0; i < 5; i++) {
            assertEquals(unknown, b.post("/api/login", "email", "super@example.com", "password", "wrong-password"));
        }
        b.post("/api/login", "email", "super@example.com", "password", PASSWORD);
        assertEquals(429, b.status);
    }

    @Test
    @DisplayName("Each network has its own tests, its own sign-on, and its own results on the dashboard")
    void networksAreSeparate() throws Exception {
        Browser boss = superAdmin();
        assertTrue(boss.post("/api/network", "network", "VISA", "code", "001").contains("\"result\":\"PASS\""));
        assertTrue(boss.get("/api/state?network=VISA").contains("\"signedOn\":true"));
        String rupay = boss.get("/api/state?network=RUPAY");
        assertTrue(rupay.contains("\"signedOn\":false") && rupay.contains("CVD2") && rupay.contains("652100"));

        SimCases.Case c = SimCases.of(Scheme.VISA).byId("ECOM-02");
        String run = boss.post("/api/run", "network", "VISA", "id", c.id, "pan", c.pan, "expiry", c.expiry, "cvc2", c.cvc2, "pin", "", "amount", "100", "currency", "INR");
        assertTrue(run.contains("\"result\":\"PASS\"") && run.contains("N7"), run);
        String home = boss.get("/api/home");
        assertTrue(home.contains("\"network\":\"VISA\",\"name\":\"Visa\",\"tests\":134,\"passed\":1,\"failed\":0"), home);
        assertTrue(home.contains("super@example.com"), "the dashboard says who ran it");
        boss.get("/api/state?network=AMEX");
        assertEquals(400, boss.status);
    }

    @Test
    @DisplayName("Another site cannot post to the simulator, even with the person's cookie")
    void otherSites() throws Exception {
        Browser boss = superAdmin();
        HttpRequest r = boss.request("/api/logout").POST(HttpRequest.BodyPublishers.noBody()).build();
        assertEquals(403, http.send(r, HttpResponse.BodyHandlers.ofString()).statusCode());
    }
}
