package com.rover.common.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RoverDataSourceTest {

    @TempDir
    Path tempDir;

    @Test
    void databaseTypeParsesAliasesAndJdbcUrls() {
        assertEquals(DatabaseType.SQLITE, DatabaseType.from(null));
        assertEquals(DatabaseType.SQLITE, DatabaseType.from("sqlite3"));
        assertEquals(DatabaseType.MYSQL, DatabaseType.from("mysql"));
        assertEquals(DatabaseType.POSTGRESQL, DatabaseType.from("pg"));
        assertEquals(DatabaseType.POSTGRESQL, DatabaseType.from("postgres"));
        assertEquals(DatabaseType.H2, DatabaseType.from("h2"));

        assertEquals(DatabaseType.MYSQL, DatabaseType.detectFromJdbcUrl("jdbc:mysql://127.0.0.1:3306/rover"));
        assertEquals(DatabaseType.POSTGRESQL, DatabaseType.detectFromJdbcUrl("jdbc:postgresql://127.0.0.1:5432/rover"));
        assertEquals(DatabaseType.SQLITE, DatabaseType.detectFromJdbcUrl("jdbc:sqlite:/tmp/rover.db"));
    }

    @Test
    void dialectAdaptsDdlForAllFourBackends() {
        String template = "CREATE TABLE t (id BIGINT AUTO_INCREMENT PRIMARY KEY, score DOUBLE, body CLOB)";
        assertEquals(
                "CREATE TABLE t (id INTEGER PRIMARY KEY AUTOINCREMENT, score DOUBLE PRECISION, body TEXT)",
                SqlSchemaHelper.adaptDdl(template, SqlDialect.forType(DatabaseType.SQLITE)));
        assertEquals(
                "CREATE TABLE t (id BIGINT AUTO_INCREMENT PRIMARY KEY, score DOUBLE PRECISION, body LONGTEXT)",
                SqlSchemaHelper.adaptDdl(template, SqlDialect.forType(DatabaseType.MYSQL)));
        assertEquals(
                "CREATE TABLE t (id BIGSERIAL PRIMARY KEY, score DOUBLE PRECISION, body TEXT)",
                SqlSchemaHelper.adaptDdl(template, SqlDialect.forType(DatabaseType.POSTGRESQL)));
        assertEquals(
                "CREATE TABLE t (id BIGINT AUTO_INCREMENT PRIMARY KEY, score DOUBLE PRECISION, body CLOB)",
                SqlSchemaHelper.adaptDdl(template, SqlDialect.forType(DatabaseType.H2)));
    }

    @Test
    void sqliteDataSourceSupportsWalSchemaEvolutionAndOnlineBackup() throws Exception {
        DatabaseConfig config = DatabaseConfig.sqlite(tempDir.resolve("rover"));
        assertEquals(DatabaseType.SQLITE, config.type());
        assertTrue(config.embeddedFile().getFileName().toString().endsWith(".db"));

        Path backupFile = tempDir.resolve("backup.db");
        try (RoverDataSource ds = RoverDataSource.open(config);
             Connection conn = ds.getConnection()) {
            try (Statement st = conn.createStatement()) {
                st.execute(SqlSchemaHelper.adaptDdl(
                        "CREATE TABLE IF NOT EXISTS demo (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(64), body CLOB)",
                        ds.dialect()));
            }
            SqlSchemaHelper.addColumnIfAbsent(conn, ds.dialect(), "demo", "score", "DOUBLE DEFAULT 0");
            SqlSchemaHelper.addColumnIfAbsent(conn, ds.dialect(), "demo", "score", "DOUBLE DEFAULT 0");
            SqlSchemaHelper.createIndexIfAbsent(conn, "demo", "idx_demo_name", "name");
            SqlSchemaHelper.createIndexIfAbsent(conn, "demo", "idx_demo_name", "name");

            assertTrue(SqlSchemaHelper.tableExists(conn, "demo"));
            assertTrue(SqlSchemaHelper.columnExists(conn, "demo", "score"));
            assertTrue(SqlSchemaHelper.indexExists(conn, "demo", "idx_demo_name"));

            try (Statement st = conn.createStatement()) {
                st.executeUpdate("INSERT INTO demo(name, body, score) VALUES('alice', 'payload', 9.5)");
            }
            ds.dialect().backupTo(conn, backupFile);
        }

        assertTrue(Files.exists(backupFile));
        try (Connection restored = RoverDataSource.openDirectConnection(DatabaseConfig.sqlite(backupFile));
             Statement st = restored.createStatement();
             ResultSet rs = st.executeQuery("SELECT name, score FROM demo")) {
            assertTrue(rs.next());
            assertEquals("alice", rs.getString(1));
            assertEquals(9.5, rs.getDouble(2));
        }
    }

    @Test
    void h2CompatibilityModeStillWorksEndToEnd() throws Exception {
        DatabaseConfig config = DatabaseConfig.h2(tempDir.resolve("legacy-h2"));
        assertEquals(DatabaseType.H2, config.type());
        try (RoverDataSource ds = RoverDataSource.open(config);
             Connection conn = ds.getConnection()) {
            try (Statement st = conn.createStatement()) {
                st.execute(SqlSchemaHelper.adaptDdl(
                        "CREATE TABLE IF NOT EXISTS legacy (id BIGINT AUTO_INCREMENT PRIMARY KEY, body CLOB)",
                        ds.dialect()));
                st.executeUpdate("INSERT INTO legacy(body) VALUES('ok')");
            }
            SqlSchemaHelper.addColumnIfAbsent(conn, ds.dialect(), "legacy", "tag", "VARCHAR(32)");
            assertTrue(SqlSchemaHelper.columnExists(conn, "legacy", "tag"));
        }
    }

    @Test
    void externalDatabaseConfigRequiresJdbcUrl() {
        DatabaseConfig mysql = DatabaseConfig.resolve("mysql", null,
                "jdbc:mysql://127.0.0.1:3306/rover?useSSL=false", "rover", "secret", 16);
        assertFalse(mysql.type().isEmbedded());
        assertEquals(16, mysql.maxPoolSize());
        assertEquals("jdbc:mysql://127.0.0.1:3306/rover", mysql.displayTarget());

        DatabaseConfig pg = DatabaseConfig.resolve(null, null,
                "jdbc:postgresql://127.0.0.1:5432/rover", "rover", "secret", 0);
        assertEquals(DatabaseType.POSTGRESQL, pg.type());
        assertEquals(DatabaseConfig.DEFAULT_EXTERNAL_POOL_SIZE, pg.maxPoolSize());

        assertThrows(IllegalArgumentException.class,
                () -> DatabaseConfig.resolve("postgresql", null, null, "rover", "secret", 10));
    }

    @Test
    void deriveSiblingWithSuffixPreservesExplicitEmbeddedPathAndExternalConfig() {
        Path sharedPath = tempDir.resolve("shared/routes.db");
        DatabaseConfig sqlite = DatabaseConfig.sqlite(sharedPath);
        Path fallback = tempDir.resolve("local/routes.overlay.json.state");

        DatabaseConfig stateDb = sqlite.deriveSibling(fallback, ".state");
        assertEquals(tempDir.resolve("shared/routes.state.db").toAbsolutePath(), stateDb.embeddedFile());
        assertEquals(tempDir.resolve("shared/routes.state").toAbsolutePath(),
                stateDb.embeddedBasePathOrDefault(fallback));

        DatabaseConfig isoDb = sqlite.deriveSibling(fallback, ".isolations");
        assertEquals(tempDir.resolve("shared/routes.isolations.db").toAbsolutePath(), isoDb.embeddedFile());

        DatabaseConfig pg = DatabaseConfig.postgresql("jdbc:postgresql://127.0.0.1:5432/rover", "rover", "secret");
        assertEquals(pg, pg.deriveSibling(fallback, ".state"));
        assertEquals(fallback, pg.embeddedBasePathOrDefault(fallback));
    }
}
