package io.floci.aws.services.rds.proxy;

import io.floci.aws.core.common.BackendAuthenticator;
import io.floci.aws.core.common.PostgresWire;
import org.jboss.logging.Logger;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lends an RDS for PostgreSQL IAM session a login as its token's role, so PostgreSQL authenticates the session as
 * that role, as RDS does, and refuses it any other session user. While the proxy logs the backend in, the role has
 * a random password, stored as a SCRAM verifier so the password itself never reaches the server or its log, with no
 * {@code VALID UNTIL} limit, since a token login does not depend on the role's password, and, for a logical
 * replication connection, the {@code REPLICATION} attribute, which PostgreSQL checks when a WAL sender starts.
 *
 * <p>Logins of one role at the same time share what is lent, and the last to finish puts back what the role had.
 * All of it is bound to the role's OID, not its name, and each change is one transaction that holds
 * {@code pg_authid} against other role changes. So a role renamed in the meantime is put back under its new name,
 * a role dropped and created again under its name is never touched, and a password or VALID UNTIL another session
 * sets in the meantime is kept. Every password lent is recorded before it is written, and kept until the role is
 * seen not to hold it, so a put-back that fails, or a loan whose write fails or whose outcome is unknown, is settled
 * by the role's next IAM login: it takes the role's password as its own unless it is one lent. One instance serves
 * every backend, under its own key, so all proxies of a backend share what is lent.
 */
public final class RdsIamRoleLogins {

    private static final Logger LOG = Logger.getLogger(RdsIamRoleLogins.class);

    private static final String PASSWORD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final int PASSWORD_LENGTH = 32;
    private static final int SCRAM_ITERATIONS = 4096;
    private static final int SCRAM_SALT_BYTES = 16;
    private static final String NO_LIMIT = "infinity";
    /**
     * Keeps the password verifiers this transaction writes out of the server log, {@code pg_stat_activity} and
     * {@code pg_stat_statements}. PostgreSQL decides whether to log a query string before it runs any of it, so
     * these go in a message of their own, ahead of every statement that carries a verifier.
     */
    private static final String UNRECORDED = "SET LOCAL log_statement = 'none'; "
            + "SET LOCAL log_min_duration_statement = -1; SET LOCAL log_min_error_statement = 'panic'; "
            + "SET LOCAL track_activities = off; SET LOCAL pg_stat_statements.track = 'none'; ";

    private record Key(String backendKey, String oid) { }

    /** What one role is lent, while a login of it is in flight or until a failed put-back is settled. */
    private static final class Loan {
        private int logins;
        private int replicationLogins;
        /** The password the logins in flight are lent. */
        private String password;
        /** The verifier of every password lent that the role may hold, the one in flight or one not put back. */
        private final Set<String> lentVerifiers = new HashSet<>();
        /** The role's own password verifier, or null, and its own VALID UNTIL where that was lifted. */
        private String ownPassword;
        private String ownValidUntil;
        private boolean replicationLent;

        private boolean idle() {
            return logins == 0 && lentVerifiers.isEmpty() && !replicationLent;
        }
    }

    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<Key, Loan> loans = new ConcurrentHashMap<>();
    // One lock per key that outlives its loan, so a login waiting on it never carries on with a loan the last
    // release has already removed.
    private final ConcurrentHashMap<Key, Object> locks = new ConcurrentHashMap<>();

    /** The logins of the backend {@code backendKey} names. */
    public PostgresProtocolHandler.RoleLogins forBackend(String backendKey) {
        return (role, oid, replication, superuser) -> lend(backendKey, role, oid, replication, superuser);
    }

