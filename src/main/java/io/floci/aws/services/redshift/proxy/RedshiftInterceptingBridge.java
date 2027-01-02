package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.RedshiftAuditLogPublisher;
import io.floci.aws.services.redshift.RedshiftAuditSql;
import io.floci.aws.services.redshift.RedshiftAuditSql.UserChange;
import io.floci.aws.services.redshift.RedshiftAuditSql.UserChanges;
import io.floci.aws.services.redshift.proxy.S3CopySimulator.S3TransferException;
import io.floci.aws.services.redshift.spectrum.BackendSql;
import io.floci.aws.services.redshift.spectrum.ExternalReferenceScanner;
import io.floci.aws.services.redshift.spectrum.PostgresBackendSession;
import io.floci.aws.services.redshift.spectrum.PostgresExtendedBackendSession;
import io.floci.aws.services.redshift.spectrum.SpectrumColumn;
import io.floci.aws.services.redshift.spectrum.SpectrumInterceptor;
import io.floci.aws.services.redshift.spectrum.SpectrumQueryRewriter;
import io.floci.aws.services.redshift.spectrum.SpectrumReadException;
import io.floci.aws.services.redshift.spectrum.SpectrumSession;
import io.floci.aws.services.redshift.spectrum.SpectrumSqlException;
import io.floci.aws.services.s3.S3Service;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Replaces the transparent {@code bridge()} for Redshift connections so SQL in Simple and Extended
 * Query traffic can be inspected before it reaches the backing PostgreSQL container.
 *
 * <p><b>Model.</b> Backend&rarr;client is a byte pump on a virtual thread. Client&rarr;backend is a
 * framed loop: SQL-bearing Query and Parse frames can be rewritten, while other frontend messages
 * are forwarded with their original bytes.
 *
 * <p><b>Backend ownership.</b> A future interceptor that injects its own query and reads the reply
 * (the S3 COPY simulator) must own the backend exclusively and only start when no earlier request
 * is still being answered. {@link #backendLock} serialises pump reads against such an exchange, and
 * the response coordinator plus {@link #pumpBetweenMessages} gate it to a safe boundary. If the
 * backend cannot be caught idle within {@link #PUMP_PARK_WAIT_MS}, a Simple Query exchange is
 * skipped and the original {@code 'Q'} is forwarded (fail-open).
 */
public class RedshiftInterceptingBridge {

    private static final Logger LOG = Logger.getLogger(RedshiftInterceptingBridge.class);

    private static final byte[] EMPTY_BODY = new byte[0];

    private static final int PUMP_READ_TIMEOUT_MS = 200;
    private static final int CLIENT_READ_TIMEOUT_MS = 10_000;
    static final long PUMP_PARK_WAIT_MS = 2_000L;
    /** Bounded read timeout while an exchange owns the backend, so a stalled backend cannot hang the session. */
    private static final int EXCHANGE_READ_TIMEOUT_MS = 60_000;
    private static final long BUSY_BACKOFF_NANOS = 2_000_000L;

    private final Socket client;
    private final Socket backend;
    private final S3Service s3Service;
    private final RedshiftParquetWriter parquetWriter;
    private final IamService iamService;
    private final String clusterAccountId;
    private final List<String> iamRoleArns;
    private final RedshiftRoleCaller roleCaller;
    private final String defaultIamRoleArn;
    private final SpectrumInterceptor spectrumInterceptor;
    private final String clusterKey;
    private final String databaseName;
    private final RedshiftAuditLogPublisher auditLogPublisher;
    private final String databaseUser;
    private final UserChanges auditUserChanges = new UserChanges();
    private final PostgresExtendedBackendSession relationalBackend;
    private final Map<String, RelationalStatement> relationalStatements = new HashMap<>();
    private final Map<String, BoundPortal> relationalPortals = new HashMap<>();
    private final ExtendedQuerySession session = new ExtendedQuerySession();
    private final Map<String, SpectrumInterceptor.Plan> spectrumStatements = new HashMap<>();
    private final Map<String, SpectrumInterceptor.Plan> spectrumPortals = new HashMap<>();
    private final Map<String, ExtendedSpectrumExchange.PortalCursor> spectrumCursors = new HashMap<>();
    private final Map<String, PortalExecution> activePortals = new HashMap<>();
    private final BackendResponseCoordinator coordinator = new BackendResponseCoordinator(session);
    private final CopyBackendSession copyBackend;
    private final boolean serverless;
    private Consumer<CopyLoadError> loadErrorSink;
    private Consumer<CopyLoadHistory> loadHistorySink;
    private Consumer<QueryHistoryRecord> queryHistorySink;
    private LongSupplier queryIdSupplier = CopyLoadError::nextQueryId;

    void loadErrorSink(Consumer<CopyLoadError> sink) {
        loadErrorSink = sink;
        copyBackend.loadErrorSink(sink);
    }

    void loadHistorySink(Consumer<CopyLoadHistory> sink) {
        loadHistorySink = sink;
        copyBackend.loadHistorySink(sink);
    }

    void queryHistorySink(Consumer<QueryHistoryRecord> sink) {
        queryHistorySink = sink;
    }

    void queryIdSupplier(LongSupplier supplier) {
        queryIdSupplier = supplier != null ? supplier : CopyLoadError::nextQueryId;
        copyBackend.queryIdSupplier(queryIdSupplier);
    }

    void monitoringLog(RedshiftMonitoringLog monitoring) {
        monitoringLog(monitoring, CopyLoadError::nextQueryId);
    }

    void monitoringLog(RedshiftMonitoringLog monitoring, LongSupplier queryIds) {
        queryIdSupplier(queryIds);
        loadErrorSink(monitoring);
        loadHistorySink(monitoring == null ? null : monitoring::recordLoad);
        queryHistorySink(monitoring == null ? null : monitoring::recordQuery);
    }

    private final ReentrantLock backendLock;
    /** Budget of {@link #runWithBackendOwned} only; the Extended Query paths keep {@link #PUMP_PARK_WAIT_MS}. */
    private final long ownershipWaitMillis;
    private volatile boolean pumpBetweenMessages = true;
    private volatile boolean pumpFinished = false;
    private boolean extendedSpectrumError;
    private boolean rolledBackInCycle;
    private boolean auditCycleFailed;
    private volatile boolean udfStateDirty;
    /** Whether the last reset of external function state is in a transaction that can still roll it back. */
    private volatile boolean udfResetRevertible;

    public RedshiftInterceptingBridge(Socket client, Socket backend, S3Service s3Service, IamService iamService) {
        this(client, backend, s3Service, iamService, null);
    }

    public RedshiftInterceptingBridge(Socket client, Socket backend, S3Service s3Service, IamService iamService,
                                      String clusterAccountId) {
        this(client, backend, s3Service, iamService, clusterAccountId, List.of());
    }

    public RedshiftInterceptingBridge(Socket client, Socket backend, S3Service s3Service, IamService iamService,
                                       String clusterAccountId, List<String> iamRoleArns) {
        // Without a Spectrum interceptor the cluster key and database name are never read.
        this(client, backend, s3Service, iamService, clusterAccountId, iamRoleArns, null, null, null);
    }

    public RedshiftInterceptingBridge(Socket client, Socket backend, S3Service s3Service, IamService iamService,
                                      String clusterAccountId, List<String> iamRoleArns,
                                      SpectrumInterceptor spectrumInterceptor, String clusterKey, String databaseName) {
        this(client, backend, s3Service, iamService, clusterAccountId, iamRoleArns, spectrumInterceptor,
                clusterKey, databaseName, null);
    }

    public RedshiftInterceptingBridge(Socket client, Socket backend, S3Service s3Service, IamService iamService,
                                      String clusterAccountId, List<String> iamRoleArns,
                                      SpectrumInterceptor spectrumInterceptor, String clusterKey, String databaseName,
                                      String defaultIamRoleArn) {
        this(client, backend, s3Service, iamService, clusterAccountId, iamRoleArns, spectrumInterceptor,
                clusterKey, databaseName, defaultIamRoleArn, null, null, null, null);
    }

    public RedshiftInterceptingBridge(Socket client, Socket backend, S3Service s3Service, IamService iamService,
                                      String clusterAccountId, List<String> iamRoleArns,
                                      SpectrumInterceptor spectrumInterceptor, String clusterKey, String databaseName,
                                      String defaultIamRoleArn, RedshiftAuditLogPublisher auditLogPublisher) {
        this(client, backend, s3Service, iamService, clusterAccountId, iamRoleArns, spectrumInterceptor,
                clusterKey, databaseName, defaultIamRoleArn, auditLogPublisher, null, null, null);
    }

    public RedshiftInterceptingBridge(Socket client, Socket backend, S3Service s3Service, IamService iamService,
                                      String clusterAccountId, List<String> iamRoleArns,
                                      SpectrumInterceptor spectrumInterceptor, String clusterKey, String databaseName,
                                      String defaultIamRoleArn, RedshiftAuditLogPublisher auditLogPublisher,
                                      String databaseUser, String resourceArn, RedshiftParquetWriter parquetWriter) {
        this(client, backend, s3Service, iamService, clusterAccountId, iamRoleArns, spectrumInterceptor,
                clusterKey, databaseName, defaultIamRoleArn, auditLogPublisher, databaseUser, resourceArn, new ReentrantLock(true),
                PUMP_PARK_WAIT_MS, parquetWriter);
    }

    /** A bridge whose fair backend lock and {@link #runWithBackendOwned} budget the caller supplies. */
    RedshiftInterceptingBridge(Socket client, Socket backend, S3Service s3Service, IamService iamService,
                               String clusterAccountId, SpectrumInterceptor spectrumInterceptor,
                               ReentrantLock backendLock, long ownershipWaitMillis) {
        this(client, backend, s3Service, iamService, clusterAccountId, List.of(), spectrumInterceptor,
                clusterAccountId + ":c", "dev", null, null, null, null, backendLock, ownershipWaitMillis, null);
    }

    private RedshiftInterceptingBridge(Socket client, Socket backend, S3Service s3Service, IamService iamService,
                                       String clusterAccountId, List<String> iamRoleArns,
                                       SpectrumInterceptor spectrumInterceptor, String clusterKey, String databaseName,
                                       String defaultIamRoleArn, RedshiftAuditLogPublisher auditLogPublisher,
                                       String databaseUser, String resourceArn, ReentrantLock backendLock,
                                       long ownershipWaitMillis, RedshiftParquetWriter parquetWriter) {
        this.client = client;
        this.parquetWriter = parquetWriter;
        this.backend = backend;
        this.s3Service = s3Service;
        this.iamService = iamService;
        this.clusterAccountId = clusterAccountId;
        this.iamRoleArns = iamRoleArns == null ? List.of() : List.copyOf(iamRoleArns);
        this.roleCaller = new RedshiftRoleCaller(clusterAccountId, this.iamRoleArns, resourceArn, databaseUser);
        this.defaultIamRoleArn = defaultIamRoleArn;
        this.spectrumInterceptor = spectrumInterceptor;
        this.clusterKey = clusterKey;
        this.databaseName = databaseName;
        this.auditLogPublisher = auditLogPublisher;
        this.databaseUser = databaseUser;
        this.relationalBackend = new PostgresExtendedBackendSession(backend);
        this.copyBackend = new CopyBackendSession(backend,
                response -> write(client.getOutputStream(), response.toPacketBytes()));
        this.backendLock = backendLock;
        this.ownershipWaitMillis = ownershipWaitMillis;
        this.serverless = AwsArnUtils.isArnFor(resourceArn, "redshift-serverless");
        this.copyBackend.sessionIdentity(databaseName, databaseUser);
    }

    private SpectrumSession spectrumSession() {
        return spectrumSession(coordinator.lastReadyStatus() != 'I');
    }

    private SpectrumSession spectrumSession(boolean inTransaction) {
        return new SpectrumSession(clusterAccountId, clusterKey, databaseName, iamRoleArns, inTransaction,
                roleCaller.resourceArn(), roleCaller.databaseUser());
    }

    @FunctionalInterface
    interface BackendExchange {
        /** @return {@code true} if the exchange handled the query; {@code false} to forward the original. */
        boolean run() throws IOException;
    }

    public void run() {
        try {
            backend.setSoTimeout(PUMP_READ_TIMEOUT_MS);
            client.setSoTimeout(CLIENT_READ_TIMEOUT_MS);
            Thread.ofVirtual().name("redshift-pump-backend-to-client").start(this::pumpBackendToClient);

            InputStream clientIn = client.getInputStream();
            OutputStream backendOut = backend.getOutputStream();
            PostgresWireDecoder decoder = new PostgresWireDecoder(clientIn);

            while (true) {
                PostgresWireDecoder.FrontendMessage msg;
                try {
                    msg = decoder.nextMessage(backendOut, type -> type == 'Q' || type == 'P'
                            || type == 'B' || type == 'D' || type == 'E' || type == 'C' || type == 'S');
                } catch (SocketTimeoutException e) {
                    if (decoder.isBetweenMessages()) {
                        continue;
                    }
                    LOG.warnv("Client socket timed out mid-message: {0}", e.getMessage());
                    break;
                }
                if (msg == null) {
                    break;
                }

                if (msg.body() == null) {
                    if (msg.type() == 'P') {
                        session.clear();
                        coordinator.register(BackendResponseCoordinator.Operation.PARSE, null);
                    } else if (msg.type() == 'B') {
                        session.clearPortals();
                        coordinator.register(BackendResponseCoordinator.Operation.BIND, null);
                    } else if (msg.type() == 'D') {
                        coordinator.register(BackendResponseCoordinator.Operation.DESCRIBE_PORTAL, null);
                    } else if (msg.type() == 'E') {
                        session.clearPortals();
                        coordinator.register(BackendResponseCoordinator.Operation.EXECUTE, null);
                    } else if (msg.type() == 'C') {
                        coordinator.register(BackendResponseCoordinator.Operation.CLOSE, null);
                    } else if (msg.type() == 'X') {
                        break;
                    }
                    continue;
                }
                if (extendedSpectrumError && msg.type() != 'S' && msg.type() != 'X') {
                    continue;
                }
                switch (msg.type()) {
                    case 'Q' -> handleSimpleQuery(msg, backendOut);
                    case 'P' -> handleParse(decoder, msg, backendOut);
                    case 'B' -> handleBind(decoder, msg, backendOut);
                    case 'D' -> handleDescribe(decoder, msg, backendOut);
                    case 'E' -> handleExecute(decoder, msg, backendOut);
                    case 'C' -> handleClose(decoder, msg, backendOut);
                    case 'S' -> {
                        extendedSpectrumError = false;
                        BackendResponseCoordinator.Ticket sync = coordinator.register(
                                BackendResponseCoordinator.Operation.SYNC, null);
                        if (copyBackend.requiresCompletion()) {
                            finishCopyCycle(sync, backendOut);
                        }
                        onOwnedExecuteFailed();
                        write(backendOut, msg.toPacketBytes());
                    }
                    default -> write(backendOut, msg.toPacketBytes());
                }
            }
        } catch (IOException e) {
            LOG.debugv(e, "RedshiftInterceptingBridge client loop ended");
        } catch (Exception e) {
            LOG.warnv(e, "Unexpected error in RedshiftInterceptingBridge");
        } finally {
            flushRemainingSpectrumCursors();
            if (spectrumInterceptor != null && spectrumInterceptor.preparation() != null) {
                spectrumInterceptor.preparation().finishCycle(relationalBackend);
            }
            coordinator.close();
            closeQuietly(client, "client");
            closeQuietly(backend, "backend");
        }
    }

    /**
     * Clears external function state while the backend is owned, so the pump cannot see the outcome of a later
     * statement before the reset is recorded as one that statement's transaction may still roll back.
     */
    private void resetUdfState(BackendSql backendSql) {
        spectrumInterceptor.preparation().resetUdfState(backendSql);
        udfResetRevertible = true;
        udfStateDirty = false;
    }

    /** A rollback also undoes a reset made in the same transaction, so the state has to be reset again. */
    private void onUdfResetRolledBack() {
        if (udfResetRevertible) {
            udfStateDirty = true;
        }
    }

    /** A COPY or UNLOAD reads its own backend errors, so the pump never sees the rollback they cause. */
    private void onOwnedExecuteFailed() {
        if (coordinator.extendedCycleFailed()) {
            onUdfResetRolledBack();
        }
    }

    private void handleSimpleQuery(PostgresWireDecoder.FrontendMessage message, OutputStream backendOut)
            throws IOException {
        if (copyBackend.requiresCompletion()) {
            BackendResponseCoordinator.Ticket sync = coordinator.register(BackendResponseCoordinator.Operation.SYNC, null);
            finishCopyCycle(sync, backendOut, true);
        }
        String sql = message.getSql();
        Instant queryStarted = Instant.now();
        publishActivity(sql);
        if (spectrumInterceptor != null) {
            boolean usesUdf = spectrumInterceptor.preparation() != null
                    && spectrumInterceptor.preparation().referencesExternalFunction(sql, spectrumSession());
            boolean usesFederatedTable = spectrumInterceptor.preparation() != null
                    && spectrumInterceptor.preparation().referencesFederatedTable(sql, spectrumSession());
            if (udfStateDirty && !usesUdf && spectrumInterceptor.preparation() != null
                    && coordinator.lastReadyStatus() != 'E') {
                try {
                    boolean cleared = runWithBackendOwned(() -> {
                        resetUdfState(new PostgresBackendSession(backend));
                        return true;
                    });
                    if (!cleared) {
                        LOG.debug("Backend stayed busy; external function state is reset before a later query");
                    }
                } catch (RuntimeException exception) {
                    LOG.debugv(exception, "Could not reset external function state before Simple Query");
                }
            }
            if (coordinator.lastReadyStatus() == 'I' && parseS3Statement(sql) == null
                    && !ExternalReferenceScanner.hasCopyFromStdin(sql)) {
                if (usesUdf && runExternalFunctionStatementInOneTransaction(sql, usesFederatedTable, queryStarted)) {
                    udfStateDirty = true;
                    return;
                }
                if (usesFederatedTable && runFederatedStatementInOneTransaction(sql, queryStarted)) {
                    return;
                }
            }
            SpectrumInterceptor.Decision[] decision = new SpectrumInterceptor.Decision[1];
            boolean intercepted;
            try {
                intercepted = runWithBackendOwned(() -> {
                    decision[0] = spectrumInterceptor.intercept(sql, spectrumSession(), backend);
                    return true;
                });
            } catch (RuntimeException exception) {
                if (usesUdf) {
                    udfStateDirty = true;
                }
                writeSimpleSpectrumError(sql, queryStarted, exception);
                return;
            }
            if (intercepted && usesUdf) {
                udfStateDirty = true;
            }
            if (!intercepted && spectrumInterceptor.preparation() != null
                    && spectrumInterceptor.preparation().referencesExternal(sql, spectrumSession())) {
                writeSimpleSpectrumError(sql, queryStarted,
                        new SpectrumReadException("58030", "Unable to prepare external query"));
                return;
            }
            if (intercepted && decision[0] instanceof SpectrumInterceptor.Decision.Handled handled) {
                coordinator.register(BackendResponseCoordinator.Operation.SIMPLE_QUERY, null);
                write(client.getOutputStream(), commandComplete(handled.commandTag() + "\0"));
                reportLocalReady();
                recordQuery(sql, QueryHistoryRecord.STATUS_SUCCESS, queryStarted, null, 0L, 0L);
                return;
            }
            if (intercepted && decision[0] instanceof SpectrumInterceptor.Decision.Rewritten rewritten) {
                // The response streams back to the client through the async backend->client pump
                // (see class docs), so the materialized temp table cannot be dropped synchronously
                // here without racing that pump; it is cleaned up implicitly when the underlying
                // PostgreSQL session ends (CREATE TEMP TABLE is session-scoped). The Extended Query
                // path (ExtendedSpectrumExchange) owns the whole round trip and can clean up eagerly.
                coordinator.register(BackendResponseCoordinator.Operation.SIMPLE_QUERY, null, auditResponses(sql));
                write(backendOut, PostgresWireDecoder.encodeQuery(rewritten.sql()));
                return;
            }
        }
        CopyStatementParser.S3Statement parsed = parseS3Statement(sql);
        if (parsed != null) {
            CopyStatementParser.S3Statement statement = parsed;
            Instant s3Started = Instant.now();
            boolean intercepted = runWithBackendOwned(() -> switch (statement) {
                case CopyStatementParser.S3CopyJobRun run -> CopyEtlLoader.runSimple(
                        client, backend, run, s3Service, iamService, roleCaller,
                        coordinator.lastReadyStatus(), status -> coordinator.onBackendFrame('Z', new byte[]{(byte) status}),
                        loadErrorSink, loadHistorySink, queryHistorySink, sql, databaseName, databaseUser, serverless,
                        parquetWriter, queryIdSupplier);
                case CopyStatementParser.S3CopyFrom copy ->
                        (loadErrorSink != null || loadHistorySink != null || queryHistorySink != null)
                        ? CopyEtlLoader.runSimple(
                        client, backend, copy, s3Service, iamService, roleCaller, coordinator.lastReadyStatus(),
                        status -> coordinator.onBackendFrame('Z', new byte[]{(byte) status}), loadErrorSink,
                        loadHistorySink, queryHistorySink, sql, databaseName, databaseUser, serverless, parquetWriter,
                        queryIdSupplier)
                        : S3CopySimulator.runCopyFrom(
                        client, backend, copy, s3Service, iamService, roleCaller, coordinator.lastReadyStatus(),
                        status -> coordinator.onBackendFrame('Z', new byte[]{(byte) status}), parquetWriter);
                case CopyStatementParser.S3Unload unload -> {
                    String[] unloadSqlState = new String[1];
                    String[] unloadError = new String[1];
                    boolean handled = S3CopySimulator.runUnload(
                            client, backend, unload, s3Service, iamService, roleCaller, coordinator.lastReadyStatus(),
                            status -> coordinator.onBackendFrame('Z', new byte[]{(byte) status}), parquetWriter,
                            (errState, errMsg) -> {
                                unloadSqlState[0] = errState;
                                unloadError[0] = errMsg;
                            });
                    if (handled && queryHistorySink != null) {
                        if (unloadError[0] == null) {
                            recordQuery(sql, QueryHistoryRecord.STATUS_SUCCESS, s3Started, null, 0L, 0L);
                        } else {
                            recordQuery(sql, QueryHistoryRecord.statusForError(unloadSqlState[0]),
                                    s3Started, unloadError[0], 0L, 0L);
                        }
                    }
                    yield handled;
                }
            });
            if (intercepted) {
                return;
            }
        }

        byte[] packet = message.toPacketBytes();
        String baseRewritten = sql;
        try {
            baseRewritten = rewriteSql(sql);
        } catch (RuntimeException e) {
            LOG.warnv("RedshiftSqlInterceptor failed, forwarding original query: {0}", e.getMessage());
        }
        String rewritten = baseRewritten;
        try {
            rewritten = rewriteSuperNavigation(baseRewritten, false, backendOut);
        } catch (RuntimeException e) {
            LOG.warnv(e, "RedshiftSuperSqlRewriter failed, forwarding base SQL");
        }
        if (!rewritten.equals(sql)) {
            packet = PostgresWireDecoder.encodeQuery(rewritten);
        }
        coordinator.register(BackendResponseCoordinator.Operation.SIMPLE_QUERY, null, auditResponses(sql));
        write(backendOut, packet);
    }

    private void handleParse(PostgresWireDecoder decoder, PostgresWireDecoder.FrontendMessage message,
            OutputStream backendOut) throws IOException {
        PostgresWireDecoder.ParseMessage parse = decoder.decodeParse(message);
        Instant parseStarted = Instant.now();
        // A Parse with an already-used statement name (the unnamed statement, "", above all) redefines
        // it, per protocol; without this, a later non-Spectrum statement reusing that name would still
        // resolve to the stale Spectrum plan in handleBind/handleDescribe/handleExecute.
        spectrumStatements.remove(parse.statementName());
        relationalStatements.remove(parse.statementName());
        if (spectrumInterceptor != null && parse.parameterTypeOids().isEmpty()
                && !coordinator.isDiscardingUntilSync()) {
            try {
                SpectrumInterceptor.Plan plan;
                if (spectrumInterceptor.preparation() != null
                        && spectrumInterceptor.preparation().needsBackendForDdl(parse.sql(), spectrumSession())) {
                    write(backendOut, new byte[]{'H', 0, 0, 0, 4});
                    SpectrumInterceptor.Plan[] resolved = new SpectrumInterceptor.Plan[1];
                    boolean owned = runWithBackendOwned(() -> {
                        resolved[0] = spectrumInterceptor.plan(parse.sql(), spectrumSession(), relationalBackend);
                        return true;
                    });
                    if (!owned) {
                        // Forwarding would let PostgreSQL drop the stub and leave its binding behind.
                        throw new SpectrumReadException("58030", "Unable to prepare external function DDL");
                    }
                    plan = resolved[0];
                } else {
                    plan = spectrumInterceptor.plan(parse.sql(), spectrumSession());
                }
                if (plan instanceof SpectrumInterceptor.Plan.Ddl || plan instanceof SpectrumInterceptor.Plan.Query
                        || plan instanceof SpectrumInterceptor.Plan.ExternalDdl) {
                    awaitPriorBackendResponses();
                    spectrumStatements.put(parse.statementName(), plan);
                    session.confirm(session.stageParse(parse.statementName(), null, parse.sql()));
                    write(client.getOutputStream(), backendFrame('1', EMPTY_BODY));
                    return;
                }
            } catch (RuntimeException exception) {
                writeParseSpectrumError(parse.sql(), parseStarted, exception);
                return;
            }
        }
        // After a backend error the backend discards everything up to Sync, so a preparation round trip
        // would only wait out the socket timeout; forward the Parse and let the backend discard it.
        if (spectrumInterceptor != null && spectrumInterceptor.preparation() != null
                && !coordinator.isDiscardingUntilSync()
                && spectrumInterceptor.preparation().referencesExternal(parse.sql(), spectrumSession())) {
            try {
                write(backendOut, new byte[]{'H', 0, 0, 0, 4});
                boolean prepared = runWithBackendOwned(() -> {
                    // no values yet: a parameterized statement is only planned here, the Bind loads its partitions
                    spectrumInterceptor.preparation().prepare(parse.sql(), spectrumSession(), relationalBackend, null);
                    return true;
                });
                if (!prepared) {
                    throw new SpectrumReadException("58030", "Unable to prepare external query");
                }
                relationalStatements.put(parse.statementName(), new RelationalStatement(parse));
            } catch (RuntimeException exception) {
                spectrumInterceptor.preparation().finishCycle(relationalBackend);
                writeParseSpectrumError(parse.sql(), parseStarted, exception);
                return;
            }
        }
        String showModelRewritten = null;
        if (spectrumInterceptor != null && spectrumInterceptor.preparation() != null
                && !coordinator.isDiscardingUntilSync()
                && spectrumInterceptor.preparation().isShowModel(parse.sql())) {
            try {
                write(backendOut, new byte[]{'H', 0, 0, 0, 4});
                String[] showSql = new String[1];
                boolean ok = runWithBackendOwned(() -> {
                    showSql[0] = spectrumInterceptor.preparation()
                            .rewriteShowModel(parse.sql(), spectrumSession(), relationalBackend)
                            .orElse(parse.sql());
                    return true;
                });
                if (!ok) {
                    throw new SpectrumReadException("58030", "Unable to prepare SHOW MODEL statement");
                }
                showModelRewritten = showSql[0];
            } catch (RuntimeException exception) {
                writeParseSpectrumError(parse.sql(), parseStarted, exception);
                return;
            }
        }
        CopyStatementParser.S3Statement statement = parse.parameterTypeOids().isEmpty()
                ? parseS3Statement(parse.sql()) : null;
        String superRewritten = null;
        if (showModelRewritten == null && statement == null) {
            String baseRewritten = parse.sql();
            try {
                baseRewritten = rewriteSql(parse.sql());
            } catch (RuntimeException e) {
                LOG.warnv("RedshiftSqlInterceptor failed, forwarding original Parse: {0}", e.getMessage());
            }
            superRewritten = baseRewritten;
            try {
                superRewritten = rewriteSuperNavigation(baseRewritten, true, backendOut);
            } catch (RuntimeException e) {
                if (relationalBackend.isFailedUntilSync() || e instanceof SpectrumReadException) {
                    LOG.warnv(e, "SUPER catalog lookup failed during Parse");
                    writeParseSpectrumError(parse.sql(), parseStarted, e);
                    return;
                }
                LOG.warnv(e, "RedshiftSuperSqlRewriter failed, forwarding base SQL");
            }
        }
        ExtendedQuerySession.Mutation mutation = session.stageParse(parse.statementName(), statement, parse.sql());
        coordinator.register(BackendResponseCoordinator.Operation.PARSE, mutation, parseErrorResponses(parse.sql()));

        String rewritten = parse.sql();
        if (showModelRewritten != null) {
            rewritten = showModelRewritten;
        } else if (statement instanceof CopyStatementParser.S3CopyFrom
                || statement instanceof CopyStatementParser.S3CopyJobRun) {
            rewritten = "DO $$BEGIN NULL; END$$";
        } else if (statement instanceof CopyStatementParser.S3Unload unload) {
            rewritten = S3CopySimulator.unloadBackendSql(unload);
        } else if (superRewritten != null) {
            rewritten = superRewritten;
        }
        byte[] packet = rewritten.equals(parse.sql())
                ? message.toPacketBytes() : PostgresWireDecoder.encodeParse(parse, rewritten);
        write(backendOut, packet);
    }

    private void handleBind(PostgresWireDecoder decoder, PostgresWireDecoder.FrontendMessage message,
            OutputStream backendOut) throws IOException {
        PostgresWireDecoder.BindMessage bind = decoder.decodeBind(message);
        Instant bindStarted = Instant.now();
        relationalPortals.remove(bind.portalName());
        RelationalStatement relational = relationalStatements.get(bind.statementName());
        if (relational != null && !coordinator.isDiscardingUntilSync()) {
            try {
                // Parse/Describe responses may be buffered until Flush or Sync; drain them before taking ownership.
                write(backendOut, new byte[]{'H', 0, 0, 0, 4});
                BoundPortal[] bound = new BoundPortal[1];
                boolean prepared = runWithBackendOwned(() -> {
                    List<String> parameterValues = decoder.decodeBindParameters(message, relational.parameterTypeOids);
                    SpectrumSession currentSession = spectrumSession();
                    if (spectrumInterceptor.preparation().referencesExternalFunction(
                            relational.parse.sql(), currentSession)) {
                        BackendSql.RawParameters rawParameters = decoder.extractBindParameters(
                                message, relational.parameterTypeOids);
                        spectrumInterceptor.preparation().prepareTables(
                                relational.parse.sql(), currentSession, relationalBackend, parameterValues);
                        bound[0] = new BoundPortal(relational, parameterValues, rawParameters);
                    } else {
                        spectrumInterceptor.preparation().prepare(
                                relational.parse.sql(), currentSession, relationalBackend, parameterValues);
                    }
                    return true;
                });
                if (!prepared) {
                    throw new SpectrumReadException("58030", "Unable to prepare external query");
                }
                if (bound[0] != null) {
                    relationalPortals.put(bind.portalName(), bound[0]);
                }
            } catch (RuntimeException exception) {
                spectrumInterceptor.preparation().finishCycle(relationalBackend);
                writeParseSpectrumError(relational.parse.sql(), bindStarted, exception);
                return;
            }
        }
        ExtendedSpectrumExchange.PortalCursor replacedCursor = spectrumCursors.remove(bind.portalName());
        if (replacedCursor != null) {
            abandonSpectrumCursor(replacedCursor);
        }
        SpectrumInterceptor.Plan spectrumPlan = spectrumStatements.get(bind.statementName());
        if (spectrumPlan != null) {
            awaitPriorBackendResponses();
            flushActivePortal(bind.portalName());
            spectrumPortals.put(bind.portalName(), spectrumPlan);
            session.confirm(session.stageBind(bind.portalName(), bind.statementName()));
            write(client.getOutputStream(), backendFrame('2', EMPTY_BODY));
            return;
        }
        spectrumPortals.remove(bind.portalName());
        String boundStatementSql = session.statementSql(bind.statementName()).orElse(null);
        ExtendedQuerySession.Mutation mutation = session.stageBind(bind.portalName(), bind.statementName());
        coordinator.register(BackendResponseCoordinator.Operation.BIND, mutation, (type, body, bodyLength) -> {
            if (type == '2') {
                flushActivePortal(bind.portalName());
            } else if (type == 'E' && boundStatementSql != null) {
                String sqlState = QueryHistoryRecord.extractSqlState(body);
                recordQuery(boundStatementSql, QueryHistoryRecord.statusForError(sqlState), bindStarted,
                        QueryHistoryRecord.extractErrorMessage(body), 0L, 0L);
            }
        });
        write(backendOut, message.toPacketBytes());
    }

    private void handleDescribe(PostgresWireDecoder decoder, PostgresWireDecoder.FrontendMessage message,
            OutputStream backendOut) throws IOException {
        PostgresWireDecoder.TargetMessage describe = decoder.decodeDescribe(message);
        Instant describeStarted = Instant.now();
        SpectrumInterceptor.Plan spectrumPlan = describe.targetType() == 'S'
                ? spectrumStatements.get(describe.name())
                : spectrumPortals.get(describe.name());
        if (spectrumPlan != null) {
            String describeSql = describe.targetType() == 'S'
                    ? session.statementSql(describe.name()).orElse(null)
                    : session.portalSql(describe.name()).orElse(null);
            try {
                awaitPriorBackendResponses();
                if (describe.targetType() == 'S') {
                    // Describe(Statement) must answer with ParameterDescription before RowDescription
                    // or NoData; every Spectrum-owned Parse has zero parameters (handleParse only
                    // takes this path when parse.parameterTypeOids() is empty), so this is always 0.
                    write(client.getOutputStream(), backendFrame('t', new byte[]{0, 0}));
                }
                byte[] response = spectrumDescribeResponse(spectrumPlan);
                write(client.getOutputStream(), response);
            } catch (RuntimeException exception) {
                writeParseSpectrumError(describeSql, describeStarted, exception);
            }
            return;
        }
        BackendResponseCoordinator.Operation operation = describe.targetType() == 'S'
                ? BackendResponseCoordinator.Operation.DESCRIBE_STATEMENT
                : BackendResponseCoordinator.Operation.DESCRIBE_PORTAL;
        RelationalStatement relational = describe.targetType() == 'S' ? relationalStatements.get(describe.name()) : null;
        coordinator.register(operation, null, relational == null ? null : (type, body) -> {
            if (type == 't') {
                try {
                    relational.parameterTypeOids = PostgresWireDecoder.decodeParameterDescription(body);
                } catch (IOException expected) {
                    relational.parameterTypeOids = List.of();
                    LOG.debugv(expected, "Cannot read backend parameter types for statement {0}", describe.name());
                }
            }
        });
        write(backendOut, message.toPacketBytes());
    }

    /** {@code RowDescription} for a Spectrum SELECT, or {@code NoData} for a DDL statement, computed
     * entirely from catalog metadata so Describe never has to round-trip the real backend. */
    private static byte[] spectrumDescribeResponse(SpectrumInterceptor.Plan plan) {
        if (plan instanceof SpectrumInterceptor.Plan.Query query) {
            return rowDescription(SpectrumQueryRewriter.outputColumns(query.query(), query.table()));
        }
        return backendFrame('n', EMPTY_BODY);
    }

    private static byte[] rowDescription(List<SpectrumColumn> columns) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write((columns.size() >>> 8) & 0xFF);
        body.write(columns.size() & 0xFF);
        for (SpectrumColumn column : columns) {
            writeCString(body, column.name());
            writeInt32(body, 0);
            writeInt16(body, 0);
            writeInt32(body, column.type().postgresTypeOid());
            writeInt16(body, column.type().postgresTypeLength());
            writeInt32(body, -1);
            writeInt16(body, 0);
        }
        return backendFrame('T', body.toByteArray());
    }

    private static void writeInt32(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeInt16(ByteArrayOutputStream out, int value) {
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private void handleExecute(PostgresWireDecoder decoder, PostgresWireDecoder.FrontendMessage message,
            OutputStream backendOut) throws IOException {
        PostgresWireDecoder.ExecuteMessage execute = decoder.decodeExecute(message);
        String auditSql = session.portalSql(execute.portalName()).orElse(null);
        if (auditSql != null) {
            publishActivity(auditSql);
        }
        SpectrumInterceptor.Plan spectrumPlan = spectrumPortals.get(execute.portalName());
        if (spectrumPlan != null) {
            String spectrumSql = auditSql != null ? auditSql
                    : (spectrumPlan instanceof SpectrumInterceptor.Plan.ExternalDdl ddl ? ddl.sql() : null);
            BackendResponseCoordinator.Ticket ticket = coordinator.register(
                    BackendResponseCoordinator.Operation.EXECUTE, null);
            runExtendedSpectrumWithBackendOwned(spectrumPlan, execute.portalName(), execute.maxRows(),
                    ticket, spectrumSql);
            return;
        }
        BoundPortal boundPortal = relationalPortals.get(execute.portalName());
        if (boundPortal != null && !boundPortal.prepared && !coordinator.isDiscardingUntilSync()) {
            Instant prepareStarted = Instant.now();
            try {
                write(backendOut, new byte[]{'H', 0, 0, 0, 4});
                boolean prepared = runWithBackendOwned(() -> {
                    spectrumInterceptor.preparation().prepareExternalFunctions(
                            boundPortal.statement.parse.sql(), spectrumSession(), relationalBackend,
                            boundPortal.parameterValues, boundPortal.rawParameters);
                    return true;
                });
                if (!prepared) {
                    throw new SpectrumReadException("58030", "Unable to prepare external function call");
                }
                boundPortal.prepared = true;
                udfStateDirty = true;
            } catch (RuntimeException exception) {
                udfStateDirty = true;
                spectrumInterceptor.preparation().finishCycle(relationalBackend);
                writeParseSpectrumError(boundPortal.statement.parse.sql(), prepareStarted, exception);
                return;
            }
        } else if (boundPortal == null && udfStateDirty && spectrumInterceptor != null
                && spectrumInterceptor.preparation() != null && !coordinator.isDiscardingUntilSync()
                && coordinator.lastReadyStatus() != 'E') {
            try {
                write(backendOut, new byte[]{'H', 0, 0, 0, 4});
                boolean cleared = runWithBackendOwned(() -> {
                    resetUdfState(relationalBackend);
                    return true;
                });
                if (!cleared) {
                    LOG.debug("Backend stayed busy; external function state is reset before a later Execute");
                }
            } catch (RuntimeException exception) {
                LOG.debugv(exception, "Could not reset external function state before Execute");
            }
        }
        CopyStatementParser.S3Statement statement = session.portal(execute.portalName()).orElse(null);
        String statementName = session.portalStatementName(execute.portalName()).orElse("");
        BackendResponseCoordinator.FrameObserver observer = statement != null || auditSql == null
                ? null
                : extendedExecuteObserver(execute.portalName(), statementName, auditSql);
        BackendResponseCoordinator.Ticket ticket = coordinator.register(
                BackendResponseCoordinator.Operation.EXECUTE, null, observer);
        if (statement == null) {
            write(backendOut, message.toPacketBytes());
            return;
        }
        runExtendedWithBackendOwned(message, statement, ticket, auditSql);
    }

    private void runExtendedSpectrumWithBackendOwned(SpectrumInterceptor.Plan plan, String portalName, int maxRows,
            BackendResponseCoordinator.Ticket ticket, String rawSql) throws IOException {
        if (!coordinator.canOwnExtendedExecute(ticket)) {
            write(backend.getOutputStream(), backendFrame('H', EMPTY_BODY));
        }
        BackendResponseCoordinator.GateResult gate;
        try {
            gate = coordinator.awaitExtendedExecuteTurn(ticket);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while awaiting Spectrum Execute turn", e);
        }
        if (gate != BackendResponseCoordinator.GateResult.READY) {
            return;
        }

        long deadlineNanos = System.nanoTime() + PUMP_PARK_WAIT_MS * 1_000_000L;
        boolean locked = false;
        while (!pumpFinished && System.nanoTime() < deadlineNanos) {
            try {
                long remainingMillis = Math.max(1L,
                        TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                locked = backendLock.tryLock(Math.min(PUMP_PARK_WAIT_MS, remainingMillis), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while acquiring Spectrum Execute ownership", e);
            }
            if (!locked) {
                continue;
            }
            if (pumpBetweenMessages) {
                break;
            }
            backendLock.unlock();
            locked = false;
        }
        if (!locked || !pumpBetweenMessages || pumpFinished) {
            if (locked) {
                backendLock.unlock();
            }
            throw new IOException("Could not take backend ownership for Spectrum Execute");
        }
        try {
            backend.setSoTimeout(EXCHANGE_READ_TIMEOUT_MS);
            SpectrumInterceptor.Plan executionPlan = plan instanceof SpectrumInterceptor.Plan.ExternalDdl ddl
                    ? new SpectrumInterceptor.Plan.ExternalDdl(ddl.sql(), spectrumSession()) : plan;
            ExtendedSpectrumExchange.execute(client, backend, executionPlan, spectrumInterceptor, clusterAccountId, databaseName,
                    coordinator, ticket, portalName, maxRows, spectrumCursors, rawSql, this::recordQuery);
        } finally {
            try {
                backend.setSoTimeout(PUMP_READ_TIMEOUT_MS);
            } catch (IOException e) {
                LOG.debugv(e, "could not restore backend read timeout (socket closing)");
            }
            backendLock.unlock();
        }
    }

    private void handleClose(PostgresWireDecoder decoder, PostgresWireDecoder.FrontendMessage message,
            OutputStream backendOut) throws IOException {
        PostgresWireDecoder.TargetMessage close = decoder.decodeClose(message);
        boolean spectrumOwned;
        if (close.targetType() == 'S') {
            RelationalStatement closedRelational = relationalStatements.remove(close.name());
            if (closedRelational != null) {
                relationalPortals.values().removeIf(portal -> portal.statement == closedRelational);
            }
            SpectrumInterceptor.Plan closedPlan = spectrumStatements.remove(close.name());
            spectrumOwned = closedPlan != null;
            if (closedPlan != null) {
                abandonStatementPortals(closedPlan);
            }
        } else {
            relationalPortals.remove(close.name());
            spectrumOwned = spectrumPortals.remove(close.name()) != null;
            ExtendedSpectrumExchange.PortalCursor cursor = spectrumCursors.remove(close.name());
            if (cursor != null) {
                // The portal is closed before the client exhausted it (fetch-size cursor abandoned
                // mid-stream): the temp table has no other owner and would otherwise leak until the
                // backend session ends, so drop it now.
                abandonSpectrumCursor(cursor);
            }
        }
        if (spectrumOwned) {
            // Parse/Bind for a spectrum-owned statement or portal never reached the real backend
            // (they are synthesized locally, see handleParse/handleBind), so the backend has never
            // heard of this name either: forwarding Close would draw a spurious "does not exist" error.
            awaitPriorBackendResponses();
            session.confirm(session.stageClose(close.targetType(), close.name()));
            write(client.getOutputStream(), backendFrame('3', EMPTY_BODY));
            return;
        }
        ExtendedQuerySession.Mutation mutation = session.stageClose(close.targetType(), close.name());
        coordinator.register(BackendResponseCoordinator.Operation.CLOSE, mutation, (type, body, bodyLength) -> {
            if (type == '3') {
                if (close.targetType() == 'P') {
                    flushActivePortal(close.name());
                } else if (close.targetType() == 'S') {
                    flushActiveStatementPortals(close.name());
                }
            }
        });
        write(backendOut, message.toPacketBytes());
    }

    /** Closing a prepared statement also closes every portal created from it. */
    private void abandonStatementPortals(SpectrumInterceptor.Plan closedPlan) throws IOException {
        List<ExtendedSpectrumExchange.PortalCursor> abandoned = new ArrayList<>();
        Iterator<Map.Entry<String, SpectrumInterceptor.Plan>> portals = spectrumPortals.entrySet().iterator();
        while (portals.hasNext()) {
            Map.Entry<String, SpectrumInterceptor.Plan> portal = portals.next();
            if (portal.getValue() == closedPlan) {
                portals.remove();
                ExtendedSpectrumExchange.PortalCursor cursor = spectrumCursors.remove(portal.getKey());
                if (cursor != null) {
                    abandoned.add(cursor);
                }
            }
        }
        for (ExtendedSpectrumExchange.PortalCursor cursor : abandoned) {
            abandonSpectrumCursor(cursor);
        }
    }

    private void abandonSpectrumCursor(ExtendedSpectrumExchange.PortalCursor cursor) throws IOException {
        runWithBackendOwned(() -> {
            ExtendedSpectrumExchange.abandon(spectrumInterceptor, backend, cursor);
            return true;
        });
        recordQuery(cursor.sql(), QueryHistoryRecord.STATUS_SUCCESS, cursor.started(), null,
                cursor.totalDelivered(), cursor.totalBytes());
    }

    private void flushRemainingSpectrumCursors() {
        for (ExtendedSpectrumExchange.PortalCursor cursor : spectrumCursors.values()) {
            recordQuery(cursor.sql(), QueryHistoryRecord.STATUS_SUCCESS, cursor.started(), null,
                    cursor.totalDelivered(), cursor.totalBytes());
        }
        spectrumCursors.clear();
    }

    /** A COPY JOB statement becomes a call on the cluster catalog, then Redshift DDL is made PostgreSQL's. */
    private String rewriteSql(String sql) {
        String statement = CopyJobSql.rewrite(sql, false);
        return RedshiftSqlInterceptor.rewrite(statement);
    }

    private String rewriteSuperNavigation(String sql, boolean extendedQuery, OutputStream backendOut)
            throws IOException {
        if (!RedshiftSuperSqlRewriter.mightContainSuperNavigation(sql)) {
            return sql;
        }
        Set<RedshiftSuperSqlRewriter.TableRef> refs = RedshiftSuperSqlRewriter.extractTableReferences(sql);
        if (refs.isEmpty()) {
            return RedshiftSuperSqlRewriter.rewrite(sql, RedshiftSuperSqlRewriter.SuperColumnResolver.EMPTY);
        }
        if (coordinator.lastReadyStatus() == 'E'
                || (extendedQuery && (coordinator.isDiscardingUntilSync() || relationalBackend.isFailedUntilSync()))) {
            return sql;
        }
        if (extendedQuery) {
            write(backendOut, new byte[]{'H', 0, 0, 0, 4});
        }
        RedshiftSuperSqlRewriter.SuperColumnResolver[] resolved =
                new RedshiftSuperSqlRewriter.SuperColumnResolver[1];
        boolean owned = runWithBackendOwned(() -> {
            BackendSql lookupBackend = extendedQuery ? relationalBackend : new PostgresBackendSession(backend);
            resolved[0] = SuperCatalogLookup.resolve(refs, lookupBackend);
            return true;
        });
        if (!owned || resolved[0] == null) {
            return sql;
        }
        return RedshiftSuperSqlRewriter.rewrite(sql, resolved[0]);
    }

    private CopyStatementParser.S3Statement parseS3Statement(String sql) {
        if (CopyJobSql.matches(sql) && CopyJobSql.runName(sql) == null) {
            return null;
        }
        try {
            return CopyStatementParser.parse(sql, defaultIamRoleArn);
        } catch (RuntimeException e) {
            LOG.warnv("CopyStatementParser failed, forwarding original statement: {0}", e.getMessage());
            return null;
        }
    }

    private void runExtendedWithBackendOwned(PostgresWireDecoder.FrontendMessage executeFrame,
            CopyStatementParser.S3Statement statement, BackendResponseCoordinator.Ticket ticket,
            String rawSql) throws IOException {
        write(backend.getOutputStream(), new byte[]{'H', 0, 0, 0, 4});
        BackendResponseCoordinator.GateResult gate;
        try {
            gate = coordinator.awaitExtendedExecuteTurn(ticket);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while awaiting Extended Query backend ownership", e);
        }
        if (gate != BackendResponseCoordinator.GateResult.READY) {
            return;
        }

        long deadlineNanos = System.nanoTime() + PUMP_PARK_WAIT_MS * 1_000_000L;
        boolean locked = false;
        while (!pumpFinished && System.nanoTime() < deadlineNanos) {
            try {
                long remainingMillis = Math.max(1L,
                        TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                locked = backendLock.tryLock(Math.min(PUMP_PARK_WAIT_MS, remainingMillis), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while acquiring Extended Query backend ownership", e);
            }
            if (!locked) {
                continue;
            }
            if (pumpBetweenMessages) {
                break;
            }
            backendLock.unlock();
            locked = false;
        }
        if (!locked || !pumpBetweenMessages || pumpFinished) {
            if (locked) {
                backendLock.unlock();
            }
            throw new IOException("Could not take backend ownership for Extended Query Execute");
        }
        try {
            backend.setSoTimeout(EXCHANGE_READ_TIMEOUT_MS);
            ExtendedS3Exchange.execute(client, backend, executeFrame, statement, s3Service, iamService,
                    roleCaller, coordinator, ticket, copyBackend, parquetWriter,
                    rawSql, queryHistorySink, serverless);
        } finally {
            try {
                backend.setSoTimeout(PUMP_READ_TIMEOUT_MS);
            } catch (IOException e) {
                LOG.debugv(e, "could not restore backend read timeout (socket closing)");
            }
            backendLock.unlock();
        }
    }

    private void finishCopyCycle(BackendResponseCoordinator.Ticket sync, OutputStream output) throws IOException {
        finishCopyCycle(sync, output, false);
    }

    private void finishCopyCycle(BackendResponseCoordinator.Ticket sync, OutputStream output, boolean consumeSync)
            throws IOException {
        write(output, new byte[]{'H', 0, 0, 0, 4});
        try {
            if (!coordinator.awaitSyncTurn(sync, EXCHANGE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw new IOException("Timed out awaiting prior COPY cycle responses");
            }
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(EXCHANGE_READ_TIMEOUT_MS);
            while (true) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0 || !backendLock.tryLock(remaining, TimeUnit.NANOSECONDS)) {
                    throw new IOException("Timed out awaiting COPY transaction completion");
                }
                if (pumpBetweenMessages) {
                    break;
                }
                backendLock.unlock();
                LockSupport.parkNanos(BUSY_BACKOFF_NANOS);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted awaiting COPY transaction completion", exception);
        }
        try {
            backend.setSoTimeout(EXCHANGE_READ_TIMEOUT_MS);
            boolean failed = coordinator.extendedCycleFailed();
            try {
                copyBackend.finish(failed);
            } catch (S3TransferException e) {
                copyBackend.recover();
                coordinator.discardUntilSync();
                write(client.getOutputStream(), PostgresWire.frame('E',
                        S3CopySimulator.errorBody(e.sqlState(), e.getMessage())));
            }
            if (consumeSync) {
                onOwnedExecuteFailed();
                copyBackend.synchronize();
                byte[] status = new byte[]{(byte) copyBackend.readyStatus()};
                coordinator.onBackendFrame('Z', status);
                copyBackend.onClientReady((char) status[0]);
                relationalBackend.onSync();
                completeUserChanges(status);
            }
        } finally {
            try {
                backend.setSoTimeout(PUMP_READ_TIMEOUT_MS);
            } finally {
                backendLock.unlock();
            }
        }
    }

    private static void write(OutputStream out, byte[] packet) throws IOException {
        out.write(packet);
        out.flush();
    }

    private static byte[] commandComplete(String tag) {
        return backendFrame('C', tag.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] readyForQuery(char status) {
        return backendFrame('Z', new byte[]{(byte) status});
    }

    private static byte[] errorResponse(String sqlState, String message) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write('S');
        writeCString(body, "ERROR");
        body.write('C');
        writeCString(body, sqlState);
        body.write('M');
        writeCString(body, message == null ? "Spectrum statement failed" : message);
        body.write(0);
        return backendFrame('E', body.toByteArray());
    }

    private static byte[] backendFrame(char type, byte[] body) {
        int length = body.length + 4;
        byte[] frame = new byte[body.length + 5];
        frame[0] = (byte) type;
        frame[1] = (byte) (length >>> 24);
        frame[2] = (byte) (length >>> 16);
        frame[3] = (byte) (length >>> 8);
        frame[4] = (byte) length;
        System.arraycopy(body, 0, frame, 5, body.length);
        return frame;
    }

    private static void writeCString(ByteArrayOutputStream out, String value) {
        out.writeBytes(value.getBytes(StandardCharsets.UTF_8));
        out.write(0);
    }

    /**
     * Runs an autocommit Simple Query statement that calls an external function inside one transaction together
     * with its collect passes, so {@code now()} and the other transaction-time values the calls are keyed on stay
     * the same from the first pass to the statement itself. The bridge owns the backend for the whole exchange,
     * relays the statement's response, and reports the transaction closed once it has committed or rolled back.
     *
     * @return {@code false} when the statement is not a plain forwarded one or the backend could not be owned, so
     *         the caller handles it the usual way
     */
    private boolean runExternalFunctionStatementInOneTransaction(String sql, boolean usesFederatedTable,
                                                                  Instant queryStarted)
            throws IOException {
        return runWithBackendOwned(() -> {
            PostgresBackendSession backendSql = new PostgresBackendSession(backend);
            BackendSql preparedBackend = backendSql;
            SpectrumSession autocommit = spectrumSession();
            boolean transactionStarted = false;
            try {
                if (!(spectrumInterceptor.plan(sql, autocommit, backendSql) instanceof SpectrumInterceptor.Plan.Forward)) {
                    return false;
                }
                if (usesFederatedTable) {
                    backendSql.execute("BEGIN");
                    transactionStarted = true;
                    preparedBackend = new PostgresBackendSession(backend, false);
                    spectrumInterceptor.preparation().prepareTables(sql, autocommit, preparedBackend, List.of());
                } else {
                    spectrumInterceptor.preparation().prepareTables(sql, autocommit, backendSql, List.of());
                    backendSql.execute("BEGIN");
                    transactionStarted = true;
                }
            } catch (RuntimeException exception) {
                if (transactionStarted) {
                    endOwnedTransaction(backendSql, preparedBackend, true);
                }
                writeSimpleSpectrumError(sql, queryStarted, exception);
                return true;
            }
            try {
                spectrumInterceptor.preparation().prepareExternalFunctions(sql, spectrumSession(true), backendSql, List.of(), null);
            } catch (RuntimeException exception) {
                endOwnedTransaction(backendSql, preparedBackend, true);
                writeSimpleSpectrumError(sql, queryStarted, exception);
                return true;
            }
            return executeOwnedTransactionStatement(sql, backendSql, preparedBackend);
        });
    }

    /**
     * Wraps a standalone federated Simple Query in one backend transaction so all tables it reads are
     * locked and materialized under a single consistent snapshot through execution.
     */
    private boolean runFederatedStatementInOneTransaction(String sql, Instant queryStarted) throws IOException {
        return runWithBackendOwned(() -> {
            PostgresBackendSession backendSql = new PostgresBackendSession(backend);
            BackendSql preparedBackend = new PostgresBackendSession(backend, false);
            SpectrumSession autocommit = spectrumSession();
            boolean transactionStarted = false;
            try {
                if (!(spectrumInterceptor.plan(sql, autocommit, backendSql) instanceof SpectrumInterceptor.Plan.Forward)) {
                    return false;
                }
                backendSql.execute("BEGIN");
                transactionStarted = true;
                spectrumInterceptor.preparation().prepare(sql, autocommit, preparedBackend);
            } catch (RuntimeException exception) {
                if (transactionStarted) {
                    endOwnedTransaction(backendSql, preparedBackend, true);
                }
                writeSimpleSpectrumError(sql, queryStarted, exception);
                return true;
            }
            return executeOwnedTransactionStatement(sql, backendSql, preparedBackend);
        });
    }

    private boolean executeOwnedTransactionStatement(String sql, PostgresBackendSession backendSql,
                                                   BackendSql preparedBackend)
            throws IOException {
        String statement = sql;
        try {
            statement = rewriteSql(sql);
        } catch (RuntimeException e) {
            LOG.warnv("RedshiftSqlInterceptor failed, forwarding original query: {0}", e.getMessage());
        }
        write(backend.getOutputStream(), PostgresWireDecoder.encodeQuery(statement));
        boolean failed = relayUntilReady(auditResponses(sql));
        RuntimeException commitFailure = endOwnedTransaction(backendSql, preparedBackend, failed);
        if (commitFailure != null) {
            write(client.getOutputStream(),
                    errorResponse(spectrumSqlState(commitFailure), commitFailure.getMessage()));
        }
        byte[] idle = new byte[]{'I'};
        write(client.getOutputStream(), readyForQuery('I'));
        coordinator.onBackendFrame('Z', idle);
        completeUserChanges(idle);
        return true;
    }

    /**
     * Relays the backend's response to one Simple Query to the client, holding back its ReadyForQuery because the
     * transaction the bridge opened around it is still to be ended.
     *
     * @return whether the statement failed
     */
    private boolean relayUntilReady(BackendResponseCoordinator.FrameObserver audit) throws IOException {
        PostgresWireDecoder decoder = new PostgresWireDecoder(backend.getInputStream());
        OutputStream out = client.getOutputStream();
        boolean failed = false;
        PostgresWireDecoder.FrontendMessage message = decoder.nextMessage();
        while (message != null) {
            if (message.type() == 'Z') {
                out.flush();
                return failed;
            }
            if (message.type() == 'E') {
                failed = true;
            }
            audit.accept(message.type(), message.body(), message.body().length);
            out.write(message.toPacketBytes());
            message = decoder.nextMessage();
        }
        throw new IOException("PostgreSQL closed before ReadyForQuery");
    }

    /**
     * Commits, or rolls back after a failure, the transaction the bridge opened around a statement, and publishes
     * or drops the external table state it staged.
     *
     * @return the failure of a COMMIT, which the client has not been told about yet; null otherwise
     */
    private RuntimeException endOwnedTransaction(PostgresBackendSession backendSql, BackendSql preparedBackend,
                                                 boolean failed) {
        RuntimeException commitFailure = null;
        try {
            backendSql.execute(failed ? "ROLLBACK" : "COMMIT");
        } catch (RuntimeException exception) {
            if (failed) {
                LOG.warnv(exception, "Could not roll back the transaction around an external function statement");
            } else {
                commitFailure = exception;
            }
        }
        if (failed || commitFailure != null) {
            spectrumInterceptor.preparation().finishCycle(preparedBackend);
            if (preparedBackend != relationalBackend) {
                spectrumInterceptor.preparation().finishCycle(relationalBackend);
            }
        } else {
            spectrumInterceptor.preparation().finishCycle(preparedBackend, true);
            if (preparedBackend != relationalBackend) {
                spectrumInterceptor.preparation().finishCycle(relationalBackend, true);
            }
        }
        return commitFailure;
    }

    private void writeSimpleSpectrumError(String sql, Instant started, RuntimeException exception) throws IOException {
        onUdfResetRolledBack();
        coordinator.register(BackendResponseCoordinator.Operation.SIMPLE_QUERY, null);
        String sqlState = spectrumSqlState(exception);
        write(client.getOutputStream(), errorResponse(sqlState, exception.getMessage()));
        reportLocalReady();
        recordQuery(sql, QueryHistoryRecord.statusForError(sqlState), started, exception.getMessage(), 0L, 0L);
    }

    /** A query answered locally never reaches the backend, so its transaction state must be reported unchanged. */
    private void reportLocalReady() throws IOException {
        char status = coordinator.lastReadyStatus();
        write(client.getOutputStream(), readyForQuery(status));
        coordinator.onBackendFrame('Z', new byte[]{(byte) status});
    }

    private void writeParseSpectrumError(String sql, Instant started, RuntimeException exception) throws IOException {
        onUdfResetRolledBack();
        session.clear();
        relationalPortals.clear();
        extendedSpectrumError = true;
        awaitPriorBackendResponses();
        String sqlState = spectrumSqlState(exception);
        write(client.getOutputStream(), errorResponse(sqlState, exception.getMessage()));
        recordQuery(sql, QueryHistoryRecord.statusForError(sqlState), started, exception.getMessage(), 0L, 0L);
    }

    /**
     * Waits until any earlier pipelined backend query (such as a {@code BEGIN} dispatched by
     * {@code setAutoCommit(false)}) has finished streaming its response to the client. This
     * prevents synthesized Spectrum responses (e.g. {@code ParseComplete}, {@code BindComplete},
     * {@code RowDescription}) from racing and overtaking earlier backend responses on the wire.
     */
    private void awaitPriorBackendResponses() throws IOException {
        long deadlineNanos = System.nanoTime() + PUMP_PARK_WAIT_MS * 1_000_000L;
        while (!pumpFinished) {
            try {
                if (coordinator.awaitIdle(PUMP_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for prior backend responses", e);
            }
            if (System.nanoTime() >= deadlineNanos) {
                throw new IOException("Backend did not go idle in time before local Spectrum response");
            }
        }
    }

    private static String spectrumSqlState(RuntimeException exception) {
        if (exception instanceof SpectrumSqlException spectrumSqlException) {
            return spectrumSqlException.sqlState();
        }
        if (exception instanceof SpectrumReadException spectrumReadException) {
            return spectrumReadException.sqlState();
        }
        if (exception instanceof IllegalArgumentException) {
            return "22023";
        }
        LOG.warnv(exception, "External query preparation failed unexpectedly");
        return "58030";
    }

    /**
     * Take exclusive ownership of an idle backend at a wire-message boundary, run {@code exchange},
     * then release it. Returns {@code false} if the backend could not be caught idle within the
     * ownership budget ({@link #PUMP_PARK_WAIT_MS} outside tests); the caller must then forward the
     * original {@code 'Q'} unmodified.
     */
    boolean runWithBackendOwned(BackendExchange exchange) throws IOException {
        long deadlineNanos = System.nanoTime() + ownershipWaitMillis * 1_000_000L;
        while (true) {
            if (pumpFinished) {
                return false;
            }
            try {
                if (!coordinator.awaitIdle(PUMP_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    if (System.nanoTime() >= deadlineNanos) {
                        LOG.warn("backend did not go idle in time; forwarding the COPY unintercepted");
                        return false;
                    }
                    continue;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while waiting for backend responses", e);
            }
            boolean locked;
            try {
                // One queued wait for the rest of the budget: a fair-lock waiter that times out and retries
                // can miss every handoff to an idle pump, which takes the lock back as soon as it releases it.
                long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
                locked = backendLock.tryLock(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while acquiring the backend lock", e);
            }
            if (!locked) {
                // A timed tryLock returns false only once the whole remaining budget has elapsed.
                LOG.warn("could not take the backend stream in time; forwarding the COPY unintercepted");
                return false;
            }
            boolean backendBusy;
            try {
                backendBusy = !pumpBetweenMessages;
                if (!backendBusy || pumpFinished) {
                    backend.setSoTimeout(EXCHANGE_READ_TIMEOUT_MS);
                    try {
                        return exchange.run();
                    } finally {
                        try {
                            backend.setSoTimeout(PUMP_READ_TIMEOUT_MS);
                        } catch (IOException e) {
                            LOG.debugv(e, "could not restore backend read timeout (socket closing)");
                        }
                    }
                }
            } finally {
                backendLock.unlock();
            }
            if (System.nanoTime() >= deadlineNanos) {
                LOG.warn("backend did not go idle in time; forwarding the COPY unintercepted");
                return false;
            }
            LockSupport.parkNanos(BUSY_BACKOFF_NANOS);
        }
    }

    private void pumpBackendToClient() {
        WireFrameTracker tracker = WireFrameTracker.observing((type, body, bodyLength) -> {
            // Publish or drop pending preparation state before the coordinator reports the backend idle,
            // so the next preparation already sees a schema bound by a committed CREATE EXTERNAL SCHEMA.
            if (spectrumInterceptor != null && spectrumInterceptor.preparation() != null) {
                if (type == 'E') {
                    onUdfResetRolledBack();
                    spectrumInterceptor.preparation().finishCycle(relationalBackend);
                }
                if (type == 'C' && "ROLLBACK\0".equals(new String(body, StandardCharsets.UTF_8))) {
                    // Loads are dropped on every rollback; bindings and Glue tables only once ReadyForQuery
                    // reports the transaction closed, because ROLLBACK TO SAVEPOINT keeps it open.
                    onUdfResetRolledBack();
                    rolledBackInCycle = true;
                    spectrumInterceptor.preparation().discardPendingLoads(relationalBackend);
                }
                if (type == 'Z' && body.length > 0 && body[0] == 'I') {
                    udfResetRevertible = false;
                    if (rolledBackInCycle) {
                        spectrumInterceptor.preparation().finishCycle(relationalBackend);
                    } else {
                        spectrumInterceptor.preparation().finishCycle(relationalBackend, true);
                    }
                }
                if (type == 'Z') {
                    rolledBackInCycle = false;
                }
            }
            if (type == 'E') {
                relationalBackend.onBackendError();
            }
            if (type == 'E') {
                auditCycleFailed = true;
                copyBackend.onBackendError();
            }
            coordinator.onBackendFrame(type, body, bodyLength);
            if (type == 'Z') {
                relationalBackend.onSync();
                if (body.length > 0) {
                    char readyStatus = (char) body[0];
                    copyBackend.onClientReady(readyStatus);
                    if (readyStatus == 'I') {
                        flushAllActivePortals();
                    }
                }
                completeUserChanges(body);
            }
        });
        try {
            InputStream backendIn = backend.getInputStream();
            OutputStream clientOut = client.getOutputStream();
            byte[] buffer = new byte[8192];
            while (true) {
                backendLock.lockInterruptibly();
                try {
                    int read;
                    try {
                        read = backendIn.read(buffer);
                    } catch (SocketTimeoutException e) {
                        continue;
                    }
                    if (read == -1) {
                        break;
                    }
                    // The client can send its next Parse as soon as ReadyForQuery reaches it.
                    tracker.consume(buffer, 0, read);
                    pumpBetweenMessages = tracker.betweenMessages();
                    clientOut.write(buffer, 0, read);
                    clientOut.flush();
                } finally {
                    backendLock.unlock();
                }
            }
        } catch (IOException e) {
            LOG.debugv(e, "backend->client pump ended");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            flushAllActivePortals();
            pumpFinished = true;
            coordinator.close();
            closeQuietly(client, "client");
            closeQuietly(backend, "backend");
        }
    }

    private void publishActivity(String sql) {
        if (auditLogPublisher == null) {
            return;
        }
        auditLogPublisher.publishRegisteredActivity(clusterAccountId, SpectrumSession.clusterIdentifier(clusterKey),
                databaseName, databaseUser, sql);
    }

    private BackendResponseCoordinator.FrameObserver parseErrorResponses(String sql) {
        if (queryHistorySink == null) {
            return null;
        }
        Instant started = Instant.now();
        return (type, body, bodyLength) -> {
            if (type == 'E') {
                String sqlState = QueryHistoryRecord.extractSqlState(body);
                recordQuery(sql, QueryHistoryRecord.statusForError(sqlState), started,
                        QueryHistoryRecord.extractErrorMessage(body), 0L, 0L);
            }
        };
    }

    private BackendResponseCoordinator.FrameObserver auditResponses(String sql) {
        ArrayDeque<String> commands = new ArrayDeque<>(RedshiftAuditSql.statements(sql));
        Instant[] statementStart = new Instant[]{Instant.now()};
        long[] returnedRows = new long[1];
        long[] returnedBytes = new long[1];
        return (type, body, bodyLength) -> {
            if (type == 'D') {
                returnedRows[0]++;
                returnedBytes[0] += Math.max(0L, bodyLength);
                return;
            }
            if (type == 'E') {
                String failedCommand = commands.pollFirst();
                if (failedCommand == null) {
                    failedCommand = sql;
                }
                if (queryHistorySink != null) {
                    String sqlState = QueryHistoryRecord.extractSqlState(body);
                    String message = QueryHistoryRecord.extractErrorMessage(body);
                    recordQuery(failedCommand, QueryHistoryRecord.statusForError(sqlState), statementStart[0],
                            message != null ? message : "Query failed", returnedRows[0], returnedBytes[0]);
                }
                returnedRows[0] = 0L;
                returnedBytes[0] = 0L;
                statementStart[0] = Instant.now();
                return;
            }
            if (type != 'C') {
                return;
            }
            String command = commands.pollFirst();
            if (command == null) {
                return;
            }
            String tag = new String(body, StandardCharsets.UTF_8).replace("\0", "");
            copyBackend.onClientCommand(command, tag);
            if (tag.equals("ROLLBACK") && RedshiftAuditSql.savepoint(command) == null) {
                coordinator.transactionEnded();
            }
            if (auditLogPublisher != null) {
                auditUserChanges.complete(command, tag);
                publishCompletedUserChanges();
            }
            if (queryHistorySink != null) {
                recordQuery(command, QueryHistoryRecord.STATUS_SUCCESS, statementStart[0], null,
                        returnedRows[0], returnedBytes[0]);
            }
            returnedRows[0] = 0L;
            returnedBytes[0] = 0L;
            statementStart[0] = Instant.now();
        };
    }

    private BackendResponseCoordinator.FrameObserver extendedExecuteObserver(
            String portalName, String statementName, String sql) {
        Instant batchStart = Instant.now();
        return (type, body, bodyLength) -> {
            if (type == 'D') {
                synchronized (activePortals) {
                    PortalExecution exec = activePortals.computeIfAbsent(portalName,
                            ignored -> new PortalExecution(statementName, sql, batchStart));
                    exec.returnedRows++;
                    exec.returnedBytes += Math.max(0L, bodyLength);
                }
                return;
            }
            if (type == 's') {
                synchronized (activePortals) {
                    activePortals.computeIfAbsent(portalName,
                            ignored -> new PortalExecution(statementName, sql, batchStart));
                }
                return;
            }
            if (type == 'I') {
                synchronized (activePortals) {
                    activePortals.remove(portalName);
                }
                return;
            }
            if (type == 'E') {
                PortalExecution exec;
                synchronized (activePortals) {
                    exec = activePortals.remove(portalName);
                }
                Instant started = exec != null ? exec.started : batchStart;
                long rows = exec != null ? exec.returnedRows : 0L;
                long bytes = exec != null ? exec.returnedBytes : 0L;
                String sqlState = QueryHistoryRecord.extractSqlState(body);
                String message = QueryHistoryRecord.extractErrorMessage(body);
                recordQuery(sql, QueryHistoryRecord.statusForError(sqlState), started,
                        message != null ? message : "Query failed", rows, bytes);
                return;
            }
            if (type != 'C') {
                return;
            }
            PortalExecution exec;
            synchronized (activePortals) {
                exec = activePortals.remove(portalName);
            }
            String tag = new String(body, StandardCharsets.UTF_8).replace("\0", "");
            copyBackend.onClientCommand(sql, tag);
            if (tag.equals("ROLLBACK") && RedshiftAuditSql.savepoint(sql) == null) {
                coordinator.transactionEnded();
            }
            if (auditLogPublisher != null) {
                auditUserChanges.complete(sql, tag);
                publishCompletedUserChanges();
            }
            Instant started = exec != null ? exec.started : batchStart;
            long rows = exec != null ? exec.returnedRows : 0L;
            long bytes = exec != null ? exec.returnedBytes : 0L;
            recordQuery(sql, QueryHistoryRecord.STATUS_SUCCESS, started, null, rows, bytes);
        };
    }

    private void flushActivePortal(String portalName) {
        PortalExecution exec;
        synchronized (activePortals) {
            exec = activePortals.remove(portalName);
        }
        if (exec != null) {
            recordQuery(exec.sql, QueryHistoryRecord.STATUS_SUCCESS, exec.started, null,
                    exec.returnedRows, exec.returnedBytes);
        }
    }

    private void flushActiveStatementPortals(String statementName) {
        List<PortalExecution> flushed = new ArrayList<>();
        synchronized (activePortals) {
            Iterator<Map.Entry<String, PortalExecution>> it = activePortals.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, PortalExecution> entry = it.next();
                if (statementName.equals(entry.getValue().statementName)) {
                    flushed.add(entry.getValue());
                    it.remove();
                }
            }
        }
        for (PortalExecution exec : flushed) {
            recordQuery(exec.sql, QueryHistoryRecord.STATUS_SUCCESS, exec.started, null,
                    exec.returnedRows, exec.returnedBytes);
        }
    }

    private void flushAllActivePortals() {
        List<PortalExecution> flushed;
        synchronized (activePortals) {
            if (activePortals.isEmpty()) {
                return;
            }
            flushed = new ArrayList<>(activePortals.values());
            activePortals.clear();
        }
        for (PortalExecution exec : flushed) {
            recordQuery(exec.sql, QueryHistoryRecord.STATUS_SUCCESS, exec.started, null,
                    exec.returnedRows, exec.returnedBytes);
        }
    }

    private void recordQuery(String sql, String status, Instant started, String errorMessage,
                             long returnedRows, long returnedBytes) {
        if (queryHistorySink == null || sql == null || sql.isBlank()) {
            return;
        }
        queryHistorySink.accept(QueryHistoryRecord.of(
                0, queryIdSupplier.getAsLong(), 0, databaseName, databaseUser,
                sql, status, started, Instant.now(), errorMessage,
                returnedRows, returnedBytes, serverless));
    }

    private static final class PortalExecution {
        final String statementName;
        final String sql;
        final Instant started;
        long returnedRows;
        long returnedBytes;

        PortalExecution(String statementName, String sql, Instant started) {
            this.statementName = statementName;
            this.sql = sql;
            this.started = started;
        }
    }

    private void completeUserChanges(byte[] readyStatus) {
        if (readyStatus.length > 0 && readyStatus[0] == 'I') {
            if (auditCycleFailed) {
                auditUserChanges.rollback();
            } else {
                auditUserChanges.commit();
            }
            publishCompletedUserChanges();
        }
        auditCycleFailed = false;
    }

    private void publishCompletedUserChanges() {
        for (UserChange change : auditUserChanges.drainCommitted()) {
            auditLogPublisher.publishRegisteredUserChange(clusterAccountId,
                    SpectrumSession.clusterIdentifier(clusterKey), databaseName, change.username(), change.action(),
                    change.oldUsername());
        }
    }

    private void closeQuietly(Socket socket, String which) {
        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        } catch (IOException e) {
            LOG.debugv(e, "error closing {0} socket", which);
        }
    }

    private static final class RelationalStatement {
        private final PostgresWireDecoder.ParseMessage parse;
        private volatile List<Integer> parameterTypeOids;

        private RelationalStatement(PostgresWireDecoder.ParseMessage parse) {
            this.parse = parse;
            this.parameterTypeOids = parse.parameterTypeOids();
        }
    }

    private static final class BoundPortal {
        private final RelationalStatement statement;
        private final List<String> parameterValues;
        private final BackendSql.RawParameters rawParameters;
        private boolean prepared;

        private BoundPortal(RelationalStatement statement, List<String> parameterValues,
                            BackendSql.RawParameters rawParameters) {
            this.statement = statement;
            this.parameterValues = parameterValues;
            this.rawParameters = rawParameters;
        }
    }

    /** Tracks frames while retaining bounded command tags, parameter types and ReadyForQuery status. */
    static final class WireFrameTracker {
        private static final int MAX_PARAMETER_DESCRIPTION_BYTES = 2 + 4 * 0xFFFF;
        private static final int MAX_ERROR_RESPONSE_BYTES = 4096;
        private final BackendResponseCoordinator.FrameObserver onFrame;
        private int headerBytesSeen = 0;
        private final byte[] header = new byte[5];
        private long bodyRemaining = 0;
        private long declaredBodyLength = 0;
        private char pendingType = 0;
        private byte readyStatus;
        private byte[] retainedBody = EMPTY_BODY;

        WireFrameTracker(FrameCompletion onFrame) {
            this.onFrame = (type, body, bodyLength) -> onFrame.accept(type, body);
        }

        private WireFrameTracker(BackendResponseCoordinator.FrameObserver onFrame, boolean unused) {
            this.onFrame = onFrame;
        }

        static WireFrameTracker observing(BackendResponseCoordinator.FrameObserver onFrame) {
            return new WireFrameTracker(onFrame, true);
        }

        boolean betweenMessages() {
            return headerBytesSeen == 0 && bodyRemaining == 0;
        }

        void consume(byte[] buf, int off, int len) {
            for (int i = off; i < off + len; i++) {
                if (bodyRemaining > 0) {
                    int current = buf[i] & 0xFF;
                    if (pendingType == 'Z' && declaredBodyLength == 1) {
                        readyStatus = (byte) current;
                    }
                    if (retainedBody.length > 0) {
                        retainedBody[(int) (declaredBodyLength - bodyRemaining)] = (byte) current;
                    }
                    bodyRemaining--;
                    if (bodyRemaining == 0) {
                        publishCompletion();
                    }
                    continue;
                }
                header[headerBytesSeen++] = buf[i];
                if (headerBytesSeen == 5) {
                    long msgLen = ((header[1] & 0xFFL) << 24) | ((header[2] & 0xFFL) << 16)
                            | ((header[3] & 0xFFL) << 8) | (header[4] & 0xFFL);
                    pendingType = (char) (header[0] & 0xFF);
                    bodyRemaining = Math.max(0, msgLen - 4);
                    declaredBodyLength = bodyRemaining;
                    boolean retain = pendingType == 'C' && bodyRemaining <= 128
                            || pendingType == 't' && bodyRemaining <= MAX_PARAMETER_DESCRIPTION_BYTES
                            || pendingType == 'E' && bodyRemaining <= MAX_ERROR_RESPONSE_BYTES;
                    retainedBody = retain ? new byte[(int) bodyRemaining] : EMPTY_BODY;
                    headerBytesSeen = 0;
                    if (bodyRemaining == 0) {
                        publishCompletion();
                    }
                }
            }
        }

        private void publishCompletion() {
            byte[] body = pendingType == 'Z' && declaredBodyLength == 1
                    ? new byte[]{readyStatus} : retainedBody;
            onFrame.accept(pendingType, body, declaredBodyLength);
        }
    }

    @FunctionalInterface
    interface FrameCompletion {
        void accept(char type, byte[] body);
    }
}
