package io.floci.aws.services.rds.proxy;

import io.floci.aws.core.common.BackendAuthenticator;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import org.jboss.logging.Logger;

import javax.net.ssl.SSLSocket;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Handles the PostgreSQL wire protocol auth intercept.
 *
 * <p>Flow:
 * <ol>
 *   <li>Read client StartupMessage (handles PostgreSQL SSL negotiation), refusing one sent
 *       without TLS when {@code rds.force_ssl} requires it
 *   <li>Challenge client with AuthenticationCleartextPassword
 *   <li>Read client password
 *   <li>Validate (IAM SigV4 or plain password)
 *   <li>For an IAM login as a role other than the master, check the role on a session of the instance's
 *       superuser and lend it a login there, so the backend logs in as the role itself
 *   <li>Connect to backend with cleartext, MD5 or SCRAM-SHA-256 auth, checking SCRAM's server signature
 *   <li>Buffer backend messages until ReadyForQuery
 *   <li>Send AuthOK + buffered messages to client, then bridge
 * </ol>
 */
public class PostgresProtocolHandler {

    private static final Logger LOG = Logger.getLogger(PostgresProtocolHandler.class);

    private static final int MAX_HANDSHAKE_PACKET_LENGTH = 1_048_576;

    /**
     * An authenticated client connection ready to be bridged. {@code iamRole} is the role an IAM
     * token or a role handover named and the backend logged in as, or {@code null} for every other login.
     */
    public record AuthenticatedSession(Socket client, Socket backend, String iamRole,
                                       Map<String, String> startupParameters) {
        public AuthenticatedSession(Socket client, Socket backend, String iamRole) {
            this(client, backend, iamRole, Map.of());
        }
    }

    @FunctionalInterface
    public interface StartupObserver {
        void onStartup(String username, String database, Map<String, String> parameters);
    }

    /**
     * Optional callback used by Redshift proxies to provision/verify a database role and
     * temporary group memberships before the backend session opens. The backend then
     * authenticates as that role, so PostgreSQL itself keeps the session from becoming another user.
     */
    @FunctionalInterface
    public interface SessionRoleHandover {
        HandoverOutcome prepare(String clientUsername, String clientPassword, String database) throws SQLException;
    }

    /**
     * {@code backendPassword} is the password the backend session logs in as {@code databaseRole}
     * with; {@code null} means the cluster master password, for the master user itself.
     * {@code onBackendLogin} runs once that login has finished, whether it succeeded or not, so the
     * role's own password can be restored while the session stays open; {@code onClose} runs when the
     * session ends or the login is refused.
     */
    public record HandoverOutcome(String databaseRole, String backendPassword,
                                  Runnable onBackendLogin, Runnable onClose) {
        public HandoverOutcome(String databaseRole, String backendPassword, Runnable onClose) {
            this(databaseRole, backendPassword, null, onClose);
        }
    }

    /** The username/password the proxy opens the backend PostgreSQL connection with. */
    public record BackendLogin(String user, String password) {
        @Override
        public String toString() {
            return "BackendLogin[user=" + user + "]";
        }
    }

    /**
     * Lends an IAM token's role a login for the one backend login the proxy makes as it, so PostgreSQL
     * authenticates the session as the role and refuses it any other session user. {@code oid} is the role the
     * proxy admitted, which what is lent stays bound to; {@code replication} asks for what a logical replication
     * connection of the role needs to start as well.
     */
    @FunctionalInterface
    public interface RoleLogins {
        RoleLogin lend(String role, String oid, boolean replication, SuperuserSql superuser) throws SQLException;
    }

    /**
     * The password a lent login logs in with, and {@code release}, which puts back what the role had once the
     * backend has started, or refused, that login. A second release does nothing.
     */
    public record RoleLogin(String password, Runnable release) {
        @Override
        public String toString() {
            return "RoleLogin";
        }
    }

    /** Runs one statement on the superuser session a role was checked on, returning its rows; null is SQL NULL. */
    @FunctionalInterface
    public interface SuperuserSql {
        List<String[]> run(String sql) throws SQLException;
    }

    /**
     * Opens the backend connection. Called only once the client's startup message and credentials
     * have been validated, so an unauthenticated or malformed client never causes a backend
     * connection attempt.
     */
    @FunctionalInterface
    public interface BackendConnector {
        Socket connect() throws IOException;
    }

    /**
     * Picks the backend login: the cluster master whenever the proxy is the authority for this
     * connection (an IAM token, the master user itself, or a client the validator vouched for),
     * otherwise the client's own credentials so the backend enforces its ACLs.
     */
    static BackendLogin resolveBackendLogin(boolean isMaster, boolean isIam,
                                            PasswordValidator.AuthResult result,
                                            String masterUsername, String masterPassword,
                                            String clientUsername, String clientPassword) {
        boolean useMaster = isIam || isMaster
                || result == PasswordValidator.AuthResult.MASTER_EQUIVALENT;
        if (useMaster) {
            return new BackendLogin(masterUsername, masterPassword);
        }
        return new BackendLogin(clientUsername, clientPassword);
    }

    /**
     * Authenticates the client, opening the backend session with only {@code user} and
     * {@code database}: the client's other StartupMessage parameters are not forwarded.
     */
    public static AuthenticatedSession authenticate(Socket client, BackendConnector backendConnector,
                                      String masterUsername, String masterPassword, String dbName,
                                      boolean iamEnabled, RdsSigV4Validator sigV4,
                                      RdsProxyBinding binding,
                                      RdsProxyTlsCertificates tlsCertificates,
                                      PasswordValidator passwordValidator,
                                      int handshakeTimeoutMillis) throws IOException {
        return authenticate(client, backendConnector, masterUsername, masterPassword, dbName,
                iamEnabled, sigV4, binding, tlsCertificates, passwordValidator,
                handshakeTimeoutMillis, false);
    }

    /**
     * Authenticates the client. With {@code forwardStartupParameters}, the client's other
     * StartupMessage parameters ({@code options}, {@code application_name} and any run-time
     * parameter) apply as they would on the server itself: they open the backend session, or,
     * for an IAM login handed over to the token's role, are set once the role owns the session.
     * {@code replication} opens the backend session in both cases, since it can only be chosen
     * at connection start.
     */
    public static AuthenticatedSession authenticate(Socket client, BackendConnector backendConnector,
                                      String masterUsername, String masterPassword, String dbName,
                                      boolean iamEnabled, RdsSigV4Validator sigV4,
                                      RdsProxyBinding binding,
                                      RdsProxyTlsCertificates tlsCertificates,
                                      PasswordValidator passwordValidator,
                                      int handshakeTimeoutMillis,
                                      boolean forwardStartupParameters) throws IOException {

        return authenticate(client, backendConnector, masterUsername, masterPassword, dbName,
                iamEnabled, sigV4, binding, tlsCertificates, passwordValidator,
                handshakeTimeoutMillis, forwardStartupParameters, true);
    }

    /**
     * {@code databaseIamAuthentication} is false on a standard DB Proxy endpoint, which neither
     * enrolls the backend role in database-native IAM nor forwards a client's CancelRequest.
     */
    public static AuthenticatedSession authenticate(Socket client, BackendConnector backendConnector,
                                      String masterUsername, String masterPassword, String dbName,
                                      boolean iamEnabled, RdsSigV4Validator sigV4,
                                      RdsProxyBinding binding,
                                      RdsProxyTlsCertificates tlsCertificates,
                                      PasswordValidator passwordValidator,
                                      int handshakeTimeoutMillis, boolean forwardStartupParameters,
                                      boolean databaseIamAuthentication) throws IOException {

        return authenticate(client, backendConnector, masterUsername, masterPassword, dbName, iamEnabled, sigV4,
                binding, tlsCertificates, passwordValidator, handshakeTimeoutMillis, forwardStartupParameters,
                databaseIamAuthentication, (user, database) -> { });
    }

    public static AuthenticatedSession authenticate(Socket client, BackendConnector backendConnector,
                                      String masterUsername, String masterPassword, String dbName,
                                      boolean iamEnabled, RdsSigV4Validator sigV4,
                                      RdsProxyBinding binding, RdsProxyTlsCertificates tlsCertificates,
                                      PasswordValidator passwordValidator, int handshakeTimeoutMillis,
                                      boolean forwardStartupParameters, boolean databaseIamAuthentication,
                                      BiConsumer<String, String> startupObserver) throws IOException {
        return authenticate(client, backendConnector, masterUsername, masterPassword, dbName,
                iamEnabled, sigV4, binding, tlsCertificates, passwordValidator,
                handshakeTimeoutMillis, forwardStartupParameters, databaseIamAuthentication,
                (username, database, parameters) -> startupObserver.accept(username, database));
    }

