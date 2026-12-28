package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;
import io.floci.aws.services.redshift.proxy.RedshiftRoleCaller;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPOutputStream;

/**
 * Streams a source table's CSV rows into one or more S3 staging objects under {@code BucketName} and
 * {@code BucketFolder}, splitting only at unquoted row boundaries once a part reaches {@code MaxFileSize} and
 * gzipping each part when {@code CompressCsvFiles} is enabled.
 */
@ApplicationScoped
public class RedshiftCsvStager {

    private static final Logger LOG = Logger.getLogger(RedshiftCsvStager.class);
    private static final String PUT_OBJECT = IamAuthorizedActions.actionFor("s3", "PutObject");
    private static final String DELETE_OBJECT = IamAuthorizedActions.actionFor("s3", "DeleteObject");

    /** Thrown when a replication task stop is requested while a table's CSV is streaming. */
    static final class StageCancelledException extends IOException {
        StageCancelledException() {
            super("Replication task stop requested while staging CSV.");
        }
    }

    /** Streams CSV bytes for one table into {@code out} and returns the row count written. */
    @FunctionalInterface
    public interface RowStreamer {
        long stream(OutputStream out) throws SQLException, IOException;
    }

    /** The S3 keys staged for one table and the row count written across them. */
    public record StagedTable(List<String> keys, long rows) {
    }

    private final S3Service s3Service;
    private final ServiceRoleAuthorizer roleAuthorizer;
    private final IamService iamService;
    private final Path stagingDirectory;

    @Inject
    public RedshiftCsvStager(S3Service s3Service, ServiceRoleAuthorizer roleAuthorizer, IamService iamService) {
        this(s3Service, roleAuthorizer, iamService, null);
    }

    RedshiftCsvStager(S3Service s3Service, ServiceRoleAuthorizer roleAuthorizer) {
        this(s3Service, roleAuthorizer, null, null);
    }

    /** {@code stagingDirectory} holds the temporary part files; {@code null} uses the JVM temp directory. */
    RedshiftCsvStager(S3Service s3Service, ServiceRoleAuthorizer roleAuthorizer, IamService iamService,
                      Path stagingDirectory) {
        this.s3Service = s3Service;
        this.roleAuthorizer = roleAuthorizer;
        this.iamService = iamService;
        this.stagingDirectory = stagingDirectory;
    }

    public StagedTable stage(String accountId, String region, String taskArn, String runId, SourceTable table,
                             RedshiftEndpointOptions options, RowStreamer streamer, BooleanSupplier stopRequested)
            throws SQLException, IOException {
        if (stopRequested.getAsBoolean()) {
            throw new StageCancelledException();
        }
        List<String> keys = new ArrayList<>();
        long rows;
        try (CsvChunkingOutputStream out = new CsvChunkingOutputStream(
                accountId, region, taskArn, runId, table, options, stopRequested, keys)) {
            rows = streamer.stream(out);
            out.finish();
        } catch (Throwable failure) {
            deleteStagedKeys(accountId, region, taskArn, options, keys);
            throw failure;
        }
        return new StagedTable(List.copyOf(keys), rows);
    }

    void deleteStagedKeys(String accountId, String region, String taskArn,
                          RedshiftEndpointOptions options, List<String> keys) {
        String roleArn = options.serviceAccessRoleArn();
        for (String key : keys) {
            try {
                RedshiftCopySqlBuilder.requireS3Access(roleAuthorizer, roleArn, accountId, taskArn,
                        DELETE_OBJECT, options.bucketName(), key, "delete");
                authorizeBucketAndRolePolicy(accountId, roleArn, DELETE_OBJECT, options.bucketName(), key,
                        s3Service::authorizeSignedDeleteObject);
                RequestScopes.callAsService(accountId, region, () -> {
                    s3Service.deleteObject(options.bucketName(), key);
                    return null;
                });
            } catch (RuntimeException cleanupError) {
                LOG.warnv(cleanupError, "Could not clean up staged S3 object s3://{0}/{1}",
                        options.bucketName(), key);
            }
        }
    }

    private void uploadPart(String accountId, String region, String taskArn, String key, byte[] payload,
                            RedshiftEndpointOptions options) {
        String roleArn = options.serviceAccessRoleArn();
        RedshiftCopySqlBuilder.requireS3Access(roleAuthorizer, roleArn, accountId, taskArn,
                PUT_OBJECT, options.bucketName(), key, "stage");
        authorizeBucketAndRolePolicy(accountId, roleArn, PUT_OBJECT, options.bucketName(), key,
                s3Service::authorizeSignedPutObject);
        String contentType = options.compressCsvFiles() ? "application/gzip" : "text/csv";
        PutObjectOptions putOptions = options.compressCsvFiles()
                ? new PutObjectOptions().withContentEncoding("gzip")
                : new PutObjectOptions();
        RequestScopes.callAsService(accountId, region, () -> s3Service.putObject(
                options.bucketName(), key, payload, contentType, Map.of(), putOptions));
    }

    /** S3's own check of one object action, made as the session a signed request would name. */
    @FunctionalInterface
    private interface SignedObjectCheck {
        void authorize(String accessKeyId, String sessionToken, String bucket, String key);
    }

