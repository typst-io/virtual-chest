package dev.entree.vchest;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationInfo;
import org.jetbrains.annotations.Nullable;
import org.sqlite.JDBC;
import org.sqlite.SQLiteConfig;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

public class JDBCUtils {
    /** SQLite allows only one writer, so more connections would only wait for each other. */
    public static final int SQLITE_POOL_SIZE = 1;
    public static final int MYSQL_POOL_SIZE = 4;

    private static final Logger LOGGER = Logger.getLogger("VirtualChest");
    private static final List<String> DATA_TABLES = List.of("player", "chest", "slot");

    public static File getSqliteFile(JDBCContext ctx) {
        return new File(ctx.getDir(), ctx.getDbName() + ".db").getAbsoluteFile();
    }

    public static HikariDataSource getDataSource(JDBCContext ctx) {
        HikariConfig hikariConfig = new HikariConfig();
        if (ctx.getDir() != null) {
            File file = getSqliteFile(ctx);
            try {
                Files.createDirectories(file.toPath().getParent());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            hikariConfig.setJdbcUrl("jdbc:sqlite:" + file.getPath());
            hikariConfig.setMaximumPoolSize(SQLITE_POOL_SIZE);
            hikariConfig.addDataSourceProperty("transaction_mode", "IMMEDIATE");
            hikariConfig.addDataSourceProperty("foreign_keys", "true");
            hikariConfig.addDataSourceProperty("busy_timeout", "5000");
        } else {
            String host = ctx.getHost();
            if (host.contains(":") && !host.startsWith("[")) {
                host = "[" + host + "]"; // IPv6
            }
            hikariConfig.setJdbcUrl(String.format(
                    "jdbc:%s://%s:%s/%s?createDatabaseIfNotExist=true&useSSL=false&allowPublicKeyRetrieval=true"
                            + "&useAffectedRows=true&connectTimeout=10000&socketTimeout=30000",
                    ctx.getProtocol(), host, ctx.getPort(),
                    URLEncoder.encode(ctx.getDbName(), StandardCharsets.UTF_8)));
            hikariConfig.setUsername(ctx.getUsername());
            hikariConfig.setPassword(ctx.getPassword());
            hikariConfig.setMaximumPoolSize(MYSQL_POOL_SIZE);
        }
        return new HikariDataSource(hikariConfig);
    }

    public static void initDatabase(HikariDataSource dataSource, @Nullable ClassLoader loader, String protocol) {
        Thread thread = Thread.currentThread();
        ClassLoader prevLoader = thread.getContextClassLoader();
        if (loader != null) {
            thread.setContextClassLoader(loader);
        }
        try {
            Flyway flyway = Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration/" + protocol)
                    .baselineOnMigrate(true)             // 기존 DB에 스키마 히스토리 없을 때 베이스라인 허용
                    .baselineVersion(findBaselineVersion(dataSource))
                    .outOfOrder(false)                   // 버전 역전 허용 여부
                    .cleanDisabled(true)                 // 운영에서는 clean 금지 권장
                    .validateMigrationNaming(true)
                    .load();
            try {
                flyway.migrate();
            } catch (FlywayException e) {
                logFailedMigration(flyway, e);
                throw e;
            }
        } finally {
            thread.setContextClassLoader(prevLoader);
        }
    }

    /** Finds the last migration that is already part of the schema. Only used if there is no Flyway history. */
    private static String findBaselineVersion(HikariDataSource dataSource) {
        try (Connection connection = dataSource.getConnection()) {
            if (!hasTable(connection, "chest")) return "0";
            if (hasColumn(connection, "chest", "chest_lease_id")) return "3";
            if (hasColumn(connection, "chest", "chest_expires_at")) return "2";
            return "1";
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to inspect the database schema", e);
        }
    }

    private static boolean hasTable(Connection connection, String table) throws SQLException {
        DatabaseMetaData metaData = connection.getMetaData();
        try (ResultSet rows = metaData.getTables(connection.getCatalog(), null, table, new String[]{"TABLE"})) {
            return rows.next();
        }
    }

    private static boolean hasColumn(Connection connection, String table, String column) throws SQLException {
        DatabaseMetaData metaData = connection.getMetaData();
        try (ResultSet rows = metaData.getColumns(connection.getCatalog(), null, table, null)) {
            while (rows.next()) {
                if (column.equalsIgnoreCase(rows.getString("COLUMN_NAME"))) return true;
            }
            return false;
        }
    }

    /** A failed migration stays in the history if the DDL cannot be rolled back, and then blocks every start. */
    private static void logFailedMigration(Flyway flyway, FlywayException cause) {
        try {
            for (MigrationInfo info : flyway.info().all()) {
                if (info.getState().isFailed()) {
                    LOGGER.severe("The database migration V" + info.getVersion() + " (" + info.getDescription()
                            + ") has failed. Fix the cause, run 'flyway repair' on this database,"
                            + " and then start the server again.");
                }
            }
        } catch (RuntimeException e) {
            cause.addSuppressed(e);
        }
    }

    /**
     * Moves the database that older versions created in the working directory, under the URL-encoded path of
     * {@code target}, to {@code target}. Throws instead of letting the server start with an empty database.
     */
    public static void migrateLegacySqlite(Path workingDir, File target) {
        Path targetPath = target.getAbsoluteFile().toPath();
        String legacyName = URLEncoder.encode(target.getAbsolutePath(), StandardCharsets.UTF_8);
        Path legacy = workingDir.resolve(legacyName);
        try {
            boolean hasLegacy = Files.isRegularFile(legacy) && Files.size(legacy) > 0;
            if (Files.exists(targetPath)) {
                if (!hasLegacy) return;
                if (Files.size(targetPath) == 0 || !hasPlayerTable(targetPath)) {
                    throw new IllegalStateException("The database " + targetPath + " has no data, but the old database "
                            + legacy + " does. Remove the former to use the old data, or move the latter away.");
                }
                if (!hasRows(targetPath, false) && hasRows(legacy, true)) {
                    throw new IllegalStateException("The database " + targetPath + " is empty, but the old database "
                            + legacy + " has data. Neither was changed. Move the former away to use the old data,"
                            + " or move the latter away to keep the empty database, and then start the server again.");
                }
                LOGGER.warning("Using the database " + targetPath + ". The old database " + legacy
                        + " is ignored; move it away if it is no longer needed.");
                return;
            }
            if (hasLegacy) {
                copyLegacySqlite(legacy, targetPath);
                backUpLegacySqlite(legacy);
                LOGGER.info("Moved the database " + legacy + " to " + targetPath);
                return;
            }
            Path relocated = findRelocatedSqlite(workingDir, target.getName());
            if (relocated != null) {
                throw new IllegalStateException("Found the database " + relocated + " of another server directory."
                        + " Move it to " + targetPath + " to use it, or move it away to start with a new database.");
            }
        } catch (IOException | SQLException e) {
            throw new IllegalStateException("Failed to check the old database " + legacy + " or to move it to "
                    + targetPath + ". The old database was kept. Fix the cause and start the server again."
                    + " If " + targetPath + " exists but is empty, move it away to use the old data.", e);
        }
    }

    private static @Nullable Path findRelocatedSqlite(Path workingDir, String fileName) throws IOException {
        String encodedName = URLEncoder.encode(fileName, StandardCharsets.UTF_8);
        try (Stream<Path> files = Files.list(workingDir)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                String name = file.getFileName().toString();
                boolean isEncodedPath = name.endsWith("%2F" + encodedName) || name.endsWith("%5C" + encodedName);
                if (isEncodedPath && Files.isRegularFile(file) && Files.size(file) > 0) return file;
            }
            return null;
        }
    }