    public static AuthenticatedSession authenticate(Socket client, BackendConnector backendConnector,
                                      String masterUsername, String masterPassword, String dbName,
                                      boolean iamEnabled, RdsSigV4Validator sigV4,
                                      RdsProxyBinding binding, RdsProxyTlsCertificates tlsCertificates,
                                      PasswordValidator passwordValidator, int handshakeTimeoutMillis,
                                      boolean forwardStartupParameters, boolean databaseIamAuthentication,
                                      StartupObserver startupObserver) throws IOException {
        return authenticate(client, backendConnector, masterUsername, masterPassword, dbName,
                iamEnabled, sigV4, binding, tlsCertificates, passwordValidator, handshakeTimeoutMillis,
                forwardStartupParameters, databaseIamAuthentication, startupObserver, null);
    }

    public static AuthenticatedSession authenticate(Socket client, BackendConnector backendConnector,
                                      String masterUsername, String masterPassword, String dbName,
                                      boolean iamEnabled, RdsSigV4Validator sigV4,
                                      RdsProxyBinding binding, RdsProxyTlsCertificates tlsCertificates,
                                      PasswordValidator passwordValidator, int handshakeTimeoutMillis,
                                      boolean forwardStartupParameters, boolean databaseIamAuthentication,
                                      StartupObserver startupObserver,
                                      SessionRoleHandover roleHandover) throws IOException {
        return authenticate(client, backendConnector, masterUsername, masterPassword, dbName,
                iamEnabled, sigV4, binding, tlsCertificates, passwordValidator, handshakeTimeoutMillis,
                forwardStartupParameters, databaseIamAuthentication, startupObserver, roleHandover, false);
    }

    public static AuthenticatedSession authenticate(Socket client, BackendConnector backendConnector,
                                      String masterUsername, String masterPassword, String dbName,
                                      boolean iamEnabled, RdsSigV4Validator sigV4,
                                      RdsProxyBinding binding, RdsProxyTlsCertificates tlsCertificates,
                                      PasswordValidator passwordValidator, int handshakeTimeoutMillis,
                                      boolean forwardStartupParameters, boolean databaseIamAuthentication,
                                      StartupObserver startupObserver,
                                      SessionRoleHandover roleHandover,
                                      boolean requireSsl) throws IOException {
        return authenticate(client, backendConnector, masterUsername, masterPassword, dbName,
                iamEnabled, sigV4, binding, tlsCertificates, passwordValidator, handshakeTimeoutMillis,
                forwardStartupParameters, databaseIamAuthentication, startupObserver, roleHandover, requireSsl,
                null);
    }

    public static AuthenticatedSession authenticate(Socket client, BackendConnector backendConnector,
                                      String masterUsername, String masterPassword, String dbName,
                                      boolean iamEnabled, RdsSigV4Validator sigV4,
                                      RdsProxyBinding binding, RdsProxyTlsCertificates tlsCertificates,
                                      PasswordValidator passwordValidator, int handshakeTimeoutMillis,
                                      boolean forwardStartupParameters, boolean databaseIamAuthentication,
                                      StartupObserver startupObserver,
                                      SessionRoleHandover roleHandover,
                                      boolean requireSsl, BackendLogin handoverLogin) throws IOException {
        return authenticate(client, backendConnector, masterUsername, masterPassword, dbName,
                iamEnabled, sigV4, binding, tlsCertificates, passwordValidator, handshakeTimeoutMillis,
                forwardStartupParameters, databaseIamAuthentication, startupObserver, roleHandover, requireSsl,
                handoverLogin, null);
    }

    public static AuthenticatedSession authenticate(Socket client, BackendConnector backendConnector,
                                      String masterUsername, String masterPassword, String dbName,
                                      boolean iamEnabled, RdsSigV4Validator sigV4,
                                      RdsProxyBinding binding, RdsProxyTlsCertificates tlsCertificates,
                                      PasswordValidator passwordValidator, int handshakeTimeoutMillis,
                                      boolean forwardStartupParameters, boolean databaseIamAuthentication,
                                      StartupObserver startupObserver,
                                      SessionRoleHandover roleHandover,
                                      boolean requireSsl, BackendLogin handoverLogin,
                                      String databaseFunctionsSql) throws IOException {
        return authenticate(client, backendConnector, masterUsername, masterPassword, dbName,
                iamEnabled, sigV4, binding, tlsCertificates, passwordValidator, handshakeTimeoutMillis,
                forwardStartupParameters, databaseIamAuthentication, startupObserver, roleHandover, requireSsl,
                handoverLogin, databaseFunctionsSql, null);
    }

