package io.floci.aws.services.rds.proxy;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.rds.model.DatabaseEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RdsMysqlIamLoginsTest {

    @Test
    void theIamPasswordIsStoredOnceUnderAFixedAccountAndReadBack() {
        AccountAwareStorageBackend<String> store = AccountAwareStorageBackend.inMemory("111122223333");
        RdsMysqlIamLogins logins = new RdsMysqlIamLogins(store);

        String password = logins.password();

        assertTrue(password.matches("[0-9a-f]{64}"), password);
        assertEquals(password, logins.password());
        assertEquals(Optional.of(password),
                store.getForAccount(RdsMysqlIamLogins.STORE_ACCOUNT, RdsMysqlIamLogins.STORE_KEY),
                "the configurable default account does not hold it");
        assertEquals(password, new RdsMysqlIamLogins(store).password(), "a restart reads the same password back");
        assertNotEquals(password, RdsMysqlIamLogins.inMemory().password(), "another store, another password");
    }

    @Test
    void aResetOfTheStoreDoesNotChangeThePasswordDatabasesMayHold() {
        AccountAwareStorageBackend<String> store = AccountAwareStorageBackend.inMemory("111122223333");
        RdsMysqlIamLogins logins = new RdsMysqlIamLogins(store);
        String password = logins.password();

        store.clear();

        assertEquals(password, logins.password());
        assertEquals(Optional.of(password),
                store.getForAccount(RdsMysqlIamLogins.STORE_ACCOUNT, RdsMysqlIamLogins.STORE_KEY),
                "a restart after the reset must still find it");
    }

    @Test
    void theHashIsWhatMysqlNativePasswordStores() {
        // MySQL 5.7: SELECT PASSWORD('password')
        assertEquals("*2470C0C06DEE42FD1618BB99005ADCA2EC9D1E19", RdsMysqlIamLogins.nativePasswordHash("password"));
        assertEquals("*0000000000000000000000000000000000000000", RdsMysqlIamLogins.NO_MATCHING_PASSWORD_HASH);
    }

    @ParameterizedTest
    @EnumSource(value = DatabaseEngine.class, names = {"MYSQL", "MARIADB"})
    void onlyAccountsStillHoldingTheHashAnIamUserIsCreatedWithGetThePasswordInOneStatement(DatabaseEngine engine)
            throws Exception {
        RdsMysqlIamLogins logins = RdsMysqlIamLogins.inMemory();
        Connection master = mock(Connection.class);
        PreparedStatement update = mock(PreparedStatement.class);
        Statement flush = mock(Statement.class);
        String settle = engine == DatabaseEngine.MARIADB
                ? RdsMysqlIamLogins.MARIADB_SETTLE : RdsMysqlIamLogins.MYSQL_SETTLE;
        when(master.prepareStatement(settle)).thenReturn(update);
        when(update.executeUpdate()).thenReturn(2);
        when(master.createStatement()).thenReturn(flush);

        assertTrue(logins.settle(master, engine, "app"));

        verify(update).setString(1, RdsMysqlIamLogins.nativePasswordHash(logins.password()));
        verify(update).setString(2, "app");
        verify(update).setString(3, RdsMysqlIamLogins.NO_MATCHING_PASSWORD_HASH);
        verify(flush).execute("FLUSH PRIVILEGES");
        verify(master, never()).prepareStatement(RdsMysqlIamLogins.SETTLED);
    }

    @Test
    void theMariadbStatementChangesOnlyTheNativePasswordOfTheAccount() {
        assertTrue(RdsMysqlIamLogins.MARIADB_SETTLE.contains("JSON_SET(Priv, '$.authentication_string', ?)"),
                RdsMysqlIamLogins.MARIADB_SETTLE);
        assertTrue(RdsMysqlIamLogins.MARIADB_SETTLE.contains("JSON_VALUE(Priv, '$.authentication_string') = ?"),
                "only while the account still has the hash an IAM user is created with");
        assertTrue(RdsMysqlIamLogins.MYSQL_SETTLE.endsWith("AND authentication_string = ?"),
                RdsMysqlIamLogins.MYSQL_SETTLE);
    }

    @Test
    void aUserAnotherLoginAlreadyGaveThePasswordIsSettledAndTheGrantTablesReloaded() throws Exception {
        RdsMysqlIamLogins logins = RdsMysqlIamLogins.inMemory();
        Connection master = mock(Connection.class);
        PreparedStatement settled = settledQuery(master, true);
        Statement flush = mock(Statement.class);
        when(master.prepareStatement(RdsMysqlIamLogins.MYSQL_SETTLE)).thenReturn(mock(PreparedStatement.class));
        when(master.createStatement()).thenReturn(flush);

        assertTrue(logins.settle(master, DatabaseEngine.MYSQL, "app"),
                "the login that lost the race to settle the user tries again");

        verify(settled).setString(1, "app");
        verify(settled).setString(2, RdsMysqlIamLogins.nativePasswordHash(logins.password()));
        // The settle that changed the row may have lost its connection before it reloaded the grant tables.
        verify(flush).execute("FLUSH PRIVILEGES");
    }

    @Test
    void aUserWithNoAccountHoldingEitherHashIsLeftAlone() throws Exception {
        Connection master = mock(Connection.class);
        settledQuery(master, false);
        when(master.prepareStatement(RdsMysqlIamLogins.MYSQL_SETTLE)).thenReturn(mock(PreparedStatement.class));

        assertFalse(RdsMysqlIamLogins.inMemory().settle(master, DatabaseEngine.MYSQL, "reporting"));

        verify(master, never()).createStatement();
    }

    /** Answers the query for an account of the user with the IAM password's hash on {@code master}. */
    private static PreparedStatement settledQuery(Connection master, boolean found) throws Exception {
        PreparedStatement query = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        when(master.prepareStatement(RdsMysqlIamLogins.SETTLED)).thenReturn(query);
        when(query.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(found);
        return query;
    }
}
