package practice.iso;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Who may use the simulator. Roles: SUPERADMIN > ADMIN > QA. Everyone can run
 * tests. A super admin manages admins and QA users; an admin manages QA users.
 *
 * There is no built-in password: the first person to open the page creates
 * the super admin.
 */
final class Users {

    enum Role {
        QA, ADMIN, SUPERADMIN;

        boolean manages(Role other) {
            return this != QA && ordinal() > other.ordinal();
        }
    }

    record User(long id, String email, String name, Role role, boolean mustChange) {
    }

    /** The message is shown to the person, with this HTTP status. */
    static final class Refused extends Exception {
        final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private static final class Session {
        final long userId;
        LocalDateTime expires;

        Session(long userId) {
            this.userId = userId;
        }
    }

    static final Duration SESSION_LENGTH = Duration.ofHours(8);
    private static final int MAX_TRIES = 5;
    private static final Duration LOCK = Duration.ofMinutes(15);
    private static final int ITERATIONS = 600_000;
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Checked when the email is unknown, so the answer takes equally long. */
    private static final String DUMMY_HASH = hash("no such user");

    private final Db db;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    Users(Db db) {
        this.db = db;
    }

    synchronized boolean setupNeeded() throws SQLException {
        db.ready();
        boolean needed = db.first("SELECT COUNT(*) AS n FROM app_user WHERE user_role = 'SUPERADMIN'").num("n") == 0;
        db.commit();
        return needed;
    }

    /** Creates the first super admin. Refused once there is one. */
    synchronized void setup(String name, String email, String password) throws SQLException, Refused {
        if (!setupNeeded()) {
            throw new Refused(403, "The super admin already exists.");
        }
        insert(name, email, Role.SUPERADMIN, password, false, "setup");
    }

    synchronized String login(String email, String password) throws SQLException, Refused {
        db.ready();
        Db.Row row = db.first("SELECT u.*, CASE WHEN u.locked_until > ? THEN 'Y' ELSE 'N' END AS locked FROM app_user u WHERE u.email = ?",
                LocalDateTime.now(), normal(email));
        db.commit();
        if (row != null && row.yes("locked")) {
            throw new Refused(429, "Too many wrong passwords. Try again in " + LOCK.toMinutes() + " minutes.");
        }
        boolean right = matches(password, row == null ? DUMMY_HASH : row.str("password_hash"));
        if (row == null || !right) {
            if (row != null) {
                long tries = row.num("failed_logins") + 1;
                boolean lock = tries >= MAX_TRIES;
                db.update("UPDATE app_user SET failed_logins = ?, locked_until = ? WHERE user_id = ?", lock ? 0 : tries,
                        lock ? LocalDateTime.now().plus(LOCK) : null, row.num("user_id"));
                db.commit();
            }
            throw new Refused(401, "Wrong email or password.");
        }
        if (!row.yes("active")) {
            throw new Refused(403, "This login has been turned off. Ask your admin.");
        }
        db.update("UPDATE app_user SET failed_logins = 0, locked_until = NULL, last_login_at = ? WHERE user_id = ?", LocalDateTime.now(), row.num("user_id"));
        db.commit();
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Session s = new Session(row.num("user_id"));
        s.expires = LocalDateTime.now().plus(SESSION_LENGTH);
        sessions.put(token, s);
        return token;
    }

