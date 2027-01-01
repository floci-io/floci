package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.ListenBacklog;
import io.floci.aws.core.common.ProxyAcceptLoop;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.rds.proxy.PasswordValidator;
import io.floci.aws.services.rds.proxy.PostgresProtocolHandler;
import io.floci.aws.services.rds.proxy.RdsProxyTlsCertificates;
import io.floci.aws.services.rds.proxy.RdsSigV4Validator;
import io.floci.aws.services.redshift.RedshiftAuditLogPublisher;
import io.floci.aws.services.redshift.RedshiftCredentialBroker;
import io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner;
import io.floci.aws.services.redshift.TempCredential;
import io.floci.aws.services.redshift.spectrum.SpectrumInterceptor;
import io.floci.aws.services.redshift.spectrum.SpectrumSession;
import io.floci.aws.services.s3.S3Service;
import org.jboss.logging.Logger;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * TCP auth proxy for a single Redshift cluster's backing PostgreSQL container.
 * Redshift speaks the PostgreSQL wire protocol, so the RDS PostgreSQL protocol
 * handler is reused verbatim for the auth intercept; client and backend are then
 * bridged transparently. IAM auth is never enabled for Redshift, so the SigV4
 * validator is carried only to satisfy the shared handler signature.
 */
public class RedshiftAuthProxy {

    private static final Logger LOG = Logger.getLogger(RedshiftAuthProxy.class);

    private final String clusterKey;
    private final String backendHost;
    private final int backendPort;
    private final String masterUsername;
    private volatile String masterPassword;
    private final String dbName;
    private final RdsSigV4Validator sigV4;
    private final RdsProxyTlsCertificates tlsCertificates;
    private final PasswordValidator passwordValidator;
    private final S3Service s3Service;
    private final RedshiftParquetWriter parquetWriter;
    private final IamService iamService;
    private final SpectrumInterceptor spectrumInterceptor;
    private final RedshiftAuditLogPublisher auditLogPublisher;
    private final RedshiftCredentialBroker credentialBroker;
    private final RedshiftDbIdentityProvisioner identityProvisioner;
    private final String clusterAccountId;
    private final String resourceArn;
    private volatile RoleConfiguration roleConfiguration;

    record RoleConfiguration(List<String> iamRoleArns, String defaultIamRoleArn) {
        RoleConfiguration {
            iamRoleArns = iamRoleArns == null ? List.of() : List.copyOf(iamRoleArns);
        }
    }
    private final int handshakeTimeoutMillis;
    private final int backendConnectTimeoutMillis;
    private final int maxConnections;
    private final Semaphore connectionPermits;

    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    public RedshiftAuthProxy(String clusterKey, String backendHost, int backendPort,
                             String masterUsername, String masterPassword, String dbName,
                             RdsSigV4Validator sigV4, RdsProxyTlsCertificates tlsCertificates,
                             PasswordValidator passwordValidator,
                             S3Service s3Service, IamService iamService,
                             int handshakeTimeoutMillis, int backendConnectTimeoutMillis,
                             int maxConnections) {
        this(clusterKey, backendHost, backendPort, masterUsername, masterPassword, dbName, sigV4,
                tlsCertificates, passwordValidator, s3Service, iamService, null,
                List.of(),
                handshakeTimeoutMillis, backendConnectTimeoutMillis, maxConnections, null);
    }

    public RedshiftAuthProxy(String clusterKey, String backendHost, int backendPort,
                             String masterUsername, String masterPassword, String dbName,
                             RdsSigV4Validator sigV4, RdsProxyTlsCertificates tlsCertificates,
                             PasswordValidator passwordValidator,
                             S3Service s3Service, IamService iamService,
                             String clusterAccountId,
                             List<String> iamRoleArns,
                             int handshakeTimeoutMillis, int backendConnectTimeoutMillis,
                             int maxConnections) {
        this(clusterKey, backendHost, backendPort, masterUsername, masterPassword, dbName, sigV4,
                tlsCertificates, passwordValidator, s3Service, iamService, clusterAccountId, iamRoleArns,
                handshakeTimeoutMillis, backendConnectTimeoutMillis, maxConnections, null);
    }

    public RedshiftAuthProxy(String clusterKey, String backendHost, int backendPort,
                             String masterUsername, String masterPassword, String dbName,
                             RdsSigV4Validator sigV4, RdsProxyTlsCertificates tlsCertificates,
                             PasswordValidator passwordValidator,
                             S3Service s3Service, IamService iamService,
                             String clusterAccountId,
                             List<String> iamRoleArns,
                             int handshakeTimeoutMillis, int backendConnectTimeoutMillis,
                             int maxConnections, SpectrumInterceptor spectrumInterceptor) {
        this(clusterKey, backendHost, backendPort, masterUsername, masterPassword, dbName, sigV4,
                tlsCertificates, passwordValidator, s3Service, iamService, clusterAccountId, iamRoleArns,
                handshakeTimeoutMillis, backendConnectTimeoutMillis, maxConnections, spectrumInterceptor, null, null);
    }

