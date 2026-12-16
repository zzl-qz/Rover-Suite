package com.rover.gateway.bootstrap.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.rover.common.db.DatabaseConfig;
import com.rover.common.db.DatabaseType;
import org.junit.jupiter.api.Test;

class GatewayConfigStorageValidatorTest {

    @Test
    void omittedStorageDefaultsToOverlayAdjacentSqlite() {
        GatewayConfig config = new GatewayConfig();
        assertDoesNotThrow(config::validate);
        assertNull(config.toGatewayOptions().storage());
    }

    @Test
    void mysqlAndPostgresqlConfigsValidateAndBuildTypedDatabaseConfig() {
        GatewayConfig mysql = new GatewayConfig();
        mysql.gatewayProperties().getStorage().setType("mysql");
        mysql.gatewayProperties().getStorage().setUrl("jdbc:mysql://127.0.0.1:3306/rover");
        mysql.gatewayProperties().getStorage().setUsername("rover");
        mysql.gatewayProperties().getStorage().setPassword("secret");
        mysql.gatewayProperties().getStorage().setMaxPoolSize(12);
        assertDoesNotThrow(mysql::validate);

        DatabaseConfig mysqlDb = mysql.toGatewayOptions().storage();
        assertEquals(DatabaseType.MYSQL, mysqlDb.type());
        assertEquals(12, mysqlDb.maxPoolSize());

        GatewayConfig pg = new GatewayConfig();
        pg.gatewayProperties().getStorage().setType("pg");
        pg.gatewayProperties().getStorage().setUrl("jdbc:postgresql://127.0.0.1:5432/rover");
        pg.gatewayProperties().getStorage().setUsername("rover");
        assertDoesNotThrow(pg::validate);
        assertEquals(DatabaseType.POSTGRESQL, pg.toGatewayOptions().storage().type());
    }

    @Test
    void missingUrlForExternalDatabaseOrInvalidTypeFailsFast() {
        GatewayConfig missingUrl = new GatewayConfig();
        missingUrl.gatewayProperties().getStorage().setType("postgresql");
        assertThrows(IllegalStateException.class, missingUrl::validate);

        GatewayConfig invalidType = new GatewayConfig();
        invalidType.gatewayProperties().getStorage().setType("oracle");
        assertThrows(IllegalStateException.class, invalidType::validate);
    }
}