    /**
     * {@code handoverLogin} is the instance's superuser, {@code rdsadmin} in an instance initialized as RDS
     * initializes one; null when the master user is that superuser. An IAM login for a role other than the master
     * is checked on a session of it, and {@code roleLogins} lends the role a login there, so the backend logs in
     * as the role itself; without {@code roleLogins} such a login is refused. No client may log in as that
     * superuser.
     *
     * <p>{@code databaseFunctionsSql}, when not null, is run in the session's database before the session is
     * handed to the client, over a connection of its own as that superuser, wherever the built-in
     * {@code pg_create_logical_replication_slot} is still in place or the extension privilege trigger is missing:
     * in a database created from {@code template0} after the instance started, for one. A physical replication
     * connection skips the check; a logical one ({@code replication=database}) accepts SQL and runs it. A failure
     * of the check or of the install, whether PostgreSQL reports it or the connection fails or times out, refuses
     * the login with FATAL 42501.
     */
    public static AuthenticatedSession authenticate(Socket client, BackendConnector backendConnector,
                                      String masterUsername, String masterPassword, String dbName,
                                      boolean iamEnabled, RdsSigV4Validator sigV4,
                                      RdsProxyBinding binding, RdsProxyTlsCertificates tlsCertificates,
                                      PasswordValidator passwordValidator, int handshakeTimeoutMillis,
                                      boolean forwardStartupParameters, boolean databaseIamAuthentication,
                                      StartupObserver startupObserver,
                                      SessionRoleHandover roleHandover,
                                      boolean requireSsl, BackendLogin handoverLogin,
                                      String databaseFunctionsSql, RoleLogins roleLogins) throws IOException {

        client.setSoTimeout(handshakeTimeoutMillis);

        // Phase 1: Read client startup message (possibly preceded by SSL request)
        StartupMessage startup = readStartupMessage(client, backendConnector, databaseIamAuthentication,
                tlsCertificates, handshakeTimeoutMillis, requireSsl);
        if (startup == null) {
            closeQuietly(client);
            return null;
        }
        client = startup.socket();
        String clientUsername = startup.username();
        startupObserver.onStartup(clientUsername, resolveEffectiveDbName(startup.database(), dbName),
                startup.parameters());
        InputStream clientIn = client.getInputStream();
        // PgBouncer rejects partial login packets; keep the challenge together until flush().
        // https://github.com/pgbouncer/pgbouncer/blob/pgbouncer_1_24_0/src/server.c#L116-L119
        OutputStream clientOut = new BufferedOutputStream(client.getOutputStream());

        // Phase 2: Challenge client with cleartext password request
        PostgresWire.write(clientOut, 'R', PostgresWire.int32(3)); // AuthenticationCleartextPassword
        clientOut.flush();

        // Phase 3: Read client password
        String clientPassword = readPasswordMessage(clientIn);
        if (clientPassword == null) {
            closeQuietly(client);
            return null;
        }

        // Phase 4: Validate credentials.
        // - IAM tokens: validated locally via SigV4.
        // - Every non-IAM client: classified by passwordValidator into REJECT / PASSTHROUGH /
        //   MASTER_EQUIVALENT. PASSTHROUGH keeps the legacy non-master behaviour (the backend is
        //   the authority for the password); MASTER_EQUIVALENT means the proxy vouched for the
        //   client, so the backend leg runs as the cluster master. The RDS validator reads from
        //   RdsService, so a master login still reflects modifyDBInstance password changes.
        boolean isIam = iamEnabled && clientPassword.contains("X-Amz-Signature");
        boolean isMaster = masterUsername.equals(clientUsername);

        // The instance's superuser is RDS's own role, which no client logs in as.
        if (handoverLogin != null && !isMaster && handoverLogin.user().equals(clientUsername)) {
            LOG.infov("RDS login refused for the internal superuser {0}",
                    SigV4RequestValidator.sanitizeForLog(clientUsername));
            sendErrorResponse(clientOut, "FATAL", "28P01",
                    "password authentication failed for user \"" + clientUsername + "\"");
            clientOut.flush();
            closeQuietly(client);
            return null;
        }

        PasswordValidator.AuthResult authResult = PasswordValidator.AuthResult.PASSTHROUGH;
        if (isIam) {
            if (!sigV4.validate(clientPassword, clientUsername, binding)) {
                sendErrorResponse(clientOut, "FATAL", "28P01",
                        "password authentication failed for user \"" + clientUsername + "\"");
                clientOut.flush();
                closeQuietly(client);
                return null;
            }
        } else {
            authResult = passwordValidator.validate(clientUsername, clientPassword);
            if (authResult == PasswordValidator.AuthResult.REJECT) {
                sendErrorResponse(clientOut, "FATAL", "28P01",
                        "password authentication failed for user \"" + clientUsername + "\"");
                clientOut.flush();
                closeQuietly(client);
                return null;
            }
        }

        // Phase 4b: A client the proxy vouched for through a role handover runs as the role the
        // handover names, which the backend authenticates directly. Prepared before any backend
        // session opens so a refused role never costs a connection.
        boolean iamRoleLogin = isIam && !isMaster;
        boolean customHandover = !iamRoleLogin && roleHandover != null
                && authResult == PasswordValidator.AuthResult.MASTER_EQUIVALENT && !isMaster;
        String effectiveDbName = resolveEffectiveDbName(startup.database(), dbName);
        BackendLogin superuser = handoverLogin != null ? handoverLogin : new BackendLogin(masterUsername, masterPassword);
        if (iamRoleLogin) {
            return authenticateIamRole(client, clientOut, backendConnector, superuser, roleLogins, startup,
                    effectiveDbName, forwardStartupParameters, databaseIamAuthentication, databaseFunctionsSql,
                    handshakeTimeoutMillis);
        }
        HandoverOutcome handoverOutcome = null;
        if (customHandover) {
            try {
                handoverOutcome = roleHandover.prepare(clientUsername, clientPassword, effectiveDbName);
            } catch (SQLException failure) {
                String sqlState = failure.getSQLState() == null || failure.getSQLState().isBlank()
                        ? "28000" : failure.getSQLState();
                sendErrorResponse(clientOut, "FATAL", sqlState, failure.getMessage());
                clientOut.flush();
                closeQuietly(client);
                return null;
            }
            if (handoverOutcome == null || handoverOutcome.databaseRole() == null
                    || handoverOutcome.databaseRole().isBlank()) {
                if (handoverOutcome != null && handoverOutcome.onClose() != null) {
                    handoverOutcome.onClose().run();
                }
                sendErrorResponse(clientOut, "FATAL", "28000",
                        "password authentication failed for user \"" + clientUsername + "\"");
                clientOut.flush();
                closeQuietly(client);
                return null;
            }
        }
        Runnable handoverClose = handoverOutcome == null || handoverOutcome.onClose() == null
                ? () -> { } : handoverOutcome.onClose();

        // Phase 5: Connect to backend PostgreSQL, now that the client's startup message and
        // credentials have been validated. IAM (the master's own) and master: use master credentials.
        // The backend has the original container password and is never updated directly, so the proxy
        // always authenticates as master. Non-master: forward the client's own credentials so the
        // backend enforces its own ACLs, unless the proxy vouched for the client (MASTER_EQUIVALENT).
        Socket backend;
        try {
            backend = backendConnector.connect();
        } catch (IOException e) {
            handoverClose.run();
            sendErrorResponse(clientOut, "FATAL", "08006", "could not connect to backend database");
            clientOut.flush();
            closeQuietly(client);
            return null;
        }

        try {
            // The backend accepted the TCP connection but may never answer (or answer only
            // partially); bound every blocking backend read during the handshake so a silent
            // backend cannot pin this handler thread and its connection permit forever.
            backend.setSoTimeout(handshakeTimeoutMillis);

            InputStream backendIn = backend.getInputStream();
            OutputStream backendOut = backend.getOutputStream();

            BackendLogin backendLogin = resolveBackendLogin(isMaster, isIam, authResult,
                    masterUsername, masterPassword, clientUsername, clientPassword);
            String backendUser = backendLogin.user();
            String backendPass = backendLogin.password();
            if (handoverOutcome != null) {
                backendUser = handoverOutcome.databaseRole();
                backendPass = handoverOutcome.backendPassword() != null
                        ? handoverOutcome.backendPassword() : masterPassword;
            }
            Map<String, String> backendParameters = forwardStartupParameters ? startup.parameters() : Map.of();
            byte[] backendRejection;
            try {
                backendRejection = loginToBackend(backendIn, backendOut, backendUser, backendPass,
                        effectiveDbName, backendParameters);
            } finally {
                if (handoverOutcome != null && handoverOutcome.onBackendLogin() != null) {
                    handoverOutcome.onBackendLogin().run();
                }
            }
            if (backendRejection != null) {
                handoverClose.run();
                clientOut.write(backendRejection);
                clientOut.flush();
                closeQuietly(client);
                closeQuietly(backend);
                return null;
            }

            // Buffer all backend messages until ReadyForQuery ('Z')
            List<byte[]> bufferedMessages = readUntilReadyForQuery(backendIn);

            // Native IAM-enabled PostgreSQL roles opt in through actual rds_iam membership. A
            // superuser is not implicitly a member, and an opted-in role uses IAM rather
            // than its password. Standard DB Proxy checks LOGIN without database IAM opt-in.
            if (iamEnabled && !endsWithErrorResponse(bufferedMessages)) {
                DatabaseRole admittedRole = readDatabaseRole(backendIn, backendOut, clientUsername, isIam, false,
                        databaseIamAuthentication);
                if (admittedRole == null || !admittedRole.allowed()) {
                    refuseDatabaseRole(clientOut, client, backend, clientUsername,
                            admittedRole != null && admittedRole.pamRequired(),
                            admittedRole == null ? "catalog lookup failed"
                                    : !databaseIamAuthentication ? "LOGIN required"
                                    : isIam ? "LOGIN and rds_iam membership required"
                                    : "LOGIN without rds_iam membership required");
                    return null;
                }
            }

            return handToClient(client, clientOut, backend, bufferedMessages,
                    handoverOutcome != null ? handoverOutcome.databaseRole() : null, startup, backendConnector,
                    superuser, effectiveDbName, databaseFunctionsSql, handshakeTimeoutMillis, handoverClose);
        } catch (IOException | RuntimeException e) {
            closeQuietly(backend);
            throw e;
        }
    }