    public RedshiftAuthProxy(String clusterKey, String backendHost, int backendPort,
                             String masterUsername, String masterPassword, String dbName,
                             RdsSigV4Validator sigV4, RdsProxyTlsCertificates tlsCertificates,
                             PasswordValidator passwordValidator,
                             S3Service s3Service, IamService iamService,
                             String clusterAccountId,
                             List<String> iamRoleArns,
                             int handshakeTimeoutMillis, int backendConnectTimeoutMillis,
                             int maxConnections, SpectrumInterceptor spectrumInterceptor,
                             RedshiftAuditLogPublisher auditLogPublisher, RedshiftParquetWriter parquetWriter) {
        this(clusterKey, backendHost, backendPort, masterUsername, masterPassword, dbName, sigV4,
                tlsCertificates, passwordValidator, s3Service, iamService, clusterAccountId, iamRoleArns,
                handshakeTimeoutMillis, backendConnectTimeoutMillis, maxConnections, spectrumInterceptor,
                auditLogPublisher, parquetWriter, null, null, null);
    }

    public RedshiftAuthProxy(String clusterKey, String backendHost, int backendPort,
                             String masterUsername, String masterPassword, String dbName,
                             RdsSigV4Validator sigV4, RdsProxyTlsCertificates tlsCertificates,
                             PasswordValidator passwordValidator,
                             S3Service s3Service, IamService iamService,
                             String clusterAccountId,
                             List<String> iamRoleArns,
                             int handshakeTimeoutMillis, int backendConnectTimeoutMillis,
                             int maxConnections, SpectrumInterceptor spectrumInterceptor,
                             RedshiftAuditLogPublisher auditLogPublisher, RedshiftParquetWriter parquetWriter,
                             RedshiftCredentialBroker credentialBroker,
                             RedshiftDbIdentityProvisioner identityProvisioner, String resourceArn) {
        this.clusterKey = clusterKey;
        this.backendHost = backendHost;
        this.backendPort = backendPort;
        this.masterUsername = masterUsername;
        this.masterPassword = masterPassword;
        this.dbName = dbName;
        this.sigV4 = sigV4;
        this.tlsCertificates = tlsCertificates;
        this.passwordValidator = passwordValidator;
        this.s3Service = s3Service;
        this.parquetWriter = parquetWriter;
        this.iamService = iamService;
        this.spectrumInterceptor = spectrumInterceptor;
        this.auditLogPublisher = auditLogPublisher;
        this.credentialBroker = credentialBroker;
        this.identityProvisioner = identityProvisioner;
        this.clusterAccountId = clusterAccountId;
        this.resourceArn = resourceArn;
        this.roleConfiguration = new RoleConfiguration(iamRoleArns, null);
        this.handshakeTimeoutMillis = handshakeTimeoutMillis;
        this.backendConnectTimeoutMillis = backendConnectTimeoutMillis;
        this.maxConnections = Math.max(1, maxConnections);
        this.connectionPermits = new Semaphore(this.maxConnections);
    }

    /** Client connections currently open on this proxy: each holds one permit from accept to close. */
    public int activeConnections() {
        return maxConnections - connectionPermits.availablePermits();
    }

    public void start(int proxyPort) throws IOException {
        serverSocket = bindListener(proxyPort);
        running = true;
        acceptThread = Thread.ofVirtual().name("redshift-proxy-accept-" + clusterKey).unstarted(this::acceptLoop);
        acceptThread.start();
        LOG.infov("Redshift proxy started for cluster {0} on port {1} -> {2}:{3}",
                clusterKey, String.valueOf(proxyPort), backendHost, String.valueOf(backendPort));
    }

    /**
     * Bind the listener, retrying briefly on {@link BindException}. A reboot keeps the
     * cluster's proxy port fixed so the advertised endpoint is stable, which means the
     * same port must be rebound. Retry transient bind conflicts for up to a second.
     * Any other {@link IOException} propagates immediately.
     */
    private ServerSocket bindListener(int proxyPort) throws IOException {
        BindException lastFailure = null;
        for (int attempt = 0; attempt < 40; attempt++) {
            try {
                return listenSocket(proxyPort, ListenBacklog.ACCEPT);
            } catch (BindException e) {
                lastFailure = e;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while binding Redshift proxy port " + proxyPort, e);
            }
        }
        throw lastFailure;
    }

    /**
     * Binds one listener attempt. A seam so a test can pin the accept backlog: a bound
     * {@code ServerSocket} does not report the backlog it was created with.
     */
    ServerSocket listenSocket(int proxyPort, int backlog) throws IOException {
        return ListenBacklog.acceptSocket(proxyPort, backlog);
    }