    void logout(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    /** The signed-in person, or null. Read from the database each time, so a change of access works at once. */
    synchronized User current(String token) throws SQLException {
        Session s = token == null ? null : sessions.get(token);
        if (s == null) {
            return null;
        }
        if (s.expires.isBefore(LocalDateTime.now())) {
            sessions.remove(token);
            return null;
        }
        s.expires = LocalDateTime.now().plus(SESSION_LENGTH);
        db.ready();
        Db.Row row = db.first("SELECT * FROM app_user WHERE user_id = ? AND active = 'Y'", s.userId);
        db.commit();
        return row == null ? null : user(row);
    }

    synchronized void changeOwnPassword(User me, String token, String current, String next) throws SQLException, Refused {
        Db.Row row = db.first("SELECT password_hash FROM app_user WHERE user_id = ?", me.id());
        db.commit();
        if (!matches(current, row.str("password_hash"))) {
            throw new Refused(400, "The current password is wrong.");
        }
        if (current.equals(next)) {
            throw new Refused(400, "Choose a password different from the current one.");
        }
        setPassword(me.id(), next, false);
        sessions.entrySet().removeIf(e -> e.getValue().userId == me.id() && !e.getKey().equals(token));
    }

    /** Everyone this person manages. */
    synchronized List<Map<String, Object>> list(User me) throws SQLException, Refused {
        if (me.role() == Role.QA) {
            throw new Refused(403, "Only admins can manage users.");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Db.Row r : db.query("SELECT u.*, TO_CHAR(u.last_login_at, 'YYYY-MM-DD HH24:MI') AS last_login FROM app_user u ORDER BY u.user_role, u.full_name")) {
            if (me.role().manages(Role.valueOf(r.str("user_role")))) {
                Map<String, Object> m = json(user(r));
                m.put("active", r.yes("active"));
                m.put("lastLogin", r.str("last_login"));
                m.put("createdBy", r.str("created_by"));
                out.add(m);
            }
        }
        db.commit();
        return out;
    }

    synchronized void create(User me, String name, String email, String role, String password) throws SQLException, Refused {
        Role wanted;
        try {
            wanted = Role.valueOf(role);
        } catch (IllegalArgumentException e) {
            throw new Refused(400, "Choose a role.");
        }
        if (!me.role().manages(wanted)) {
            throw new Refused(403, "You cannot create a " + wanted + " login.");
        }
        insert(name, email, wanted, password, true, me.email());
    }

    synchronized void setActive(User me, long id, boolean active) throws SQLException, Refused {
        managed(me, id);
        db.update("UPDATE app_user SET active = ? WHERE user_id = ?", active ? "Y" : "N", id);
        db.commit();
        endSessions(id);
    }

    synchronized void resetPassword(User me, long id, String password) throws SQLException, Refused {
        managed(me, id);
        setPassword(id, password, true);
        endSessions(id);
    }

    static Map<String, Object> json(User u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.id());
        m.put("email", u.email());
        m.put("name", u.name());
        m.put("role", u.role().name());
        m.put("mustChange", u.mustChange());
        return m;
    }

    private void managed(User me, long id) throws SQLException, Refused {
        Db.Row r = db.first("SELECT user_role FROM app_user WHERE user_id = ?", id);
        db.commit();
        if (r == null || !me.role().manages(Role.valueOf(r.str("user_role")))) {
            throw new Refused(403, "You cannot change this login.");
        }
    }

    private void endSessions(long id) {
        sessions.values().removeIf(s -> s.userId == id);
    }

    private void insert(String name, String email, Role role, String password, boolean mustChange, String by) throws SQLException, Refused {
        String clean = normal(email);
        if (name.isBlank() || name.length() > 80) {
            throw new Refused(400, "Enter a name, up to 80 characters.");
        }
        if (!clean.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || clean.length() > 120) {
            throw new Refused(400, "Enter a valid email.");
        }
        checkPassword(password);
        db.ready();
        if (db.first("SELECT user_id FROM app_user WHERE email = ?", clean) != null) {
            db.commit();
            throw new Refused(400, "This email already has a login.");
        }
        db.insert("app_user", "user_id", "email", clean, "full_name", name.trim(), "user_role", role.name(), "password_hash", hash(password),
                "must_change", mustChange ? "Y" : "N", "created_by", by, "created_at", LocalDateTime.now());
        db.commit();
    }

    private void setPassword(long id, String password, boolean mustChange) throws SQLException, Refused {
        checkPassword(password);
        db.update("UPDATE app_user SET password_hash = ?, must_change = ?, failed_logins = 0, locked_until = NULL WHERE user_id = ?",
                hash(password), mustChange ? "Y" : "N", id);
        db.commit();
    }

    private static void checkPassword(String password) throws Refused {
        if (password.length() < 8 || password.length() > 128) {
            throw new Refused(400, "Password: 8 to 128 characters.");
        }
    }

    private static User user(Db.Row r) {
        return new User(r.num("user_id"), r.str("email"), r.str("full_name"), Role.valueOf(r.str("user_role")), r.yes("must_change"));
    }

    private static String normal(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------- password hashing: iterations$salt$hash

    private static String hash(String password) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        Base64.Encoder b64 = Base64.getEncoder();
        return ITERATIONS + "$" + b64.encodeToString(salt) + "$" + b64.encodeToString(derive(password, salt, ITERATIONS));
    }

    private static boolean matches(String password, String stored) {
        String[] p = stored.split("\\$");
        return MessageDigest.isEqual(derive(password, Base64.getDecoder().decode(p[1]), Integer.parseInt(p[0])), Base64.getDecoder().decode(p[2]));
    }

    private static byte[] derive(String password, byte[] salt, int iterations) {
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(password.toCharArray(), salt, iterations, 256)).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