    /**
     * Logs an IAM session for a role other than the master in as that role, as RDS does, so PostgreSQL itself
     * refuses the session any other session user. The role is checked on a session of the instance's superuser,
     * which lends it a login for the moment the backend logs in as it: a temporary password, and the REPLICATION
     * attribute a logical replication connection of a member of {@code rds_replication} needs to start. The
     * client's startup parameters, and the role's own defaults, then apply as at any login of the role.
     */
    private static AuthenticatedSession authenticateIamRole(Socket client, OutputStream clientOut,
                                                            BackendConnector backendConnector, BackendLogin superuser,
                                                            RoleLogins roleLogins, StartupMessage startup,
                                                            String database, boolean forwardStartupParameters,
                                                            boolean databaseIamAuthentication,
                                                            String databaseFunctionsSql, int handshakeTimeoutMillis)
            throws IOException {
        String role = startup.username();
        if (roleLogins == null) {
            LOG.warnv("RDS IAM login refused for role {0}: the proxy cannot log the backend in as the role",
                    SigV4RequestValidator.sanitizeForLog(role));
            sendErrorResponse(clientOut, "FATAL", "28P01", "password authentication failed for user \"" + role + "\"");
            clientOut.flush();
            closeQuietly(client);
            return null;
        }
        Socket admin;
        try {
            admin = backendConnector.connect();
        } catch (IOException e) {
            sendErrorResponse(clientOut, "FATAL", "08006", "could not connect to backend database");
            clientOut.flush();
            closeQuietly(client);
            return null;
        }
        Socket backend = null;
        RoleLogin lent = null;
        try {
            admin.setSoTimeout(handshakeTimeoutMillis);
            InputStream adminIn = admin.getInputStream();
            OutputStream adminOut = admin.getOutputStream();
            // The proxy reads this session's results and sends it SQL of its own, so it fixes the encoding.
            byte[] adminRejection = loginToBackend(adminIn, adminOut, superuser.user(), superuser.password(),
                    database, Map.of("client_encoding", "UTF8"));
            List<byte[]> adminMessages = adminRejection != null ? List.of(adminRejection)
                    : readUntilReadyForQuery(adminIn);
            if (endsWithErrorResponse(adminMessages)) {
                clientOut.write(adminMessages.getLast());
                clientOut.flush();
                closeQuietly(client);
                closeQuietly(admin);
                return null;
            }

            DatabaseRole admitted = readDatabaseRole(adminIn, adminOut, role, true, false, databaseIamAuthentication);
            if (admitted == null || !admitted.allowed()) {
                refuseDatabaseRole(clientOut, client, admin, role, false, admitted == null ? "catalog lookup failed"
                        : databaseIamAuthentication ? "LOGIN and rds_iam membership required" : "LOGIN required");
                return null;
            }
            // A physical replication connection is left to the instance, which refuses it as it does a password
            // login's; only a logical one gets what it needs to start from the proxy.
            boolean logicalReplication = requestsReplication(startup.parameters())
                    && !requestsPhysicalReplication(startup.parameters());
            if (logicalReplication && !mayReplicate(adminIn, adminOut, role)) {
                LOG.infov("RDS IAM replication connection refused for role {0}: replication privilege required",
                        SigV4RequestValidator.sanitizeForLog(role));
                sendErrorResponse(clientOut, "FATAL", "42501", "permission denied to start WAL sender");
                clientOut.flush();
                closeQuietly(client);
                closeQuietly(admin);
                return null;
            }

            try {
                lent = roleLogins.lend(role, admitted.oid(), logicalReplication,
                        sql -> superuserRows(adminIn, adminOut, sql));
            } catch (SQLException e) {
                LOG.warnv("RDS IAM login refused for role {0}: could not lend it a login: {1}",
                        SigV4RequestValidator.sanitizeForLog(role), e.getMessage());
                sendErrorResponse(clientOut, "FATAL", "28P01",
                        "password authentication failed for user \"" + role + "\"");
                clientOut.flush();
                closeQuietly(client);
                closeQuietly(admin);
                return null;
            }

            try {
                backend = backendConnector.connect();
            } catch (IOException e) {
                lent.release().run();
                terminate(admin);
                sendErrorResponse(clientOut, "FATAL", "08006", "could not connect to backend database");
                clientOut.flush();
                closeQuietly(client);
                return null;
            }
            InputStream backendIn = backend.getInputStream();
            OutputStream backendOut = backend.getOutputStream();
            byte[] rejection;
            List<byte[]> bufferedMessages = null;
            try {
                backend.setSoTimeout(handshakeTimeoutMillis);
                rejection = loginToBackend(backendIn, backendOut, role, lent.password(),
                        database, forwardStartupParameters ? startup.parameters() : Map.of());
                if (rejection == null) {
                    // PostgreSQL checks REPLICATION for a WAL sender after AuthenticationOk, so what was lent stays
                    // until the backend has started.
                    bufferedMessages = readUntilReadyForQuery(backendIn);
                }
            } finally {
                // The role's own password, and the attribute it had, are back as soon as the backend has started.
                try {
                    lent.release().run();
                } finally {
                    terminate(admin);
                }
            }
            if (rejection != null) {
                clientOut.write(rejection);
                clientOut.flush();
                closeQuietly(client);
                closeQuietly(backend);
                return null;
            }

            // The lent password is the role's only while the login lasts, but a role dropped and created again
            // under its name in the meantime, or one that lost LOGIN or rds_iam, must not get the session.
            if (!endsWithErrorResponse(bufferedMessages)) {
                DatabaseRole sessionRole = readDatabaseRole(backendIn, backendOut, role, true, true,
                        databaseIamAuthentication);
                if (sessionRole == null || !sessionRole.allowed() || !sessionRole.oid().equals(admitted.oid())) {
                    refuseDatabaseRole(clientOut, client, backend, role, false,
                            sessionRole == null ? "final catalog lookup failed"
                                    : !sessionRole.allowed() ? (databaseIamAuthentication
                                            ? "final LOGIN and rds_iam membership required" : "final LOGIN required")
                                    : "role identity changed during login");
                    return null;
                }
            }
            return handToClient(client, clientOut, backend, bufferedMessages, role, startup, backendConnector,
                    superuser, database, databaseFunctionsSql, handshakeTimeoutMillis, () -> { });
        } catch (IOException | RuntimeException e) {
            if (lent != null) {
                lent.release().run();
            }
            closeQuietly(admin);
            closeQuietly(backend);
            throw e;
        }
    }

    /**
     * Prepares the database for the session and hands it to the client: AuthenticationOK and the buffered startup
     * messages, or PostgreSQL's own error if the login ended in one. {@code iamRole} is the role an IAM token or a
     * role handover named, which the bridge guards.
     */
    private static AuthenticatedSession handToClient(Socket client, OutputStream clientOut, Socket backend,
                                                     List<byte[]> bufferedMessages, String iamRole,
                                                     StartupMessage startup, BackendConnector backendConnector,
                                                     BackendLogin superuser, String database,
                                                     String databaseFunctionsSql, int handshakeTimeoutMillis,
                                                     Runnable handoverClose) throws IOException {
        InputStream backendIn = backend.getInputStream();
        OutputStream backendOut = backend.getOutputStream();
        if (databaseFunctionsSql != null && !endsWithErrorResponse(bufferedMessages)
                && !requestsPhysicalReplication(startup.parameters())
                && !ensureDatabaseFunctions(backendIn, backendOut, backendConnector, superuser, database,
                        databaseFunctionsSql, handshakeTimeoutMillis)) {
            // The extension guard is one of the functions: a session without it could install an extension
            // the server treats as trusted, so the login fails instead of going ahead.
            handoverClose.run();
            sendErrorResponse(clientOut, "FATAL", "42501", "could not prepare the database for the session");
            clientOut.flush();
            closeQuietly(client);
            closeQuietly(backend);
            return null;
        }

        // Phase 6: Send AuthenticationOK to client, forward buffered messages, then bridge
        if (endsWithErrorResponse(bufferedMessages)) {
            handoverClose.run();
            for (byte[] msg : bufferedMessages) {
                clientOut.write(msg);
            }
            clientOut.flush();
            closeQuietly(client);
            closeQuietly(backend);
            return null;
        }

        PostgresWire.write(clientOut, 'R', PostgresWire.int32(0)); // AuthenticationOK
        for (byte[] msg : bufferedMessages) {
            clientOut.write(msg);
        }
        clientOut.flush();

        client.setSoTimeout(0);
        backend.setSoTimeout(0);
        return new AuthenticatedSession(client, backend, iamRole, startup.parameters());
    }

    /** Ends a session of the proxy's own with a Terminate, as a client should; it is closed either way. */
    private static void terminate(Socket session) {
        try {
            OutputStream out = session.getOutputStream();
            PostgresWire.write(out, 'X');
            out.flush();
        } catch (IOException e) {
            LOG.debugv("Backend session ended before its Terminate: {0}", e.getMessage());
        } finally {
            closeQuietly(session);
        }
    }

    /** Runs {@code sql} on the superuser session as a {@link SuperuserSql}: its rows, or PostgreSQL's error. */
    private static List<String[]> superuserRows(InputStream in, OutputStream out, String sql) throws SQLException {
        List<byte[]> messages;
        try {
            messages = runQuery(in, out, sql);
        } catch (IOException e) {
            throw new SQLException("the superuser session failed: " + e.getMessage(), "08006", e);
        }
        byte[] error = firstErrorResponse(messages);
        if (error != null) {
            throw new SQLException(errorMessage(error, "unknown error"), errorField(error, 'C', "XX000"));
        }
        return dataRows(messages);
    }

    // ── Startup ───────────────────────────────────────────────────────────────