    private static void closeQuietly(ServerSocket s) {
        try {
            s.close();
        } catch (IOException e) {
            LOG.debugv(e, "Error closing a discarded Redshift proxy listener socket");
        }
    }

    /** Swap the master-password snapshot after a rotation; new connections authenticate against it. */
    public void updateMasterPassword(String newPassword) {
        this.masterPassword = newPassword;
    }

    /** Swap the associated-role snapshot; new connections authorize COPY and UNLOAD against it. */
    public synchronized void updateIamRoles(List<String> newIamRoleArns) {
        updateIamRoles(newIamRoleArns, roleConfiguration.defaultIamRoleArn());
    }

    public synchronized void updateIamRoles(List<String> newIamRoleArns, String defaultIamRoleArn) {
        this.roleConfiguration = new RoleConfiguration(newIamRoleArns, defaultIamRoleArn);
    }

    RoleConfiguration roleConfiguration() {
        return roleConfiguration;
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException e) {
            LOG.warnv(e, "Error closing Redshift proxy server socket for cluster {0}", clusterKey);
            throw new RuntimeException("Failed to stop Redshift proxy for cluster " + clusterKey, e);
        }
        ProxyAcceptLoop.awaitExit(acceptThread, ProxyAcceptLoop.DEFAULT_STOP_TIMEOUT,
                "Redshift proxy", "cluster " + clusterKey);
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                if (!connectionPermits.tryAcquire()) {
                    LOG.warnv("Refusing Redshift connection for cluster {0}: connection limit reached",
                            clusterKey);
                    closeQuietly(client);
                    continue;
                }
                Thread.ofVirtual().name("redshift-proxy-conn-" + clusterKey)
                        .start(() -> {
                            try {
                                handleConnection(client);
                            } finally {
                                connectionPermits.release();
                            }
                        });
            } catch (IOException e) {
                if (running) {
                    LOG.warnv("Accept error for Redshift cluster {0}: {1}", clusterKey, e.getMessage());
                }
            }
        }
    }

    private void handleConnection(Socket client) {
        PostgresProtocolHandler.AuthenticatedSession session = null;
        LoginAttempt login = new LoginAttempt();
        AtomicReference<Runnable> leaseCloser = new AtomicReference<>();
        try {
            client.setTcpNoDelay(true);
            PostgresProtocolHandler.BackendConnector connector = () -> {
                Socket backendSocket = new Socket();
                try {
                    backendSocket.connect(new InetSocketAddress(backendHost, backendPort),
                            backendConnectTimeoutMillis);
                } catch (IOException failure) {
                    login.backendUnavailable = true;
                    closeQuietly(backendSocket);
                    throw failure;
                }
                backendSocket.setTcpNoDelay(true);
                return backendSocket;
            };
            PostgresProtocolHandler.SessionRoleHandover roleHandover = buildRoleHandover(leaseCloser, login);
            // iamEnabled = false: the SigV4 branch inside authenticate is never taken, so no
            // token binding is needed.
            session = PostgresProtocolHandler.authenticate(
                            client, connector, masterUsername, masterPassword, dbName,
                            false, sigV4, null, tlsCertificates,
                            forLogin(passwordValidator, masterUsername, () -> login.dataApi),
                            handshakeTimeoutMillis, false, true, (user, database, params) -> {
                                login.username = user;
                                login.databaseUser = user;
                                login.database = database;
                                Optional<RedshiftInternalAuth.DataApiConnection> dataApi =
                                        RedshiftInternalAuth.consumeDataApiToken(params.get("application_name"));
                                login.dataApi = dataApi.isPresent();
                                dataApi.ifPresent(connection ->
                                        login.callerAccessKeyId = connection::callerAccessKeyId);
                            }, roleHandover);
            if (session != null) {
                publishConnection(client, login, "authenticated");
                // Redshift-only DDL (DISTKEY/SORTKEY/ENCODE/...) is rewritten for the plain
                // PostgreSQL backend on the way through; every other message is relayed verbatim.
                RoleConfiguration roles = roleConfiguration;
                RedshiftAuditLogPublisher bridgeAudit = login.dataApi ? null : auditLogPublisher;
                SpectrumInterceptor bridgeSpectrum = login.dataApi ? null : spectrumInterceptor;
                RedshiftInterceptingBridge bridge = new RedshiftInterceptingBridge(session.client(), session.backend(), s3Service, iamService,
                        clusterAccountId, roles.iamRoleArns(), bridgeSpectrum, clusterKey, login.database,
                        roles.defaultIamRoleArn(), bridgeAudit, login.databaseUser, resourceArn, parquetWriter,
                        login.callerAccessKeyId);
                try (CopyLoadErrorLog loadErrors = new CopyLoadErrorLog(() -> openAdminConnection(login.database))) {
                    bridge.loadErrorSink(loadErrors);
                    bridge.run();
                }
                publishConnection(client, login, "disconnection");
            } else {
                publishConnection(client, login, login.backendUnavailable ? "connection_error" : "authentication failure");
            }
        } catch (Exception e) {
            LOG.debugv("Redshift connection error for cluster {0}: {1}", clusterKey, e.getMessage());
            publishConnection(client, login, "connection_error");
        } finally {
            Runnable release = leaseCloser.getAndSet(null);
            if (release != null) {
                release.run();
            }
            // authenticate's success path hands both sockets to the bridge, which closes both
            // itself; every other path (early return on a bare probe, auth failure, thrown
            // IOException) never had a backend connection to begin with. Closing here is
            // idempotent, and also covers a RuntimeException thrown between authenticate()
            // returning a session and the bridge finishing its own cleanup, which would
            // otherwise leak session.backend().
            closeQuietly(client);
            if (session != null) {
                closeQuietly(session.backend());
            }
        }
    }

    private PostgresProtocolHandler.SessionRoleHandover buildRoleHandover(AtomicReference<Runnable> leaseCloser,
                                                                          LoginAttempt login) {
        if (credentialBroker == null || identityProvisioner == null) {
            return null;
        }
        int colon = clusterKey.indexOf(':');
        if (colon <= 0 || colon >= clusterKey.length() - 1) {
            return (user, password, database) -> {
                throw new SQLException("password authentication failed for user \"" + user + "\"", "28000");
            };
        }
        String accountId = clusterKey.substring(0, colon);
        String clusterId = clusterKey.substring(colon + 1);
        return (user, password, database) -> {
            Optional<TempCredential> credential = credentialBroker.authenticate(accountId, clusterId, user, password);
            if (credential.isEmpty()) {
                throw new SQLException("password authentication failed for user \"" + user + "\"", "28P01");
            }
            TempCredential cred = credential.get();
            try (Connection admin = openAdminConnection(database)) {
                RedshiftDbIdentityProvisioner.PreparedIdentity prepared = identityProvisioner.prepare(
                        admin, clusterKey, cred.databaseRole(), cred.autoCreate(), cred.dbGroups(),
                        () -> openAdminConnection(database));
                leaseCloser.set(prepared.releaseLease());
                login.databaseUser = prepared.databaseRole();
                login.callerAccessKeyId = cred::callerAccessKeyId;
                return new PostgresProtocolHandler.HandoverOutcome(
                        prepared.databaseRole(), prepared.backendPassword(),
                        prepared.restorePassword(), prepared.releaseLease());
            }
        };
    }

    private Connection openAdminConnection(String database) throws SQLException {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setServerNames(new String[]{backendHost});
        source.setPortNumbers(new int[]{backendPort});
        source.setDatabaseName(database);
        source.setUser(masterUsername);
        source.setPassword(masterPassword);
        source.setConnectTimeout(Math.max(1, backendConnectTimeoutMillis / 1000));
        source.setSocketTimeout(10);
        source.setSslMode("disable");
        return source.getConnection();
    }

    /**
     * The password check of one login. A Data API session logs in as its database role with the temporary
     * password Floci set on the role, which the backend checks, so a broker credential live under the same name,
     * which knows only its own password, does not refuse it. Only a login carrying the Data API's single-use
     * token counts as one, and the master keeps its own check.
     */
    static PasswordValidator forLogin(PasswordValidator validator, String masterUsername, BooleanSupplier dataApi) {
        return (user, password) -> {
            PasswordValidator.AuthResult result = validator.validate(user, password);
            if (result == PasswordValidator.AuthResult.REJECT && dataApi.getAsBoolean()
                    && !user.equals(masterUsername)) {
                return PasswordValidator.AuthResult.PASSTHROUGH;
            }
            return result;
        };
    }

    private static final class LoginAttempt {
        private String username;
        /** The database role the session runs as, which temporary credentials name apart from the login. */
        private String databaseUser;
        /** Gives the access key of the IAM identity that signed in, or null when a database user did. */
        private Supplier<String> callerAccessKeyId = () -> null;
        private String database;
        private boolean backendUnavailable;
        private boolean dataApi;
    }

    private void publishConnection(Socket client, LoginAttempt login, String event) {
        if (auditLogPublisher == null || login.username == null || login.dataApi) {
            return;
        }
        String remoteAddress = client.getInetAddress() == null ? null : client.getInetAddress().getHostAddress();
        auditLogPublisher.publishRegisteredConnection(clusterAccountId, SpectrumSession.clusterIdentifier(clusterKey),
                login.database, login.username, event, remoteAddress, client.getPort());
    }

    private static void closeQuietly(Socket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (IOException e) {
            LOG.debugv(e, "Error closing Redshift proxy client socket");
        }
    }
}
