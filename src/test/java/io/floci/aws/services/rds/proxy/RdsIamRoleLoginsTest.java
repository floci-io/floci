package io.floci.aws.services.rds.proxy;

import io.floci.aws.core.common.BackendAuthenticator;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RdsIamRoleLoginsTest {

    private static final String BACKEND = "arn:aws:rds:us-east-1:000000000000:db:db1";
    private static final String OWN = "SCRAM-SHA-256$4096:c2FsdA==$c3RvcmVk:c2VydmVy";
    private static final String EXPIRED = "2001-01-01 00:00:00+00";

    private final RdsIamRoleLogins logins = new RdsIamRoleLogins();

    @Test
    void lendsARandomPasswordAsAScramVerifierAndPutsTheRolesOwnBack() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);

        PostgresProtocolHandler.RoleLogin login = lend(server, "approle", "100", false);

        assertEquals(32, login.password().length());
        assertTrue(role.password.startsWith("SCRAM-SHA-256$4096:"), role.password);
        String salt = role.password.substring("SCRAM-SHA-256$4096:".length(), role.password.indexOf('$', 19));
        assertEquals(BackendAuthenticator.scramVerifier(login.password(), Base64.getDecoder().decode(salt), 4096),
                role.password, "PostgreSQL gets the verifier, never the password");
        assertEquals(List.of(lockRole("100"), "ALTER ROLE \"approle\" WITH PASSWORD E'" + role.password + "'; COMMIT"),
                server.statements);

        login.release().run();
        login.release().run();

        assertEquals(OWN, role.password);
        assertEquals(List.of(lockRole("100"), "ALTER ROLE \"approle\" WITH PASSWORD E'" + OWN + "'; COMMIT"),
                server.statements.subList(2, server.statements.size()), "put back once");
    }

    @Test
    void aRoleWithoutAPasswordHasNoneAgainAfterward() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", null);

        lend(server, "approle", "100", false).release().run();

        assertNull(role.password);
        assertEquals("ALTER ROLE \"approle\" WITH PASSWORD NULL; COMMIT", server.statements.getLast());
    }

    @Test
    void loginsOfOneRoleAtTheSameTimeShareTheLentPassword() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);

        PostgresProtocolHandler.RoleLogin first = lend(server, "approle", "100", false);
        PostgresProtocolHandler.RoleLogin second = lend(server, "approle", "100", false);

        assertEquals(first.password(), second.password());
        assertEquals(2, server.statements.size(), "the second login lends nothing");
        first.release().run();
        assertNotEquals(OWN, role.password, "the second login is still in flight");
        assertEquals(2, server.statements.size());
        second.release().run();
        assertEquals(OWN, role.password);
    }

    @Test
    void aPasswordLimitIsLiftedForTheLoginAndPutBack() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);
        role.validUntil = EXPIRED;

        PostgresProtocolHandler.RoleLogin login = lend(server, "approle", "100", false);

        assertEquals("infinity", role.validUntil, "a token login does not depend on the password's VALID UNTIL");
        assertTrue(server.statements.getLast().endsWith("' VALID UNTIL E'infinity'; COMMIT"));
        login.release().run();
        assertEquals(EXPIRED, role.validUntil);
        assertEquals("ALTER ROLE \"approle\" WITH PASSWORD E'" + OWN + "' VALID UNTIL E'" + EXPIRED + "'; COMMIT",
                server.statements.getLast());

        role.validUntil = "infinity";
        lend(server, "approle", "100", false).release().run();
        assertFalse(server.statements.stream().skip(4).anyMatch(sql -> sql.contains("VALID UNTIL")),
                "no limit, nothing to lift");
    }

    @Test
    void aLogicalReplicationLoginLendsReplicationOnlyToARoleWithoutIt() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);

        PostgresProtocolHandler.RoleLogin login = lend(server, "approle", "100", true);

        assertTrue(role.replication);
        assertTrue(server.statements.getLast().endsWith("' REPLICATION; COMMIT"));
        login.release().run();
        assertFalse(role.replication);
        assertEquals("ALTER ROLE \"approle\" WITH PASSWORD E'" + OWN + "' NOREPLICATION; COMMIT",
                server.statements.getLast());

        Role replicating = server.role("200", "replicator", OWN);
        replicating.replication = true;
        lend(server, "replicator", "200", true).release().run();
        assertTrue(replicating.replication);
        assertFalse(server.statements.stream().anyMatch(sql -> sql.startsWith("ALTER ROLE \"replicator\"")
                && sql.contains("REPLICATION")), "an attribute the role has of its own is left alone");
    }

    @Test
    void replicationIsTakenBackAfterTheLastReplicationLoginWhileThePasswordStaysLent() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);

        PostgresProtocolHandler.RoleLogin ordinary = lend(server, "approle", "100", false);
        String lent = role.password;
        PostgresProtocolHandler.RoleLogin replication = lend(server, "approle", "100", true);

        assertEquals("ALTER ROLE \"approle\" WITH REPLICATION; COMMIT", server.statements.getLast());
        assertEquals(ordinary.password(), replication.password());
        replication.release().run();
        assertEquals("ALTER ROLE \"approle\" WITH NOREPLICATION; COMMIT", server.statements.getLast());
        assertEquals(lent, role.password, "the ordinary login is still in flight");
        ordinary.release().run();
        assertEquals(OWN, role.password);
        assertFalse(role.replication);
    }

    @Test
    void aPasswordOrLimitSetWhileTheLoginWasInFlightIsKept() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);
        role.validUntil = EXPIRED;
        PostgresProtocolHandler.RoleLogin login = lend(server, "approle", "100", false);

        role.password = "SCRAM-SHA-256$4096:bmV3$bmV3:bmV3";
        login.release().run();

        assertEquals("SCRAM-SHA-256$4096:bmV3$bmV3:bmV3", role.password);
        assertEquals(EXPIRED, role.validUntil, "the lifted limit is the proxy's, and goes back");

        login = lend(server, "approle", "100", false);
        role.validUntil = "2099-01-01 00:00:00+00";
        login.release().run();
        assertEquals("2099-01-01 00:00:00+00", role.validUntil);
        assertEquals("SCRAM-SHA-256$4096:bmV3$bmV3:bmV3", role.password,
                "the next login took the password set in the meantime as the role's own");
    }

    @Test
    void aRoleRenamedWhileTheLoginWasInFlightIsPutBackUnderItsNewName() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);
        PostgresProtocolHandler.RoleLogin login = lend(server, "approle", "100", true);

        role.name = "renamed";
        login.release().run();

        assertEquals(OWN, role.password);
        assertFalse(role.replication);
        assertEquals("ALTER ROLE \"renamed\" WITH PASSWORD E'" + OWN + "' NOREPLICATION; COMMIT",
                server.statements.getLast());
    }

    @Test
    void aRoleDroppedAndCreatedAgainUnderItsNameIsNeverTouched() throws Exception {
        FakeServer server = new FakeServer();
        server.role("100", "approle", OWN);
        PostgresProtocolHandler.RoleLogin login = lend(server, "approle", "100", true);

        server.roles.remove("100");
        Role replacement = server.role("200", "approle", "SCRAM-SHA-256$4096:cmVwbA==$cg==:cg==");
        replacement.replication = true;
        login.release().run();

        assertEquals("SCRAM-SHA-256$4096:cmVwbA==$cg==:cg==", replacement.password);
        assertTrue(replacement.replication);
        assertEquals(List.of(lockRole("100"), "COMMIT"), server.statements.subList(2, server.statements.size()));
    }

    @Test
    void aFailedPutBackIsSettledByTheRolesNextLogin() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);
        role.validUntil = EXPIRED;
        server.failing = sql -> sql.contains("NOREPLICATION");
        lend(server, "approle", "100", true).release().run();

        assertEquals("ROLLBACK", server.statements.getLast());
        assertTrue(role.replication);
        assertNotEquals(OWN, role.password);

        server.failing = sql -> false;
        lend(server, "approle", "100", false).release().run();

        assertEquals(OWN, role.password, "the password still lent is not mistaken for the role's own");
        assertEquals(EXPIRED, role.validUntil);
        assertFalse(role.replication, "the next release takes REPLICATION back");
    }

    @Test
    void aPasswordSetAfterAFailedPutBackIsTheRolesOwn() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);
        server.failing = sql -> sql.contains("PASSWORD E'" + OWN + "'");
        lend(server, "approle", "100", false).release().run();
        server.failing = sql -> false;

        role.password = "SCRAM-SHA-256$4096:bmV3$bmV3:bmV3";
        lend(server, "approle", "100", false).release().run();

        assertEquals("SCRAM-SHA-256$4096:bmV3$bmV3:bmV3", role.password,
                "neither a new password nor another backend's role is given an old one");
    }

    @Test
    void aLimitSetAfterAFailedPutBackIsTheRolesOwn() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);
        role.validUntil = EXPIRED;
        server.failing = sql -> sql.contains("PASSWORD E'" + OWN + "'");
        lend(server, "approle", "100", false).release().run();
        server.failing = sql -> false;

        role.validUntil = "2099-01-01 00:00:00+00";
        lend(server, "approle", "100", false).release().run();

        assertEquals("2099-01-01 00:00:00+00", role.validUntil, "a limit set while the password was still lent is kept");
        assertEquals(OWN, role.password);
    }

    @Test
    void aLoanThatFailsAfterAFailedPutBackLeavesTheRolesOwnPasswordToPutBack() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);
        role.validUntil = EXPIRED;
        server.failing = sql -> sql.contains("PASSWORD E'" + OWN + "'");
        lend(server, "approle", "100", false).release().run();
        String stillLent = role.password;

        server.failing = sql -> sql.startsWith("ALTER ROLE");
        assertThrows(SQLException.class, () -> lend(server, "approle", "100", false));
        assertEquals(stillLent, role.password);
        server.failing = sql -> false;
        lend(server, "approle", "100", false).release().run();

        assertEquals(OWN, role.password, "the password lent first is not mistaken for the role's own");
        assertEquals(EXPIRED, role.validUntil);
    }

    @Test
    void aLoanWhoseReplyIsLostCountsAsWritten() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);
        server.failing = sql -> sql.contains("PASSWORD E'" + OWN + "'");
        lend(server, "approle", "100", false).release().run();
        String stillLent = role.password;
        server.failing = sql -> false;

        server.replyLost = sql -> sql.startsWith("ALTER ROLE");
        assertThrows(SQLException.class, () -> lend(server, "approle", "100", false));
        assertNotEquals(stillLent, role.password, "the write went through");
        server.replyLost = sql -> false;
        lend(server, "approle", "100", false).release().run();

        assertEquals(OWN, role.password);
    }

    @Test
    void aFailedLoanIsRolledBackAndTheNextOneStartsFromTheRoleAsItIs() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("100", "approle", OWN);
        server.failing = sql -> sql.startsWith("ALTER ROLE");

        SQLException failure = assertThrows(SQLException.class, () -> lend(server, "approle", "100", true));

        assertEquals("XX000", failure.getSQLState());
        assertEquals("ROLLBACK", server.statements.getLast());
        assertEquals(OWN, role.password);
        server.failing = sql -> false;
        lend(server, "approle", "100", false).release().run();
        assertEquals(OWN, role.password);
        assertFalse(role.replication);
    }

    @Test
    void aRoleThatNoLongerExistsIsRefused() {
        FakeServer server = new FakeServer();

        SQLException refusal = assertThrows(SQLException.class, () -> lend(server, "approle", "100", false));

        assertEquals("28000", refusal.getSQLState());
        assertEquals(List.of(lockRole("100"), "ROLLBACK"), server.statements);
    }

    @Test
    void predefinedRolesAndMalformedOidsAreRefusedWithoutSql() {
        FakeServer server = new FakeServer();

        assertEquals("28000", assertThrows(SQLException.class,
                () -> lend(server, "pg_monitor", "3373", false)).getSQLState());
        assertEquals("28000", assertThrows(SQLException.class,
                () -> lend(server, "approle", "100'::oid; DROP ROLE x; --", false)).getSQLState());
        assertEquals("28000", assertThrows(SQLException.class,
                () -> lend(server, "approle", null, false)).getSQLState());
        assertTrue(server.statements.isEmpty());
    }

    @Test
    void eachBackendKeepsItsOwnLoans() throws Exception {
        FakeServer first = new FakeServer();
        FakeServer second = new FakeServer();
        Role firstRole = first.role("100", "approle", OWN);
        Role secondRole = second.role("100", "approle", null);

        PostgresProtocolHandler.RoleLogin one = logins.forBackend(BACKEND).lend("approle", "100", false, first);
        PostgresProtocolHandler.RoleLogin other = logins.forBackend(BACKEND + "-2")
                .lend("approle", "100", false, second);

        assertNotEquals(one.password(), other.password());
        other.release().run();
        one.release().run();
        assertEquals(OWN, firstRole.password);
        assertNull(secondRole.password);
    }

    @Test
    void theRoleIsFoundByOidAndItsNameQuoted() throws Exception {
        FakeServer server = new FakeServer();
        Role role = server.role("16384", "we\"ird", OWN);

        lend(server, "we\"ird", "16384", false).release().run();

        assertEquals("BEGIN; SET LOCAL log_statement = 'none'; SET LOCAL log_min_duration_statement = -1; "
                + "SET LOCAL log_min_error_statement = 'panic'; SET LOCAL track_activities = off; "
                + "SET LOCAL pg_stat_statements.track = 'none'; LOCK TABLE pg_catalog.pg_authid IN SHARE ROW "
                + "EXCLUSIVE MODE; SELECT rolname, rolpassword, rolvaliduntil::pg_catalog.text, "
                + "rolsuper OR rolreplication FROM pg_catalog.pg_authid "
                + "WHERE oid OPERATOR(pg_catalog.=) '16384'::pg_catalog.oid", server.statements.getFirst(),
                "nothing the transaction runs after this is logged, shown in pg_stat_activity or counted");
        assertEquals("ALTER ROLE \"we\"\"ird\" WITH PASSWORD E'" + OWN + "'; COMMIT", server.statements.getLast());
        assertEquals(OWN, role.password);
    }

    private PostgresProtocolHandler.RoleLogin lend(FakeServer server, String role, String oid, boolean replication)
            throws SQLException {
        return logins.forBackend(BACKEND).lend(role, oid, replication, server);
    }

    private static String lockRole(String oid) {
        return "BEGIN; SET LOCAL log_statement = 'none'; SET LOCAL log_min_duration_statement = -1; "
                + "SET LOCAL log_min_error_statement = 'panic'; SET LOCAL track_activities = off; "
                + "SET LOCAL pg_stat_statements.track = 'none'; "
                + "LOCK TABLE pg_catalog.pg_authid IN SHARE ROW EXCLUSIVE MODE; SELECT rolname, rolpassword, "
                + "rolvaliduntil::pg_catalog.text, rolsuper OR rolreplication FROM pg_catalog.pg_authid "
                + "WHERE oid OPERATOR(pg_catalog.=) '" + oid + "'::pg_catalog.oid";
    }

    private static final class Role {
        private String name;
        private String password;
        private String validUntil;
        private boolean replication;

        private Role(String name, String password) {
            this.name = name;
            this.password = password;
        }
    }

    /**
     * pg_authid as the superuser session sees it, by OID: answers the locked read, applies an ALTER ROLE that
     * commits, and records every statement. A failing statement changes nothing and leaves the transaction open
     * for the ROLLBACK the caller must send; one whose reply is lost is applied and then fails as a broken
     * connection does.
     */
    private static final class FakeServer implements PostgresProtocolHandler.SuperuserSql {
        private static final Pattern ALTER = Pattern.compile("ALTER ROLE \"((?:[^\"]|\"\")*)\" WITH(.*); COMMIT");
        private static final Pattern OPTION = Pattern.compile(
                " (PASSWORD E'([^']*)'|PASSWORD NULL|VALID UNTIL E'([^']*)'|REPLICATION|NOREPLICATION)");

        private final List<String> statements = new ArrayList<>();
        private final Map<String, Role> roles = new LinkedHashMap<>();
        private boolean inTransaction;
        private Predicate<String> failing = sql -> false;
        private Predicate<String> replyLost = sql -> false;

        private Role role(String oid, String name, String password) {
            Role role = new Role(name, password);
            roles.put(oid, role);
            return role;
        }

        @Override
        public List<String[]> run(String sql) throws SQLException {
            statements.add(sql);
            if (sql.equals("ROLLBACK")) {
                inTransaction = false;
                return List.of();
            }
            if (failing.test(sql)) {
                throw new SQLException("could not change the role", "XX000");
            }
            if (sql.startsWith("BEGIN; SET LOCAL log_statement = 'none'; ")) {
                assertFalse(inTransaction, "a transaction was left open");
                inTransaction = true;
                String oid = sql.substring(sql.lastIndexOf(") '") + 3, sql.lastIndexOf("'::pg_catalog.oid"));
                Role role = roles.get(oid);
                return role == null ? List.of() : List.<String[]>of(new String[] {role.name, role.password,
                        role.validUntil, role.replication ? "t" : "f"});
            }
            assertTrue(inTransaction, "every change is made in the transaction holding pg_authid: " + sql);
            inTransaction = false;
            if (sql.equals("COMMIT")) {
                return List.of();
            }
            Matcher alter = ALTER.matcher(sql);
            assertTrue(alter.matches(), sql);
            String name = alter.group(1).replace("\"\"", "\"");
            Role role = roles.values().stream().filter(r -> r.name.equals(name)).findFirst().orElseThrow();
            Matcher option = OPTION.matcher(alter.group(2));
            int end = 0;
            while (option.find()) {
                assertEquals(end, option.start(), alter.group(2));
                end = option.end();
                if (option.group(2) != null) {
                    role.password = option.group(2);
                } else if (option.group(1).equals("PASSWORD NULL")) {
                    role.password = null;
                } else if (option.group(3) != null) {
                    role.validUntil = option.group(3);
                } else {
                    role.replication = option.group(1).equals("REPLICATION");
                }
            }
            assertEquals(alter.group(2).length(), end, alter.group(2));
            if (replyLost.test(sql)) {
                throw new SQLException("the superuser session failed: connection reset", "08006");
            }
            return List.of();
        }
    }
}