    private static StartupMessage readStartupMessage(Socket socket, BackendConnector backendConnector,
            boolean forwardCancel, RdsProxyTlsCertificates tlsCertificates,
            int handshakeTimeoutMillis, boolean requireSsl) throws IOException {
        Socket currentSocket = socket;
        while (true) {
            InputStream in = currentSocket.getInputStream();
            OutputStream out = currentSocket.getOutputStream();
            PostgresWire.Startup startup = PostgresWire.readStartup(in, MAX_HANDSHAKE_PACKET_LENGTH, "startup message");

            if (startup.code() == PostgresWire.SSL_REQUEST) {
                out.write('S');
                out.flush();
                currentSocket = acceptSsl(currentSocket, tlsCertificates);
                // acceptSsl wraps the socket in a new SSLSocket; re-apply the handshake timeout
                // since it is not guaranteed to be inherited from the underlying socket.
                currentSocket.setSoTimeout(handshakeTimeoutMillis);
                continue;
            }

            if (startup.code() == PostgresWire.CANCEL_REQUEST) {
                if (!forwardCancel) {
                    // RDS Proxy does not support a CancelRequest from a client, so it drops one.
                    LOG.debugv("Dropping a PostgreSQL CancelRequest sent to a DB proxy endpoint");
                } else if (startup.body().length == 8) {
                    forwardCancelRequest(startup.body(), backendConnector);
                } else {
                    LOG.warnv("Dropping a PostgreSQL CancelRequest of length {0}; it must be 16",
                            startup.body().length + 8);
                }
                return null;
            }

            if (startup.code() != PostgresWire.PROTOCOL_3) {
                LOG.warnv("Unexpected PostgreSQL startup protocol version: {0}", startup.code());
                return null;
            }

            Map<String, String> params = PostgresWire.startupParameters(startup.body());
            String user = params.getOrDefault("user", "postgres");
            if (requireSsl && !(currentSocket instanceof SSLSocket)) {
                sendErrorResponse(out, "FATAL", "28000", "no pg_hba.conf entry for host \""
                        + currentSocket.getInetAddress().getHostAddress() + "\", user \"" + user
                        + "\", database \"" + params.getOrDefault("database", user) + "\", no encryption");
                out.flush();
                return null;
            }
            return new StartupMessage(currentSocket, user, params.get("database"), params);
        }
    }

    /**
     * Relays a CancelRequest to the backend on a connection of its own, as PostgreSQL expects.
     * The client holds the backend's own process id and key from its BackendKeyData, so the
     * request goes through unchanged. Nothing is answered: the server never replies to one.
     */
    private static void forwardCancelRequest(byte[] key, BackendConnector backendConnector)
            throws IOException {
        try (Socket backend = backendConnector.connect()) {
            OutputStream out = backend.getOutputStream();
            PostgresWire.writeInt32(out, 16);
            PostgresWire.writeInt32(out, PostgresWire.CANCEL_REQUEST);
            out.write(key);
            out.flush();
        }
    }

    static Socket acceptSsl(Socket socket, RdsProxyTlsCertificates tlsCertificates) throws IOException {
        try {
            SSLSocket sslSocket = (SSLSocket) tlsCertificates.sslContext().getSocketFactory()
                    .createSocket(socket, socket.getInetAddress().getHostAddress(), socket.getPort(), true);
            sslSocket.setUseClientMode(false);
            sslSocket.startHandshake();
            return sslSocket;
        } catch (Exception e) {
            throw new IOException("Unable to negotiate PostgreSQL SSL", e);
        }
    }

    private record StartupMessage(Socket socket, String username, String database,
                                  Map<String, String> parameters) {}

    static String resolveEffectiveDbName(String clientDatabase, String instanceDbName) {
        // A nonempty client database is a literal identifier, even if it is all spaces.
        if (clientDatabase != null && !clientDatabase.isEmpty()) {
            return clientDatabase;
        }
        if (instanceDbName != null && !instanceDbName.isBlank()) {
            return instanceDbName;
        }
        return "postgres";
    }

    private static boolean endsWithErrorResponse(List<byte[]> messages) {
        return !messages.isEmpty() && messages.get(messages.size() - 1)[0] == 'E';
    }

    /**
     * Writes the backend StartupMessage: the proxy's own {@code user} and {@code database}, then
     * the client's other parameters in the order the client sent them. {@code _pq_.} names request
     * protocol extensions, which the proxy does not negotiate with the backend.
     */
    private static void sendStartupToBackend(OutputStream out, String username, String dbName,
                                             Map<String, String> clientParameters) throws IOException {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("user", username);
        parameters.put("database", dbName);
        for (Map.Entry<String, String> parameter : clientParameters.entrySet()) {
            String name = parameter.getKey();
            if (!"user".equals(name) && !"database".equals(name) && !name.startsWith("_pq_.")) {
                parameters.put(name, parameter.getValue());
            }
        }
        out.write(PostgresWire.startupMessage(parameters));
    }

    // ── Client auth phase ─────────────────────────────────────────────────────

    private static String readPasswordMessage(InputStream in) throws IOException {
        int type = in.read();
        if (type < 0) {
            return null;
        }
        if (type != 'p') {
            LOG.warnv("Expected PasswordMessage (''p''), got {0}", (char) type);
            return null;
        }
        int length = PostgresWire.checkedLength(PostgresWire.readInt32(in), 5, MAX_HANDSHAKE_PACKET_LENGTH, "password message");
        byte[] data = new byte[length - 4];
        PostgresWire.readFully(in, data);
        // Strip trailing null terminator
        int end = data.length;
        while (end > 0 && data[end - 1] == 0) {
            end--;
        }
        return new String(data, 0, end, StandardCharsets.UTF_8);
    }

    // ── Backend auth phase ────────────────────────────────────────────────────

    /**
     * Sends the backend StartupMessage and authenticates. Returns {@code null} once logged in, or
     * the ErrorResponse to give the client: PostgreSQL's own refusal where it gave one.
     */
    private static byte[] loginToBackend(InputStream in, OutputStream out, String user, String password,
                                         String database, Map<String, String> parameters) throws IOException {
        sendStartupToBackend(out, user, database, parameters);
        out.flush();
        try {
            if (authenticateWithBackend(in, out, user, password)) {
                return null;
            }
        } catch (BackendRejectedException e) {
            // PostgreSQL's own refusal, such as a missing pg_hba.conf entry for a forwarded
            // replication=true, says far more than the proxy's generic error.
            return e.errorResponse();
        }
        return responseMessage('E', "FATAL", "08006", "Backend database authentication failed");
    }

    /**
     * Answers the backend's authentication requests through {@link BackendAuthenticator}, in its
     * general mode: trust, cleartext, MD5 or SCRAM-SHA-256, whose server signature must be proved
     * before an AuthenticationOk is taken. False, with the cause logged but no secret, when the
     * backend asks for something the proxy cannot or will not answer.
     */
    private static boolean authenticateWithBackend(InputStream in, OutputStream out,
                                                   String username, String password) throws IOException {
        BackendAuthenticator authenticator = new BackendAuthenticator(username, password);
        String packetName = "backend authentication message";
        while (true) {
            int type = readAuthenticationType(in);
            if (type != 'R') {
                LOG.warnv("Expected Authentication (''R'') from backend, got type={0}", type);
                return false;
            }
            byte[] body = PostgresWire.readBody(in, 8, MAX_HANDSHAKE_PACKET_LENGTH, packetName);
            Optional<PostgresWire.Message> answer;
            try {
                answer = authenticator.answer(new PostgresWire.Message((byte) 'R', body));
            } catch (IOException e) {
                LOG.warnv("Backend PostgreSQL authentication failed: {0}", e.getMessage());
                return false;
            }
            int authType = PostgresWire.int32(body, 0);
            if (authType == 0) {
                return true;
            }
            if (answer.isPresent()) {
                PostgresWire.write(out, answer.get());
                out.flush();
            }
            packetName = switch (authType) {
                case 10 -> "SASL continue message";
                case 11 -> "SASL final message";
                default -> "authentication response";
            };
        }
    }

    /**
     * Reads the type byte of a message the handshake expects to be an Authentication one. When
     * PostgreSQL refuses the login instead, the whole ErrorResponse is read and thrown so the
     * client sees PostgreSQL's reason.
     */
    private static int readAuthenticationType(InputStream in) throws IOException {
        int type = in.read();
        if (type == 'E') {
            throw new BackendRejectedException(readMessage(in, type));
        }
        return type;
    }

    /** PostgreSQL refused the backend login with {@code errorResponse}, a complete message. */
    private static final class BackendRejectedException extends IOException {
        private final byte[] errorResponse;

        BackendRejectedException(byte[] errorResponse) {
            super("Backend rejected the login: " + errorMessage(errorResponse, "no message"));
            this.errorResponse = errorResponse;
        }

        byte[] errorResponse() {
            return errorResponse;
        }
    }

    // ── Post-auth buffering ───────────────────────────────────────────────────

    private static List<byte[]> readUntilReadyForQuery(InputStream in) throws IOException {
        List<byte[]> messages = new ArrayList<>();
        while (true) {
            int type = in.read();
            if (type < 0) {
                throw new EOFException("Connection closed before ReadyForQuery");
            }
            messages.add(readMessage(in, type));

            if (type == 'Z') { // ReadyForQuery
                break;
            }
            // Error from backend during startup
            if (type == 'E') {
                break;
            }
        }
        return messages;
    }

