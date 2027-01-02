package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3ConditionKeys;
import io.floci.aws.services.s3.S3Requests;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;

/**
 * Emulates {@code COPY <table> FROM 's3://bucket/keyOrPrefix'} and
 * {@code UNLOAD ('<select>') TO 's3://bucket/prefix'} by streaming data between {@link S3Service}
 * and the backing PostgreSQL container over a fabricated {@code COPY ... FROM STDIN} or
 * {@code COPY (...) TO STDOUT} exchange.
 *
 * <p>The caller must own the backend socket exclusively for the whole call: this class writes a
 * query and reads its response frames directly. Every exit path leaves the client with exactly one
 * response for its original {@code 'Q'} (a {@code CommandComplete}/{@code ReadyForQuery} on success,
 * a single {@code ErrorResponse}/{@code ReadyForQuery} on failure) and never closes the connection.
 */
public final class S3CopySimulator {

    private static final Logger LOG = Logger.getLogger(S3CopySimulator.class);

    private static final int LIST_PAGE_SIZE = 1000;
    private static final int CHUNK = 8192;

    // The two limits below are package-private and non-final only so unit tests can shrink them to
    // force multi-slice and over-limit paths on small inputs. Surefire runs a test class serially, and
    // each test restores the previous value in a finally block, so there is no cross-test interference.
    /** Default per-object size when the statement gives no MAXFILESIZE. Small because each slice is buffered in heap. */
    static long UNLOAD_TARGET_FILE_BYTES = 6L * 1024 * 1024;
    /** Whole-result ceiling; a larger UNLOAD is aborted rather than filling the in-memory S3 store. */
    static long UNLOAD_MAX_TOTAL_BYTES = 256L * 1024 * 1024;
    /** Decompressed size ceiling for one object when a COPY field-content option forces it into heap. */
    static long COPY_TRANSFORM_MAX_OBJECT_BYTES = 64L * 1024 * 1024;
    /** One expression per column of a table takes far less. */
    static final int JSON_PATHS_MAX_BYTES = 4 * 1024 * 1024;
    /** Shared across every connection: a transform holds the input plus about two further copies of it. */
    static final Semaphore COPY_TRANSFORM_HEAP_MIB = new Semaphore(192);
    private static final int COPY_TRANSFORM_HEAP_FACTOR = 3;
    private static final long UNLOAD_WARN_BYTES = 32L * 1024 * 1024;
    /** Shared across every connection so concurrent UNLOADs cannot multiply the per-slice heap cost without bound. */
    static final Semaphore UNLOAD_HEAP_MIB = new Semaphore(192);
    private static final int UNLOAD_INITIAL_MIB = 12;

    private static final String SQLSTATE_PROGRAM_LIMIT_EXCEEDED = "54000";
    private static final String SQLSTATE_CONFIGURATION_LIMIT_EXCEEDED = "53400";
    private static final String SQLSTATE_INSUFFICIENT_PRIVILEGE = "42501";
    private static final String SQLSTATE_INTERNAL = "XX000";

    private S3CopySimulator() {
    }

