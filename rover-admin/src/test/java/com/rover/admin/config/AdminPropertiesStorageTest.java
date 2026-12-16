package com.rover.admin.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.DatabaseType;
import org.junit.jupiter.api.Test;

class AdminPropertiesStorageTest {

    @Test
    void defaultsToSqliteUsingLegacyLogStorePath() {
        AdminProperties props = new AdminProperties();
        props.setLogStorePath("./target/test-admin/rover");

        DatabaseConfig config = props.toDatabaseConfig();
        assertEquals(DatabaseType.SQLITE, config.type());
        assertEquals("./target/test-admin/rover", config.path());
    }

    @Test
    void storageBlockSupportsMysqlAndPostgresqlAliases() {
        AdminProperties mysqlProps = new AdminProperties();
        mysqlProps.getStorage().setType("mysql");
        mysqlProps.getStorage().setUrl("jdbc:mysql://127.0.0.1:3306/rover_admin");
        mysqlProps.getStorage().setUsername("rover");
        mysqlProps.getStorage().setPassword("secret");
        mysqlProps.getStorage().setMaxPoolSize(12);

        DatabaseConfig mysql = mysqlProps.toDatabaseConfig();
        assertEquals(DatabaseType.MYSQL, mysql.type());
        assertEquals("jdbc:mysql://127.0.0.1:3306/rover_admin", mysql.effectiveJdbcUrl());
        assertEquals(12, mysql.maxPoolSize());
        assertNull(mysql.embeddedFile());

        AdminProperties pgProps = new AdminProperties();
        pgProps.getStorage().setType("pg");
        pgProps.getStorage().setUrl("jdbc:postgresql://127.0.0.1:5432/rover_admin");
        pgProps.getStorage().setUsername("rover");

        DatabaseConfig pg = pgProps.toDatabaseConfig();
        assertEquals(DatabaseType.POSTGRESQL, pg.type());
        assertEquals("jdbc:postgresql://127.0.0.1:5432/rover_admin", pg.effectiveJdbcUrl());
    }

    @Test
    void legacyH2TypeRemainsSelectable() {
        AdminProperties props = new AdminProperties();
        props.getStorage().setType("h2");
        props.getStorage().setPath("./target/test-admin/legacy");

        DatabaseConfig h2 = props.toDatabaseConfig();
        assertEquals(DatabaseType.H2, h2.type());
        assertEquals("sa", h2.username());
    }
}