    /** Reads the rest of a backend message whose type byte was {@code type}, returning it whole. */
    private static byte[] readMessage(InputStream in, int type) throws IOException {
        return PostgresWire.frame(type, PostgresWire.readBody(in, 4, MAX_HANDSHAKE_PACKET_LENGTH, "backend message"));
    }

    // ── IAM session role ──────────────────────────────────────────────────────

    /** A real PostgreSQL role identity and its choice of authentication method. */
    private record DatabaseRole(String oid, boolean allowed, boolean pamRequired) {}

    /**
     * Follow catalog membership edges, including indirect grants. pg_has_role treats a
     * superuser as privileged without a grant, which is not an IAM authentication opt-in.
     * A grant of ADMIN OPTION alone (PostgreSQL 16 and later), such as the one a role gets on each
     * role it creates, or rds_superuser's on rds_iam, which lets the master grant it, makes no
     * member, so it is not followed; servers before 16 record no such grant.
     * All SQL is ASCII even when the client selected a non-UTF8 encoding, and catalog
     * objects and operators are qualified independently of the client's search_path.
     */
    /**
     * Whether a {@code pg_auth_members} row {@code a} makes its member a member of its role: a grant with INHERIT
     * or SET. The options are read through {@code to_jsonb}, so the query also runs on a server before 16, whose
     * rows have neither column and are memberships.
     */
    private static final String MAKES_MEMBER = "(COALESCE((pg_catalog.to_jsonb(a) "
            + "OPERATOR(pg_catalog.->>) 'inherit_option')::pg_catalog.bool, true) "
            + "OR COALESCE((pg_catalog.to_jsonb(a) OPERATOR(pg_catalog.->>) 'set_option')"
            + "::pg_catalog.bool, true))";

    static String databaseRoleQuery(String role, boolean iam, boolean sessionRole) {
        return databaseRoleQuery(role, iam, sessionRole, true);
    }

    static String databaseRoleQuery(String role, boolean iam, boolean sessionRole,
                                    boolean databaseIamAuthentication) {
        String name = sessionRole ? "SESSION_USER" : roleName(role);
        if (!databaseIamAuthentication) {
            return "SELECT r.oid::pg_catalog.text, r.rolcanlogin FROM pg_catalog.pg_roles r "
                    + "WHERE r.rolname OPERATOR(pg_catalog.=) " + name;
        }
        String membership = "EXISTS (SELECT 1 FROM memberships m JOIN pg_catalog.pg_roles i "
                + "ON i.oid OPERATOR(pg_catalog.=) m.oid "
                + "WHERE i.rolname OPERATOR(pg_catalog.=) 'rds_iam')";
        String admission = iam ? "r.rolcanlogin AND " + membership
                : "CASE WHEN " + membership + " THEN 'pam' WHEN r.rolcanlogin THEN 't' ELSE 'f' END";
        return "WITH RECURSIVE memberships(oid) AS ("
                + "SELECT a.roleid FROM pg_catalog.pg_auth_members a JOIN pg_catalog.pg_roles r "
                + "ON r.oid OPERATOR(pg_catalog.=) a.member WHERE r.rolname OPERATOR(pg_catalog.=) " + name
                + " AND " + MAKES_MEMBER
                + " UNION SELECT a.roleid FROM pg_catalog.pg_auth_members a JOIN memberships m "
                + "ON a.member OPERATOR(pg_catalog.=) m.oid WHERE " + MAKES_MEMBER + ") "
                + "SELECT r.oid::pg_catalog.text, " + admission
                + " FROM pg_catalog.pg_roles r WHERE r.rolname OPERATOR(pg_catalog.=) " + name;
    }

    private static DatabaseRole readDatabaseRole(InputStream in, OutputStream out, String role,
                                                 boolean iam, boolean sessionRole,
                                                 boolean databaseIamAuthentication) throws IOException {
        List<byte[]> messages = runQuery(in, out,
                databaseRoleQuery(role, iam, sessionRole, databaseIamAuthentication));
        if (firstErrorResponse(messages) != null) {
            logDatabaseRoleRefusal(role, "catalog query returned an error");
            return null;
        }
        List<String[]> rows = dataRows(messages);
        if (rows.size() != 1) {
            logDatabaseRoleRefusal(role, rows.isEmpty() ? "database role not found" : "unexpected catalog row count");
            return null;
        }
        String[] row = rows.getFirst();
        String oidText = row.length == 2 ? row[0] : null;
        String admission = row.length == 2 ? row[1] : null;
        boolean pamRequired = databaseIamAuthentication && !iam && "pam".equals(admission);
        if (oidText == null || !oidText.matches("[0-9]{1,10}")
                || !("t".equals(admission) || "f".equals(admission) || pamRequired)) {
            logDatabaseRoleRefusal(role, "invalid catalog row format");
            return null;
        }
        long oid = Long.parseLong(oidText);
        if (oid == 0 || oid > 4_294_967_295L) {
            logDatabaseRoleRefusal(role, "invalid database role OID");
            return null;
        }
        return new DatabaseRole(oidText, "t".equals(admission), pamRequired);
    }

    private static void refuseDatabaseRole(OutputStream out, Socket client, Socket backend, String user,
                                             boolean pamRequired, String reason)
            throws IOException {
        logDatabaseRoleRefusal(user, reason);
        try {
            sendErrorResponse(out, "FATAL", pamRequired ? "28000" : "28P01",
                    (pamRequired ? "PAM" : "password") + " authentication failed for user \"" + user + "\"");
            out.flush();
        } finally {
            closeQuietly(client);
            closeQuietly(backend);
        }
    }

    private static void logDatabaseRoleRefusal(String user, String reason) {
        LOG.infov("PostgreSQL role admission refused for user {0}: {1}",
                SigV4RequestValidator.sanitizeForLog(user), reason);
    }

    /**
     * The name {@code role} as a SQL expression that is ASCII whatever the session's encoding: its UTF-8 bytes,
     * hex encoded and decoded on the server.
     */
    static String roleName(String role) {
        return "pg_catalog.convert_from(pg_catalog.decode('"
                + HexFormat.of().formatHex(role.getBytes(StandardCharsets.UTF_8)) + "', 'hex'), 'UTF8')";
    }

    /** The DataRow messages among {@code messages}, in order, each a value per column, null for SQL NULL. */
    static List<String[]> dataRows(List<byte[]> messages) {
        List<String[]> rows = new ArrayList<>();
        for (byte[] message : messages) {
            if (message[0] != 'D') {
                continue;
            }
            int offset = 5; // skip type byte and Int32 length
            int columns = ((message[offset] & 0xFF) << 8) | (message[offset + 1] & 0xFF);
            offset += 2;
            String[] values = new String[columns];
            for (int column = 0; column < columns; column++) {
                int length = ((message[offset] & 0xFF) << 24) | ((message[offset + 1] & 0xFF) << 16)
                        | ((message[offset + 2] & 0xFF) << 8) | (message[offset + 3] & 0xFF);
                offset += 4;
                if (length >= 0) {
                    values[column] = new String(message, offset, length, StandardCharsets.UTF_8);
                    offset += length;
                }
            }
            rows.add(values);
        }
        return rows;
    }

    private static byte[] firstErrorResponse(List<byte[]> messages) {
        for (byte[] message : messages) {
            if (message[0] == 'E') {
                return message;
            }
        }
        return null;
    }

    /** Runs {@code sql} as a simple query and returns every message up to ReadyForQuery. */
    private static List<byte[]> runQuery(InputStream in, OutputStream out, String sql) throws IOException {
        PostgresWire.write(out, 'Q', sql.getBytes(StandardCharsets.UTF_8), new byte[]{0});
        out.flush();
        List<byte[]> messages = new ArrayList<>();
        while (true) {
            int type = in.read();
            if (type < 0) {
                throw new EOFException("Connection closed before ReadyForQuery");
            }
            byte[] message = readMessage(in, type);
            if (type == 'Z') {
                return messages;
            }
            messages.add(message);
        }
    }

    static boolean requestsReplication(Map<String, String> startupParameters) {
        String value = startupParameters.get("replication");
        return value != null && ("database".equals(value) || Boolean.TRUE.equals(parseBool(value)));
    }

    static boolean requestsPhysicalReplication(Map<String, String> startupParameters) {
        return requestsReplication(startupParameters) && !"database".equals(startupParameters.get("replication"));
    }