    private static void requireDefaultIamRole(CopyStatementParser.S3Statement statement) {
        if (statement.defaultIamRoleRequested() && statement.iamRoleArn() == null) {
            throw new S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    "No default IAM role is associated with the Redshift cluster", null);
        }
    }

    record CopyInput(CopyStatementParser.S3CopyFrom spec, List<String> keys, S3Service s3,
                     IamService iamService, RedshiftRoleAccess.RoleSession roleSession,
                     String expectedETag, String versionId, JsonPaths jsonPaths) {
        S3Object readObject(String key) {
            S3Object object = versionId != null
                    ? s3.getObject(spec.bucket(), key, versionId)
                    : s3.getObject(spec.bucket(), key);
            if (expectedETag != null && (object == null || !expectedETag.equals(object.getETag()))) {
                throw new S3TransferException(SQLSTATE_INTERNAL,
                        "S3 object s3://" + spec.bucket() + "/" + key + " changed during COPY", null);
            }
            return object;
        }
    }

    /**
     * The JSONPaths file of a COPY job, read with the first data file of a run. The others get the same mapping, so a
     * file replaced meanwhile counts from the next run on.
     */
    static final class JobJsonPaths {
        private boolean read;
        private JsonPaths paths;

        private JsonPaths get(Supplier<JsonPaths> file) {
            if (!read) {
                paths = file.get();
                read = true;
            }
            return paths;
        }
    }

    interface UnloadCollector extends AutoCloseable {
        void accept(byte[] body) throws IOException;

        void columns(List<RedshiftParquetWriter.Column> columns);

        void complete() throws IOException;

        void abort();

        @Override
        void close();
    }

    public static class S3TransferException extends RuntimeException {
        private final String sqlState;
        private final Map<Character, String> fields;

        public S3TransferException(String sqlState, String message, Throwable cause) {
            this(sqlState, message, cause, Map.of());
        }

        S3TransferException(String sqlState, String message, Throwable cause, Map<Character, String> fields) {
            super(message, cause);
            this.sqlState = sqlState;
            this.fields = Map.copyOf(fields);
        }

        Map<Character, String> fields() {
            return fields;
        }

        public String sqlState() {
            return sqlState;
        }

        /** Syntax or unsupported-feature states: retrying the same job cannot succeed until the job is fixed. */
        public static boolean isJobFailure(String sqlState) {
            return sqlState != null && (sqlState.startsWith("42") || "0A000".equals(sqlState));
        }
    }

    static S3TransferException transformedRecordTooLarge() {
        return new S3TransferException(SQLSTATE_PROGRAM_LIMIT_EXCEEDED,
                "COPY transformed record exceeds the size limit", null);
    }

    static CopyInput prepareCopy(CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService) {
        return prepareCopy(spec, s3, iamService, (String) null);
    }

    static CopyInput prepareCopy(CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                 String clusterAccountId) {
        return prepareCopy(spec, s3, iamService, new RedshiftRoleCaller(clusterAccountId, null));
    }

    static CopyInput prepareCopy(CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                 RedshiftRoleCaller caller) {
        return asKeyAccount(spec, s3, iamService,
                () -> prepareCopyScoped(spec, s3, iamService, caller, false, null, null, new JobJsonPaths()));
    }

    static CopyInput prepareObjectCopy(CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                       RedshiftRoleCaller caller) {
        return prepareObjectCopy(spec, s3, iamService, caller, null, null, new JobJsonPaths());
    }

    static CopyInput prepareObjectCopy(CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                       RedshiftRoleCaller caller,
                                       String expectedETag, String versionId, JobJsonPaths jsonPaths) {
        return asKeyAccount(spec, s3, iamService,
                () -> prepareCopyScoped(spec, s3, iamService, caller, true,
                        expectedETag, versionId, jsonPaths));
    }

    private static CopyInput prepareCopyScoped(CopyStatementParser.S3CopyFrom spec, S3Service s3,
                                               IamService iamService, RedshiftRoleCaller caller,
                                               boolean exactObject,
                                               String expectedETag, String versionId,
                                               JobJsonPaths jobJsonPaths) {
        requireDefaultIamRole(spec);
        RedshiftRoleAccess.RoleSession roleSession = resolveS3Session(spec.iamRoleArn(), spec.accessKeys(), s3,
                iamService, caller);
        try {
            try {
                if (spec.manifest()) {
                    authorizeCopyObject(spec, s3, iamService, roleSession, spec.keyOrPrefix());
                } else if (!exactObject) {
                    if (roleSession != null) {
                        RedshiftRoleAccess.authorizeSessionAction(s3, iamService, roleSession, spec.iamRoleArn(),
                                S3Requests.action(S3Requests.listing(spec.bucket(), spec.keyOrPrefix())),
                                s3BucketArn(spec.iamRoleArn(), spec.bucket(), s3),
                                S3ConditionKeys.listing(spec.bucket(), spec.keyOrPrefix()));
                        s3.authorizeSignedListBucket(roleSession.accessKeyId(), roleSession.sessionToken(), spec.bucket(),
                                spec.keyOrPrefix());
                    } else {
                        s3.authorizeAnonymousListBucket(spec.bucket());
                    }
                }
            } catch (AwsException e) {
                throw accessDenied(spec.bucket(), spec.keyOrPrefix(), e);
            }

            List<String> keys;
            try {
                keys = exactObject ? List.of(spec.keyOrPrefix()) : resolveKeys(spec, s3);
            } catch (AwsException e) {
                throw new S3TransferException(SQLSTATE_INTERNAL,
                        "S3 COPY could not list s3://" + spec.bucket() + "/" + spec.keyOrPrefix(), e);
            }
            if (keys.isEmpty()) {
                throw new S3TransferException(SQLSTATE_INTERNAL,
                        "S3 object s3://" + spec.bucket() + "/" + spec.keyOrPrefix() + " not found", null);
            }

            try {
                for (String key : keys) {
                    authorizeCopyObject(spec, s3, iamService, roleSession, key);
                }
            } catch (AwsException e) {
                throw accessDenied(spec.bucket(), spec.keyOrPrefix(), e);
            }
            JsonPaths jsonPaths = spec.jsonPaths() == null ? null
                    : jobJsonPaths.get(() -> readJsonPaths(spec, s3, iamService, roleSession));
            return new CopyInput(spec, List.copyOf(keys), s3, iamService, roleSession, expectedETag, versionId, jsonPaths);
        } catch (RuntimeException e) {
            RedshiftRoleAccess.releaseRoleSession(roleSession, spec.iamRoleArn(), iamService);
            throw e;
        }
    }

    private static S3TransferException accessDenied(String bucket, String key, AwsException cause) {
        return new S3TransferException(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                "S3 access denied for s3://" + bucket + "/" + key, cause);
    }

    /** The JSONPaths file of the statement, read as the data files are; null when it has no {@code jsonpaths} key. */
    private static JsonPaths readJsonPaths(CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                           RedshiftRoleAccess.RoleSession roleSession) {
        S3Uri file = spec.jsonPaths();
        String location = "s3://" + file.bucket() + "/" + file.key();
        try {
            authorizeGetObject(spec.iamRoleArn(), s3, iamService, roleSession, file.bucket(), file.key());
        } catch (AwsException e) {
            throw accessDenied(file.bucket(), file.key(), e);
        }
        byte[] content;
        try (S3Service.ObjectRead object = s3.openObject(file.bucket(), file.key(), null)) {
            content = object.body().readNBytes(JSON_PATHS_MAX_BYTES + 1);
        } catch (AwsException | IOException | UncheckedIOException e) {
            throw JsonPaths.invalidFile("S3 COPY could not read " + location, e);
        }
        if (content.length > JSON_PATHS_MAX_BYTES) {
            throw JsonPaths.invalidFile("The JSONPaths file " + location + " exceeds the " + JSON_PATHS_MAX_BYTES
                    + "-byte limit", null);
        }
        JsonPaths jsonPaths = JsonPaths.parse(content).orElse(null);
        if (jsonPaths != null && spec.columns() != null && !spec.columns().isEmpty()) {
            jsonPaths.requireOnePerColumn(spec.columns().size());
        }
        return jsonPaths;
    }

    /**
     * The session a COPY or UNLOAD reaches S3 as: the role's, or the one the statement's own access keys name.
     * Keys are only checked when S3 checks access, under {@code enforce-auth} or IAM enforcement, since with
     * neither on every request is allowed and a statement may carry placeholder keys.
     */
    private static RedshiftRoleAccess.RoleSession resolveS3Session(
            String iamRoleArn, CopyStatementParser.AccessKeys accessKeys, S3Service s3, IamService iamService,
            RedshiftRoleCaller caller) {
        if (iamRoleArn != null) {
            return RedshiftRoleAccess.resolveRoleSession(iamRoleArn, iamService, caller);
        }
        if (accessKeys != null && s3.checksAccess()) {
            return RedshiftRoleAccess.resolveKeySession(accessKeys, iamService);
        }
        return null;
    }

    /** A role's ARNs live in its partition; an access key has none, so the bucket's own region decides. */
    private static String s3BucketArn(String iamRoleArn, String bucket, S3Service s3) {
        if (iamRoleArn != null) {
            return RedshiftRoleAccess.bucketArn(iamRoleArn, bucket);
        }
        return S3ResourceArns.bucket(s3.bucketPartition(bucket), bucket);
    }

    private static String s3ObjectArn(String iamRoleArn, String bucket, S3Service s3, String key) {
        return s3BucketArn(iamRoleArn, bucket, s3) + "/" + key;
    }

    /**
     * Runs {@code body} in the account that owns the statement's access key, since IAM and S3 look a key up in
     * the current account and the proxy's connection thread carries none. A role-based or keyless COPY, or one
     * whose keys are ignored because S3 checks no access, runs as is.
     */
    private static <T> T asKeyAccount(CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                      Supplier<T> body) {
        return RequestScopes.callAs(keyAccount(spec.iamRoleArn(), spec.accessKeys(), s3, iamService), body);
    }

    /** Null when no key is in play, which {@link RequestScopes} reads as "stay in the current account". */
    static String keyAccount(String iamRoleArn, CopyStatementParser.AccessKeys accessKeys, S3Service s3,
                             IamService iamService) {
        if (iamRoleArn != null || accessKeys == null || !s3.checksAccess()) {
            return null;
        }
        return iamService.findAccountForAccessKeyId(accessKeys.accessKeyId()).orElse(null);
    }

    /**
     * Terminal role's account when an {@code IAM_ROLE} (or chain) is used, or null when the current request scope
     * already identifies the uploader.
     */
    static String unloadWriterAccount(String iamRoleArn) {
        if (iamRoleArn == null) {
            return null;
        }
        return AwsArnUtils.parse(RedshiftRoleAccess.RoleChain.terminalRoleArn(iamRoleArn)).accountId();
    }

    static String copyBackendSql(CopyStatementParser.S3CopyFrom spec) {
        return fabricateCopy(spec, null);
    }

    static String copyBackendSql(CopyStatementParser.S3CopyFrom spec, List<String> discoveredColumns) {
        return fabricateCopy(spec, discoveredColumns);
    }

    static void streamCopyInput(CopyInput input, OutputStream backendOut) throws IOException {
        streamCopyInput(input, null, backendOut);
    }

    static void streamCopyInput(CopyInput input, List<String> discoveredColumns, OutputStream backendOut) throws IOException {
        streamCopyInput(input, discoveredColumns, null, backendOut);
    }

    static void streamCopyInput(CopyInput input, List<String> discoveredColumns,
                                List<Integer> columnMaxBytes, OutputStream backendOut) throws IOException {
        streamCopyInput(input, discoveredColumns, columnMaxBytes, null, backendOut);
    }

    static void streamCopyInput(CopyInput input, List<String> discoveredColumns,
                                List<Integer> columnMaxBytes, List<CopyRecordTransformer.ColumnKind> columnKinds,
                                OutputStream backendOut) throws IOException {
        streamCopyInput(input, discoveredColumns, columnMaxBytes, columnKinds, backendOut, null, null);
    }

    static void streamCopyInput(CopyInput input, List<String> discoveredColumns,
                                List<Integer> columnMaxBytes, List<CopyRecordTransformer.ColumnKind> columnKinds,
                                OutputStream backendOut, RedshiftParquetWriter parquetWriter,
                                String clusterAccountId) throws IOException {
        String keyAccount = keyAccount(input.spec().iamRoleArn(), input.spec().accessKeys(), input.s3(),
                input.iamService());
        String effectiveAccount = keyAccount != null ? keyAccount : clusterAccountId;
        try {
            RequestScopes.callAsChecked(keyAccount, () -> {
                streamObjects(input, discoveredColumns, columnMaxBytes, columnKinds, backendOut, parquetWriter,
                        effectiveAccount);
                return null;
            });
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            // The body throws only IOException and unchecked exceptions, so this is unreachable.
            throw new IllegalStateException(e);
        }
    }

    static void releaseCopySession(CopyInput input) {
        RedshiftRoleAccess.releaseRoleSession(input.roleSession(), input.spec().iamRoleArn(), input.iamService());
    }

    static UnloadCollector prepareUnload(CopyStatementParser.S3Unload spec, S3Service s3, IamService iamService) {
        return prepareUnload(spec, s3, iamService, null);
    }

    static UnloadCollector prepareUnload(CopyStatementParser.S3Unload spec, S3Service s3, IamService iamService,
                                         String clusterAccountId) {
        return prepareUnload(spec, s3, iamService, new RedshiftRoleCaller(clusterAccountId, null), null);
    }

    static UnloadCollector prepareUnload(CopyStatementParser.S3Unload spec, S3Service s3, IamService iamService,
                                         RedshiftRoleCaller caller, RedshiftParquetWriter parquetWriter) {
        String keyAccount = keyAccount(spec.iamRoleArn(), spec.accessKeys(), s3, iamService);
        return RequestScopes.callAs(keyAccount, () -> prepareUnloadScoped(spec, s3, iamService, caller,
                parquetWriter, keyAccount));
    }

    private static UnloadCollector prepareUnloadScoped(CopyStatementParser.S3Unload spec, S3Service s3,
                                                       IamService iamService, RedshiftRoleCaller caller,
                                                       RedshiftParquetWriter parquetWriter, String keyAccount) {
        requireDefaultIamRole(spec);
        RedshiftRoleAccess.RoleSession roleSession = resolveS3Session(spec.iamRoleArn(), spec.accessKeys(), s3,
                iamService, caller);
        String probeKey = unloadDataKey(spec, 0);
        boolean cleanPath = false;
        try {
            if (roleSession != null) {
                RedshiftRoleAccess.authorizeSessionAction(s3, iamService, roleSession, spec.iamRoleArn(),
                        S3Requests.action(S3Requests.objectWrite(spec.bucket(), probeKey)),
                        s3ObjectArn(spec.iamRoleArn(), spec.bucket(), s3, probeKey));
                s3.authorizeSignedPutObject(roleSession.accessKeyId(), roleSession.sessionToken(), spec.bucket(), probeKey);
                if (spec.manifest()) {
                    String manifestKey = spec.prefix() + "manifest";
                    RedshiftRoleAccess.authorizeSessionAction(s3, iamService, roleSession, spec.iamRoleArn(),
                            S3Requests.action(S3Requests.objectWrite(spec.bucket(), manifestKey)),
                            s3ObjectArn(spec.iamRoleArn(), spec.bucket(), s3, manifestKey));
                    s3.authorizeSignedPutObject(roleSession.accessKeyId(), roleSession.sessionToken(), spec.bucket(), manifestKey);
                }
                if (!spec.allowOverwrite() && !spec.cleanPath()) {
                    RedshiftRoleAccess.authorizeSessionAction(s3, iamService, roleSession, spec.iamRoleArn(),
                            S3Requests.action(S3Requests.listing(spec.bucket(), spec.prefix())),
                            s3BucketArn(spec.iamRoleArn(), spec.bucket(), s3),
                            S3ConditionKeys.listing(spec.bucket(), spec.prefix()));
                    s3.authorizeSignedListBucket(roleSession.accessKeyId(), roleSession.sessionToken(), spec.bucket(),
                            spec.prefix());
                    if (targetPrefixHasObjects(spec, s3)) {
                        throw new S3TransferException(SQLSTATE_INTERNAL,
                                "S3 prefix s3://" + spec.bucket() + "/" + spec.prefix()
                                        + " is not empty; specify ALLOWOVERWRITE to overwrite", null);
                    }
                }
            } else {
                s3.authorizeAnonymousPutObject(spec.bucket(), probeKey);
                if (spec.manifest()) {
                    s3.authorizeAnonymousPutObject(spec.bucket(), spec.prefix() + "manifest");
                }
                if (!spec.allowOverwrite() && !spec.cleanPath()) {
                    s3.authorizeAnonymousListBucket(spec.bucket());
                    if (targetPrefixHasObjects(spec, s3)) {
                        throw new S3TransferException(SQLSTATE_INTERNAL,
                                "S3 prefix s3://" + spec.bucket() + "/" + spec.prefix()
                                        + " is not empty; specify ALLOWOVERWRITE to overwrite", null);
                    }
                }
            }
            if (spec.cleanPath()) {
                collectCleanPathKeys(spec, s3, iamService, roleSession);
                cleanPath = true;
            }
        } catch (AwsException e) {
            RedshiftRoleAccess.releaseRoleSession(roleSession, spec.iamRoleArn(), iamService);
            throw new S3TransferException(unloadWriteSqlState(e), unloadWriteMessage(e, spec), e);
        } catch (RuntimeException e) {
            RedshiftRoleAccess.releaseRoleSession(roleSession, spec.iamRoleArn(), iamService);
            throw e;
        }

        if (!UNLOAD_HEAP_MIB.tryAcquire(UNLOAD_INITIAL_MIB)) {
            RedshiftRoleAccess.releaseRoleSession(roleSession, spec.iamRoleArn(), iamService);
            throw new S3TransferException(SQLSTATE_CONFIGURATION_LIMIT_EXCEEDED,
                    "UNLOAD memory budget exhausted; retry shortly", null);
        }
        try {
            String effectiveAccount = keyAccount != null ? keyAccount : caller.accountId();
            String writerAccount = unloadWriterAccount(spec.iamRoleArn());
            return new S3UnloadCollector(spec, s3, iamService, roleSession, cleanPath, parquetWriter,
                    effectiveAccount, keyAccount, writerAccount);
        } catch (IOException e) {
            UNLOAD_HEAP_MIB.release(UNLOAD_INITIAL_MIB);
            RedshiftRoleAccess.releaseRoleSession(roleSession, spec.iamRoleArn(), iamService);
            throw new S3TransferException(SQLSTATE_INTERNAL, "UNLOAD failed: " + e.getMessage(), e);
        }
    }

    static String unloadBackendSql(CopyStatementParser.S3Unload spec) {
        return fabricateUnloadCopy(spec);
    }

    /**
     * @param txStatus the transaction-status byte from the client's last {@code ReadyForQuery}
     *                 ({@code 'I'} idle, {@code 'T'} in a block, {@code 'E'} failed block); a
     *                 synthesized error reports {@code 'I'} outside a block and {@code 'E'} inside.
     * @return {@code true} when the exchange was handled (success or a clean error sent to the
     *         client). Part 4 always handles; the value exists so a later interceptor can decline.
     */
    public static boolean runCopyFrom(Socket client, Socket backend,
                                      CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                      char txStatus) throws IOException {
        return runCopyFrom(client, backend, spec, s3, iamService, txStatus, null);
    }

    public static boolean runCopyFrom(Socket client, Socket backend,
                                      CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                      char txStatus, IntConsumer onStatusChange) throws IOException {
        return runCopyFrom(client, backend, spec, s3, iamService, (String) null, txStatus, onStatusChange);
    }

    public static boolean runCopyFrom(Socket client, Socket backend,
                                      CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                      String clusterAccountId, char txStatus, IntConsumer onStatusChange) throws IOException {
        return runCopyFrom(client, backend, spec, s3, iamService, new RedshiftRoleCaller(clusterAccountId, null), txStatus,
                onStatusChange);
    }

    public static boolean runCopyFrom(Socket client, Socket backend,
                                      CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                      RedshiftRoleCaller caller,
                                      char txStatus, IntConsumer onStatusChange) throws IOException {
        return runCopyFrom(client, backend, spec, s3, iamService, caller,
                txStatus, onStatusChange, null);
    }

    public static boolean runCopyFrom(Socket client, Socket backend,
                                      CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                      RedshiftRoleCaller caller,
                                      char txStatus, IntConsumer onStatusChange,
                                      RedshiftParquetWriter parquetWriter) throws IOException {
        if (spec.transforms().toleratesErrors()) {
            return CopyEtlLoader.runSimple(client, backend, spec, s3, iamService, caller,
                    txStatus, onStatusChange, null, parquetWriter);
        }
        CopyInput input;
        try {
            input = prepareCopy(spec, s3, iamService, caller);
        } catch (S3TransferException e) {
            LOG.debugv(e, "COPY preparation failed for s3://{0}/{1}", spec.bucket(), spec.keyOrPrefix());
            sendError(client, backend, e.sqlState(), e.getMessage(), txStatus, onStatusChange);
            return true;
        }

        try {
            boolean noColumnList = spec.columns() == null || spec.columns().isEmpty();
            boolean discoverForJson = spec.jsonAuto() && noColumnList;
            boolean truncate = spec.transforms().truncateColumns();
            boolean columnTypes = spec.transforms().needsColumnTypes();
            List<String> discoveredColumns = null;
            List<Integer> columnMaxBytes = null;
            List<CopyRecordTransformer.ColumnKind> columnKinds = null;
            if (discoverForJson || truncate || columnTypes) {
                List<ColumnInfo> catalog = discoverColumnInfo(client, backend, spec, txStatus, onStatusChange);
                if (catalog == null) {
                    return true;
                }
                if (discoverForJson) {
                    discoveredColumns = catalog.stream().map(ColumnInfo::name).toList();
                    if (input.jsonPaths() != null) {
                        try {
                            input.jsonPaths().requireOnePerColumn(discoveredColumns.size());
                        } catch (S3TransferException e) {
                            sendError(client, backend, e.sqlState(), e.getMessage(), txStatus, onStatusChange);
                            return true;
                        }
                    }
                }
                if (truncate) {
                    columnMaxBytes = alignMaxBytes(spec, catalog);
                }
                if (columnTypes) {
                    columnKinds = alignKinds(spec, catalog);
                }
            }

            OutputStream backendOut = backend.getOutputStream();
            backendOut.write(PostgresWireDecoder.encodeQuery(copyBackendSql(spec, discoveredColumns)));
            backendOut.flush();

            PostgresWireDecoder backendDecoder = new PostgresWireDecoder(backend.getInputStream());
            PostgresWireDecoder.FrontendMessage first;
            try {
                first = nextNonAsync(backendDecoder, client);
            } catch (IOException e) {
                LOG.warnv(e, "backend read failed while awaiting CopyInResponse");
                closeQuietly(backend);
                sendError(client, null, SQLSTATE_INTERNAL, "S3 COPY failed: backend closed or timed out", txStatus, onStatusChange);
                closeQuietly(client);
                return true;
            }
            if (first == null) {
                LOG.warn("backend closed before answering the fabricated COPY");
                closeQuietly(backend);
                sendError(client, null, SQLSTATE_INTERNAL, "S3 COPY failed: backend closed before COPY started", txStatus, onStatusChange);
                closeQuietly(client);
                return true;
            }
            if (first.type() != 'G') {
                // Backend rejected the COPY itself (e.g. no such table). Its ErrorResponse and the
                // ReadyForQuery that follows are the client's one response.
                forward(client, first);
                drainToReadyForQuery(backendDecoder, client, onStatusChange);
                return true;
            }

            // The CopyIn stream is open. Any failure from here is resolved with exactly one response:
            // a CopyFail to the backend, whose ErrorResponse/ReadyForQuery is relayed to the client;
            // or, if the backend is unreachable, one synthesized ErrorResponse/ReadyForQuery.
            try {
                streamCopyInput(input, discoveredColumns, columnMaxBytes, columnKinds, backendOut, parquetWriter,
                        caller.accountId());
                writeCopyDone(backendOut);
                drainToReadyForQuery(backendDecoder, client, onStatusChange);
            } catch (RuntimeException | IOException e) {
                LOG.warnv(e, "S3 COPY streaming failed; aborting the open CopyIn");
                abortOpenCopyIn(client, backend, backendOut, backendDecoder, e, txStatus, onStatusChange);
            }
            return true;
        } finally {
            releaseCopySession(input);
        }
    }

    private static void abortOpenCopyIn(Socket client, Socket backend, OutputStream backendOut,
                                        PostgresWireDecoder backendDecoder, Exception cause,
                                        char txStatus, IntConsumer onStatusChange) throws IOException {
        try {
            writeCopyFail(backendOut, cause.getMessage());
            S3TransferException localFormatError = cause instanceof S3TransferException transfer
                    && "22P04".equals(transfer.sqlState()) ? transfer : null;
            drainToReadyForQuery(backendDecoder, client, onStatusChange, localFormatError);
        } catch (IOException backendGone) {
            LOG.debugv(backendGone, "backend unreachable while aborting CopyIn; synthesizing client error");
            closeQuietly(backend);
            String detail = cause.getMessage() != null ? cause.getMessage() : cause.toString();
            sendError(client, null, SQLSTATE_INTERNAL, "S3 COPY failed: " + detail, txStatus, onStatusChange);
            closeQuietly(client);
        }
    }

    private static List<String> resolveKeys(CopyStatementParser.S3CopyFrom spec, S3Service s3) {
        if (spec.manifest()) {
            return ManifestReader.resolveManifestKeys(spec.bucket(), spec.keyOrPrefix(), s3);
        }
        List<String> keys = new ArrayList<>();
        if (s3.objectExists(spec.bucket(), spec.keyOrPrefix())) {
            keys.add(spec.keyOrPrefix());
            return keys;
        }
        String continuationToken = null;
        do {
            S3Service.ListObjectsResult result = s3.listObjectsWithPrefixes(
                    spec.bucket(), spec.keyOrPrefix(), null, LIST_PAGE_SIZE, continuationToken, null);
            if (result != null && result.objects() != null) {
                for (S3Object object : result.objects()) {
                    keys.add(object.getKey());
                }
            }
            continuationToken = (result != null && result.isTruncated()) ? result.nextContinuationToken() : null;
        } while (continuationToken != null);

        keys.sort(String::compareTo);
        return keys;
    }

    private static String fabricateCopy(CopyStatementParser.S3CopyFrom spec, List<String> discoveredColumns) {
        StringBuilder sql = new StringBuilder("COPY ").append(spec.targetTable());
        if (discoveredColumns != null && !discoveredColumns.isEmpty()) {
            sql.append(" (")
                    .append(discoveredColumns.stream()
                            .map(c -> "\"" + c.replace("\"", "\"\"") + "\"")
                            .collect(Collectors.joining(", ")))
                    .append(")");
        } else if (spec.columns() != null && !spec.columns().isEmpty()) {
            sql.append(" (")
                    .append(String.join(", ", spec.columns()))
                    .append(")");
        }
        boolean csv = spec.csv() || spec.jsonAuto() || spec.parquet();
        sql.append(" FROM STDIN WITH (FORMAT ").append(csv ? "csv" : "text");
        String delimiter = (spec.jsonAuto() || spec.parquet())
                ? "," : (spec.delimiter() != null ? spec.delimiter() : (csv ? "," : "|"));
        sql.append(", DELIMITER '").append(quoteLiteral(delimiter)).append("'");
        if (spec.nullAs() != null) {
            sql.append(", NULL '").append(quoteLiteral(spec.nullAs())).append("'");
        }
        sql.append(")");
        return sql.toString();
    }

    static List<String> jsonColumns(CopyStatementParser.S3CopyFrom spec, List<String> discoveredColumns) {
        if (discoveredColumns != null && !discoveredColumns.isEmpty()) {
            return discoveredColumns;
        }
        return spec.columns() == null ? List.of()
                : spec.columns().stream().map(S3CopySimulator::normalizeColumnName).toList();
    }

    static String normalizeColumnName(String identifier) {
        if (identifier != null && identifier.length() >= 2
                && identifier.startsWith("\"") && identifier.endsWith("\"")) {
            return identifier.substring(1, identifier.length() - 1).replace("\"\"", "\"");
        }
        return identifier == null ? null : identifier.toLowerCase(Locale.ROOT);
    }

    static void authorizeCopyObject(CopyStatementParser.S3CopyFrom spec, S3Service s3, IamService iamService,
                                    RedshiftRoleAccess.RoleSession roleSession, String key) {
        authorizeGetObject(spec.iamRoleArn(), s3, iamService, roleSession, spec.bucket(), key);
    }

    private static void authorizeGetObject(String iamRoleArn, S3Service s3, IamService iamService,
                                           RedshiftRoleAccess.RoleSession roleSession, String bucket, String key) {
        if (roleSession != null) {
            RedshiftRoleAccess.authorizeSessionAction(s3, iamService, roleSession, iamRoleArn,
                    S3Requests.action(S3Requests.objectRead(bucket, key)), s3ObjectArn(iamRoleArn, bucket, s3, key));
            s3.authorizeSignedGetObject(roleSession.accessKeyId(), roleSession.sessionToken(), bucket, key);
        } else {
            s3.authorizeAnonymousGetObject(bucket, key);
        }
    }

    /**
     * Quote a value for a single-quoted SQL string literal. PostgreSQL defaults to
     * {@code standard_conforming_strings = on}, where a backslash is an ordinary character, so only
     * the quote itself is doubled: {@code NULL AS '\N'} must reach the backend as {@code '\N'}.
     */
    private static String quoteLiteral(String value) {
        return value.replace("'", "''");
    }

    private static void streamObjects(CopyInput input, List<String> discoveredColumns,
                                      List<Integer> columnMaxBytes, List<CopyRecordTransformer.ColumnKind> columnKinds,
                                      OutputStream backendOut, RedshiftParquetWriter parquetWriter,
                                      String effectiveAccount) throws IOException {
        CopyStatementParser.S3CopyFrom spec = input.spec();
        if (spec.transforms().truncateColumns() && columnMaxBytes == null) {
            // Extended Query fixes the statement at Parse time, so there is no catalog round trip to
            // learn column lengths; same limitation and remedy as FORMAT AS JSON 'auto'.
            throw new S3TransferException(SQLSTATE_INTERNAL,
                    "COPY ... TRUNCATECOLUMNS needs catalog column lengths, which are only available over "
                            + "the Simple Query protocol; connect with preferQueryMode=simple", null);
        }
        if (spec.transforms().needsColumnTypes() && columnKinds == null) {
            throw new S3TransferException(SQLSTATE_INTERNAL,
                    "COPY ... DATEFORMAT, TIMEFORMAT, FILLRECORD and TRIMBLANKS need catalog column types, which are only "
                            + "available over the Simple Query protocol; connect with preferQueryMode=simple", null);
        }
        if (spec.parquet() && parquetWriter == null) {
            throw new S3TransferException("0A000", "COPY FORMAT AS PARQUET requires floci-duck", null);
        }
        byte[] buffer = new byte[CHUNK];
        List<String> keys = input.keys();
        for (int i = 0; i < keys.size(); i++) {
            authorizeCopyObject(spec, input.s3(), input.iamService(), input.roleSession(), keys.get(i));
            if (spec.parquet()) {
                byte[] parquet = readBoundedParquetObject(input, keys.get(i));
                try (RedshiftParquetWriter.StagedCsv csv = parquetWriter.readToCsv(
                        parquet, effectiveAccount, input.roleSession())) {
                    writeStreamedBytes(csv.bytes(), backendOut);
                }
                continue;
            }
            S3Object object = input.readObject(keys.get(i));
            byte[] data = object != null && object.getData() != null ? object.getData() : new byte[0];
            InputStream rawIn = new ByteArrayInputStream(data);
            try (PushbackInputStream in = new PushbackInputStream(CopySourceInputStream.open(rawIn, spec.gzip()), 1)) {
                if (spec.jsonAuto()) {
                    CopyDataOutputStream copyDataOut = new CopyDataOutputStream(backendOut);
                    JsonLinesToCsvConverter.convert(in, JsonMapping.of(input, discoveredColumns), copyDataOut);
                    copyDataOut.flush();
                } else {
                    // Every object has its own header, as in a parallel load of several files.
                    if (spec.headerLines() > 0) {
                        new CopyRecordReader(in, spec, false).skipHeaders(spec.headerLines());
                    }
                    InputStream source = in;
                    if (spec.transforms().any()) {
                        source = new ByteArrayInputStream(transformObject(spec, columnMaxBytes, columnKinds, in));
                    }
                    int read;
                    boolean endsWithNewline = false;
                    boolean hasData = false;
                    while ((read = source.read(buffer)) != -1) {
                        if (read > 0) {
                            hasData = true;
                            endsWithNewline = (buffer[read - 1] == '\n');
                            writeCopyData(backendOut, buffer, read);
                        }
                    }
                    if (hasData && !endsWithNewline) {
                        writeCopyData(backendOut, new byte[]{'\n'}, 1);
                    }
                }
            }
        }
        backendOut.flush();
    }

    static void writeStreamedBytes(byte[] data, OutputStream backendOut) throws IOException {
        if (data.length == 0) {
            return;
        }
        for (int offset = 0; offset < data.length; offset += CHUNK) {
            int length = Math.min(CHUNK, data.length - offset);
            byte[] slice = new byte[length];
            System.arraycopy(data, offset, slice, 0, length);
            writeCopyData(backendOut, slice, length);
        }
        if (data[data.length - 1] != '\n') {
            writeCopyData(backendOut, new byte[]{'\n'}, 1);
        }
    }

    private static void checkTransformObjectLimit(long bytes) {
        if (bytes > COPY_TRANSFORM_MAX_OBJECT_BYTES) {
            throw new S3TransferException(SQLSTATE_PROGRAM_LIMIT_EXCEEDED,
                    "COPY object exceeds the " + COPY_TRANSFORM_MAX_OBJECT_BYTES
                            + "-byte limit for the field-level options "
                            + "(EMPTYASNULL, BLANKSASNULL, REMOVEQUOTES, ACCEPTINVCHARS, TRUNCATECOLUMNS, "
                            + "DATEFORMAT, TIMEFORMAT, FILLRECORD, TRIMBLANKS)", null);
        }
    }

    static byte[] readBoundedParquetObject(CopyInput input, String key) {
        S3Object metadata = input.s3().getObjectMetadata(input.spec().bucket(), key, input.versionId());
        if (metadata != null && metadata.getSize() > COPY_TRANSFORM_MAX_OBJECT_BYTES) {
            throw new S3TransferException(SQLSTATE_PROGRAM_LIMIT_EXCEEDED,
                    "COPY Parquet object exceeds the " + COPY_TRANSFORM_MAX_OBJECT_BYTES + "-byte limit", null);
        }
        S3Object object = input.readObject(key);
        byte[] data = object != null && object.getData() != null ? object.getData() : new byte[0];
        if (data.length > COPY_TRANSFORM_MAX_OBJECT_BYTES) {
            throw new S3TransferException(SQLSTATE_PROGRAM_LIMIT_EXCEEDED,
                    "COPY Parquet object exceeds the " + COPY_TRANSFORM_MAX_OBJECT_BYTES + "-byte limit", null);
        }
        return data;
    }

    static void acquireTransformHeap(int[] heldMib, int wantedMib) {
        while (heldMib[0] < wantedMib) {
            if (!COPY_TRANSFORM_HEAP_MIB.tryAcquire(1)) {
                throw new S3TransferException(SQLSTATE_CONFIGURATION_LIMIT_EXCEEDED,
                        "COPY memory budget exhausted; retry shortly", null);
            }
            heldMib[0]++;
        }
    }

    /**
     * Reads one decompressed object into heap and transforms it. The read and transformed output are
     * bounded by a per-object ceiling and by a budget shared across connections, so a large or highly
     * compressed object, or short rows expanded by FILLRECORD, fail their own statement instead of
     * exhausting the emulator heap.
     */
    private static byte[] transformObject(CopyStatementParser.S3CopyFrom spec, List<Integer> columnMaxBytes,
                                          List<CopyRecordTransformer.ColumnKind> columnKinds,
                                          InputStream in) throws IOException {
        int[] heldMib = new int[]{0};
        try {
            ByteArrayOutputStream buffered = new ByteArrayOutputStream();
            byte[] chunk = new byte[CHUNK];
            long total = 0;
            int read;
            while ((read = in.read(chunk)) != -1) {
                total += read;
                checkTransformObjectLimit(total);
                acquireTransformHeap(heldMib, (int) ((total * COPY_TRANSFORM_HEAP_FACTOR) / (1024 * 1024)) + 1);
                buffered.write(chunk, 0, read);
            }
            long inputTotal = total;
            return new CopyRecordTransformer(spec, columnMaxBytes, columnKinds).apply(
                    buffered.toByteArray(),
                    outputSize -> {
                        checkTransformObjectLimit(outputSize);
                        acquireTransformHeap(heldMib,
                                (inputTotal == 0 && outputSize == 0) ? 0
                                        : (int) ((inputTotal + 2L * outputSize) / (1024 * 1024)) + 1);
                    });
        } finally {
            if (heldMib[0] > 0) {
                COPY_TRANSFORM_HEAP_MIB.release(heldMib[0]);
            }
        }
    }

    record ColumnInfo(String name, Integer maxBytes, CopyRecordTransformer.ColumnKind kind, Integer scale, String typeOid) {
        ColumnInfo(String name, Integer maxBytes, CopyRecordTransformer.ColumnKind kind) {
            this(name, maxBytes, kind, null, null);
        }

        ColumnInfo(String name, Integer maxBytes) {
            this(name, maxBytes, CopyRecordTransformer.ColumnKind.OTHER);
        }
    }

    static List<Integer> alignScales(CopyStatementParser.S3CopyFrom spec, List<ColumnInfo> catalog) {
        return align(spec, catalog, ColumnInfo::scale);
    }

    /** Positional max character length per COPY column; null entries mean no limit. */
    static List<Integer> alignMaxBytes(CopyStatementParser.S3CopyFrom spec, List<ColumnInfo> catalog) {
        return align(spec, catalog, ColumnInfo::maxBytes);
    }

    /** Positional kind per COPY column; a name the table does not have counts as an ordinary column. */
    static List<CopyRecordTransformer.ColumnKind> alignKinds(CopyStatementParser.S3CopyFrom spec,
                                                             List<ColumnInfo> catalog) {
        return align(spec, catalog, ColumnInfo::kind).stream()
                .map(kind -> kind == null ? CopyRecordTransformer.ColumnKind.OTHER : kind)
                .toList();
    }

    private static <T> List<T> align(CopyStatementParser.S3CopyFrom spec, List<ColumnInfo> catalog,
                                     Function<ColumnInfo, T> attribute) {
        if (spec.columns() == null || spec.columns().isEmpty()) {
            return catalog.stream().map(attribute).toList();
        }
        Map<String, T> byName = new HashMap<>();
        for (ColumnInfo info : catalog) {
            byName.put(info.name(), attribute.apply(info));
        }
        List<T> aligned = new ArrayList<>();
        for (String column : spec.columns()) {
            String key = normalizeColumnName(column);
            aligned.add(byName.get(key));
        }
        return aligned;
    }

    /**
     * 1082 = date, 1114 = timestamp, and 25 = text, 1043 = varchar for the character columns.
     * 1042 = bpchar (CHAR) has its own kind so missing columns load as NULL under FILLRECORD
     * while present empty fields remain character strings.
     * A timestamptz (1184) is read by PostgreSQL as it stands.
     */
    static CopyRecordTransformer.ColumnKind kindOf(String typeOid) {
        if ("1082".equals(typeOid)) {
            return CopyRecordTransformer.ColumnKind.DATE;
        }
        if ("1114".equals(typeOid)) {
            return CopyRecordTransformer.ColumnKind.TIMESTAMP;
        }
        if ("25".equals(typeOid) || "1043".equals(typeOid)) {
            return CopyRecordTransformer.ColumnKind.TEXT;
        }
        if ("1042".equals(typeOid)) {
            return CopyRecordTransformer.ColumnKind.CHAR;
        }
        return CopyRecordTransformer.ColumnKind.OTHER;
    }

    static String columnInfoQuery(CopyStatementParser.S3CopyFrom spec) {
        // 1042 = bpchar, 1043 = varchar; atttypmod carries the declared length plus a 4-byte header.
        return "SELECT a.attname, CASE WHEN a.atttypid IN (1042, 1043) AND a.atttypmod > 4 "
                + "THEN a.atttypmod - 4 END, a.atttypid, "
                + "CASE WHEN a.atttypid = 1700 AND a.atttypmod >= 4 "
                + "THEN (((a.atttypmod - 4) & 2047) # 1024) - 1024 END FROM pg_catalog.pg_attribute a "
                + "WHERE a.attrelid = to_regclass(" + PostgresWire.quoteLiteral(spec.targetTable()) + ") "
                + "AND a.attnum > 0 AND NOT a.attisdropped AND a.attgenerated = '' "
                + "ORDER BY a.attnum";
    }

    static ColumnInfo columnInfo(List<String> values) {
        Integer maxBytes = values.size() >= 2 && values.get(1) != null
                ? Integer.valueOf(values.get(1)) : null;
        String typeOid = values.size() >= 3 ? values.get(2) : null;
        Integer scale = values.size() >= 4 && values.get(3) != null ? Integer.valueOf(values.get(3)) : null;
        return new ColumnInfo(values.get(0), maxBytes, kindOf(typeOid), scale, typeOid);
    }

    private static List<ColumnInfo> discoverColumnInfo(Socket client, Socket backend,
                                                       CopyStatementParser.S3CopyFrom spec,
                                                       char txStatus, IntConsumer onStatusChange) throws IOException {
        String query = columnInfoQuery(spec);

        OutputStream backendOut = backend.getOutputStream();
        backendOut.write(PostgresWireDecoder.encodeQuery(query));
        backendOut.flush();

        PostgresWireDecoder backendDecoder = new PostgresWireDecoder(backend.getInputStream());
        List<ColumnInfo> cols = new ArrayList<>();
        PostgresWireDecoder.FrontendMessage msg;
        while ((msg = backendDecoder.nextMessage()) != null) {
            char type = msg.type();
            if (type == 'D') {
                List<String> values = PostgresWire.dataRowValues(msg.body());
                if (!values.isEmpty() && values.get(0) != null) {
                    cols.add(columnInfo(values));
                }
            } else if (type == 'E') {
                forward(client, msg);
                drainToReadyForQuery(backendDecoder, client, onStatusChange);
                return null;
            } else if (type == 'N' || type == 'A' || type == 'S') {
                forward(client, msg);
            } else if (type == 'Z') {
                if (onStatusChange != null && msg.body().length > 0) {
                    onStatusChange.accept(msg.body()[0]);
                }
                break;
            }
        }
        if (cols.isEmpty()) {
            sendError(client, backend, "42P01",
                    "relation \"" + spec.targetTable() + "\" does not exist or has no user columns",
                    txStatus, onStatusChange);
            return null;
        }
        return cols;
    }

    private static final class CopyDataOutputStream extends OutputStream {
        private final OutputStream backendOut;
        private final byte[] chunkBuf = new byte[CHUNK];
        private int count = 0;

        CopyDataOutputStream(OutputStream backendOut) {
            this.backendOut = backendOut;
        }

        @Override
        public void write(int b) throws IOException {
            chunkBuf[count++] = (byte) b;
            if (count == chunkBuf.length) {
                flushChunk();
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            int remaining = len;
            int offset = off;
            while (remaining > 0) {
                int space = chunkBuf.length - count;
                int toCopy = Math.min(remaining, space);
                System.arraycopy(b, offset, chunkBuf, count, toCopy);
                count += toCopy;
                offset += toCopy;
                remaining -= toCopy;
                if (count == chunkBuf.length) {
                    flushChunk();
                }
            }
        }

        private void flushChunk() throws IOException {
            if (count > 0) {
                writeCopyData(backendOut, chunkBuf, count);
                count = 0;
            }
        }

        @Override
        public void flush() throws IOException {
            flushChunk();
            backendOut.flush();
        }
    }

    static void skipLines(InputStream in, int lines) throws IOException {
        int seen = 0;
        int b;
        while (seen < lines && (b = in.read()) != -1) {
            if (b == '\n') {
                seen++;
            }
        }
    }

    static void writeCopyData(OutputStream out, byte[] buf, int len) throws IOException {
        out.write('d');
        out.write(intBytes(4 + len));
        out.write(buf, 0, len);
    }

    private static void writeCopyDone(OutputStream out) throws IOException {
        out.write('c');
        out.write(intBytes(4));
        out.flush();
    }

    static void writeCopyFail(OutputStream out, String reason) throws IOException {
        byte[] message = (reason == null ? "S3 COPY aborted" : reason).getBytes(StandardCharsets.UTF_8);
        out.write('f');
        out.write(intBytes(4 + message.length + 1));
        out.write(message);
        out.write(0);
        out.flush();
    }

    /** Read the next backend message, relaying asynchronous messages to the client as it goes. */
    private static PostgresWireDecoder.FrontendMessage nextNonAsync(PostgresWireDecoder decoder, Socket client)
            throws IOException {
        OutputStream clientOut = client.getOutputStream();
        while (true) {
            PostgresWireDecoder.FrontendMessage message = decoder.nextMessage();
            if (message == null) {
                return null;
            }
            char type = message.type();
            if (type == 'N' || type == 'A' || type == 'S') {
                clientOut.write(message.toPacketBytes());
                clientOut.flush();
                continue;
            }
            return message;
        }
    }

    private static void drainToReadyForQuery(PostgresWireDecoder decoder, Socket client,
                                            IntConsumer onStatusChange) throws IOException {
        drainToReadyForQuery(decoder, client, onStatusChange, null);
    }

    private static void drainToReadyForQuery(PostgresWireDecoder decoder, Socket client,
                                            IntConsumer onStatusChange, S3TransferException localFormatError)
            throws IOException {
        OutputStream clientOut = client.getOutputStream();
        while (true) {
            PostgresWireDecoder.FrontendMessage message = decoder.nextMessage();
            if (message == null) {
                return;
            }
            if (localFormatError != null && message.type() == 'E'
                    && "57014".equals(PostgresWire.parseFields(message.body(), 0).get('C'))) {
                message = new PostgresWireDecoder.FrontendMessage('E',
                        errorBody(localFormatError.sqlState(), localFormatError.getMessage()));
            }
            clientOut.write(message.toPacketBytes());
            clientOut.flush();
            if (message.type() == 'Z') {
                if (onStatusChange != null && message.body().length > 0) {
                    onStatusChange.accept(message.body()[0]);
                }
                return;
            }
        }
    }

    private static void forward(Socket client, PostgresWireDecoder.FrontendMessage message) throws IOException {
        client.getOutputStream().write(message.toPacketBytes());
        client.getOutputStream().flush();
    }

    private static void sendError(Socket client, Socket backend, String sqlState, String message,
                                  char txStatus, IntConsumer onStatusChange) throws IOException {
        if (txStatus == 'T' && backend != null && !backend.isClosed()) {
            if (!failBackendTransaction(backend, onStatusChange)) {
                closeQuietly(backend);
                // Backend transaction state could not be confirmed; do not report an unconfirmed
                // failed transaction ('E') or leave a desynchronized backend in the pump.
                try {
                    OutputStream out = client.getOutputStream();
                    byte[] body = errorBody(sqlState, message);
                    out.write('E');
                    out.write(intBytes(4 + body.length));
                    out.write(body);
                    out.flush();
                } catch (IOException e) {
                    LOG.debugv(e, "failed to send ErrorResponse to client before closing socket");
                } finally {
                    closeQuietly(client);
                }
                return;
            }
        }
        OutputStream out = client.getOutputStream();
        byte[] body = errorBody(sqlState, message);
        out.write('E');
        out.write(intBytes(4 + body.length));
        out.write(body);
        byte status = (txStatus == 'I' || txStatus == 0) ? (byte) 'I' : (byte) 'E';
        out.write(new byte[]{'Z', 0, 0, 0, 5, status});
        out.flush();
        if (onStatusChange != null) {
            onStatusChange.accept(status);
        }
    }

    private static boolean failBackendTransaction(Socket backend, IntConsumer onStatusChange) {
        try {
            OutputStream out = backend.getOutputStream();
            out.write(PostgresWireDecoder.encodeQuery("(FLOCI_ABORT_TX)"));
            out.flush();
            PostgresWireDecoder decoder = new PostgresWireDecoder(backend.getInputStream());
            while (true) {
                PostgresWireDecoder.FrontendMessage msg = decoder.nextMessage();
                if (msg == null) {
                    LOG.warn("backend closed before transaction abort could be synchronized");
                    return false;
                }
                if (msg.type() == 'Z') {
                    char status = (msg.body().length > 0) ? (char) msg.body()[0] : 0;
                    if (onStatusChange != null && status != 0) {
                        onStatusChange.accept(status);
                    }
                    if (status != 'E') {
                        LOG.warnv("backend returned unexpected transaction status {0} instead of ''E'' after abort query", status);
                        return false;
                    }
                    return true;
                }
            }
        } catch (IOException e) {
            LOG.warnv(e, "failed to synchronize backend transaction abort state");
            return false;
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            if (s != null && !s.isClosed()) {
                s.close();
            }
        } catch (IOException e) {
            LOG.debugv(e, "failed to close socket: {0}", s);
        }
    }

    static byte[] errorBody(String sqlState, String message) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        writeField(bytes, 'S', "ERROR");
        writeField(bytes, 'C', sqlState);
        writeField(bytes, 'M', message);
        bytes.write(0);
        return bytes.toByteArray();
    }

    private static void writeField(ByteArrayOutputStream bytes, char tag, String value) {
        bytes.write(tag);
        byte[] raw = value.getBytes(StandardCharsets.UTF_8);
        bytes.write(raw, 0, raw.length);
        bytes.write(0);
    }

    private static byte[] intBytes(int value) {
        return new byte[]{
                (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value
        };
    }

    public static boolean runUnload(Socket client, Socket backend,
            CopyStatementParser.S3Unload spec, S3Service s3, IamService iamService, char txStatus) throws IOException {
        return runUnload(client, backend, spec, s3, iamService, txStatus, null);
    }

    public static boolean runUnload(Socket client, Socket backend,
            CopyStatementParser.S3Unload spec, S3Service s3, IamService iamService, char txStatus,
            IntConsumer onStatusChange) throws IOException {
        return runUnload(client, backend, spec, s3, iamService, null, txStatus, onStatusChange);
    }

    public static boolean runUnload(Socket client, Socket backend,
            CopyStatementParser.S3Unload spec, S3Service s3, IamService iamService, String clusterAccountId,
            char txStatus, IntConsumer onStatusChange) throws IOException {
        return runUnload(client, backend, spec, s3, iamService, new RedshiftRoleCaller(clusterAccountId, null), txStatus,
                onStatusChange, null);
    }

    public static boolean runUnload(Socket client, Socket backend,
            CopyStatementParser.S3Unload spec, S3Service s3, IamService iamService, RedshiftRoleCaller caller,
            char txStatus, IntConsumer onStatusChange,
            RedshiftParquetWriter parquetWriter) throws IOException {
        return runUnload(client, backend, spec, s3, iamService, caller, txStatus, onStatusChange, parquetWriter, null);
    }

    static boolean runUnload(Socket client, Socket backend,
            CopyStatementParser.S3Unload spec, S3Service s3, IamService iamService, RedshiftRoleCaller caller,
            char txStatus, IntConsumer onStatusChange,
            RedshiftParquetWriter parquetWriter, BiConsumer<String, String> onError) throws IOException {
        UnloadCollector collector;
        try {
            collector = prepareUnload(spec, s3, iamService, caller, parquetWriter);
        } catch (S3TransferException e) {
            LOG.debugv(e, "UNLOAD preparation failed for s3://{0}/{1}", spec.bucket(), spec.prefix());
            reportUnloadError(onError, e.sqlState(), e.getMessage());
            sendError(client, backend, e.sqlState(), e.getMessage(), txStatus, onStatusChange);
            return true;
        }

        try (collector) {
            if (spec.parquet()) {
                RedshiftParquetWriter.Description description = RedshiftParquetWriter.describe(client, backend, spec.selectQuery());
                if (description.error() != null) {
                    reportUnloadError(onError,
                            QueryHistoryRecord.extractSqlState(description.error().body()),
                            QueryHistoryRecord.extractErrorMessage(description.error().body()));
                    forward(client, description.error());
                    backend.getOutputStream().write(new byte[]{'S', 0, 0, 0, 4});
                    backend.getOutputStream().flush();
                    drainToReadyForQuery(new PostgresWireDecoder(backend.getInputStream()), client, onStatusChange);
                    return true;
                }
                collector.columns(description.columns());
            }
            return runUnloadStreaming(client, backend, spec, collector, txStatus, onStatusChange, onError);
        }
    }

    private static void reportUnloadError(BiConsumer<String, String> onError, String sqlState, String message) {
        if (onError != null) {
            onError.accept(sqlState, message != null && !message.isEmpty() ? message : "UNLOAD failed");
        }
    }

    private static boolean runUnloadStreaming(Socket client, Socket backend,
            CopyStatementParser.S3Unload spec, UnloadCollector collector, char txStatus,
            IntConsumer onStatusChange, BiConsumer<String, String> onError) throws IOException {

        PostgresWireDecoder.FrontendMessage cmdComplete = null;
        PostgresWireDecoder.FrontendMessage readyForQuery = null;

        OutputStream backendOut = backend.getOutputStream();
        backendOut.write(PostgresWireDecoder.encodeQuery(unloadBackendSql(spec)));
        backendOut.flush();

        PostgresWireDecoder backendDecoder = new PostgresWireDecoder(backend.getInputStream());
        PostgresWireDecoder.FrontendMessage first;
        try {
            first = nextNonAsync(backendDecoder, client);
        } catch (IOException e) {
            LOG.warnv(e, "backend read failed while awaiting CopyOutResponse");
            collector.abort();
            closeQuietly(backend);
            reportUnloadError(onError, SQLSTATE_INTERNAL, "UNLOAD failed: backend closed or timed out");
            sendError(client, null, SQLSTATE_INTERNAL,
                    "UNLOAD failed: backend closed or timed out", txStatus, onStatusChange);
            closeQuietly(client);
            return true;
        }
        if (first == null) {
            collector.abort();
            closeQuietly(backend);
            reportUnloadError(onError, SQLSTATE_INTERNAL, "UNLOAD failed: backend closed before COPY started");
            sendError(client, null, SQLSTATE_INTERNAL,
                    "UNLOAD failed: backend closed before COPY started", txStatus, onStatusChange);
            closeQuietly(client);
            return true;
        }
        if (first.type() != 'H') {
            collector.abort();
            if (first.type() == 'E') {
                reportUnloadError(onError,
                        QueryHistoryRecord.extractSqlState(first.body()),
                        QueryHistoryRecord.extractErrorMessage(first.body()));
            } else {
                reportUnloadError(onError, SQLSTATE_INTERNAL,
                        "UNLOAD failed: unexpected backend response " + first.type());
            }
            forward(client, first);
            drainToReadyForQuery(backendDecoder, client, onStatusChange);
            return true;
        }

        try {
            while (true) {
                PostgresWireDecoder.FrontendMessage message = backendDecoder.nextMessage();
                if (message == null) {
                    collector.abort();
                    closeQuietly(backend);
                    reportUnloadError(onError, SQLSTATE_INTERNAL, "UNLOAD failed: backend closed mid-stream");
                    sendError(client, null, SQLSTATE_INTERNAL,
                            "UNLOAD failed: backend closed mid-stream", txStatus, onStatusChange);
                    closeQuietly(client);
                    return true;
                }
                char type = message.type();
                if (type == 'd') {
                    collector.accept(message.body());
                } else if (type == 'C') {
                    cmdComplete = message;
                } else if (type == 'Z') {
                    readyForQuery = message;
                    break;
                } else if (type == 'E') {
                    collector.abort();
                    reportUnloadError(onError,
                            QueryHistoryRecord.extractSqlState(message.body()),
                            QueryHistoryRecord.extractErrorMessage(message.body()));
                    forward(client, message);
                    drainToReadyForQuery(backendDecoder, client, onStatusChange);
                    return true;
                } else if (type == 'N' || type == 'A' || type == 'S') {
                    forward(client, message);
                }
            }
            collector.complete();
        } catch (S3TransferException e) {
            LOG.debugv(e, "UNLOAD S3 operation failed during streaming");
            reportUnloadError(onError, e.sqlState(), e.getMessage());
            if (readyForQuery != null) {
                sendError(client, backend, e.sqlState(), e.getMessage(), txStatus, onStatusChange);
                return true;
            }
            if (SQLSTATE_PROGRAM_LIMIT_EXCEEDED.equals(e.sqlState())) {
                closeQuietly(backend);
                sendError(client, null, e.sqlState(), e.getMessage(), txStatus, onStatusChange);
                closeQuietly(client);
                return true;
            }
            return abortUnload(client, backend, backendDecoder, collector,
                    e.sqlState(), e.getMessage(), txStatus, onStatusChange);
        } catch (RuntimeException | IOException e) {
            LOG.warnv(e, "UNLOAD streaming failed");
            String detail = e.getMessage() != null ? e.getMessage() : e.toString();
            reportUnloadError(onError, SQLSTATE_INTERNAL, "UNLOAD failed: " + detail);
            if (readyForQuery != null) {
                sendError(client, backend, SQLSTATE_INTERNAL,
                        "UNLOAD failed: " + detail, txStatus, onStatusChange);
                return true;
            }
            return abortUnload(client, backend, backendDecoder, collector,
                    SQLSTATE_INTERNAL, "UNLOAD failed: " + detail, txStatus, onStatusChange);
        }

        if (cmdComplete != null) {
            forward(client, cmdComplete);
        }
        forward(client, readyForQuery);
        if (onStatusChange != null && readyForQuery.body().length > 0) {
            onStatusChange.accept(readyForQuery.body()[0]);
        }
        return true;
    }

    /**
     * Lists every object under the target prefix and authorizes the delete of each, so a denial fails
     * the UNLOAD before anything is removed or written. It runs at preparation, to fail early, and
     * again when the first output arrives, to delete what is there then. Nothing is deleted here, so
     * a query the backend rejects, or a failed memory reservation, leaves the previous export in place.
     */
    private static List<String> collectCleanPathKeys(CopyStatementParser.S3Unload spec, S3Service s3,
                                                     IamService iamService,
                                                     RedshiftRoleAccess.RoleSession roleSession) {
        authorizeCleanPathList(spec, s3, iamService, roleSession);
        List<String> keys = new ArrayList<>();
        String continuationToken = null;
        do {
            S3Service.ListObjectsResult result = s3.listObjectsWithPrefixes(
                    spec.bucket(), spec.prefix(), null, LIST_PAGE_SIZE, continuationToken, null);
            if (result != null && result.objects() != null) {
                for (S3Object object : result.objects()) {
                    keys.add(object.getKey());
                }
            }
            continuationToken = (result != null && result.isTruncated()) ? result.nextContinuationToken() : null;
        } while (continuationToken != null);

        for (String key : keys) {
            authorizeCleanPathDelete(spec, s3, iamService, roleSession, key);
        }
        return keys;
    }

    private static void authorizeCleanPathList(CopyStatementParser.S3Unload spec, S3Service s3,
                                               IamService iamService,
                                               RedshiftRoleAccess.RoleSession roleSession) {
        if (roleSession != null) {
            RedshiftRoleAccess.authorizeSessionAction(s3, iamService, roleSession, spec.iamRoleArn(),
                    S3Requests.action(S3Requests.listing(spec.bucket(), spec.prefix())),
                    s3BucketArn(spec.iamRoleArn(), spec.bucket(), s3),
                    S3ConditionKeys.listing(spec.bucket(), spec.prefix()));
            s3.authorizeSignedListBucket(roleSession.accessKeyId(), roleSession.sessionToken(), spec.bucket(),
                    spec.prefix());
        } else {
            s3.authorizeAnonymousListBucket(spec.bucket());
        }
    }

    private static void authorizeCleanPathDelete(CopyStatementParser.S3Unload spec, S3Service s3,
                                                 IamService iamService,
                                                 RedshiftRoleAccess.RoleSession roleSession, String key) {
        if (roleSession != null) {
            RedshiftRoleAccess.authorizeSessionAction(s3, iamService, roleSession, spec.iamRoleArn(),
                    S3Requests.action(S3Requests.objectDelete(spec.bucket(), key)),
                    s3ObjectArn(spec.iamRoleArn(), spec.bucket(), s3, key));
            s3.authorizeSignedDeleteObject(roleSession.accessKeyId(), roleSession.sessionToken(),
                    spec.bucket(), key);
        } else {
            s3.authorizeAnonymousDeleteObject(spec.bucket(), key);
        }
    }

    /** Server-side encryption headers requested by ENCRYPTED KMS_KEY_ID, or null when none apply. */
    private static PutObjectOptions unloadObjectOptions(CopyStatementParser.S3Unload spec) {
        if (spec.sseKmsKeyId() == null) {
            return null;
        }
        return new PutObjectOptions()
                .withServerSideEncryption("aws:kms")
                .withSseKmsKeyId(spec.sseKmsKeyId());
    }

    private static void putUnloadObject(S3Service s3, CopyStatementParser.S3Unload spec, String key,
                                        byte[] payload, String contentType, String writerAccount) {
        PutObjectOptions options = unloadObjectOptions(spec);
        if (writerAccount != null) {
            s3.putObject(writerAccount, spec.bucket(), key, payload, contentType, Map.of(), options);
        } else if (options == null) {
            s3.putObject(spec.bucket(), key, payload, contentType, Map.of());
        } else {
            s3.putObject(spec.bucket(), key, payload, contentType, Map.of(), options);
        }
    }

    private static boolean targetPrefixHasObjects(CopyStatementParser.S3Unload spec, S3Service s3) {
        S3Service.ListObjectsResult r = s3.listObjectsWithPrefixes(
                spec.bucket(), spec.prefix(), null, 1, null, null);
        return r != null && r.objects() != null && !r.objects().isEmpty();
    }

    private static String fabricateUnloadCopy(CopyStatementParser.S3Unload spec) {
        if (spec.parquet()) {
            return "COPY (" + spec.selectQuery() + ") TO STDOUT WITH (FORMAT csv, DELIMITER ',')";
        }
        boolean csvFraming = spec.csv() || spec.addQuotes() || spec.header();
        StringBuilder sql = new StringBuilder("COPY (").append(spec.selectQuery())
                .append(") TO STDOUT WITH (FORMAT ").append(csvFraming ? "csv" : "text");
        String delimiter = spec.delimiter() != null ? spec.delimiter() : (csvFraming ? "," : "|");
        sql.append(", DELIMITER '").append(quoteLiteral(delimiter)).append("'");
        if (spec.header()) {
            sql.append(", HEADER true");
        }
        if (spec.addQuotes()) {
            sql.append(", FORCE_QUOTE *");
        }
        if (spec.nullAs() != null) {
            sql.append(", NULL '").append(quoteLiteral(spec.nullAs())).append("'");
        }
        sql.append(")");
        return sql.toString();
    }

    private static final class S3UnloadCollector implements UnloadCollector {
        private final CopyStatementParser.S3Unload spec;
        private final RedshiftParquetWriter parquetWriter;
        private final String accountId;
        private final String keyAccount;
        private final String writerAccount;
        private List<RedshiftParquetWriter.Column> columns = List.of();
        private boolean quotedCsv;
        private final S3Service s3;
        private final IamService iamService;
        private final RedshiftRoleAccess.RoleSession roleSession;
        private final long threshold;
        private final String contentType;
        private final List<String> writtenKeys = new ArrayList<>();
        private final List<Integer> writtenLengths = new ArrayList<>();
        private final boolean cleanPathPending;
        private boolean cleanPathDone;

        private ByteArrayOutputStream sink = new ByteArrayOutputStream();
        private OutputStream acc;
        private ByteArrayOutputStream headerBuf;
        private byte[] headerBytes;
        private long rawSlice;
        private long slicePayload;
        private long rawTotal;
        private boolean lastByteNewline = true;
        private boolean warned;
        private boolean capturingHeader;
        private boolean finished;
        private boolean aborted;
        private boolean closed;
        private int sliceIndex;
        private int heldMib = UNLOAD_INITIAL_MIB;

        private S3UnloadCollector(CopyStatementParser.S3Unload spec, S3Service s3,
                                  IamService iamService, RedshiftRoleAccess.RoleSession roleSession,
                                  boolean cleanPath, RedshiftParquetWriter parquetWriter,
                                  String accountId, String keyAccount, String writerAccount) throws IOException {
            this.spec = spec;
            this.parquetWriter = parquetWriter;
            this.accountId = accountId;
            this.keyAccount = keyAccount;
            this.writerAccount = writerAccount;
            this.cleanPathPending = cleanPath;
            this.s3 = s3;
            this.iamService = iamService;
            this.roleSession = roleSession;
            threshold = spec.maxFileSizeBytes() > 0 ? spec.maxFileSizeBytes() : UNLOAD_TARGET_FILE_BYTES;
            contentType = spec.parquet() ? "application/octet-stream"
                    : spec.gzip() ? "application/gzip" : "text/plain";
            acc = newAccumulator();
            headerBuf = spec.header() ? new ByteArrayOutputStream() : null;
            capturingHeader = spec.header();
        }

        @Override
        public void columns(List<RedshiftParquetWriter.Column> columns) {
            this.columns = columns;
        }

        @Override
        public void accept(byte[] body) throws IOException {
            ensureOpen();
            if (spec.parquet()) {
                for (byte value : body) {
                    if (value == '"') {
                        quotedCsv = !quotedCsv;
                    }
                }
            }
            runCleanPath();
            int dataStart = 0;
            if (capturingHeader) {
                int newline = -1;
                for (int i = 0; i < body.length; i++) {
                    if (body[i] == '\n') {
                        newline = i;
                        break;
                    }
                }
                int end = newline >= 0 ? newline + 1 : body.length;
                headerBuf.write(body, 0, end);
                if (newline >= 0) {
                    headerBytes = headerBuf.toByteArray();
                    headerBuf = null;
                    capturingHeader = false;
                }
                dataStart = end;
            } else if (headerBytes != null && sliceIndex > 0 && rawSlice == 0) {
                acc.write(headerBytes);
                rawSlice += headerBytes.length;
            }

            acc.write(body, 0, body.length);
            rawSlice += body.length;
            rawTotal += body.length;
            slicePayload += body.length - dataStart;
            if (body.length > 0) {
                lastByteNewline = body[body.length - 1] == '\n';
            }
            if (!warned && rawTotal > UNLOAD_WARN_BYTES) {
                warned = true;
                LOG.warnv("UNLOAD result passed {0} bytes and is buffered a slice at a time "
                        + "(bucket={1}, prefix={2})", UNLOAD_WARN_BYTES, spec.bucket(), spec.prefix());
            }
            acquireForCurrentSlice();
            if (rawTotal > UNLOAD_MAX_TOTAL_BYTES) {
                fail(SQLSTATE_PROGRAM_LIMIT_EXCEEDED,
                        "UNLOAD result exceeds the " + UNLOAD_MAX_TOTAL_BYTES + "-byte limit", null);
            }
            long bufferThreshold = spec.parquet() ? UNLOAD_TARGET_FILE_BYTES : threshold;
            if (slicePayload >= bufferThreshold && lastByteNewline && !quotedCsv) {
                writeCurrentSlice();
                resetSlice();
            }
        }

        @Override
        public void complete() throws IOException {
            ensureOpen();
            runCleanPath();
            byte[] payload = finishSlice(acc, sink);
            if (slicePayload > 0 || writtenKeys.isEmpty()) {
                writeSlice(payload);
            }
            if (spec.manifest()) {
                try {
                    RequestScopes.runAs(keyAccount, () -> {
                        String key = spec.prefix() + "manifest";
                        if (roleSession != null) {
                            RedshiftRoleAccess.authorizeSessionAction(s3, iamService, roleSession, spec.iamRoleArn(),
                                    S3Requests.action(S3Requests.objectWrite(spec.bucket(), key)),
                                    s3ObjectArn(spec.iamRoleArn(), spec.bucket(), s3, key));
                            s3.authorizeSignedPutObject(roleSession.accessKeyId(), roleSession.sessionToken(),
                                    spec.bucket(), key);
                        } else {
                            s3.authorizeAnonymousPutObject(spec.bucket(), key);
                        }
                        putUnloadObject(s3, spec, key,
                                manifestJson(spec.bucket(), writtenKeys, writtenLengths)
                                        .getBytes(StandardCharsets.UTF_8),
                                "application/json", writerAccount);
                    });
                } catch (RuntimeException e) {
                    fail(SQLSTATE_INTERNAL, "UNLOAD manifest write failed", e);
                }
            }
            finished = true;
        }

        @Override
        public void abort() {
            if (aborted || finished) {
                return;
            }
            closeAcc(acc, sink);
            if (spec.manifest()) {
                RequestScopes.runAs(keyAccount, () -> deleteWritten(s3, iamService, spec, writtenKeys, roleSession));
            }
            aborted = true;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            if (!finished && !aborted) {
                abort();
            }
            UNLOAD_HEAP_MIB.release(heldMib);
            heldMib = 0;
            RedshiftRoleAccess.releaseRoleSession(roleSession, spec.iamRoleArn(), iamService);
            closed = true;
        }

        /**
         * CLEANPATH, second half: once, before the first write, removes what is under the prefix then.
         * S3 lists, authorizes every delete and deletes under one bucket lock, so an object uploaded
         * since preparation, or while this runs, does not survive next to the new export.
         */
        private void runCleanPath() {
            if (cleanPathDone || !cleanPathPending) {
                return;
            }
            cleanPathDone = true;
            try {
                RequestScopes.runAs(keyAccount, () -> {
                    authorizeCleanPathList(spec, s3, iamService, roleSession);
                    s3.deleteObjectsWithPrefix(spec.bucket(), spec.prefix(),
                            key -> authorizeCleanPathDelete(spec, s3, iamService, roleSession, key));
                });
            } catch (RuntimeException e) {
                fail(SQLSTATE_INTERNAL, "UNLOAD CLEANPATH failed", e);
            }
        }

        private void acquireForCurrentSlice() {
            int wantedMib = (int) ((rawSlice * 3) / (1024 * 1024)) + 1;
            while (heldMib < wantedMib) {
                if (!UNLOAD_HEAP_MIB.tryAcquire(1)) {
                    fail(SQLSTATE_CONFIGURATION_LIMIT_EXCEEDED,
                            "UNLOAD memory budget exhausted; retry with a smaller result", null);
                }
                heldMib++;
            }
        }

        private void writeCurrentSlice() throws IOException {
            byte[] payload = finishSlice(acc, sink);
            writeSlice(payload);
        }

        private void writeSlice(byte[] payload) throws IOException {
            if (spec.parquet()) {
                try {
                    for (byte[] file : parquetWriter.convert(payload, columns, accountId, roleSession, threshold)) {
                        writePayload(file, sliceIndex++);
                    }
                } catch (IOException | RuntimeException exception) {
                    abort();
                    if (exception instanceof S3TransferException transfer) {
                        throw transfer;
                    }
                    throw new S3TransferException(SQLSTATE_INTERNAL,
                            "UNLOAD Parquet conversion failed: " + exception.getMessage(), exception);
                }
            } else {
                writePayload(payload, sliceIndex++);
            }
        }

        private void writePayload(byte[] payload, int index) {
            String key = unloadDataKey(spec, index);
            try {
                RequestScopes.runAs(keyAccount, () -> {
                    if (roleSession != null) {
                        RedshiftRoleAccess.authorizeSessionAction(s3, iamService, roleSession, spec.iamRoleArn(),
                                S3Requests.action(S3Requests.objectWrite(spec.bucket(), key)),
                                s3ObjectArn(spec.iamRoleArn(), spec.bucket(), s3, key));
                        s3.authorizeSignedPutObject(roleSession.accessKeyId(), roleSession.sessionToken(),
                                spec.bucket(), key);
                    } else {
                        s3.authorizeAnonymousPutObject(spec.bucket(), key);
                    }
                    putUnloadObject(s3, spec, key, payload, contentType, writerAccount);
                });
            } catch (AwsException e) {
                fail(unloadWriteSqlState(e), unloadWriteMessage(e, spec), e);
            } catch (RuntimeException e) {
                String detail = e.getMessage() != null ? e.getMessage() : e.toString();
                fail(SQLSTATE_INTERNAL, "UNLOAD failed: " + detail, e);
            }
            writtenKeys.add(key);
            writtenLengths.add(payload.length);
        }

        private void resetSlice() throws IOException {
            int release = heldMib - UNLOAD_INITIAL_MIB;
            if (release > 0) {
                UNLOAD_HEAP_MIB.release(release);
                heldMib = UNLOAD_INITIAL_MIB;
            }
            rawSlice = 0;
            slicePayload = 0;
            lastByteNewline = true;
            sink = new ByteArrayOutputStream();
            acc = newAccumulator();
        }

        private OutputStream newAccumulator() throws IOException {
            return spec.gzip() ? new GZIPOutputStream(sink) : sink;
        }

        private void ensureOpen() {
            if (finished || aborted || closed) {
                throw new IllegalStateException("UNLOAD collector is no longer open");
            }
        }

        private void fail(String sqlState, String message, Throwable cause) {
            abort();
            throw new S3TransferException(sqlState, message, cause);
        }
    }

    /** {@code 404} from the S3 layer means the bucket is absent, not that access was denied. */
    private static String unloadWriteSqlState(AwsException e) {
        return e.getHttpStatus() == 404 ? SQLSTATE_INTERNAL : SQLSTATE_INSUFFICIENT_PRIVILEGE;
    }

    private static String unloadWriteMessage(AwsException e, CopyStatementParser.S3Unload spec) {
        return e.getHttpStatus() == 404
                ? "S3 bucket s3://" + spec.bucket() + " not found"
                : "S3 access denied for s3://" + spec.bucket() + "/" + spec.prefix();
    }

    private static String unloadDataKey(CopyStatementParser.S3Unload spec, int index) {
        String base = spec.parallel()
                ? spec.prefix() + String.format("%04d_part_00", index)
                : spec.prefix() + String.format("%03d", index);
        if (spec.extension() != null) {
            // AWS adds the compression suffix only when no extension is given (its example is
            // EXTENSION 'txt.gz' GZIP), so the caller's extension is the whole suffix.
            return spec.extension().startsWith(".") ? base + spec.extension() : base + "." + spec.extension();
        }
        return spec.parquet() ? base + ".parquet" : spec.gzip() ? base + ".gz" : base;
    }

    private static byte[] finishSlice(OutputStream acc, ByteArrayOutputStream sink) throws IOException {
        if (acc != sink) {
            acc.close(); // flush the GZIP trailer
        }
        return sink.toByteArray();
    }

    private static void closeAcc(OutputStream acc, ByteArrayOutputStream sink) {
        if (acc != sink) {
            try {
                acc.close();
            } catch (IOException e) {
                LOG.debugv(e, "error closing the UNLOAD accumulation stream");
            }
        }
    }

    private static boolean abortUnload(Socket client, Socket backend, PostgresWireDecoder backendDecoder,
            UnloadCollector collector, String sqlState, String message,
            char txStatus, IntConsumer onStatusChange) throws IOException {
        collector.abort();
        try {
            drainBackendDiscarding(backendDecoder);
        } catch (IOException backendGone) {
            LOG.debugv(backendGone, "backend unreachable while draining an aborted UNLOAD; synthesizing client error");
            closeQuietly(backend);
            sendError(client, null, sqlState, message, txStatus, onStatusChange);
            closeQuietly(client);
            return true;
        }
        sendError(client, backend, sqlState, message, txStatus, onStatusChange);
        return true;
    }

    /** Read backend messages, forwarding nothing, until its ReadyForQuery or EOF. Leaves the backend socket clean. */
    private static void drainBackendDiscarding(PostgresWireDecoder decoder) throws IOException {
        PostgresWireDecoder.FrontendMessage m;
        while ((m = decoder.nextMessage()) != null) {
            if (m.type() == 'Z') {
                return;
            }
        }
    }

    private static void deleteWritten(S3Service s3, IamService iamService,
                                      CopyStatementParser.S3Unload spec, List<String> keys,
                                      RedshiftRoleAccess.RoleSession roleSession) {
        if (spec.allowOverwrite()) {
            // Under ALLOWOVERWRITE a slice key may have replaced a pre-existing object, and there is no
            // reliable way to tell an overwrite from a fresh write (the check and the write are not
            // atomic, and a concurrent UNLOAD to the same prefix could own the stored object). Rather
            // than risk deleting data this operation did not create, leave every written object in
            // place. A failed MANIFEST + ALLOWOVERWRITE UNLOAD can therefore leave valid data objects
            // without a manifest; rerunning the same statement overwrites them cleanly.
            return;
        }
        // Non-overwrite runs verified the prefix was empty before streaming, so every written key was
        // created by this operation and is safe to remove.
        for (String k : keys) {
            try {
                if (roleSession != null) {
                    RedshiftRoleAccess.authorizeSessionAction(s3, iamService, roleSession, spec.iamRoleArn(),
                            S3Requests.action(S3Requests.objectDelete(spec.bucket(), k)),
                            s3ObjectArn(spec.iamRoleArn(), spec.bucket(), s3, k));
                    s3.authorizeSignedDeleteObject(roleSession.accessKeyId(), roleSession.sessionToken(), spec.bucket(), k);
                } else {
                    s3.authorizeAnonymousDeleteObject(spec.bucket(), k);
                }
                s3.deleteObject(spec.bucket(), k);
            } catch (RuntimeException e) {
                LOG.debugv(e, "could not remove partial UNLOAD object s3://{0}/{1}", spec.bucket(), k);
            }
        }
    }

    private static String manifestJson(String bucket, List<String> keys, List<Integer> lengths) {
        StringBuilder json = new StringBuilder("{\"entries\":[");
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append("{\"url\":\"s3://").append(escapeJson(bucket)).append('/').append(escapeJson(keys.get(i)))
                    .append("\",\"meta\":{\"content_length\":").append(lengths.get(i)).append("}}");
        }
        return json.append("]}").toString();
    }

    private static String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < ' ') {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