    /**
     * Checks the role's own policies, then has S3 check the bucket's policy and ACLs for a session of the role, as
     * {@code COPY} does: the write or delete that follows is Floci's own call, which S3 does not check.
     */
    private void authorizeBucketAndRolePolicy(String accountId, String roleArn, String action, String bucket,
                                              String key, SignedObjectCheck signedCheck) {
        if (!s3Service.checksAccess()) {
            return;
        }
        if (iamService == null || !AwsArnUtils.isArn(roleArn) || !RedshiftRoleAccess.roleExists(roleArn, iamService)) {
            return;
        }
        RequestScopes.runAs(accountId, () -> {
            RedshiftRoleAccess.authorizeRoleAction(s3Service, iamService, roleArn, action,
                    RedshiftRoleAccess.objectArn(roleArn, bucket, key));
            RedshiftRoleAccess.RoleSession session =
                    RedshiftRoleAccess.resolveRoleSession(roleArn, iamService, RedshiftRoleCaller.NO_CLUSTER);
            try {
                signedCheck.authorize(session.accessKeyId(), session.sessionToken(), bucket, key);
            } finally {
                RedshiftRoleAccess.releaseRoleSession(session, roleArn, iamService);
            }
        });
    }

    static String partKey(String runId, SourceTable table, RedshiftEndpointOptions options, int partIndex) {
        String prefix = options.bucketFolder() == null ? "" : options.bucketFolder() + "/";
        String extension = options.compressCsvFiles() ? ".csv.gz" : ".csv";
        return prefix + "dms/" + sanitizeSegment(runId)
                + "/" + sanitizeSegment(table.name().schema())
                + "/" + sanitizeSegment(table.name().table())
                + "/LOAD" + String.format("%08d", partIndex) + extension;
    }

    private static String sanitizeSegment(String segment) {
        // Percent-encode characters that RedshiftCopySqlBuilder rejects in S3 object keys (whitespace, quotes).
        String encoded = URLEncoder.encode(segment, StandardCharsets.UTF_8);
        return encoded.replace("+", "%20");
    }

    private final class CsvChunkingOutputStream extends OutputStream {

        private final String accountId;
        private final String region;
        private final String taskArn;
        private final String runId;
        private final SourceTable table;
        private final RedshiftEndpointOptions options;
        private final BooleanSupplier stopRequested;
        private final List<String> keys;

        private Path partFile;
        private OutputStream sink;
        private long partBytes;
        private boolean inQuotes;
        private int partIndex = 1;
        private boolean closed;

        private CsvChunkingOutputStream(String accountId, String region, String taskArn, String runId,
                                        SourceTable table, RedshiftEndpointOptions options,
                                        BooleanSupplier stopRequested, List<String> keys) throws IOException {
            this.accountId = accountId;
            this.region = region;
            this.taskArn = taskArn;
            this.runId = runId;
            this.table = table;
            this.options = options;
            this.stopRequested = stopRequested;
            this.keys = keys;
            openPart();
        }

        @Override
        public void write(int b) throws IOException {
            byte[] single = new byte[] {(byte) b};
            write(single, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return;
            }
            int chunkStart = off;
            int end = off + len;
            for (int i = off; i < end; i++) {
                byte ch = b[i];
                if (ch == '"') {
                    inQuotes = !inQuotes;
                } else if (ch == '\n' && !inQuotes) {
                    int sliceLen = i - chunkStart + 1;
                    sink.write(b, chunkStart, sliceLen);
                    partBytes += sliceLen;
                    chunkStart = i + 1;
                    if (stopRequested.getAsBoolean()) {
                        throw new StageCancelledException();
                    }
                    if (partBytes >= options.maxFileSizeBytes()) {
                        flushPart();
                        openPart();
                    }
                }
            }
            if (chunkStart < end) {
                int remaining = end - chunkStart;
                sink.write(b, chunkStart, remaining);
                partBytes += remaining;
            }
        }

        /** Uploads the last part when it holds rows; {@link #close()} still releases an open, empty part. */
        void finish() throws IOException {
            if (closed || partBytes == 0) {
                return;
            }
            if (stopRequested.getAsBoolean()) {
                throw new StageCancelledException();
            }
            flushPart();
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (sink != null) {
                    sink.close();
                }
            } finally {
                deletePartFile();
            }
        }

        private void openPart() throws IOException {
            partFile = stagingDirectory == null
                    ? Files.createTempFile("dms-stage-", ".tmp")
                    : Files.createTempFile(stagingDirectory, "dms-stage-", ".tmp");
            OutputStream fileOut = new BufferedOutputStream(Files.newOutputStream(partFile));
            sink = options.compressCsvFiles() ? new GZIPOutputStream(fileOut) : fileOut;
            partBytes = 0L;
        }

        private void flushPart() throws IOException {
            OutputStream finished = sink;
            sink = null;
            partBytes = 0L;
            try {
                finished.close();
                byte[] payload = Files.readAllBytes(partFile);
                String key = partKey(runId, table, options, partIndex++);
                uploadPart(accountId, region, taskArn, key, payload, options);
                keys.add(key);
            } finally {
                deletePartFile();
            }
        }

        private void deletePartFile() {
            if (partFile == null) {
                return;
            }
            try {
                Files.deleteIfExists(partFile);
            } catch (IOException cleanupError) {
                LOG.warnv(cleanupError, "Could not delete temporary staging file {0}", partFile);
            } finally {
                partFile = null;
            }
        }
    }
}