    /**
     * Whether {@code role} may start a logical replication connection on RDS: it is a superuser, has
     * {@code REPLICATION}, or is a member of {@code rds_replication}, directly or through another role.
     */
    static String replicationPrivilegeQuery(String role) {
        return "SELECT r.oid::pg_catalog.text, r.rolsuper OR r.rolreplication OR EXISTS ("
                + "SELECT 1 FROM pg_catalog.pg_roles g WHERE g.rolname OPERATOR(pg_catalog.=) 'rds_replication' "
                + "AND pg_catalog.pg_has_role(r.oid, g.oid, 'MEMBER')) "
                + "FROM pg_catalog.pg_roles r WHERE r.rolname OPERATOR(pg_catalog.=) " + roleName(role);
    }

    private static boolean mayReplicate(InputStream in, OutputStream out, String role) throws IOException {
        List<String[]> rows = dataRows(runQuery(in, out, replicationPrivilegeQuery(role)));
        return rows.size() == 1 && rows.getFirst().length == 2 && "t".equals(rows.getFirst()[1]);
    }

    static final String MISSING_DATABASE_FUNCTIONS_QUERY = "SELECT 1 WHERE EXISTS (SELECT FROM pg_catalog.pg_proc "
            + "WHERE proname OPERATOR(pg_catalog.=) 'pg_create_logical_replication_slot' AND pronamespace "
            + "OPERATOR(pg_catalog.=) 'pg_catalog'::pg_catalog.regnamespace AND prolang OPERATOR(pg_catalog.=) 12) "
            + "OR (SELECT pg_catalog.count(*) FROM pg_catalog.pg_event_trigger t, pg_catalog.pg_proc p "
            + "WHERE p.oid OPERATOR(pg_catalog.=) t.evtfoid AND p.proname OPERATOR(pg_catalog.=) t.evtname "
            + "AND p.pronamespace OPERATOR(pg_catalog.=) 'pg_catalog'::pg_catalog.regnamespace "
            + "AND t.evtname OPERATOR(pg_catalog.=) ANY ('{floci_extension_privilege_grant,"
            + "floci_extension_privilege_revoke,floci_extension_guard}'::pg_catalog.name[])) "
            + "OPERATOR(pg_catalog.<) 3";

    /**
     * Whether the database has the Floci functions when the session goes ahead: they were there, or this
     * installed them. A check or an install that fails answers false.
     */
    private static boolean ensureDatabaseFunctions(InputStream in, OutputStream out,
                                                   BackendConnector backendConnector, BackendLogin superuser,
                                                   String database, String sql, int timeoutMillis)
            throws IOException {
        List<byte[]> messages = runQuery(in, out, MISSING_DATABASE_FUNCTIONS_QUERY);
        if (endsWithErrorResponse(messages)) {
            LOG.warnv("Could not check for the Floci database functions in database {0}: {1}",
                    SigV4RequestValidator.sanitizeForLog(database), errorMessage(messages.getLast(), "unknown error"));
            return false;
        }
        if (messages.stream().noneMatch(message -> message[0] == 'D')) {
            return true;
        }
        return installDatabaseFunctions(backendConnector, superuser, database, sql, timeoutMillis);
    }

    private static boolean installDatabaseFunctions(BackendConnector backendConnector, BackendLogin superuser,
                                                    String database, String sql, int timeoutMillis) {
        try (Socket backend = backendConnector.connect()) {
            backend.setSoTimeout(timeoutMillis);
            InputStream in = backend.getInputStream();
            OutputStream out = backend.getOutputStream();
            byte[] rejection = loginToBackend(in, out, superuser.user(), superuser.password(), database, Map.of());
            List<byte[]> messages = rejection != null ? List.of(rejection) : readUntilReadyForQuery(in);
            if (!endsWithErrorResponse(messages)) {
                messages = runQuery(in, out, sql);
                PostgresWire.write(out, 'X');
                out.flush();
            }
            if (endsWithErrorResponse(messages)) {
                LOG.warnv("Could not install the Floci database functions in database {0}: {1}",
                        SigV4RequestValidator.sanitizeForLog(database),
                        errorMessage(messages.getLast(), "unknown error"));
                return false;
            }
            return true;
        } catch (IOException e) {
            LOG.warnv(e, "Could not install the Floci database functions in database {0}",
                    SigV4RequestValidator.sanitizeForLog(database));
            return false;
        }
    }

    /**
     * A boolean as PostgreSQL's {@code parse_bool} reads it: any case-insensitive prefix of
     * {@code true}, {@code false}, {@code yes} or {@code no}, at least two letters of {@code on}
     * or {@code off}, or exactly {@code 1} or {@code 0}. {@code null} for anything else,
     * including the ambiguous {@code o}.
     */
    static Boolean parseBool(String value) {
        if (value.isEmpty()) {
            return null;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if ("true".startsWith(lower) || "yes".startsWith(lower)) {
            return Boolean.TRUE;
        }
        if ("false".startsWith(lower) || "no".startsWith(lower)) {
            return Boolean.FALSE;
        }
        if (lower.length() >= 2 && "on".startsWith(lower)) {
            return Boolean.TRUE;
        }
        if (lower.length() >= 2 && "off".startsWith(lower)) {
            return Boolean.FALSE;
        }
        if ("1".equals(lower)) {
            return Boolean.TRUE;
        }
        if ("0".equals(lower)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * Splits the {@code name}/{@code value} pair a ParameterStatus carries, reading from
     * {@code offset}, or {@code null} when the message is truncated.
     */
    private static String[] parameterStatus(byte[] message, int offset) {
        int nameEnd = offset;
        while (nameEnd < message.length && message[nameEnd] != 0) {
            nameEnd++;
        }
        if (nameEnd >= message.length) {
            return null;
        }
        int valueEnd = nameEnd + 1;
        while (valueEnd < message.length && message[valueEnd] != 0) {
            valueEnd++;
        }
        return new String[] {
                new String(message, offset, nameEnd - offset, StandardCharsets.UTF_8),
                new String(message, nameEnd + 1, valueEnd - nameEnd - 1, StandardCharsets.UTF_8)
        };
    }

    /** Human-readable 'M' field of an ErrorResponse, or {@code fallback} when it carries none. */
    static String errorMessage(byte[] errorResponse, String fallback) {
        return errorField(errorResponse, 'M', fallback);
    }

    /** The {@code field} of an ErrorResponse, such as 'C' for SQLSTATE, or {@code fallback}. */
    static String errorField(byte[] errorResponse, char field, String fallback) {
        // The fields start after the type byte and the Int32 length.
        return PostgresWire.parseFields(errorResponse, 5).getOrDefault(field, fallback);
    }

    /**
     * Relays the authenticated session until either side closes.
     *
     * <p>An IAM session gets its backend→client direction read message by message so the proxy
     * sees PostgreSQL report the session's identity. The backend logged in as the token's role, so
     * PostgreSQL itself refuses the session any other session user; should it ever report another
     * {@code session_authorization}, whatever SQL produced it, the session is terminated.
     */
    public static void bridge(AuthenticatedSession session) {
        Socket client = session.client();
        Socket backend = session.backend();
        InputStream clientIn, backendIn;
        OutputStream clientOut, backendOut;
        try {
            clientIn = client.getInputStream();
            clientOut = client.getOutputStream();
            backendIn = backend.getInputStream();
            backendOut = backend.getOutputStream();
        } catch (IOException e) {
            closeQuietly(client);
            closeQuietly(backend);
            return;
        }
        AtomicBoolean closed = new AtomicBoolean();
        Runnable closeBoth = () -> {
            if (closed.compareAndSet(false, true)) {
                closeQuietly(client);
                closeQuietly(backend);
            }
        };
        boolean logicalReplication = session.iamRole() != null && requestsReplication(session.startupParameters());
        Thread t1 = RelayThreads.start("rds-pg-c2b", logicalReplication
                ? () -> relayRefusingPhysicalReplication(clientIn, backendOut, session.iamRole(), closeBoth)
                : () -> relay(clientIn, backendOut, closeBoth));
        Thread t2 = RelayThreads.start("rds-pg-b2c",
                () -> relayToClient(backendIn, clientOut, session.iamRole(), closeBoth));
        try {
            t1.join();
            t2.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeQuietly(client);
            closeQuietly(backend);
        }
    }

    private static void relayToClient(InputStream from, OutputStream to, String iamRole,
                                      Runnable onDone) {
        if (iamRole == null) {
            relay(from, to, onDone);
            return;
        }
        BufferedOutputStream buffered = new BufferedOutputStream(to, 8192);
        try {
            relayGuardingSessionRole(new RelayInputStream(from), buffered, iamRole);
        } catch (IOException e) {
            // Either side closing mid-relay is the normal way a session ends, so this stays at
            // debug: it is one line per connection teardown, not per message.
            LOG.debugv("RDS IAM session relay for role {0} ended: {1}", iamRole, e.getMessage());
        } finally {
            try {
                buffered.flush();
            } catch (IOException e) {
                LOG.debugv("Client for RDS IAM role {0} gone before the last flush: {1}",
                        iamRole, e.getMessage());
            }
            onDone.run();
        }
    }

    /**
     * Copies framed backend messages, stopping the session if PostgreSQL ever reports a
     * {@code session_authorization} other than {@code iamRole}.
     */
    private static void relayGuardingSessionRole(RelayInputStream from, OutputStream to, String iamRole)
            throws IOException {
        byte[] buf = new byte[8192];
        while (true) {
            int type = from.read();
            if (type < 0) {
                return;
            }
            byte[] header = new byte[4];
            PostgresWire.readFully(from, header);
            int length = PostgresWire.int32(header, 0);
            if (length < 4) {
                return;
            }
            int remaining = length - 4;

            if (type == 'S') {
                // ParameterStatus is always small, so reading it whole to inspect costs nothing.
                byte[] payload = new byte[remaining];
                PostgresWire.readFully(from, payload);
                String[] status = parameterStatus(payload, 0);
                if (status != null && "session_authorization".equals(status[0])
                        && !iamRole.equals(status[1])) {
                    LOG.warnv("RDS IAM session for role {0} tried to switch to {1}; terminating",
                            iamRole, status[1]);
                    sendErrorResponse(to, "FATAL", "42501",
                            "permission denied to set session authorization");
                    to.flush();
                    return;
                }
                to.write(type);
                to.write(header);
                to.write(payload);
            } else {
                to.write(type);
                to.write(header);
                while (remaining > 0) {
                    int n = from.read(buf, 0, Math.min(buf.length, remaining));
                    if (n < 0) {
                        return;
                    }
                    to.write(buf, 0, n);
                    remaining -= n;
                }
            }

            // Batch while the backend keeps talking, flush as soon as it pauses.
            if (from.isDrained()) {
                to.flush();
            }
        }
    }

    private static void relay(InputStream from, OutputStream to, Runnable onDone) {
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = from.read(buf)) != -1) {
                to.write(buf, 0, n);
                to.flush();
            }
        } catch (IOException ignored) {
        } finally {
            onDone.run();
        }
    }

