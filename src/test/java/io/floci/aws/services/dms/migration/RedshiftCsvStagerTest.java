package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StageCancelledException;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StagedTable;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedshiftCsvStagerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final SourceTable ORDERS = new SourceTable(new TableName("public", "orders"), false, 0,
            List.of(new SourceColumn("id", "int4", DmsDataType.of(Name.INT4), false, 1),
                    new SourceColumn("note", "text", DmsDataType.of(Name.NCLOB), true, 0)));

    private S3Service s3Service;
    private ServiceRoleAuthorizer roleAuthorizer;
    private RedshiftCsvStager stager;
    private List<StagedUpload> uploads;

    private record StagedUpload(String bucket, String key, byte[] data, String contentType, PutObjectOptions options) {
    }

    @BeforeEach
    void setUp() {
        s3Service = mock(S3Service.class);
        roleAuthorizer = mock(ServiceRoleAuthorizer.class);
        when(roleAuthorizer.refusal(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.empty());
        uploads = new ArrayList<>();
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(), anyMap(),
                any(PutObjectOptions.class))).thenAnswer(invocation -> {
            uploads.add(new StagedUpload(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2), invocation.getArgument(3), invocation.getArgument(5)));
            return new S3Object();
        });
        stager = new RedshiftCsvStager(s3Service, roleAuthorizer);
    }

    @Test
    void splitsAtMaxFileSizeWithoutBreakingQuotedNewlinesAndCompressesWhenEnabled() throws Exception {
        RedshiftEndpointOptions options = options(true, 1L);
        String row1 = "1,\"hello\nworld" + "x".repeat(1020) + "\"\n";
        String row2 = "2,\"second\"\n";
        String csv = row1 + row2;

        StagedTable staged = stager.stage("000000000000", "us-east-1", "arn:task", "run-1", ORDERS, options,
                out -> {
                    out.write(csv.getBytes(StandardCharsets.UTF_8));
                    return 2L;
                }, () -> false);

        assertEquals(2L, staged.rows());
        assertEquals(List.of(
                "folder/dms/run-1/public/orders/LOAD00000001.csv.gz",
                "folder/dms/run-1/public/orders/LOAD00000002.csv.gz"), staged.keys());
        assertEquals(2, uploads.size());
        assertEquals("application/gzip", uploads.get(0).contentType());
        assertEquals("gzip", uploads.get(0).options().getContentEncoding());
        assertEquals(row1, gunzip(uploads.get(0).data()));
        assertEquals(row2, gunzip(uploads.get(1).data()));
    }

    @Test
    void writesPlainCsvAndProducesNoObjectsForEmptyTable() throws Exception {
        RedshiftEndpointOptions options = options(false, 32_768L);

        StagedTable empty = stager.stage("000000000000", "us-east-1", "arn:task", "run-2", ORDERS, options,
                out -> 0L, () -> false);
        assertEquals(0L, empty.rows());
        assertTrue(empty.keys().isEmpty());
        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), anyMap(),
                any(PutObjectOptions.class));

        StagedTable nonEmpty = stager.stage("000000000000", "us-east-1", "arn:task", "run-2", ORDERS, options,
                out -> {
                    out.write("1,ok\n".getBytes(StandardCharsets.UTF_8));
                    return 1L;
                }, () -> false);
        assertEquals(1, uploads.size());
        assertEquals("text/csv", uploads.get(0).contentType());
        assertEquals("1,ok\n", new String(uploads.get(0).data(), StandardCharsets.UTF_8));
        assertEquals(List.of("folder/dms/run-2/public/orders/LOAD00000001.csv"), nonEmpty.keys());
    }

    @Test
    void cancelsWhenStopIsRequestedAndRefusesWhenIamDeniesPutObject() {
        RedshiftEndpointOptions options = options(false, 32_768L);
        AtomicBoolean stop = new AtomicBoolean(false);

        assertThrows(StageCancelledException.class, () -> stager.stage("000000000000", "us-east-1", "arn:task",
                "run-3", ORDERS, options, out -> {
                    out.write("1,first\n".getBytes(StandardCharsets.UTF_8));
                    stop.set(true);
                    out.write("2,second\n".getBytes(StandardCharsets.UTF_8));
                    return 2L;
                }, stop::get));

        when(roleAuthorizer.refusal(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.of("AccessDenied"));
        IllegalStateException denied = assertThrows(IllegalStateException.class, () -> stager.stage("000000000000",
                "us-east-1", "arn:task", "run-4", ORDERS, options, out -> {
                    out.write("1,first\n".getBytes(StandardCharsets.UTF_8));
                    return 1L;
                }, () -> false));
        assertTrue(denied.getMessage().contains("AccessDenied"));
        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), anyMap(),
                any(PutObjectOptions.class));

        assertThrows(SQLException.class, () -> stager.stage("000000000000", "us-east-1", "arn:task",
                "run-5", ORDERS, options, out -> {
                    out.write("1,partial\n".getBytes(StandardCharsets.UTF_8));
                    throw new SQLException("read failed mid-stream");
                }, () -> false));
        verify(s3Service, never()).putObject(anyString(), anyString(), any(byte[].class), anyString(), anyMap(),
                any(PutObjectOptions.class));

        when(roleAuthorizer.refusal(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.empty());
        RedshiftEndpointOptions splitOptions = options(false, 1L);
        String firstPartRow = "1,\"" + "x".repeat(1030) + "\"\n";
        assertThrows(SQLException.class, () -> stager.stage("000000000000", "us-east-1", "arn:task",
                "run-6", ORDERS, splitOptions, out -> {
                    out.write(firstPartRow.getBytes(StandardCharsets.UTF_8));
                    throw new SQLException("failed after first part");
                }, () -> false));
        verify(s3Service).deleteObject("stage-bucket", "folder/dms/run-6/public/orders/LOAD00000001.csv");
    }

    @Test
    void leavesNoTemporaryPartFilesForEmptyBoundaryOrCancelledStages(@TempDir Path stagingDirectory)
            throws Exception {
        RedshiftCsvStager scoped = new RedshiftCsvStager(s3Service, roleAuthorizer, null, stagingDirectory);
        RedshiftEndpointOptions plain = options(false, 1L);
        RedshiftEndpointOptions gzip = options(true, 1L);

        scoped.stage("000000000000", "us-east-1", "arn:task", "run-7", ORDERS, gzip, out -> 0L, () -> false);
        assertStagingDirectoryEmpty(stagingDirectory);

        String fullPart = "1,\"" + "x".repeat(1030) + "\"\n";
        StagedTable boundary = scoped.stage("000000000000", "us-east-1", "arn:task", "run-8", ORDERS, plain,
                out -> {
                    out.write(fullPart.getBytes(StandardCharsets.UTF_8));
                    return 1L;
                }, () -> false);
        assertEquals(1, boundary.keys().size());
        assertStagingDirectoryEmpty(stagingDirectory);

        AtomicBoolean stop = new AtomicBoolean(false);
        assertThrows(StageCancelledException.class, () -> scoped.stage("000000000000", "us-east-1", "arn:task",
                "run-9", ORDERS, plain, out -> {
                    out.write("1,unterminated".getBytes(StandardCharsets.UTF_8));
                    stop.set(true);
                    return 1L;
                }, stop::get));
        assertStagingDirectoryEmpty(stagingDirectory);
    }

    @Test
    void stagesAndDeletesOnlyWhatS3AllowsTheRolesSession() {
        String roleArn = "arn:aws:iam::000000000000:role/dms-redshift";
        IamRole role = new IamRole();
        role.setArn(roleArn);
        IamService iamService = mock(IamService.class);
        when(iamService.findRole("000000000000", "dms-redshift")).thenReturn(Optional.of(role));
        when(iamService.resolvePrincipalContext(roleArn)).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""")));
        when(s3Service.checksAccess()).thenReturn(true);
        String key = "folder/dms/run-10/public/orders/LOAD00000001.csv";
        AwsException denied = new AwsException("AccessDenied", "Access Denied", 403);
        doThrow(denied).when(s3Service).authorizeSignedPutObject(anyString(), anyString(), eq("stage-bucket"), eq(key));
        doThrow(denied).when(s3Service)
                .authorizeSignedDeleteObject(anyString(), anyString(), eq("stage-bucket"), eq(key));
        RedshiftCsvStager enforced = new RedshiftCsvStager(s3Service, roleAuthorizer, iamService, null);
        RedshiftEndpointOptions options = options(false, 32_768L);

        assertThrows(AwsException.class, () -> enforced.stage("000000000000", "us-east-1", "arn:task", "run-10",
                ORDERS, options, out -> {
                    out.write("1,first\n".getBytes(StandardCharsets.UTF_8));
                    return 1L;
                }, () -> false));
        assertTrue(uploads.isEmpty());

        enforced.deleteStagedKeys("000000000000", "us-east-1", "arn:task", options, List.of(key));
        verify(s3Service, never()).deleteObject("stage-bucket", key);
        verify(iamService, times(2)).unregisterSession(eq("000000000000"), anyString());
    }

    private static void assertStagingDirectoryEmpty(Path stagingDirectory) throws IOException {
        try (Stream<Path> files = Files.list(stagingDirectory)) {
            assertEquals(List.of(), files.toList());
        }
    }

    private static RedshiftEndpointOptions options(boolean compress, long maxFileSizeKb) {
        ObjectNode endpoint = MAPPER.createObjectNode();
        if (!compress) {
            endpoint.put("ExtraConnectionAttributes", "compressCsvFiles=false");
        }
        endpoint.putObject("RedshiftSettings")
                .put("BucketName", "stage-bucket")
                .put("BucketFolder", "folder")
                .put("MaxFileSize", maxFileSizeKb)
                .put("ServiceAccessRoleArn", "arn:aws:iam::000000000000:role/dms-redshift");
        return RedshiftEndpointOptions.from(endpoint);
    }

    private static String gunzip(byte[] bytes) throws IOException {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            return new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
