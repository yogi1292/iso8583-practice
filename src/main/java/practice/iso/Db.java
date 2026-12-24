package practice.iso;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Database access for the Mastercard-style flow.
 *
 * Settings come from config/db.properties (Oracle). Without that file it falls
 * back to a local H2 database in the data folder, so the project runs for
 * anyone who clones it.
 */
final class Db implements AutoCloseable {

    static final Path CONFIG = Path.of("config", "db.properties");
    private static final String H2_URL = "jdbc:h2:./data/practice;MODE=Oracle;AUTO_SERVER=TRUE";

    /** Child tables first, so they can be dropped in this order. */
    private static final List<String> TABLES = List.of("card_chip", "app_user", "test_check", "test_run", "saf_queue", "auth_hold", "auth_txn", "network_txn", "card_limit",
            "card", "account", "customer", "response_code", "stip_rule", "fee_rule", "bin_range", "fx_rate", "currency");

    private final String url;
    private final String user;
    private final String password;
    private Connection connection;

    private Db(String url, String user, String password) throws SQLException {
        this.url = url;
        this.user = user;
        this.password = password;
        connect();
    }

    private void connect() throws SQLException {
        DriverManager.setLoginTimeout(10);
        connection = DriverManager.getConnection(url, user, password);
        connection.setAutoCommit(false);
    }

    /** Reconnects when the connection was lost. Call it before starting a new piece of work, never in the middle. */
    void ready() throws SQLException {
        if (!connection.isValid(3)) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // already broken
            }
            connect();
        }
    }

    static Db open() throws SQLException, IOException {
        if (!Files.exists(CONFIG)) {
            return open(H2_URL, "sa", "");
        }
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(CONFIG, StandardCharsets.UTF_8)) {
            p.load(r);
        }
        String password = p.getProperty("db.password", "");
        if (password.isEmpty() || "CHANGE_ME".equals(password)) {
            throw new SQLException("Set db.password in " + CONFIG + " first");
        }
        return open(p.getProperty("db.url"), p.getProperty("db.user"), password);
    }

    static Db open(String url, String user, String password) throws SQLException {
        return new Db(url, user, password);
    }

    String description() throws SQLException {
        return connection.getMetaData().getDatabaseProductName() + " (" + url + ")";
    }

    /** One result row, keyed by lower-case column name. */
    static final class Row {
        private final Map<String, Object> values = new LinkedHashMap<>();

        String str(String column) {
            Object v = values.get(column);
            return v == null ? null : v.toString().trim();
        }

        long num(String column) {
            return ((Number) values.get(column)).longValue();
        }

        BigDecimal dec(String column) {
            Object v = values.get(column);
            return v == null ? BigDecimal.ZERO : new BigDecimal(v.toString());
        }

        /** An amount column as minor units (paise, cents). */
        long minor(String column) {
            return dec(column).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
        }

        boolean yes(String column) {
            return "Y".equals(str(column));
        }
    }

    List<Row> query(String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<Row> rows = new ArrayList<>();
                int n = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    Row row = new Row();
                    for (int i = 1; i <= n; i++) {
                        row.values.put(rs.getMetaData().getColumnLabel(i).toLowerCase(), rs.getObject(i));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    /** The first row, or null when there is none. */
    Row first(String sql, Object... args) throws SQLException {
        List<Row> rows = query(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    int update(String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        }
    }

    /** Inserts a row from column/value pairs and returns the generated key in keyColumn (or 0 when keyColumn is null). */
    long insert(String table, String keyColumn, Object... columnsAndValues) throws SQLException {
        StringBuilder columns = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        Object[] args = new Object[columnsAndValues.length / 2];
        for (int i = 0; i < args.length; i++) {
            columns.append(i == 0 ? "" : ", ").append(columnsAndValues[2 * i]);
            marks.append(i == 0 ? "?" : ", ?");
            args[i] = columnsAndValues[2 * i + 1];
        }
        String sql = "INSERT INTO " + table + " (" + columns + ") VALUES (" + marks + ")";
        if (keyColumn == null) {
            update(sql, args);
            return 0;
        }
        try (PreparedStatement ps = connection.prepareStatement(sql, new String[] {keyColumn.toUpperCase()})) {
            bind(ps, args);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    private static void bind(PreparedStatement ps, Object[] args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            if (a == null) {
                ps.setNull(i + 1, java.sql.Types.VARCHAR);
            } else if (a instanceof LocalDateTime t) {
                ps.setTimestamp(i + 1, java.sql.Timestamp.valueOf(t));
            } else if (a instanceof LocalDate d) {
                ps.setDate(i + 1, java.sql.Date.valueOf(d));
            } else {
                ps.setObject(i + 1, a);
            }
        }
    }

    /** Minor units (paise, cents) to the 2-decimal amount stored in the database. */
    static BigDecimal amount(long minor) {
        return BigDecimal.valueOf(minor, 2);
    }

    void commit() throws SQLException {
        connection.commit();
    }

    void rollback() {
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // the connection is already gone
        }
    }

    boolean hasTables() throws SQLException {
        return hasTable("card");
    }

    /** Only for startup: when the table is missing, uncommitted work is rolled back. */
    boolean hasTable(String table) throws SQLException {
        try {
            query("SELECT COUNT(*) AS n FROM " + table);
            return true;
        } catch (SQLException e) {
            // ORA-00942 on Oracle, 42S02/42S04 on H2: table does not exist
            if (e.getErrorCode() == 942 || (e.getSQLState() != null && e.getSQLState().startsWith("42S"))) {
                rollback();
                return false;
            }
            throw e;
        }
    }

    /** Runs a script from the classpath. Statements end with ";" at the end of a line; "--" starts a comment line. */
    void runScript(String resource) throws SQLException, IOException {
        String sql;
        try (InputStream in = Db.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("Script not found: " + resource);
            }
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder current = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (line.isBlank() || line.trim().startsWith("--")) {
                continue;
            }
            current.append(line).append('\n');
            if (line.trim().endsWith(";")) {
                String statement = current.substring(0, current.lastIndexOf(";"));
                try (Statement st = connection.createStatement()) {
                    st.execute(statement);
                } catch (SQLException e) {
                    throw new SQLException(e.getMessage().trim() + "\nin statement:\n" + statement, e.getSQLState(), e.getErrorCode(), e);
                }
                current.setLength(0);
            }
        }
        commit();
    }

    /** Drops only the tables this project creates. */
    int dropTables() throws SQLException {
        int dropped = 0;
        for (String table : TABLES) {
            try (Statement st = connection.createStatement()) {
                st.execute("DROP TABLE " + table);
                dropped++;
            } catch (SQLException e) {
                if (e.getErrorCode() != 942 && !(e.getSQLState() != null && e.getSQLState().startsWith("42S"))) {
                    throw e;
                }
            }
        }
        commit();
        return dropped;
    }

    @Override
    public void close() throws SQLException {
        connection.close();
    }
}