    static final String PHYSICAL_REPLICATION_REFUSAL = "DO $$BEGIN RAISE EXCEPTION "
            + "'permission denied to use physical replication' USING ERRCODE = 'insufficient_privilege'; END$$";

    private static final Set<String> REPLICATION_COMMANDS = Set.of("IDENTIFY_SYSTEM", "BASE_BACKUP",
            "START_REPLICATION", "CREATE_REPLICATION_SLOT", "DROP_REPLICATION_SLOT", "ALTER_REPLICATION_SLOT",
            "READ_REPLICATION_SLOT", "TIMELINE_HISTORY", "UPLOAD_MANIFEST", "SHOW");

    /** A WAL sender refuses the extended query protocol, so only a Query can carry a replication command. */
    private static void relayRefusingPhysicalReplication(InputStream clientIn, OutputStream backendOut,
                                                         String iamRole, Runnable onDone) {
        RelayInputStream from = new RelayInputStream(clientIn);
        BufferedOutputStream to = new BufferedOutputStream(backendOut, 8192);
        byte[] buf = new byte[8192];
        try {
            while (true) {
                int type = from.read();
                if (type < 0) {
                    return;
                }
                byte[] header = new byte[4];
                PostgresWire.readFully(from, header);
                int length = PostgresWire.int32(header, 0);
                if (length < 4) {
                    return;
                }
                int remaining = length - 4;
                if (type == 'Q') {
                    byte[] payload = new byte[remaining];
                    PostgresWire.readFully(from, payload);
                    if (!permittedOnLogicalReplication(PostgresWire.cString(payload, 0).value())) {
                        LOG.infov("RDS IAM replication session for role {0} sent a physical replication command; refused",
                                SigV4RequestValidator.sanitizeForLog(iamRole));
                        payload = PostgresWire.cStringBytes(PHYSICAL_REPLICATION_REFUSAL);
                        header = PostgresWire.int32(payload.length + 4);
                    }
                    to.write(type);
                    to.write(header);
                    to.write(payload);
                } else {
                    to.write(type);
                    to.write(header);
                    while (remaining > 0) {
                        int n = from.read(buf, 0, Math.min(buf.length, remaining));
                        if (n < 0) {
                            return;
                        }
                        to.write(buf, 0, n);
                        remaining -= n;
                    }
                }
                if (from.isDrained()) {
                    to.flush();
                }
            }
        } catch (IOException e) {
            LOG.debugv("RDS IAM replication relay for role {0} ended: {1}", iamRole, e.getMessage());
        } finally {
            try {
                to.flush();
            } catch (IOException e) {
                LOG.debugv("Backend for RDS IAM role {0} gone before the last flush: {1}", iamRole, e.getMessage());
            }
            onDone.run();
        }
    }

    /**
     * Keywords are matched ignoring ASCII case, which PostgreSQL does not, so a lowercase command
     * PostgreSQL would run as SQL and refuse as a syntax error is refused here instead.
     */
    static boolean permittedOnLogicalReplication(String query) {
        List<String> words = leadingReplicationWords(query, 4);
        if (words.isEmpty() || !REPLICATION_COMMANDS.contains(words.getFirst())) {
            return true;
        }
        return switch (words.getFirst()) {
            case "IDENTIFY_SYSTEM", "SHOW", "DROP_REPLICATION_SLOT", "ALTER_REPLICATION_SLOT" -> true;
            case "CREATE_REPLICATION_SLOT" -> words.size() > 2 && (words.get(2).equals("LOGICAL")
                    || (words.get(2).equals("TEMPORARY") && words.size() > 3 && words.get(3).equals("LOGICAL")));
            case "START_REPLICATION" -> words.size() > 3 && words.get(1).equals("SLOT")
                    && words.get(3).equals("LOGICAL");
            default -> false;
        };
    }

    /** A double-quoted identifier keeps its quotes, so it never reads as a keyword. */
    private static List<String> leadingReplicationWords(String query, int limit) {
        List<String> words = new ArrayList<>();
        int i = 0;
        int n = query.length();
        while (words.size() < limit) {
            while (i < n && " \t\n\r\f\u000b".indexOf(query.charAt(i)) >= 0) {
                i++;
            }
            if (i == n) {
                break;
            }
            StringBuilder word = new StringBuilder();
            if (query.charAt(i) == '"') {
                word.append(query.charAt(i++));
                while (i < n) {
                    char c = query.charAt(i++);
                    word.append(c);
                    if (c == '"' && (i == n || query.charAt(i) != '"')) {
                        break;
                    }
                    if (c == '"') {
                        word.append(query.charAt(i++));
                    }
                }
            } else if (isIdentifierStart(query.charAt(i))) {
                while (i < n && (isIdentifierStart(query.charAt(i))
                        || (query.charAt(i) >= '0' && query.charAt(i) <= '9') || query.charAt(i) == '$')) {
                    char c = query.charAt(i++);
                    word.append(c >= 'a' && c <= 'z' ? (char) (c - 'a' + 'A') : c);
                }
            } else {
                break;
            }
            words.add(word.toString());
        }
        return words;
    }

    private static boolean isIdentifierStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_' || c >= 0x80;
    }

    // ── Error response ────────────────────────────────────────────────────────

    private static void sendErrorResponse(OutputStream out, String severity, String sqlState,
                                          String message) throws IOException {
        out.write(responseMessage('E', severity, sqlState, message));
    }

    /** An ErrorResponse ('E') or NoticeResponse ('N') carrying severity, SQLSTATE and message. */
    static byte[] responseMessage(char type, String severity, String sqlState, String message) {
        Map<Character, String> fields = new LinkedHashMap<>();
        fields.put('S', severity);
        fields.put('C', sqlState);
        fields.put('M', message);
        return PostgresWire.frame(type, PostgresWire.fields(fields));
    }

    // ── Wire helpers ──────────────────────────────────────────────────────────

    static void closeQuietly(Socket s) {
        try { s.close(); } catch (IOException ignored) {}
    }
}