    PostgresProtocolHandler.RoleLogin lend(String backendKey, String role, String oid, boolean replication,
                                           PostgresProtocolHandler.SuperuserSql superuser) throws SQLException {
        if (role.startsWith("pg_")) {
            throw new SQLException("role \"" + role + "\" is not permitted to log in with IAM", "28000");
        }
        if (oid == null || !oid.matches("[0-9]{1,10}")) {
            throw new SQLException("role \"" + role + "\" has no valid OID", "28000");
        }
        Key key = new Key(backendKey, oid);
        String password;
        synchronized (lockFor(key)) {
            Loan loan = loans.computeIfAbsent(key, ignored -> new Loan());
            boolean lendPassword = loan.logins == 0;
            boolean lendReplication = replication && loan.replicationLogins == 0;
            if (lendPassword || lendReplication) {
                try {
                    lendTo(loan, oid, lendPassword, lendReplication, superuser);
                } catch (SQLException | RuntimeException failure) {
                    if (loan.idle()) {
                        loans.remove(key);
                    }
                    throw failure;
                }
            }
            loan.logins++;
            if (replication) {
                loan.replicationLogins++;
            }
            password = loan.password;
        }
        AtomicBoolean released = new AtomicBoolean();
        return new PostgresProtocolHandler.RoleLogin(password, () -> {
            if (released.compareAndSet(false, true)) {
                release(key, role, replication, superuser);
            }
        });
    }

    private void lendTo(Loan loan, String oid, boolean lendPassword, boolean lendReplication,
                        PostgresProtocolHandler.SuperuserSql superuser) throws SQLException {
        try {
            String[] current = lockRole(superuser, oid);
            if (current == null) {
                throw new SQLException("role with OID " + oid + " does not exist", "28000");
            }
            StringBuilder changes = new StringBuilder();
            if (lendPassword) {
                // A password lent and not put back is not the role's own, and as the role holds one password, no
                // other lent can be in place any more. Nor is a limit still lifted the role's own; anything else the
                // role has is, each on its own, so one set in between is kept.
                if (loan.lentVerifiers.contains(current[1])) {
                    loan.lentVerifiers.retainAll(Set.of(current[1]));
                } else {
                    loan.lentVerifiers.clear();
                    loan.ownPassword = current[1];
                }
                if (loan.ownValidUntil == null || !NO_LIMIT.equals(current[2])) {
                    loan.ownValidUntil = current[2] == null || NO_LIMIT.equals(current[2]) ? null : current[2];
                }
                loan.password = randomPassword();
                String verifier = verifier(loan.password);
                // Recorded before it is written: a write that fails may still have put it in place.
                loan.lentVerifiers.add(verifier);
                changes.append(" PASSWORD ").append(PostgresWire.quoteLiteral(verifier));
                if (loan.ownValidUntil != null) {
                    changes.append(" VALID UNTIL ").append(PostgresWire.quoteLiteral(NO_LIMIT));
                }
            }
            if (lendReplication && !"t".equals(current[3])) {
                changes.append(" REPLICATION");
                loan.replicationLent = true;
            }
            commit(superuser, current[0], changes);
        } catch (SQLException | RuntimeException failure) {
            rollbackQuietly(superuser);
            throw failure;
        }
    }

    private void release(Key key, String role, boolean replication, PostgresProtocolHandler.SuperuserSql superuser) {
        synchronized (lockFor(key)) {
            Loan loan = loans.get(key);
            if (loan == null) {
                return;
            }
            loan.logins--;
            if (replication) {
                loan.replicationLogins--;
            }
            boolean putPasswordBack = loan.logins == 0 && !loan.lentVerifiers.isEmpty();
            boolean takeReplicationBack = loan.replicationLogins == 0 && loan.replicationLent;
            if (putPasswordBack || takeReplicationBack) {
                try {
                    putBack(loan, key.oid(), putPasswordBack, takeReplicationBack, superuser);
                } catch (SQLException | RuntimeException failure) {
                    rollbackQuietly(superuser);
                    LOG.warnv(failure, "Failed to put back what PostgreSQL role {0} had before an IAM login; "
                            + "its next IAM login settles it", role);
                }
            }
            if (loan.idle()) {
                loans.remove(key);
            }
        }
    }