    private static void copyLegacySqlite(Path legacy, Path target) throws IOException, SQLException {
        Files.createDirectories(target.getParent());
        Path temp = target.resolveSibling(target.getFileName() + ".migrating");
        Files.deleteIfExists(temp);

        // Opening the file under its original name lets SQLite apply what is left in its journal or WAL.
        Map<String, Long> expected;
        try (Connection connection = openSqlite(legacy); Statement statement = connection.createStatement()) {
            expected = countRows(connection);
            statement.execute("VACUUM INTO '" + temp.toString().replace("'", "''") + "'");
        }
        try (Connection connection = openSqlite(temp); Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery("PRAGMA integrity_check")) {
                String result = rows.next() ? rows.getString(1) : null;
                if (!"ok".equalsIgnoreCase(result)) {
                    throw new SQLException("The copied database is damaged: " + result);
                }
            }
            Map<String, Long> actual = countRows(connection);
            if (!expected.equals(actual)) {
                throw new SQLException("The copied database has the rows " + actual + " instead of " + expected);
            }
        }
        Files.move(temp, target);
    }

    private static void backUpLegacySqlite(Path legacy) {
        Path backup = legacy.resolveSibling(legacy.getFileName() + ".migrated");
        try {
            Files.move(legacy, backup);
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "The old database " + legacy + " was copied but could not be renamed to " + backup, e);
        }
    }

    private static Connection openSqlite(Path file) throws SQLException {
        return JDBC.createConnection("jdbc:sqlite:" + file.toAbsolutePath(), new Properties());
    }

    private static boolean hasPlayerTable(Path file) throws SQLException {
        try (Connection connection = openSqlite(file)) {
            return hasTable(connection, "player");
        }
    }

    /** With {@code readOnly}, SQLite does not even write back what is left in the journal or WAL of {@code file}. */
    private static boolean hasRows(Path file, boolean readOnly) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(readOnly);
        try (Connection connection = JDBC.createConnection("jdbc:sqlite:" + file.toAbsolutePath(), config.toProperties())) {
            return countRows(connection).values().stream().anyMatch(count -> count > 0);
        }
    }

    /** Tables that do not exist are left out. */
    private static Map<String, Long> countRows(Connection connection) throws SQLException {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : DATA_TABLES) {
            if (!hasTable(connection, table)) continue;
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                rows.next();
                counts.put(table, rows.getLong(1));
            }
        }
        return counts;
    }
}