    private static void putBack(Loan loan, String oid, boolean putPasswordBack, boolean takeReplicationBack,
                                PostgresProtocolHandler.SuperuserSql superuser) throws SQLException {
        String[] current = lockRole(superuser, oid);
        StringBuilder changes = new StringBuilder();
        if (current != null && putPasswordBack) {
            // A password set since is the role's, and so is any VALID UNTIL but the one lent.
            if (loan.lentVerifiers.contains(current[1])) {
                changes.append(" PASSWORD ")
                        .append(loan.ownPassword == null ? "NULL" : PostgresWire.quoteLiteral(loan.ownPassword));
            }
            if (loan.ownValidUntil != null && NO_LIMIT.equals(current[2])) {
                changes.append(" VALID UNTIL ").append(PostgresWire.quoteLiteral(loan.ownValidUntil));
            }
        }
        if (current != null && takeReplicationBack) {
            changes.append(" NOREPLICATION");
        }
        commit(superuser, current == null ? null : current[0], changes);
        // What was not put back belongs to the role now, or the role is gone.
        if (putPasswordBack) {
            loan.password = null;
            loan.lentVerifiers.clear();
            loan.ownPassword = null;
            loan.ownValidUntil = null;
        }
        if (takeReplicationBack) {
            loan.replicationLent = false;
        }
    }

    /**
     * Opens a transaction that records none of its statements and holds {@code pg_authid} against other role changes
     * until it ends, and reads the role {@code oid} names: its name, password verifier, VALID UNTIL and whether it
     * may replicate; null when it is gone.
     */
    private static String[] lockRole(PostgresProtocolHandler.SuperuserSql superuser, String oid) throws SQLException {
        List<String[]> rows = superuser.run("BEGIN; " + UNRECORDED
                + "LOCK TABLE pg_catalog.pg_authid IN SHARE ROW EXCLUSIVE MODE; "
                + "SELECT rolname, rolpassword, rolvaliduntil::pg_catalog.text, rolsuper OR rolreplication "
                + "FROM pg_catalog.pg_authid WHERE oid OPERATOR(pg_catalog.=) '" + oid + "'::pg_catalog.oid");
        if (rows.isEmpty()) {
            return null;
        }
        if (rows.size() != 1 || rows.getFirst().length != 4) {
            throw new SQLException("unexpected pg_authid rows for the role with OID " + oid, "XX000");
        }
        return rows.getFirst();
    }

    private static void commit(PostgresProtocolHandler.SuperuserSql superuser, String roleName,
                               CharSequence changes) throws SQLException {
        superuser.run(changes.isEmpty() ? "COMMIT"
                : "ALTER ROLE " + PostgresWire.quoteIdentifier(roleName) + " WITH" + changes + "; COMMIT");
    }

    private static void rollbackQuietly(PostgresProtocolHandler.SuperuserSql superuser) {
        try {
            superuser.run("ROLLBACK");
        } catch (SQLException | RuntimeException ignored) {
            // The session is closed after the login whatever happens, which ends its transaction too.
        }
    }

    private Object lockFor(Key key) {
        return locks.computeIfAbsent(key, ignored -> new Object());
    }

    private String randomPassword() {
        StringBuilder password = new StringBuilder(PASSWORD_LENGTH);
        for (int i = 0; i < PASSWORD_LENGTH; i++) {
            password.append(PASSWORD_ALPHABET.charAt(random.nextInt(PASSWORD_ALPHABET.length())));
        }
        return password.toString();
    }

    private String verifier(String password) throws SQLException {
        byte[] salt = new byte[SCRAM_SALT_BYTES];
        random.nextBytes(salt);
        try {
            return BackendAuthenticator.scramVerifier(password, salt, SCRAM_ITERATIONS);
        } catch (GeneralSecurityException e) {
            throw new SQLException("SCRAM-SHA-256 is not available", "XX000", e);
        }
    }
}
