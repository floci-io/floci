package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static io.floci.aws.services.redshift.proxy.ClientResponseAssertions.assertNoMoreClientBytes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
@ResourceLock(ParallelLocks.REDSHIFT_COPY_LIMITS)
class S3CopySimulatorTest {

    @Test
    void columnInfoQueryEscapesApostrophesAndBackslashesInTableNames() {
        CopyStatementParser.S3CopyFrom copy = new CopyStatementParser.S3CopyFrom(
                "\"o'brien\\new\"", List.of(), "b", "data", "|", 0, false, false, null, null);

        assertTrue(S3CopySimulator.columnInfoQuery(copy).contains("to_regclass(E'\"o''brien\\\\new\"')"));
    }

    @Test
    void parquetSlicesWaitForCompleteCsvRecordsAndManifestUsesConvertedLengths() throws Exception {
        long previous = S3CopySimulator.UNLOAD_TARGET_FILE_BYTES;
        S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = 3;
        try {
            S3Service s3 = mock(S3Service.class);
            RedshiftParquetWriter writer = mock(RedshiftParquetWriter.class);
            List<RedshiftParquetWriter.Column> columns = List.of(new RedshiftParquetWriter.Column("v", "VARCHAR"));
            byte[] parquet = "PAR1testPAR1".getBytes(StandardCharsets.UTF_8);
            when(writer.convert(any(), eq(columns), eq("000000000000"), isNull(), eq(3L))).thenReturn(List.of(parquet));
            CopyStatementParser.S3Unload spec = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                    "UNLOAD ('select v from t') TO 's3://b/p/' PARQUET MANIFEST");
            try (S3CopySimulator.UnloadCollector collector = S3CopySimulator.prepareUnload(
                    spec, s3, null, new RedshiftRoleCaller("000000000000", null), writer)) {
                collector.columns(columns);
                collector.accept("\"first\n".getBytes(StandardCharsets.UTF_8));
                verifyNoInteractions(writer);
                collector.accept("second\"\n".getBytes(StandardCharsets.UTF_8));
                collector.accept("last\n".getBytes(StandardCharsets.UTF_8));
                collector.complete();
            }
            ArgumentCaptor<byte[]> slices = ArgumentCaptor.forClass(byte[].class);
            verify(writer, times(2)).convert(slices.capture(), eq(columns), eq("000000000000"), isNull(), eq(3L));
            assertEquals("\"first\nsecond\"\n", new String(slices.getAllValues().get(0), StandardCharsets.UTF_8));
            verify(s3).putObject(eq("b"), eq("p/0000_part_00.parquet"), eq(parquet), eq("application/octet-stream"), any());
            verify(s3).putObject(eq("b"), eq("p/0001_part_00.parquet"), eq(parquet), eq("application/octet-stream"), any());
        } finally {
            S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = previous;
        }
    }

    @Test
    void duckDbPartsUseExistingFlociNamesAndManifestLengths() throws Exception {
        S3Service target = mock(S3Service.class);
        RedshiftParquetWriter writer = mock(RedshiftParquetWriter.class);
        List<RedshiftParquetWriter.Column> columns = List.of(new RedshiftParquetWriter.Column("v", "VARCHAR"));
        byte[] first = new byte[30];
        byte[] second = new byte[20];
        when(writer.convert(any(), eq(columns), eq("000000000000"), isNull(), eq(1024L)))
                .thenReturn(List.of(first, second));
        CopyStatementParser.S3Unload spec = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('select v from t') TO 's3://b/p/' PARQUET MANIFEST MAXFILESIZE 1024");
        try (S3CopySimulator.UnloadCollector collector = S3CopySimulator.prepareUnload(
                spec, target, null, new RedshiftRoleCaller("000000000000", null), writer)) {
            collector.columns(columns);
            collector.accept("value\n".getBytes(StandardCharsets.UTF_8));
            collector.complete();
        }
        verify(target).putObject(eq("b"), eq("p/0000_part_00.parquet"), eq(first), anyString(), any());
        verify(target).putObject(eq("b"), eq("p/0001_part_00.parquet"), eq(second), anyString(), any());
        ArgumentCaptor<byte[]> manifest = ArgumentCaptor.forClass(byte[].class);
        verify(target).putObject(eq("b"), eq("p/manifest"), manifest.capture(), eq("application/json"), any());
        String json = new String(manifest.getValue(), StandardCharsets.UTF_8);
        assertTrue(json.contains("p/0000_part_00.parquet"));
        assertTrue(json.contains("p/0001_part_00.parquet"));
        assertTrue(json.contains("30"));
        assertTrue(json.contains("20"));
    }

    @Test
    void copyParquetStreamsConvertedCsvToBackendAndRejectsMissingDuckClient() throws Exception {
        S3Service s3 = mock(S3Service.class);
        byte[] parquetBytes = "PAR1dataPAR1".getBytes(StandardCharsets.UTF_8);
        when(s3.objectExists("b", "p/part-0.parquet")).thenReturn(true);
        when(s3.getObject("b", "p/part-0.parquet"))
                .thenReturn(new S3Object("b", "p/part-0.parquet", parquetBytes, "application/octet-stream"));
        RedshiftParquetWriter parquetWriter = mock(RedshiftParquetWriter.class);
        when(parquetWriter.readToCsv(eq(parquetBytes), eq("000000000000"), isNull()))
                .thenReturn(new RedshiftParquetWriter.StagedCsv("1,alice\n2,bob\n".getBytes(StandardCharsets.UTF_8), 0));
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY people FROM 's3://b/p/part-0.parquet' FORMAT AS PARQUET");

        assertEquals("COPY people FROM STDIN WITH (FORMAT csv, DELIMITER ',')", S3CopySimulator.copyBackendSql(spec));

        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(spec, s3, null, "000000000000");
        ByteArrayOutputStream backendOut = new ByteArrayOutputStream();
        S3CopySimulator.streamCopyInput(input, null, null, null, backendOut, parquetWriter, "000000000000");
        String streamed = backendOut.toString(StandardCharsets.UTF_8);
        assertTrue(streamed.contains("1,alice\n2,bob\n"));

        S3CopySimulator.S3TransferException missingDuck = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.streamCopyInput(input, null, null, null, new ByteArrayOutputStream(), null,
                        "000000000000"));
        assertEquals("0A000", missingDuck.sqlState());

        long saved = S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES;
        S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES = 4;
        try {
            S3Object oversizedMeta = new S3Object("b", "p/part-0.parquet", new byte[0], "application/octet-stream");
            oversizedMeta.setSize(1024);
            when(s3.getObjectMetadata("b", "p/part-0.parquet", null)).thenReturn(oversizedMeta);
            S3CopySimulator.S3TransferException oversized = assertThrows(S3CopySimulator.S3TransferException.class,
                    () -> S3CopySimulator.streamCopyInput(input, null, null, null, new ByteArrayOutputStream(),
                            parquetWriter, "000000000000"));
            assertEquals("54000", oversized.sqlState());
            verify(s3, times(1)).getObject("b", "p/part-0.parquet");
        } finally {
            S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES = saved;
        }
    }

    @Test
    void quotedDefaultIsValidatedAsAnArnForCopyAndUnload() {
        IamService iamService = mock(IamService.class);
        for (String defaultRole : new String[]{null, ROLE_ARN}) {
            for (String authorization : List.of("IAM_ROLE 'default'", "IAM_ROLE \"default\"",
                    "CREDENTIALS 'aws_iam_role=default'")) {
                CopyStatementParser.S3CopyFrom copy = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                        "COPY people FROM 's3://bucket/data' " + authorization, defaultRole);
                CopyStatementParser.S3Unload unload = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                        "UNLOAD ('SELECT 1') TO 's3://bucket/out/' " + authorization, defaultRole);
                S3CopySimulator.S3TransferException copyError = assertThrows(S3CopySimulator.S3TransferException.class,
                        () -> S3CopySimulator.prepareCopy(copy, s3, iamService, new RedshiftRoleCaller("000000000000", List.of(ROLE_ARN))));
                S3CopySimulator.S3TransferException unloadError = assertThrows(S3CopySimulator.S3TransferException.class,
                        () -> S3CopySimulator.prepareUnload(unload, s3, iamService, new RedshiftRoleCaller("000000000000", List.of(ROLE_ARN)), null));
                assertEquals("42501", copyError.sqlState());
                assertEquals("42501", unloadError.sqlState());
                assertTrue(copyError.getMessage().contains("malformed ARN"), copyError.getMessage());
                assertTrue(unloadError.getMessage().contains("malformed ARN"), unloadError.getMessage());
            }
        }
        verifyNoInteractions(s3, iamService);
    }

    @Test
    void missingDefaultRoleFailsCopyAndUnloadBeforeTouchingS3() {
        CopyStatementParser.S3CopyFrom copy = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY people FROM 's3://bucket/data' IAM_ROLE default");
        CopyStatementParser.S3Unload unload = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('SELECT 1') TO 's3://bucket/out/' IAM_ROLE default");
        S3CopySimulator.S3TransferException copyError = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(copy, s3, null, new RedshiftRoleCaller("000000000000", List.of())));
        S3CopySimulator.S3TransferException unloadError = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareUnload(unload, s3, null, new RedshiftRoleCaller("000000000000", List.of()), null));
        assertEquals("42501", copyError.sqlState());
        assertEquals("42501", unloadError.sqlState());
        assertTrue(copyError.getMessage().contains("No default IAM role"));
        assertTrue(unloadError.getMessage().contains("No default IAM role"));
        verifyNoInteractions(s3);
    }

    private static final String KEY_COPY = "COPY people FROM 's3://bucket/data.csv' CREDENTIALS "
            + "'aws_access_key_id=ASIAEXAMPLE;aws_secret_access_key=secret;token=tok'";

    private static CopyStatementParser.S3CopyFrom keyCopy() {
        return (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(KEY_COPY);
    }

    @Test
    void copyWithKnownKeysReadsS3AsThoseKeys() {
        IamService iamService = mock(IamService.class);
        when(iamService.findSecretKey("ASIAEXAMPLE", "tok")).thenReturn(Optional.of("secret"));
        when(s3.checksAccess()).thenReturn(true);
        when(iamService.resolveCallerContext("ASIAEXAMPLE")).thenReturn(CallerContext.of(List.of(
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"*\"}]}")));
        when(s3.objectExists("bucket", "data.csv")).thenReturn(true);

        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(keyCopy(), s3, iamService);

        assertEquals(List.of("data.csv"), input.keys());
        verify(s3).authorizeSignedListBucket("ASIAEXAMPLE", "tok", "bucket", "data.csv");
        verify(s3).authorizeSignedGetObject("ASIAEXAMPLE", "tok", "bucket", "data.csv");
        verify(s3, never()).authorizeAnonymousGetObject(any(), any());
    }

    @Test
    void aJsonPathsFileIsReadWithTheAuthorizationOfTheCopy() {
        IamService iamService = mock(IamService.class);
        when(iamService.findSecretKey("ASIAEXAMPLE", "tok")).thenReturn(Optional.of("secret"));
        when(s3.checksAccess()).thenReturn(true);
        when(iamService.resolveCallerContext("ASIAEXAMPLE")).thenReturn(CallerContext.of(List.of(
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::paths/denied.json\"}]}")));
        when(s3.objectExists("bucket", "data.csv")).thenReturn(true);
        when(s3.openObject("paths", "p.json", null)).thenReturn(CopyJobRunnerTest.jsonPathsFile("$.a"));

        assertNotNull(S3CopySimulator.prepareCopy(jsonPathsCopy("p.json"), s3, iamService).jsonPaths());

        verify(s3).authorizeSignedGetObject("ASIAEXAMPLE", "tok", "paths", "p.json");
        assertEquals("42501", assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(jsonPathsCopy("denied.json"), s3, iamService)).sqlState());
        verify(s3, never()).openObject("paths", "denied.json", null);
    }

    @Test
    void aJsonPathsFileOverTheSizeLimitIsRefused() throws Exception {
        when(s3.objectExists("bucket", "data.csv")).thenReturn(true);
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                return ' ';
            }
        };
        when(s3.openObject("paths", "huge.json", null)).thenReturn(new S3Service.ObjectRead(null, endless));

        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(jsonPathsCopy("huge.json"), s3, null));

        assertEquals("XX000", error.sqlState());
        assertTrue(error.getMessage().contains("exceeds the 4194304-byte limit"), error.getMessage());
    }

    private static CopyStatementParser.S3CopyFrom jsonPathsCopy(String key) {
        return (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(KEY_COPY + " JSON 's3://paths/" + key + "'");
    }

    @Test
    void sessionCopyWithAccessChecksOffNeedsOnlyTheConnectionsKey() {
        IamService iamService = mock(IamService.class);
        when(iamService.findAccountForAccessKeyId("ASIAEXAMPLE")).thenReturn(Optional.of("111122223333"));
        when(s3.objectExists("bucket", "data.csv")).thenReturn(true);
        CopyStatementParser.S3CopyFrom copy = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY t FROM 's3://bucket/data.csv' IAM_ROLE 'SESSION'");

        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(copy, s3, iamService,
                new RedshiftRoleCaller("000000000000", List.of(), null, null, "ASIAEXAMPLE"));

        assertEquals(List.of("data.csv"), input.keys());
        assertEquals("111122223333", input.spec().accessKeys().connectionAccount());
        verify(iamService, never()).findSecretKey(any());
        S3CopySimulator.S3TransferException refused = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(copy, s3, iamService, new RedshiftRoleCaller("000000000000", null)));
        assertEquals("42501", refused.sqlState());
    }

    @Test
    void copyWithAnUnknownOrExpiredKeyFailsInsteadOfReadingAnonymously() {
        IamService iamService = mock(IamService.class);
        when(s3.checksAccess()).thenReturn(true);
        when(iamService.findSecretKey("ASIAEXAMPLE", "tok")).thenReturn(Optional.empty());

        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(keyCopy(), s3, iamService));

        assertEquals("XX000", error.sqlState());
        assertTrue(error.getMessage().contains("does not exist in our records"), error.getMessage());
        assertFalse(error.getMessage().contains("secret"), error.getMessage());
        verify(s3, never()).authorizeAnonymousListBucket(any());
        verify(s3, never()).authorizeAnonymousGetObject(any(), any());
    }

    @Test
    void copyWithAWrongSecretFails() {
        IamService iamService = mock(IamService.class);
        when(s3.checksAccess()).thenReturn(true);
        when(iamService.findSecretKey("ASIAEXAMPLE", "tok")).thenReturn(Optional.of("another-secret"));

        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(keyCopy(), s3, iamService));

        assertEquals("XX000", error.sqlState());
        assertTrue(error.getMessage().contains("signature"), error.getMessage());
    }

    @Test
    void copyWithKeysDeniedByTheirIdentityPolicyFails() {
        IamService iamService = mock(IamService.class);
        when(iamService.findSecretKey("ASIAEXAMPLE", "tok")).thenReturn(Optional.of("secret"));
        when(iamService.resolveCallerContext("ASIAEXAMPLE")).thenReturn(CallerContext.of(List.of()));
        when(s3.checksAccess()).thenReturn(true);

        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(keyCopy(), s3, iamService));

        assertEquals("42501", error.sqlState());
        assertTrue(error.getMessage().contains("ASIAEXAMPLE"), error.getMessage());
        assertFalse(error.getMessage().contains("tok"), error.getMessage());
        verify(s3, never()).authorizeSignedListBucket(any(), any(), any());
    }

    private static String policy(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    private IamService knownKey() {
        IamService iamService = mock(IamService.class);
        when(iamService.findSecretKey("ASIAEXAMPLE", "tok")).thenReturn(Optional.of("secret"));
        when(s3.checksAccess()).thenReturn(true);
        when(s3.objectExists("bucket", "data.csv")).thenReturn(true);
        return iamService;
    }

    @Test
    void anOrganizationPolicyDenyStillAppliesToTheKeysCopy() {
        IamService iamService = knownKey();
        when(iamService.findAccountForAccessKeyId("ASIAEXAMPLE")).thenReturn(Optional.of("222222222222"));
        when(iamService.effectiveScpLevels("222222222222")).thenReturn(List.of(List.of(policy(
                "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}"))));
        when(iamService.resolveCallerContext("ASIAEXAMPLE")).thenReturn(CallerContext.of(List.of(policy(
                "{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"*\"}"))));

        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(keyCopy(), s3, iamService));

        assertEquals("42501", error.sqlState());
    }

    @Test
    void aConditionalDenyOnThePrincipalArnStillAppliesToTheKeysCopy() {
        IamService iamService = knownKey();
        String arn = "arn:aws:iam::111111111111:user/alice";
        when(iamService.resolveCallerArns("ASIAEXAMPLE")).thenReturn(Optional.of(
                new IamService.CallerArns(arn, arn)));
        when(iamService.resolveCallerContext("ASIAEXAMPLE")).thenReturn(CallerContext.of(List.of(policy(
                "{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"s3:GetObject\",\"Resource\":\"*\","
                        + "\"Condition\":{\"ArnEquals\":{\"aws:PrincipalArn\":\"" + arn + "\"}}}"))));

        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(keyCopy(), s3, iamService));

        assertEquals("42501", error.sqlState());
    }

    @Test
    void anAllowThatRequiresTheListedPrefixMatchesTheCopyPrefix() {
        IamService iamService = knownKey();
        when(s3.objectExists("bucket", "data.csv")).thenReturn(false);
        when(s3.listObjectsWithPrefixes(eq("bucket"), eq("data.csv"), any(), anyInt(), any(), any()))
                .thenReturn(null);
        when(iamService.resolveCallerContext("ASIAEXAMPLE")).thenReturn(CallerContext.of(List.of(policy(
                "{\"Effect\":\"Allow\",\"Action\":\"s3:ListBucket\",\"Resource\":\"*\","
                        + "\"Condition\":{\"StringLike\":{\"s3:prefix\":\"data*\"}}},"
                        + "{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}"))));

        // The listing is authorized (no 42501); the empty prefix then finds no object.
        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(keyCopy(), s3, iamService));

        assertTrue(error.getMessage().contains("not found"), error.getMessage());
    }

    @Test
    void keysAuthorizeAgainstTheArnsOfTheBucketsPartition() {
        IamService iamService = knownKey();
        when(s3.bucketPartition("bucket")).thenReturn("aws-cn");
        when(iamService.resolveCallerContext("ASIAEXAMPLE")).thenReturn(CallerContext.of(List.of(policy(
                "{\"Effect\":\"Allow\",\"Action\":\"s3:*\","
                        + "\"Resource\":[\"arn:aws-cn:s3:::bucket\",\"arn:aws-cn:s3:::bucket/*\"]}"))));

        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(keyCopy(), s3, iamService);

        assertEquals(List.of("data.csv"), input.keys());
    }

    @Test
    void theOwnerOfTheKeyIsLookedUpAcrossAccounts() {
        IamService iamService = knownKey();
        when(iamService.findAccountForAccessKeyId("ASIAEXAMPLE")).thenReturn(Optional.of("222222222222"));
        when(iamService.resolveCallerContext("ASIAEXAMPLE")).thenReturn(CallerContext.of(List.of(policy(
                "{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"*\"}"))));

        S3CopySimulator.prepareCopy(keyCopy(), s3, iamService);

        verify(iamService, atLeastOnce()).findAccountForAccessKeyId("ASIAEXAMPLE");
    }

    @Test
    void copyIgnoresPlaceholderKeysWhenS3AuthorizationIsOff() {
        IamService iamService = mock(IamService.class);
        when(s3.checksAccess()).thenReturn(false);
        when(s3.objectExists("bucket", "data.csv")).thenReturn(true);

        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(keyCopy(), s3, iamService);

        assertEquals(List.of("data.csv"), input.keys());
        verifyNoInteractions(iamService);
    }

    private ServerSocket listener;
    private Socket simClient;   // simulator's "client" end
    private Socket simBackend;  // simulator's "backend" end
    private Socket testClient;  // test reads ErrorResponse / CommandComplete here
    private Socket testBackend; // test plays PostgreSQL here
    private S3Service s3;

    private final AtomicReference<Throwable> backendFailure = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        simClient = new Socket("localhost", listener.getLocalPort());
        testClient = listener.accept();

        ServerSocket backendListener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        simBackend = new Socket("localhost", backendListener.getLocalPort());
        testBackend = backendListener.accept();
        backendListener.close();

        s3 = mock(S3Service.class);
        when(s3.bucketPartition(anyString())).thenReturn("aws");
    }

    @AfterEach
    void tearDown() throws IOException {
        for (Socket s : new Socket[]{simClient, simBackend, testClient, testBackend}) {
            if (s != null && !s.isClosed()) {
                s.close();
            }
        }
        if (listener != null && !listener.isClosed()) {
            listener.close();
        }
    }

    @FunctionalInterface
    private interface BackendScript {
        void run() throws IOException;
    }

    /** Run a fake-backend script on a virtual thread, capturing any failure for the test thread. */
    private Thread backendThread(BackendScript script) {
        return Thread.ofVirtual().start(() -> {
            try {
                script.run();
            } catch (Throwable t) {
                backendFailure.compareAndSet(null, t);
            }
        });
    }

    private void joinBackend(Thread t) throws InterruptedException {
        t.join();
        Throwable failure = backendFailure.get();
        if (failure != null) {
            throw new AssertionError("fake backend failed: " + failure, failure);
        }
    }

    private static byte[] gzip(String s) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bytes)) {
            gz.write(s.getBytes(StandardCharsets.US_ASCII));
        }
        return bytes.toByteArray();
    }

    private static byte[] intBytes(int v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private PostgresWireDecoder.FrontendMessage nextFromSimulatorToBackend() throws IOException {
        return new PostgresWireDecoder(testBackend.getInputStream()).nextMessage();
    }

    /** Play a PostgreSQL backend for a fabricated COPY (...) TO STDOUT: 'H', N 'd' rows, 'c', 'C', 'Z'. */
    private void playUnloadBackend(String... rows) throws IOException {
        OutputStream out = testBackend.getOutputStream();
        PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
        PostgresWireDecoder.FrontendMessage q = in.nextMessage();
        assertEquals('Q', q.type());
        assertTrue(q.getSql().contains("TO STDOUT"), q.getSql());
        out.write(new byte[]{'H', 0, 0, 0, 7, 0, 0, 0}); // CopyOutResponse
        for (String row : rows) {
            byte[] b = row.getBytes(StandardCharsets.US_ASCII);
            out.write('d');
            out.write(intBytes(4 + b.length));
            out.write(b);
        }
        out.write(new byte[]{'c', 0, 0, 0, 4});          // CopyDone
        byte[] tag = "COPY 2\0".getBytes(StandardCharsets.US_ASCII);
        out.write('C');
        out.write(intBytes(4 + tag.length));
        out.write(tag);
        out.write(new byte[]{'Z', 0, 0, 0, 5, 'I'});
        out.flush();
    }

    private CopyStatementParser.S3Unload unloadSpec(String bucket, String prefix,
            boolean gzip, boolean manifest, boolean allowOverwrite, boolean parallel, long maxFileSize) {
        return new CopyStatementParser.S3Unload("select a,b from t", bucket, prefix,
                "|", false, gzip, false, false, null, manifest, allowOverwrite, parallel, maxFileSize, null);
    }

    @Test
    void preparedCopyUsesSortedKeysAndBackendSql() {
        when(s3.objectExists("b", "prefix/")).thenReturn(false);
        when(s3.listObjectsWithPrefixes(
                eq("b"), eq("prefix/"), isNull(), anyInt(), isNull(), isNull()))
                .thenReturn(new S3Service.ListObjectsResult(
                        List.of(
                                new S3Object("b", "prefix/z", new byte[0], "text/plain"),
                                new S3Object("b", "prefix/a", new byte[0], "text/plain")),
                        List.of(), false, null));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "b", "prefix/", null, 0, false, true, null, null);

        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(spec, s3, null);

        assertEquals(List.of("prefix/a", "prefix/z"), input.keys());
        assertEquals("COPY t FROM STDIN WITH (FORMAT csv, DELIMITER ',')",
                S3CopySimulator.copyBackendSql(spec));
    }

    @Test
    void preparedCopyReportsMissingObject() {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "b", "missing", "|", 0, false, false, null, null);

        S3CopySimulator.S3TransferException error = assertThrows(
                S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(spec, s3, null));

        assertEquals("XX000", error.sqlState());
        assertEquals("S3 object s3://b/missing not found", error.getMessage());
    }

    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/CopyRole";

    /** A role IAM holds under {@code arn}, which is the only ARN Redshift takes it under. */
    private static IamRole heldRole(String arn) {
        IamRole role = mock(IamRole.class);
        when(role.getArn()).thenReturn(arn);
        return role;
    }

    @Test
    void prepareCopyWithMalformedIamRoleArnFailsBeforeTouchingS3() {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "b", "k", "|", 0, false, false, null, "not-an-arn");
        IamService iamService = mock(IamService.class);

        S3CopySimulator.S3TransferException error = assertThrows(
                S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(spec, s3, iamService));

        assertEquals("42501", error.sqlState());
        verifyNoInteractions(s3);
    }

    @Test
    void prepareCopyWithUnknownRoleFailsBeforeTouchingS3() {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "b", "k", "|", 0, false, false, null, ROLE_ARN);
        IamService iamService = mock(IamService.class);
        when(iamService.findRole(any(), any())).thenReturn(Optional.empty());

        S3CopySimulator.S3TransferException error = assertThrows(
                S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(spec, s3, iamService));

        assertEquals("42501", error.sqlState());
        verifyNoInteractions(s3);
    }

    @Test
    void prepareCopyRejectsCrossAccountRole() {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "b", "k", "|", 0, false, false, null, ROLE_ARN);
        IamService iamService = mock(IamService.class);

        S3CopySimulator.S3TransferException error = assertThrows(
                S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(spec, s3, iamService, "111111111111"));

        assertEquals("42501", error.sqlState());
        assertTrue(error.getMessage().contains("cross-account"));
        verifyNoInteractions(s3);
        verifyNoInteractions(iamService);
    }

    @Test
    void prepareCopyRejectsRoleNotAssociatedWithCluster() {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "b", "k", "|", 0, false, false, null, ROLE_ARN);
        IamService iamService = mock(IamService.class);

        S3CopySimulator.S3TransferException error = assertThrows(
                S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(spec, s3, iamService, new RedshiftRoleCaller("000000000000", List.of())));

        assertEquals("42501", error.sqlState());
        assertTrue(error.getMessage().contains("not associated"));
        verifyNoInteractions(s3);
        verifyNoInteractions(iamService);
    }

    @Test
    void prepareCopyRejectsRoleWithoutRedshiftTrust() {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "b", "k", "|", 0, false, false, null, ROLE_ARN);
        IamService iamService = mock(IamService.class);
        IamRole role = heldRole(ROLE_ARN);
        when(iamService.findRole("000000000000", "CopyRole"))
                .thenReturn(Optional.of(role));
        when(role.getAssumeRolePolicyDocument()).thenReturn(""
                + "{\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"lambda.amazonaws.com\"},"
                + "\"Action\":\"sts:AssumeRole\"}]}" );

        S3CopySimulator.S3TransferException error = assertThrows(
                S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareCopy(spec, s3, iamService, "000000000000"));

        assertEquals("42501", error.sqlState());
        assertTrue(error.getMessage().contains("trust policy"));
        verifyNoInteractions(s3);
    }

    @Test
    void prepareCopyWithValidRoleCallsSignedAuthorization() {
        when(s3.objectExists("b", "k")).thenReturn(true);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "b", "k", "|", 0, false, false, null, ROLE_ARN);
        IamService iamService = mock(IamService.class);
        IamRole role = heldRole(ROLE_ARN);
        when(iamService.findRole(any(), any()))
                .thenReturn(Optional.of(role));

        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(spec, s3, iamService);

        verify(s3, never()).authorizeAnonymousGetObject(any(), any());
        verify(s3, never()).authorizeAnonymousListBucket(any());
        verify(s3).authorizeSignedListBucket(any(), any(), eq("b"), any());
        verify(s3).authorizeSignedGetObject(any(), any(), eq("b"), eq("k"));
        verify(iamService).registerSessionForAccount(
                eq("000000000000"), any(), any(), any(), eq(ROLE_ARN), any(), isNull());
        verify(iamService, never()).unregisterSession(any(), any());
    }

    @Test
    void copyStreamingUsesRoleSessionForObjectAuthorization() throws Exception {
        when(s3.objectExists("b", "k")).thenReturn(true);
        when(s3.getObject("b", "k"))
                .thenReturn(new S3Object("b", "k", "1|alice\n".getBytes(StandardCharsets.UTF_8), "text/plain"));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "b", "k", "|", 0, false, false, null, ROLE_ARN);
        IamService iamService = mock(IamService.class);
        IamRole role = heldRole(ROLE_ARN);
        when(iamService.findRole(any(), any()))
                .thenReturn(Optional.of(role));

        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(spec, s3, iamService);
        S3CopySimulator.streamCopyInput(input, new ByteArrayOutputStream());

        verify(s3, times(2))
                .authorizeSignedGetObject(any(), any(), eq("b"), eq("k"));
        verify(s3, never()).authorizeAnonymousGetObject(any(), any());
    }

    @Test
    void unloadCollectorWritesOneEmptyObjectForZeroRows() throws Exception {
        Map<String, byte[]> written = new ConcurrentHashMap<>();
        when(s3.putObject(eq("b"), any(), any(), any(), any())).thenAnswer(invocation -> {
            written.put(invocation.getArgument(1), invocation.getArgument(2));
            return null;
        });
        CopyStatementParser.S3Unload spec = unloadSpec("b", "out/", false, false, true, false, 0);

        try (S3CopySimulator.UnloadCollector collector = S3CopySimulator.prepareUnload(spec, s3, null)) {
            collector.complete();
        }

        assertEquals(1, written.size());
        assertEquals(0, written.get("out/000").length);
        assertEquals("COPY (select a,b from t) TO STDOUT WITH (FORMAT text, DELIMITER '|')",
                S3CopySimulator.unloadBackendSql(spec));
    }

    private CopyStatementParser.S3Unload unloadSpecWithExtension(boolean gzip, boolean manifest, String extension) {
        return new CopyStatementParser.S3Unload("select a,b from t", "wh", "out/",
                "|", false, gzip, false, false, null, manifest, true, true, 0, null, extension);
    }

    private CopyStatementParser.S3Unload unloadSpecWithOptions(
            boolean manifest, boolean cleanPath, boolean encrypted, String kmsKeyId) {
        return new CopyStatementParser.S3Unload("select a,b from t", "wh", "out/", "|", false, false, false,
                false, null, manifest, false, true, 0, null, null, false, cleanPath, encrypted, kmsKeyId);
    }

    @Test
    void cleanPathDeletesOnlyObjectsUnderThePrefixBeforeWriting() throws Exception {
        S3Object old1 = new S3Object("wh", "out/old1", new byte[0], "text/plain");
        S3Object old2 = new S3Object("wh", "out/old2", new byte[0], "text/plain");
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(old1, old2), List.of(), false, null));
        Map<String, byte[]> written = new ConcurrentHashMap<>();
        when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
            written.put(inv.getArgument(1), inv.getArgument(2));
            return null;
        });

        Thread backend = backendThread(() -> playUnloadBackend("1|alice\n"));
        S3CopySimulator.runUnload(simClient, simBackend, unloadSpecWithOptions(false, true, false, null),
                s3, null, 'I');
        joinBackend(backend);

        verify(s3).deleteObjectsWithPrefix(eq("wh"), eq("out/"), any());
        assertTrue(written.containsKey("out/0000_part_00"), written.keySet().toString());
    }

    @Test
    void cleanPathDeletesNothingUntilOutputArrivesAndDeletesBeforeTheFirstWrite() throws Exception {
        S3Object old1 = new S3Object("wh", "out/old1", new byte[0], "text/plain");
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(old1), List.of(), false, null));

        try (S3CopySimulator.UnloadCollector collector =
                     S3CopySimulator.prepareUnload(unloadSpecWithOptions(false, true, false, null), s3, null)) {
            verify(s3, never()).deleteObjectsWithPrefix(any(), any(), any());
            collector.complete();
        }

        InOrder order = inOrder(s3);
        order.verify(s3).deleteObjectsWithPrefix(eq("wh"), eq("out/"), any());
        order.verify(s3).putObject(eq("wh"), eq("out/0000_part_00"), any(), any(), any());
    }

    @Test
    void cleanPathAuthorizesEachDeleteThroughTheCallbackItHandsToS3() throws Exception {
        doAnswer(inv -> {
            Consumer<String> authorize = inv.getArgument(2);
            authorize.accept("out/late");
            return 1;
        }).when(s3).deleteObjectsWithPrefix(eq("wh"), eq("out/"), any());

        try (S3CopySimulator.UnloadCollector collector =
                     S3CopySimulator.prepareUnload(unloadSpecWithOptions(false, true, false, null), s3, null)) {
            collector.complete();
        }

        verify(s3).authorizeAnonymousDeleteObject("wh", "out/late");
    }

    @Test
    void cleanPathKeepsObjectsWhenTheQueryNeverProducesOutput() throws Exception {
        S3Object old1 = new S3Object("wh", "out/old1", new byte[0], "text/plain");
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(old1), List.of(), false, null));

        // Closed without complete(): the backend rejected the query, e.g. an unknown column.
        try (S3CopySimulator.UnloadCollector collector =
                     S3CopySimulator.prepareUnload(unloadSpecWithOptions(false, true, false, null), s3, null)) {
            assertNotNull(collector);
        }

        verify(s3, never()).deleteObjectsWithPrefix(any(), any(), any());
    }

    @Test
    void cleanPathDeniedDeleteFailsBeforeAnythingIsWritten() {
        S3Object old1 = new S3Object("wh", "out/old1", new byte[0], "text/plain");
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(old1), List.of(), false, null));
        doThrow(new AwsException("AccessDenied", "denied", 403))
                .when(s3).authorizeAnonymousDeleteObject("wh", "out/old1");

        assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareUnload(unloadSpecWithOptions(false, true, false, null), s3, null));

        verify(s3, never()).deleteObjectsWithPrefix(any(), any(), any());
        verify(s3, never()).putObject(any(), any(), any(), any(), any());
    }

    @Test
    void kmsKeyIdIsStoredOnDataAndManifestObjects() throws Exception {
        ArgumentCaptor<PutObjectOptions> options = ArgumentCaptor.forClass(PutObjectOptions.class);
        when(s3.putObject(eq("wh"), any(), any(), any(), any(), options.capture())).thenReturn(null);

        Thread backend = backendThread(() -> playUnloadBackend("1|alice\n"));
        S3CopySimulator.runUnload(simClient, simBackend, unloadSpecWithOptions(true, false, true, "key-1"),
                s3, null, 'I');
        joinBackend(backend);

        assertEquals(2, options.getAllValues().size());
        for (PutObjectOptions captured : options.getAllValues()) {
            assertEquals("aws:kms", captured.getServerSideEncryption());
            assertEquals("key-1", captured.getSseKmsKeyId());
        }
    }

    @Test
    void unloadAppendsExtensionToDataKeys() throws Exception {
        Map<String, byte[]> written = new ConcurrentHashMap<>();
        when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
            written.put(inv.getArgument(1), inv.getArgument(2));
            return null;
        });

        Thread backend = backendThread(() -> playUnloadBackend("1|alice\n"));
        S3CopySimulator.runUnload(simClient, simBackend, unloadSpecWithExtension(false, false, ".csv"),
                s3, null, 'I');
        joinBackend(backend);

        assertTrue(written.containsKey("out/0000_part_00.csv"), written.keySet().toString());
    }

    @Test
    void unloadWithExtensionDoesNotAddAGzipSuffixAndListsTheNameInManifest() throws Exception {
        Map<String, byte[]> written = new ConcurrentHashMap<>();
        when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
            written.put(inv.getArgument(1), inv.getArgument(2));
            return null;
        });

        Thread backend = backendThread(() -> playUnloadBackend("1|alice\n"));
        S3CopySimulator.runUnload(simClient, simBackend, unloadSpecWithExtension(true, true, "txt.gz"),
                s3, null, 'I');
        joinBackend(backend);

        assertTrue(written.containsKey("out/0000_part_00.txt.gz"), written.keySet().toString());
        String manifest = new String(written.get("out/manifest"), StandardCharsets.UTF_8);
        assertTrue(manifest.contains("s3://wh/out/0000_part_00.txt.gz"), manifest);
    }

    @Test
    void unloadWritesSingleObjectAndForwardsCommandComplete() throws Exception {
        Map<String, byte[]> written = new ConcurrentHashMap<>();
        when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
            written.put(inv.getArgument(1), inv.getArgument(2));
            return null;
        });
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));

        CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, true, 0);
        Thread backend = backendThread(() -> playUnloadBackend("1|alice\n", "2|bob\n"));

        boolean handled = S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        assertTrue(handled);
        assertEquals(1, written.size());
        assertTrue(written.containsKey("out/0000_part_00"), written.keySet().toString());
        assertEquals("1|alice\n2|bob\n", new String(written.get("out/0000_part_00"), StandardCharsets.US_ASCII));

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        assertEquals('C', in.nextMessage().type());
        assertEquals('Z', in.nextMessage().type());
    }

    @Test
    void unloadRepeatsTheHeaderRowInEverySlice() throws Exception {
        long saved = S3CopySimulator.UNLOAD_TARGET_FILE_BYTES;
        S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = 4; // one data row per slice
        try {
            Map<String, byte[]> written = new ConcurrentHashMap<>();
            when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
                written.put(inv.getArgument(1), inv.getArgument(2));
                return null;
            });
            when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));

            CopyStatementParser.S3Unload spec = new CopyStatementParser.S3Unload(
                    "select a,b from t", "wh", "out/", "|", true, false, true, false, null,
                    false, false, true, 0, null);
            // The fake backend stands in for PostgreSQL: the first CopyData frame is the header row.
            Thread backend = backendThread(() -> playUnloadBackend("h1|h2\n", "1|a\n", "2|b\n", "3|c\n"));
            S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
            joinBackend(backend);

            assertEquals(3, written.size(), written.keySet().toString());
            for (Map.Entry<String, byte[]> e : written.entrySet()) {
                String body = new String(e.getValue(), StandardCharsets.US_ASCII);
                assertTrue(body.startsWith("h1|h2\n"), e.getKey() + " -> " + body);
            }
        } finally {
            S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = saved;
        }
    }

    @Test
    void unloadSplitsIntoMultipleObjectsOnNewlineBoundaries() throws Exception {
        long saved = S3CopySimulator.UNLOAD_TARGET_FILE_BYTES;
        S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = 6; // force a split after each row
        try {
            Map<String, byte[]> written = new ConcurrentHashMap<>();
            when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
                written.put(inv.getArgument(1), inv.getArgument(2));
                return null;
            });
            when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));

            CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, true, 0);
            Thread backend = backendThread(() -> playUnloadBackend("1|alice\n", "2|bob\n", "3|carol\n"));
            S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
            joinBackend(backend);

            assertTrue(written.containsKey("out/0000_part_00"));
            assertTrue(written.containsKey("out/0001_part_00"));
            assertTrue(written.containsKey("out/0002_part_00"));
            assertEquals(3, written.size(), written.keySet().toString());
            StringBuilder all = new StringBuilder();
            written.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(e -> all.append(new String(e.getValue(), StandardCharsets.US_ASCII)));
            assertEquals("1|alice\n2|bob\n3|carol\n", all.toString());
        } finally {
            S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = saved;
        }
    }

    @Test
    void unloadParallelOffUsesThreeDigitKeyNames() throws Exception {
        Map<String, byte[]> written = new ConcurrentHashMap<>();
        when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
            written.put(inv.getArgument(1), inv.getArgument(2));
            return null;
        });
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));

        CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, false, 0);
        Thread backend = backendThread(() -> playUnloadBackend("1|a\n"));
        S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        assertTrue(written.containsKey("out/000"), written.keySet().toString());
    }

    @Test
    void unloadGzipAppendsGzSuffixAndWritesDecompressibleBytes() throws Exception {
        Map<String, byte[]> written = new ConcurrentHashMap<>();
        when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
            written.put(inv.getArgument(1), inv.getArgument(2));
            return null;
        });
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));

        CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", true, false, false, true, 0);
        Thread backend = backendThread(() -> playUnloadBackend("1|a\n", "2|b\n"));
        S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        assertTrue(written.containsKey("out/0000_part_00.gz"), written.keySet().toString());
        byte[] gz = written.get("out/0000_part_00.gz");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
            in.transferTo(out);
        }
        assertEquals("1|a\n2|b\n", out.toString(StandardCharsets.US_ASCII));
    }

    @Test
    void unloadManifestListsEveryDataObject() throws Exception {
        long saved = S3CopySimulator.UNLOAD_TARGET_FILE_BYTES;
        S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = 8;
        try {
            Map<String, byte[]> written = new ConcurrentHashMap<>();
            when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
                written.put(inv.getArgument(1), inv.getArgument(2));
                return null;
            });
            when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));

            CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, true, false, true, 0);
            Thread backend = backendThread(() -> playUnloadBackend("1|alice\n", "2|bob\n", "3|carol\n"));
            S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
            joinBackend(backend);

            String manifest = new String(written.get("out/manifest"), StandardCharsets.UTF_8);
            assertTrue(manifest.contains("s3://wh/out/0000_part_00"), manifest);
            assertTrue(manifest.contains("s3://wh/out/0001_part_00"), manifest);
            assertTrue(manifest.contains("\"content_length\":"), manifest);
        } finally {
            S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = saved;
        }
    }

    @Test
    void unloadIntoNonEmptyPrefixWithoutAllowOverwriteErrorsAndSkipsSelect() throws Exception {
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(
                        List.of(new S3Object("wh", "out/old", new byte[]{1}, "text/plain")), List.of(), false, null));

        CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, true, 0);
        // No backend thread: the select must never run.
        boolean handled = S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
        assertTrue(handled);

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        assertEquals('E', in.nextMessage().type());
        assertEquals('Z', in.nextMessage().type());
    }

    @Test
    void unloadForwardsBackendErrorWhenSelectIsInvalid() throws Exception {
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
        CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, true, 0);

        Thread backend = backendThread(() -> {
            OutputStream out = testBackend.getOutputStream();
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            assertEquals('Q', in.nextMessage().type());
            byte[] err = "SERROR\0C42703\0Mcolumn \"nope\" does not exist\0\0".getBytes(StandardCharsets.US_ASCII);
            out.write('E');
            out.write(intBytes(4 + err.length));
            out.write(err);
            out.write(new byte[]{'Z', 0, 0, 0, 5, 'I'});
            out.flush();
        });

        S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        assertEquals('E', in.nextMessage().type());
        assertEquals('Z', in.nextMessage().type());
        assertNoMoreClientBytes(simClient, testClient);
    }

    @Test
    void unloadAbortsWhenResultExceedsTotalCeiling() throws Exception {
        long saved = S3CopySimulator.UNLOAD_MAX_TOTAL_BYTES;
        S3CopySimulator.UNLOAD_MAX_TOTAL_BYTES = 16;
        try {
            when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
            CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, true, 1_000_000);

            Thread backend = backendThread(() -> {
                OutputStream out = testBackend.getOutputStream();
                PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
                assertEquals('Q', in.nextMessage().type());
                out.write(new byte[]{'H', 0, 0, 0, 7, 0, 0, 0});
                byte[] big = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n".getBytes(StandardCharsets.US_ASCII);
                out.write('d');
                out.write(intBytes(4 + big.length));
                out.write(big);
                out.flush();
                try {
                    out.write(new byte[]{'c', 0, 0, 0, 4});
                    out.flush();
                } catch (IOException ignored) {
                    // Backend socket is closed immediately by simulator on ceiling exceed
                }
            });

            S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
            joinBackend(backend);

            PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
            PostgresWireDecoder.FrontendMessage err = in.nextMessage();
            assertEquals('E', err.type());
            assertTrue(new String(err.body(), StandardCharsets.US_ASCII).contains("54000"));
            assertEquals('Z', in.nextMessage().type());
            assertNull(in.nextMessage(), "Client must receive EOF after ReadyForQuery on connection close");
        } finally {
            S3CopySimulator.UNLOAD_MAX_TOTAL_BYTES = saved;
        }
    }

    @Test
    void unloadInTransactionBlockReportsFailedTransactionStatusOnError() throws Exception {
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(
                        List.of(new S3Object("wh", "out/old", new byte[]{1}, "text/plain")), List.of(), false, null));
        CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, true, 0);

        Thread backend = backendThread(() -> {
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            PostgresWireDecoder.FrontendMessage q = in.nextMessage();
            assertEquals('Q', q.type());
            assertTrue(q.getSql().contains("FLOCI_ABORT_TX"));
            OutputStream out = testBackend.getOutputStream();
            byte[] err = "SERROR\0C42601\0Msyntax error\0\0".getBytes(StandardCharsets.US_ASCII);
            out.write('E');
            out.write(intBytes(4 + err.length));
            out.write(err);
            out.write(new byte[]{'Z', 0, 0, 0, 5, 'E'});
            out.flush();
        });

        S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'T');
        joinBackend(backend);

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        assertEquals('E', in.nextMessage().type());
        PostgresWireDecoder.FrontendMessage z = in.nextMessage();
        assertEquals('Z', z.type());
        assertEquals('E', (char) z.body()[0]);
    }

    @Test
    void unloadStreamingFailureDrainsBackendAndSendsSingleError() throws Exception {
        long saved = S3CopySimulator.UNLOAD_TARGET_FILE_BYTES;
        S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = 8; // Force flush on first row
        try {
            when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
            when(s3.putObject(eq("wh"), any(), any(), any(), any()))
                    .thenThrow(new RuntimeException("simulated S3 storage failure"));

            CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, true, 0);

            Thread backend = backendThread(() -> {
                OutputStream out = testBackend.getOutputStream();
                PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
                assertEquals('Q', in.nextMessage().type());
                out.write(new byte[]{'H', 0, 0, 0, 7, 0, 0, 0});
                // Send multiple rows so the backend has pending messages when putObject throws mid-stream on the first slice
                byte[] row1 = "1|alice\n".getBytes(StandardCharsets.US_ASCII);
                out.write('d');
                out.write(intBytes(4 + row1.length));
                out.write(row1);
                byte[] row2 = "2|bob\n".getBytes(StandardCharsets.US_ASCII);
                out.write('d');
                out.write(intBytes(4 + row2.length));
                out.write(row2);
                out.write(new byte[]{'c', 0, 0, 0, 4});
                byte[] tag = "COPY 2\0".getBytes(StandardCharsets.US_ASCII);
                out.write('C');
                out.write(intBytes(4 + tag.length));
                out.write(tag);
                out.write(new byte[]{'Z', 0, 0, 0, 5, 'I'});
                out.flush();
            });

            boolean handled = S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
            joinBackend(backend);

            assertTrue(handled);
            PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
            assertEquals('E', in.nextMessage().type());
            assertEquals('Z', in.nextMessage().type());
            assertNoMoreClientBytes(simClient, testClient);
        } finally {
            S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = saved;
        }
    }

    @Test
    void unloadAbortsWhenMemoryBudgetExhaustedReports53400() throws Exception {
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));

        CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, true, 0);

        S3CopySimulator.UNLOAD_HEAP_MIB.acquire(192);
        try {
            boolean handled = S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
            assertTrue(handled);

            PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
            PostgresWireDecoder.FrontendMessage err = in.nextMessage();
            assertEquals('E', err.type());
            String errBody = new String(err.body(), StandardCharsets.UTF_8);
            assertTrue(errBody.contains("53400"), errBody);
            assertTrue(errBody.contains("memory budget exhausted"), errBody);
            assertEquals('Z', in.nextMessage().type());
        } finally {
            S3CopySimulator.UNLOAD_HEAP_MIB.release(192);
        }
    }

    @Test
    void unloadFabricatedCopySqlMatchesFormattingOptions() throws Exception {
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
        CopyStatementParser.S3Unload spec = new CopyStatementParser.S3Unload(
                "select a from t", "wh", "out/", "\t", true, false, false, true, "\\N", false, true, true, 0, null);

        AtomicReference<String> seenSql = new AtomicReference<>();
        Thread backend = backendThread(() -> {
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            PostgresWireDecoder.FrontendMessage q = in.nextMessage();
            seenSql.set(q.getSql());
            OutputStream out = testBackend.getOutputStream();
            out.write(new byte[]{'H', 0, 0, 0, 7, 0, 0, 0});
            out.write(new byte[]{'c', 0, 0, 0, 4});
            byte[] tag = "COPY 0\0".getBytes(StandardCharsets.US_ASCII);
            out.write('C');
            out.write(intBytes(4 + tag.length));
            out.write(tag);
            out.write(new byte[]{'Z', 0, 0, 0, 5, 'I'});
            out.flush();
        });

        S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        String sql = seenSql.get();
        assertNotNull(sql);
        assertTrue(sql.contains("FORMAT csv"), sql);
        assertTrue(sql.contains("DELIMITER '\t'"), sql);
        assertTrue(sql.contains("HEADER true"), sql);
        assertTrue(sql.contains("FORCE_QUOTE *"), sql);
        assertTrue(sql.contains("NULL '\\N'"), sql);
    }

    @Test
    void unloadZeroRowsEmitsSingleEmptyObject() throws Exception {
        Map<String, byte[]> written = new ConcurrentHashMap<>();
        when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
            written.put(inv.getArgument(1), inv.getArgument(2));
            return null;
        });
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));

        CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, true, 0);
        Thread backend = backendThread(() -> {
            OutputStream out = testBackend.getOutputStream();
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            assertEquals('Q', in.nextMessage().type());
            out.write(new byte[]{'H', 0, 0, 0, 7, 0, 0, 0});
            out.write(new byte[]{'c', 0, 0, 0, 4});
            byte[] tag = "COPY 0\0".getBytes(StandardCharsets.US_ASCII);
            out.write('C');
            out.write(intBytes(4 + tag.length));
            out.write(tag);
            out.write(new byte[]{'Z', 0, 0, 0, 5, 'I'});
            out.flush();
        });

        boolean handled = S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        assertTrue(handled);
        assertEquals(1, written.size());
        assertTrue(written.containsKey("out/0000_part_00"));
        assertEquals(0, written.get("out/0000_part_00").length);
    }

    @Test
    void unloadBucketNotFoundSurfacesNotFoundMessageInsteadOfAccessDenied() throws Exception {
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist.", 404));

        CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, true, 0);
        boolean handled = S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
        assertTrue(handled);

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        PostgresWireDecoder.FrontendMessage err = in.nextMessage();
        assertEquals('E', err.type());
        String body = new String(err.body(), StandardCharsets.UTF_8);
        assertTrue(body.contains("not found"), body);
        assertFalse(body.contains("access denied"), body);
        assertEquals('Z', in.nextMessage().type());
    }

    @Test
    void unloadManifestFailureCleansUpWrittenDataObjects() throws Exception {
        List<String> deleted = new ArrayList<>();
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
        when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
            String key = inv.getArgument(1);
            if (key.endsWith("manifest")) {
                throw new RuntimeException("disk full writing manifest");
            }
            return null;
        });
        when(s3.deleteObject(eq("wh"), any())).thenAnswer(inv -> {
            deleted.add(inv.getArgument(1));
            return null;
        });

        CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, true, false, true, 0);
        Thread backend = backendThread(() -> playUnloadBackend("1|a\n"));
        S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        assertEquals(1, deleted.size());
        assertEquals("out/0000_part_00", deleted.get(0));

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        assertEquals('E', in.nextMessage().type());
        assertEquals('Z', in.nextMessage().type());
    }

    @Test
    void unloadManifestFailureUnderAllowOverwriteLeavesEveryDataObjectInPlace() throws Exception {
        long saved = S3CopySimulator.UNLOAD_TARGET_FILE_BYTES;
        S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = 4; // one data row per slice
        try {
            List<String> deleted = new ArrayList<>();
            when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
            when(s3.putObject(eq("wh"), any(), any(), any(), any())).thenAnswer(inv -> {
                if (((String) inv.getArgument(1)).endsWith("manifest")) {
                    throw new RuntimeException("disk full writing manifest");
                }
                return null;
            });
            when(s3.deleteObject(eq("wh"), any())).thenAnswer(inv -> {
                deleted.add(inv.getArgument(1));
                return null;
            });

            CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, true, true, true, 0);
            Thread backend = backendThread(() -> playUnloadBackend("1|a\n", "2|b\n"));
            S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
            joinBackend(backend);

            // Under ALLOWOVERWRITE a written key may have replaced pre-existing (or another
            // operation's) data, so cleanup deletes nothing and the partial result is left behind.
            assertTrue(deleted.isEmpty(), "ALLOWOVERWRITE cleanup must not delete any object, got " + deleted);

            PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
            assertEquals('E', in.nextMessage().type());
            assertEquals('Z', in.nextMessage().type());
        } finally {
            S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = saved;
        }
    }

    @Test
    void unloadWithoutAllowOverwriteFailsIfListBucketDenied() throws Exception {
        doThrow(new AwsException("AccessDenied", "Access Denied", 403))
                .when(s3).authorizeAnonymousListBucket(eq("wh"));

        CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, false, false, true, 0);
        boolean handled = S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
        assertTrue(handled);

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        PostgresWireDecoder.FrontendMessage err = in.nextMessage();
        assertEquals('E', err.type());
        String body = new String(err.body(), StandardCharsets.UTF_8);
        assertTrue(body.contains("42501"), body);
        assertTrue(body.contains("access denied"), body);
        assertEquals('Z', in.nextMessage().type());
    }

    @Test
    void unloadWithAccessKeysEnforcesKeySessionWhenAuthIsOn() throws Exception {
        IamService iam = mock(IamService.class);
        when(s3.checksAccess()).thenReturn(true);
        when(s3.bucketPartition("b")).thenReturn("aws");
        when(iam.findAccountForAccessKeyId("AKIATEST")).thenReturn(Optional.of("111122223333"));
        when(iam.findSecretKey("AKIATEST", "tok")).thenReturn(Optional.of("secret"));
        when(iam.resolveCallerContext("AKIATEST")).thenReturn(CallerContext.of(List.of(
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[\"s3:*\"],\"Resource\":\"*\"}]}")));
        when(iam.resolveCallerArns("AKIATEST")).thenReturn(Optional.empty());
        when(iam.effectiveScpLevels("111122223333")).thenReturn(null);

        CopyStatementParser.S3Unload spec = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/out/' CREDENTIALS "
                        + "'aws_access_key_id=AKIATEST;aws_secret_access_key=secret;token=tok' ALLOWOVERWRITE");
        try (S3CopySimulator.UnloadCollector collector = S3CopySimulator.prepareUnload(
                spec, s3, iam, new RedshiftRoleCaller("000000000000", null), null)) {
            collector.accept("1\n".getBytes(StandardCharsets.UTF_8));
            collector.complete();
        }
        verify(s3, atLeastOnce()).authorizeSignedPutObject("AKIATEST", "tok", "b", "out/0000_part_00");
        verify(s3).putObject(eq("b"), eq("out/0000_part_00"), any(byte[].class), eq("text/plain"), any());

        when(iam.findSecretKey("AKIABAD", null)).thenReturn(Optional.empty());
        CopyStatementParser.S3Unload badKey = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/out/' CREDENTIALS "
                        + "'aws_access_key_id=AKIABAD;aws_secret_access_key=wrong' ALLOWOVERWRITE");
        assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareUnload(badKey, s3, iam, new RedshiftRoleCaller("000000000000", null), null));
    }

    @Test
    void unloadEmptyPrefixCheckScopesListBucketToPrefix() throws Exception {
        IamService iam = mock(IamService.class);
        when(s3.checksAccess()).thenReturn(true);
        IamRole role = heldRole(ROLE_ARN);
        when(role.getAssumeRolePolicyDocument()).thenReturn(
                "{\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Principal\":{\"Service\":\"redshift.amazonaws.com\"},"
                        + "\"Action\":\"sts:AssumeRole\"}]}");
        when(iam.findRole("000000000000", "CopyRole")).thenReturn(Optional.of(role));
        when(iam.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of(policy(
                "{\"Effect\":\"Allow\",\"Action\":\"s3:PutObject\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Allow\",\"Action\":\"s3:ListBucket\",\"Resource\":\"*\","
                        + "\"Condition\":{\"StringLike\":{\"s3:prefix\":\"out/*\"}}}"))));

        CopyStatementParser.S3Unload allowed = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/out/' IAM_ROLE '" + ROLE_ARN + "'");
        try (S3CopySimulator.UnloadCollector collector = S3CopySimulator.prepareUnload(
                allowed, s3, iam, new RedshiftRoleCaller("000000000000", List.of(ROLE_ARN)), null)) {
            verify(s3).authorizeSignedListBucket(any(), any(), eq("b"), eq("out/"));
        }

        CopyStatementParser.S3Unload denied = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/other/' IAM_ROLE '" + ROLE_ARN + "'");
        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareUnload(denied, s3, iam, new RedshiftRoleCaller("000000000000", List.of(ROLE_ARN)), null));
        assertEquals("42501", error.sqlState());
    }

    @Test
    void unloadCleanPathScopesListBucketToPrefix() throws Exception {
        IamService iam = mock(IamService.class);
        when(s3.checksAccess()).thenReturn(true);
        IamRole role = heldRole(ROLE_ARN);
        when(role.getAssumeRolePolicyDocument()).thenReturn(
                "{\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Principal\":{\"Service\":\"redshift.amazonaws.com\"},"
                        + "\"Action\":\"sts:AssumeRole\"}]}");
        when(iam.findRole("000000000000", "CopyRole")).thenReturn(Optional.of(role));
        when(iam.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of(policy(
                "{\"Effect\":\"Allow\",\"Action\":[\"s3:PutObject\",\"s3:DeleteObject\"],\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Allow\",\"Action\":\"s3:ListBucket\",\"Resource\":\"*\","
                        + "\"Condition\":{\"StringLike\":{\"s3:prefix\":\"out/*\"}}}"))));

        CopyStatementParser.S3Unload allowed = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/out/' IAM_ROLE '" + ROLE_ARN + "' CLEANPATH");
        try (S3CopySimulator.UnloadCollector collector = S3CopySimulator.prepareUnload(
                allowed, s3, iam, new RedshiftRoleCaller("000000000000", List.of(ROLE_ARN)), null)) {
            verify(s3).authorizeSignedListBucket(any(), any(), eq("b"), eq("out/"));
            collector.accept("1\n".getBytes(StandardCharsets.UTF_8));
            collector.complete();
        }
        verify(s3, times(2)).authorizeSignedListBucket(any(), any(), eq("b"), eq("out/"));

        CopyStatementParser.S3Unload denied = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/other/' IAM_ROLE '" + ROLE_ARN + "' CLEANPATH");
        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.prepareUnload(denied, s3, iam, new RedshiftRoleCaller("000000000000", List.of(ROLE_ARN)), null));
        assertEquals("42501", error.sqlState());
    }

    @Test
    void unloadBackendEofMidStreamWithManifestCleansUpWrittenDataObjects() throws Exception {
        long saved = S3CopySimulator.UNLOAD_TARGET_FILE_BYTES;
        S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = 6;
        try {
            List<String> deleted = new ArrayList<>();
            when(s3.listObjectsWithPrefixes(eq("wh"), eq("out/"), isNull(), anyInt(), any(), any()))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
            when(s3.deleteObject(eq("wh"), any())).thenAnswer(inv -> {
                deleted.add(inv.getArgument(1));
                return null;
            });

            CopyStatementParser.S3Unload spec = unloadSpec("wh", "out/", false, true, false, true, 0);

            Thread backend = backendThread(() -> {
                OutputStream out = testBackend.getOutputStream();
                PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
                assertEquals('Q', in.nextMessage().type());
                out.write(new byte[]{'H', 0, 0, 0, 7, 0, 0, 0});
                byte[] row = "1|alice\n".getBytes(StandardCharsets.US_ASCII);
                out.write('d');
                out.write(intBytes(4 + row.length));
                out.write(row);
                out.flush();
                testBackend.close();
            });

            S3CopySimulator.runUnload(simClient, simBackend, spec, s3, null, 'I');
            joinBackend(backend);

            assertEquals(1, deleted.size());
            assertEquals("out/0000_part_00", deleted.get(0));

            PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
            PostgresWireDecoder.FrontendMessage err = in.nextMessage();
            assertEquals('E', err.type());
            String body = new String(err.body(), StandardCharsets.UTF_8);
            assertTrue(body.contains("backend closed mid-stream"), body);
            assertEquals('Z', in.nextMessage().type());
        } finally {
            S3CopySimulator.UNLOAD_TARGET_FILE_BYTES = saved;
        }
    }

    /** Play a minimal happy-path PostgreSQL backend: 'G' then, after CopyDone, 'C' and 'Z'. */
    private void playHappyBackend(ByteArrayOutputStream capturedCopyData) throws IOException {
        OutputStream out = testBackend.getOutputStream();
        PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
        PostgresWireDecoder.FrontendMessage query = in.nextMessage();
        assertEquals('Q', query.type());
        // CopyInResponse 'G': body = format(1) + columnCount(2) = 3 bytes, all zero => length 7
        out.write(new byte[]{'G', 0, 0, 0, 7, 0, 0, 0});
        out.flush();
        while (true) {
            PostgresWireDecoder.FrontendMessage m = in.nextMessage();
            if (m == null || m.type() == 'c') {
                break;
            }
            if (m.type() == 'd') {
                capturedCopyData.write(m.body());
            }
        }
        byte[] tag = "COPY 1\0".getBytes(StandardCharsets.US_ASCII);
        out.write('C');
        out.write(intBytes(4 + tag.length));
        out.write(tag);
        out.write(new byte[]{'Z', 0, 0, 0, 5, 'I'});
        out.flush();
    }

    private String captureFabricatedThenComplete() throws IOException {
        OutputStream out = testBackend.getOutputStream();
        PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
        PostgresWireDecoder.FrontendMessage q = in.nextMessage();
        assertEquals('Q', q.type());
        out.write(new byte[]{'G', 0, 0, 0, 7, 0, 0, 0});
        out.flush();
        while (true) {
            PostgresWireDecoder.FrontendMessage m = in.nextMessage();
            if (m == null || m.type() == 'c') {
                break;
            }
        }
        out.write(new byte[]{'Z', 0, 0, 0, 5, 'I'});
        out.flush();
        return q.getSql();
    }

    @Test
    void loadsSingleKeyAsPipeTextAndForwardsCommandComplete() throws Exception {
        when(s3.objectExists("wh", "d/a.txt")).thenReturn(true);
        when(s3.getObject("wh", "d/a.txt")).thenReturn(
                new S3Object("wh", "d/a.txt", "1|alice\n2|bob\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));

        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "people", List.of(), "wh", "d/a.txt", "|", 0, false, false, null, null);

        ByteArrayOutputStream copyData = new ByteArrayOutputStream();
        Thread backend = backendThread(() -> playHappyBackend(copyData));

        boolean handled = S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        assertTrue(handled);
        assertEquals("1|alice\n2|bob\n", copyData.toString(StandardCharsets.US_ASCII));

        PostgresWireDecoder.FrontendMessage toClient = new PostgresWireDecoder(testClient.getInputStream()).nextMessage();
        assertEquals('C', toClient.type());
    }

    @Test
    void fabricatedQueryUsesTextFormatAndPipeDelimiterByDefault() throws Exception {
        when(s3.objectExists("wh", "k")).thenReturn(true);
        when(s3.getObject("wh", "k")).thenReturn(
                new S3Object("wh", "k", "x\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of("a", "b"), "wh", "k", "|", 0, false, false, null, null);

        AtomicReference<String> fabricated = new AtomicReference<>();
        Thread backend = backendThread(() -> fabricated.set(captureFabricatedThenComplete()));

        S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        String sql = fabricated.get();
        assertTrue(sql.contains("COPY t (a, b) FROM STDIN"), sql);
        assertTrue(sql.toUpperCase().contains("FORMAT TEXT"), sql);
        assertTrue(sql.contains("DELIMITER '|'"), sql);
        assertFalse(sql.toUpperCase().contains("HEADER"), sql);
    }

    @Test
    void fabricatedQueryUsesCsvFormatAndCommaDelimiterByDefault() throws Exception {
        when(s3.objectExists("wh", "k")).thenReturn(true);
        when(s3.getObject("wh", "k")).thenReturn(
                new S3Object("wh", "k", "x\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of("a", "b"), "wh", "k", null, 0, false, true, null, null);

        AtomicReference<String> fabricated = new AtomicReference<>();
        Thread backend = backendThread(() -> fabricated.set(captureFabricatedThenComplete()));

        S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        String sql = fabricated.get();
        assertTrue(sql.contains("COPY t (a, b) FROM STDIN"), sql);
        assertTrue(sql.toUpperCase().contains("FORMAT CSV"), sql);
        assertTrue(sql.contains("DELIMITER ','"), sql);
    }

    @Test
    void nullAsBackslashNIsPassedThroughLiterally() throws Exception {
        when(s3.objectExists("wh", "k")).thenReturn(true);
        when(s3.getObject("wh", "k")).thenReturn(
                new S3Object("wh", "k", "x\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, "\\N", null);

        AtomicReference<String> fabricated = new AtomicReference<>();
        Thread backend = backendThread(() -> fabricated.set(captureFabricatedThenComplete()));

        S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        String sql = fabricated.get();
        assertTrue(sql.contains("NULL '\\N'"), sql);
        assertFalse(sql.contains("NULL '\\\\N'"), sql);
    }

    @Test
    void concatenatesPrefixObjectsInKeyOrderAndSkipsTheHeaderOfEachObject() throws Exception {
        when(s3.objectExists("wh", "p/")).thenReturn(false);
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("p/"), isNull(), anyInt(), any(), any())).thenReturn(
                new S3Service.ListObjectsResult(List.of(
                        new S3Object("wh", "p/1", "h1|h2\n1|a\n".getBytes(StandardCharsets.US_ASCII), "text/plain"),
                        new S3Object("wh", "p/2", "h1|h2\n2|b\n".getBytes(StandardCharsets.US_ASCII), "text/plain")),
                        List.of(), false, null));
        when(s3.getObject("wh", "p/1")).thenReturn(
                new S3Object("wh", "p/1", "h1|h2\n1|a\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));
        when(s3.getObject("wh", "p/2")).thenReturn(
                new S3Object("wh", "p/2", "h1|h2\n2|b\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));

        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "p/", "|", 1, false, false, null, null);

        ByteArrayOutputStream copyData = new ByteArrayOutputStream();
        Thread backend = backendThread(() -> playHappyBackend(copyData));
        S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        assertEquals("1|a\n2|b\n", copyData.toString(StandardCharsets.US_ASCII));
    }

    @Test
    void decompressesGzipObjects() throws Exception {
        when(s3.objectExists("wh", "k.gz")).thenReturn(true);
        when(s3.getObject("wh", "k.gz")).thenReturn(
                new S3Object("wh", "k.gz", gzip("1|a\n2|b\n"), "application/gzip"));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k.gz", "|", 0, true, false, null, null);

        ByteArrayOutputStream copyData = new ByteArrayOutputStream();
        Thread backend = backendThread(() -> playHappyBackend(copyData));
        S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        assertEquals("1|a\n2|b\n", copyData.toString(StandardCharsets.US_ASCII));
    }

    @Test
    void deniedBucketSendsInsufficientPrivilegeErrorResponse() throws Exception {
        doThrow(new AwsException("AccessDenied", "no", 403))
                .when(s3).authorizeAnonymousListBucket("wh");
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, null, null);

        boolean handled = S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        assertTrue(handled);

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        PostgresWireDecoder.FrontendMessage err = in.nextMessage();
        assertEquals('E', err.type());
        assertTrue(new String(err.body(), StandardCharsets.US_ASCII).contains("42501"));
        assertEquals('Z', in.nextMessage().type());
    }

    @Test
    void missingKeySendsNotFoundErrorResponse() throws Exception {
        when(s3.objectExists("wh", "missing")).thenReturn(false);
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("missing"), isNull(), anyInt(), any(), any())).thenReturn(
                new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "missing", "|", 0, false, false, null, null);

        boolean handled = S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        assertTrue(handled);

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        PostgresWireDecoder.FrontendMessage err = in.nextMessage();
        assertEquals('E', err.type());
        assertTrue(new String(err.body(), StandardCharsets.US_ASCII).contains("not found"));
        assertEquals('Z', in.nextMessage().type());
    }

    @Test
    void backendErrorInsteadOfCopyInIsForwardedToClient() throws Exception {
        when(s3.objectExists("wh", "k")).thenReturn(true);
        when(s3.getObject("wh", "k")).thenReturn(
                new S3Object("wh", "k", "1\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "nosuch", List.of(), "wh", "k", "|", 0, false, false, null, null);

        Thread backend = backendThread(() -> {
            new PostgresWireDecoder(testBackend.getInputStream()).nextMessage();
            byte[] msg = "SERROR\0C42P01\0Mrelation \"nosuch\" does not exist\0\0".getBytes(StandardCharsets.US_ASCII);
            OutputStream out = testBackend.getOutputStream();
            out.write('E');
            out.write(intBytes(4 + msg.length));
            out.write(msg);
            out.write(new byte[]{'Z', 0, 0, 0, 5, 'I'});
            out.flush();
        });

        boolean handled = S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);
        assertTrue(handled);

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        assertEquals('E', in.nextMessage().type());
        assertEquals('Z', in.nextMessage().type());
    }

    @Test
    void midCopyFailureSendsExactlyOneErrorAndReadyForQuery() throws Exception {
        when(s3.objectExists("wh", "k")).thenReturn(true);
        when(s3.getObject("wh", "k")).thenThrow(new AwsException("InternalError", "boom", 500));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, null, null);

        Thread backend = backendThread(() -> {
            OutputStream out = testBackend.getOutputStream();
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            assertEquals('Q', in.nextMessage().type());
            out.write(new byte[]{'G', 0, 0, 0, 7, 0, 0, 0});
            out.flush();
            // wait for the simulator's CopyFail 'f'
            PostgresWireDecoder.FrontendMessage m;
            while ((m = in.nextMessage()) != null && m.type() != 'f') {
                // discard any CopyData already buffered
            }
            assertEquals('f', m == null ? 0 : m.type());
            byte[] err = "SERROR\0C57014\0MCOPY aborted\0\0".getBytes(StandardCharsets.US_ASCII);
            out.write('E');
            out.write(intBytes(4 + err.length));
            out.write(err);
            out.write(new byte[]{'Z', 0, 0, 0, 5, 'I'});
            out.flush();
        });

        S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        assertEquals('E', in.nextMessage().type());
        assertEquals('Z', in.nextMessage().type());
        assertNoMoreClientBytes(simClient, testClient);
    }

    @Test
    void backendEofBeforeCopyInResponseSendsErrorToClient() throws Exception {
        when(s3.objectExists("wh", "k")).thenReturn(true);
        when(s3.getObject("wh", "k")).thenReturn(
                new S3Object("wh", "k", "1\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, null, null);

        Thread backend = backendThread(() -> {
            new PostgresWireDecoder(testBackend.getInputStream()).nextMessage();
            testBackend.close();
        });

        boolean handled = S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);
        assertTrue(handled);

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        assertEquals('E', in.nextMessage().type());
        assertEquals('Z', in.nextMessage().type());
    }

    @Test
    void synthesizedErrorReportsFailedTransactionStatusWhenInABlock() throws Exception {
        when(s3.objectExists("wh", "missing")).thenReturn(false);
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("missing"), isNull(), anyInt(), any(), any())).thenReturn(
                new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "missing", "|", 0, false, false, null, null);

        Thread backend = backendThread(() -> {
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            PostgresWireDecoder.FrontendMessage q = in.nextMessage();
            assertEquals('Q', q.type());
            assertTrue(q.getSql().contains("FLOCI_ABORT_TX"));
            OutputStream out = testBackend.getOutputStream();
            byte[] err = "SERROR\0C42601\0Msyntax error\0\0".getBytes(StandardCharsets.US_ASCII);
            out.write('E');
            out.write(intBytes(4 + err.length));
            out.write(err);
            out.write(new byte[]{'Z', 0, 0, 0, 5, 'E'});
            out.flush();
        });

        S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'T');
        joinBackend(backend);

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        assertEquals('E', in.nextMessage().type());
        PostgresWireDecoder.FrontendMessage ready = in.nextMessage();
        assertEquals('Z', ready.type());
        assertEquals('E', (char) ready.body()[0]);
    }

    @Test
    void paginatesPrefixListingAcrossMultiplePages() throws Exception {
        when(s3.objectExists("wh", "multi/")).thenReturn(false);
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("multi/"), isNull(), anyInt(), isNull(), isNull())).thenReturn(
                new S3Service.ListObjectsResult(List.of(
                        new S3Object("wh", "multi/1", "1|a\n".getBytes(StandardCharsets.US_ASCII), "text/plain")),
                        List.of(), true, "tok-1"));
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("multi/"), isNull(), anyInt(), eq("tok-1"), isNull())).thenReturn(
                new S3Service.ListObjectsResult(List.of(
                        new S3Object("wh", "multi/2", "2|b\n".getBytes(StandardCharsets.US_ASCII), "text/plain")),
                        List.of(), false, null));

        when(s3.getObject("wh", "multi/1")).thenReturn(
                new S3Object("wh", "multi/1", "1|a\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));
        when(s3.getObject("wh", "multi/2")).thenReturn(
                new S3Object("wh", "multi/2", "2|b\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));

        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "multi/", "|", 0, false, false, null, null);

        ByteArrayOutputStream copyData = new ByteArrayOutputStream();
        Thread backend = backendThread(() -> playHappyBackend(copyData));
        S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);

        assertEquals("1|a\n2|b\n", copyData.toString(StandardCharsets.US_ASCII));
    }

    @Test
    void backendTimeoutAwaitingCopyInResponseClosesBackend() throws Exception {
        when(s3.objectExists("wh", "k")).thenReturn(true);
        when(s3.getObject("wh", "k")).thenReturn(
                new S3Object("wh", "k", "1\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, null, null);

        simBackend.setSoTimeout(100);

        // Keep the peer connected without sending a CopyInResponse.
        boolean handled = S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        assertTrue(handled);

        assertTrue(simBackend.isClosed(), "simBackend must be closed upon timeout");

        PostgresWireDecoder.FrontendMessage query = nextFromSimulatorToBackend();
        assertNotNull(query, "the backend must receive the COPY query before the timeout");
        assertEquals('Q', query.type());
        assertTrue(query.getSql().contains("FROM STDIN"));

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        assertEquals('E', in.nextMessage().type());
        assertEquals('Z', in.nextMessage().type());
    }

    @Test
    void failedBackendTransactionAbortClosesBackendAndClientWithoutReportingFailedTransaction() throws Exception {
        when(s3.objectExists("wh", "missing")).thenReturn(false);
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("missing"), isNull(), anyInt(), any(), any())).thenReturn(
                new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "missing", "|", 0, false, false, null, null);

        // Backend closes socket when abort query arrives, simulating dropped connection
        Thread backend = backendThread(() -> {
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            PostgresWireDecoder.FrontendMessage q = in.nextMessage();
            assertEquals('Q', q.type());
            assertTrue(q.getSql().contains("FLOCI_ABORT_TX"));
            testBackend.close();
        });

        S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'T');
        joinBackend(backend);

        assertTrue(simBackend.isClosed(), "simBackend must be closed upon synchronization failure");
        assertTrue(simClient.isClosed(), "simClient must be closed upon synchronization failure");

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        PostgresWireDecoder.FrontendMessage err = in.nextMessage();
        assertEquals('E', err.type());
        assertNull(in.nextMessage(), "Client must not receive an unconfirmed ReadyForQuery");
    }

    @Test
    void backendReturnsNonETransactionStatusAfterAbortClosesBackendAndClient() throws Exception {
        when(s3.objectExists("wh", "missing")).thenReturn(false);
        when(s3.listObjectsWithPrefixes(eq("wh"), eq("missing"), isNull(), anyInt(), any(), any())).thenReturn(
                new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "missing", "|", 0, false, false, null, null);

        // Fake backend returns ReadyForQuery with 'T' (e.g. abort query unexpectedly succeeded)
        Thread backend = backendThread(() -> {
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            PostgresWireDecoder.FrontendMessage q = in.nextMessage();
            assertEquals('Q', q.type());
            assertTrue(q.getSql().contains("FLOCI_ABORT_TX"));
            OutputStream out = testBackend.getOutputStream();
            out.write(new byte[]{'Z', 0, 0, 0, 5, 'T'});
            out.flush();
        });

        S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'T');
        joinBackend(backend);

        assertTrue(simBackend.isClosed(), "simBackend must be closed when abort returns non-E status");
        assertTrue(simClient.isClosed(), "simClient must be closed when abort returns non-E status");

        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        PostgresWireDecoder.FrontendMessage err = in.nextMessage();
        assertEquals('E', err.type());
        assertNull(in.nextMessage(), "Client must not receive an unconfirmed ReadyForQuery");
    }

    @Test
    void prepareCopy_withManifest_resolvesManifestKeys() {
        String manifestJson = "{\"entries\": [{\"url\": \"s3://wh/data1.csv\", \"mandatory\": true}]}";
        S3Object manifestObj = new S3Object("wh", "manifest.json", manifestJson.getBytes(StandardCharsets.UTF_8), "application/json");
        when(s3.getObject("wh", "manifest.json")).thenReturn(manifestObj);
        when(s3.objectExists("wh", "data1.csv")).thenReturn(true);

        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "manifest.json", ",", 0, false, true, null, null, false, true);

        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(spec, s3, null);
        assertEquals(List.of("data1.csv"), input.keys());
    }

    @Test
    void copyBackendSql_and_stream_withJsonAuto() throws Exception {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "users", List.of("id", "name"), "wh", "users.json", null, 0, false, false, null, null, true, false);

        assertEquals("COPY users (id, name) FROM STDIN WITH (FORMAT csv, DELIMITER ',')",
                S3CopySimulator.copyBackendSql(spec));

        String ndjson = "{\"id\": 1, \"name\": \"Alice\"}\n{\"id\": 2, \"name\": \"Bob\"}\n";
        S3Object dataObj = new S3Object("wh", "users.json", ndjson.getBytes(StandardCharsets.UTF_8), "application/json");
        when(s3.getObject("wh", "users.json")).thenReturn(dataObj);

        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("users.json"), s3, null, null, null, null, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        S3CopySimulator.streamCopyInput(input, out);

        byte[] rawBytes = out.toByteArray();
        // The output is framed as Postgres 'd' CopyData messages
        assertTrue(rawBytes.length > 0);
        assertEquals('d', rawBytes[0]);
    }

    private static String copyDataPayload(byte[] frames) {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        int i = 0;
        while (i < frames.length) {
            int length = ((frames[i + 1] & 0xFF) << 24) | ((frames[i + 2] & 0xFF) << 16)
                    | ((frames[i + 3] & 0xFF) << 8) | (frames[i + 4] & 0xFF);
            payload.write(frames, i + 5, length - 4);
            i += 1 + length;
        }
        return payload.toString(StandardCharsets.UTF_8);
    }

    @Test
    void streamCopyInput_appliesFieldTransforms() throws Exception {
        CopyStatementParser.CopyTransforms transforms =
                new CopyStatementParser.CopyTransforms(true, true, false, false, null);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "people", List.of(), "wh", "p.txt", "|", 0, false, false, null, null,
                false, false, false, transforms);
        S3Object dataObj = new S3Object("wh", "p.txt",
                "1|  \n2||x\n".getBytes(StandardCharsets.UTF_8), "text/plain");
        when(s3.getObject("wh", "p.txt")).thenReturn(dataObj);

        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("p.txt"), s3, null, null, null, null, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        S3CopySimulator.streamCopyInput(input, out);

        assertEquals("1|\\N\n2|\\N|x\n", copyDataPayload(out.toByteArray()));
    }

    @Test
    void streamCopyInput_skipsTheHeaderOfEveryObject() throws Exception {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "people", List.of(), "wh", "p/", "|", 1, false, false, null, null);
        when(s3.getObject("wh", "p/a.txt")).thenReturn(new S3Object("wh", "p/a.txt",
                "id|name\n1|a\n".getBytes(StandardCharsets.UTF_8), "text/plain"));
        when(s3.getObject("wh", "p/b.txt")).thenReturn(new S3Object("wh", "p/b.txt",
                "id|name\n2|b\n".getBytes(StandardCharsets.UTF_8), "text/plain"));
        S3CopySimulator.CopyInput input =
                new S3CopySimulator.CopyInput(spec, List.of("p/a.txt", "p/b.txt"), s3, null, null, null, null, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        S3CopySimulator.streamCopyInput(input, out);

        assertEquals("1|a\n2|b\n", copyDataPayload(out.toByteArray()));
    }

    @Test
    void streamCopyInput_skipsQuotedMultilineCsvHeadersPerObject() throws Exception {
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY people FROM 's3://wh/p/' CSV IGNOREHEADER 1");
        when(s3.getObject("wh", "p/a.csv")).thenReturn(new S3Object("wh", "p/a.csv",
                "\"col\n1\",col2\n1,hello\n".getBytes(StandardCharsets.UTF_8), "text/csv"));
        when(s3.getObject("wh", "p/b.csv")).thenReturn(new S3Object("wh", "p/b.csv",
                "\"col\"\"2\r\nnext\",col2\r\n2,world\n".getBytes(StandardCharsets.UTF_8), "text/csv"));
        S3CopySimulator.CopyInput input =
                new S3CopySimulator.CopyInput(spec, List.of("p/a.csv", "p/b.csv"), s3, null, null, null, null, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        S3CopySimulator.streamCopyInput(input, out);

        assertEquals("1,hello\n2,world\n", copyDataPayload(out.toByteArray()));
    }

    @Test
    void streamCopyInput_ignoresBareCrOnlyHeaderAndDoesNotNeedTransformMemory() throws Exception {
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY people FROM 's3://wh/p/' CSV IGNOREHEADER 1");
        when(s3.getObject("wh", "p/a.csv")).thenReturn(new S3Object("wh", "p/a.csv",
                "name\rAlice\r".getBytes(StandardCharsets.UTF_8), "text/csv"));
        when(s3.getObject("wh", "p/b.csv")).thenReturn(new S3Object("wh", "p/b.csv",
                "\"header\nline\"\nBob\n".getBytes(StandardCharsets.UTF_8), "text/csv"));
        S3CopySimulator.CopyInput input =
                new S3CopySimulator.CopyInput(spec, List.of("p/a.csv", "p/b.csv"), s3, null, null, null, null, null);
        int permits = S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.drainPermits();
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            S3CopySimulator.streamCopyInput(input, out);
            assertEquals("Bob\n", copyDataPayload(out.toByteArray()));
            assertEquals(0, S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits());
        } finally {
            S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.release(permits);
        }
    }

    @Test
    void malformedCsvHeaderReturnsOriginalSqlstateAndBackendReadyStatus() throws Exception {
        when(s3.objectExists("wh", "k")).thenReturn(true);
        when(s3.getObject("wh", "k")).thenReturn(new S3Object("wh", "k",
                "\"unterminated\nAlice\n".getBytes(StandardCharsets.UTF_8), "text/csv"));
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY t FROM 's3://wh/k' CSV IGNOREHEADER 1");
        Thread backend = backendThread(() -> {
            OutputStream out = testBackend.getOutputStream();
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            assertEquals('Q', in.nextMessage().type());
            out.write(new byte[]{'G', 0, 0, 0, 7, 0, 0, 0});
            out.flush();
            assertEquals('f', in.nextMessage().type());
            byte[] err = "SERROR\0C57014\0MCOPY aborted\0\0".getBytes(StandardCharsets.US_ASCII);
            out.write('E');
            out.write(intBytes(4 + err.length));
            out.write(err);
            out.write(new byte[]{'Z', 0, 0, 0, 5, 'E'});
            out.flush();
        });
        AtomicReference<Integer> status = new AtomicReference<>();
        S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'T', status::set);
        joinBackend(backend);
        PostgresWireDecoder in = new PostgresWireDecoder(testClient.getInputStream());
        PostgresWireDecoder.FrontendMessage error = in.nextMessage();
        assertEquals('E', error.type());
        assertTrue(new String(error.body(), StandardCharsets.UTF_8).contains("C22P04\0"));
        PostgresWireDecoder.FrontendMessage ready = in.nextMessage();
        assertEquals('Z', ready.type());
        assertEquals('E', ready.body()[0]);
        assertEquals((int) 'E', status.get());
        assertNoMoreClientBytes(simClient, testClient);
    }

    @Test
    void streamCopyInput_transformsAfterGzipDecodeAndHeaderSkip() throws Exception {
        CopyStatementParser.CopyTransforms transforms =
                new CopyStatementParser.CopyTransforms(false, true, false, false, null);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "people", List.of(), "wh", "p.gz", "|", 1, true, false, null, null,
                false, false, false, transforms);
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gz)) {
            gzip.write("id|name\n1|\n".getBytes(StandardCharsets.UTF_8));
        }
        when(s3.getObject("wh", "p.gz")).thenReturn(new S3Object("wh", "p.gz", gz.toByteArray(), "application/gzip"));

        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("p.gz"), s3, null, null, null, null, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        S3CopySimulator.streamCopyInput(input, out);

        assertEquals("1|\\N\n", copyDataPayload(out.toByteArray()));
    }

    @Test
    void alignMaxBytes_followsExplicitColumnListAndFoldsUnquotedNames() {
        List<S3CopySimulator.ColumnInfo> catalog = List.of(
                new S3CopySimulator.ColumnInfo("id", null),
                new S3CopySimulator.ColumnInfo("name", 3),
                new S3CopySimulator.ColumnInfo("Note", 5));
        CopyStatementParser.S3CopyFrom explicit = new CopyStatementParser.S3CopyFrom(
                "t", List.of("NAME", "\"Note\""), "wh", "k", "|", 0, false, false, null, null);
        assertEquals(Arrays.asList(3, 5), S3CopySimulator.alignMaxBytes(explicit, catalog));

        CopyStatementParser.S3CopyFrom all = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, null, null);
        assertEquals(Arrays.asList(null, 3, 5), S3CopySimulator.alignMaxBytes(all, catalog));
    }

    @Test
    void alignKinds_followsExplicitColumnListAndTreatsUnknownNamesAsOrdinary() {
        List<S3CopySimulator.ColumnInfo> catalog = List.of(
                new S3CopySimulator.ColumnInfo("id", null, CopyRecordTransformer.ColumnKind.OTHER),
                new S3CopySimulator.ColumnInfo("born", null, CopyRecordTransformer.ColumnKind.DATE),
                new S3CopySimulator.ColumnInfo("Seen", null, CopyRecordTransformer.ColumnKind.TIMESTAMP));
        CopyStatementParser.S3CopyFrom explicit = new CopyStatementParser.S3CopyFrom(
                "t", List.of("SEEN", "missing", "\"Seen\"", "born"), "wh", "k", "|", 0, false, false, null, null);

        assertEquals(List.of(CopyRecordTransformer.ColumnKind.OTHER, CopyRecordTransformer.ColumnKind.OTHER,
                        CopyRecordTransformer.ColumnKind.TIMESTAMP, CopyRecordTransformer.ColumnKind.DATE),
                S3CopySimulator.alignKinds(explicit, catalog));
    }

    private static String backendCopy(int maxError, boolean csv) {
        CopyStatementParser.CopyTransforms transforms = new CopyStatementParser.CopyTransforms(
                false, false, false, false, null, null, null, false, false, maxError);
        return S3CopySimulator.copyBackendSql(new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, csv, null, null, false, false, false, transforms), null);
    }

    @Test
    void corruptGzipInputIsACopyErrorRatherThanATransportFailure() {
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY t FROM 's3://bucket/broken' GZIP");
        when(s3.objectExists("bucket", "broken")).thenReturn(true);
        when(s3.getObject("bucket", "broken")).thenReturn(new S3Object("bucket", "broken",
                "not-gzip".getBytes(StandardCharsets.UTF_8), "application/gzip"));
        S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(spec, s3, null);
        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.streamCopyInput(input, new ByteArrayOutputStream()));
        assertEquals("58030", error.sqlState());
    }

    @Test
    void copyBackendSqlUsesPostgres15SyntaxWhenMaxErrorIsHandledByTheLoader() {
        assertEquals("COPY t FROM STDIN WITH (FORMAT text, DELIMITER '|')", backendCopy(10, false));
        assertEquals("COPY t FROM STDIN WITH (FORMAT csv, DELIMITER '|')", backendCopy(2, true));
    }

    @Test
    void copyBackendSql_buildsTheWholeStatementFromAParsedMaxError() {
        CopyStatementParser.S3Statement parsed = CopyStatementParser.parse(
                "COPY t FROM 's3://wh/k' DELIMITER '|' NULL AS 'x' GZIP IGNOREHEADER 1 MAXERROR AS 10");

        assertEquals("COPY t FROM STDIN WITH (FORMAT text, DELIMITER '|', NULL 'x')",
                S3CopySimulator.copyBackendSql((CopyStatementParser.S3CopyFrom) parsed, null));
    }

    @Test
    void copyBackendSql_failsAtTheFirstErrorForAMaxErrorOfZeroOrOne() {
        assertFalse(backendCopy(0, false).contains("ON_ERROR"), backendCopy(0, false));
        assertFalse(backendCopy(1, false).contains("ON_ERROR"), backendCopy(1, false));
        assertFalse(backendCopy(1, false).contains("REJECT_LIMIT"), backendCopy(1, false));
    }

    @Test
    void kindOf_mapsTheCatalogTypeOids() {
        assertEquals(CopyRecordTransformer.ColumnKind.DATE, S3CopySimulator.kindOf("1082"));
        assertEquals(CopyRecordTransformer.ColumnKind.TIMESTAMP, S3CopySimulator.kindOf("1114"));
        assertEquals(CopyRecordTransformer.ColumnKind.TEXT, S3CopySimulator.kindOf("25"));
        assertEquals(CopyRecordTransformer.ColumnKind.CHAR, S3CopySimulator.kindOf("1042"));
        assertEquals(CopyRecordTransformer.ColumnKind.TEXT, S3CopySimulator.kindOf("1043"));
        assertEquals(CopyRecordTransformer.ColumnKind.OTHER, S3CopySimulator.kindOf("1184"));
        assertEquals(CopyRecordTransformer.ColumnKind.OTHER, S3CopySimulator.kindOf("23"));
        assertEquals(CopyRecordTransformer.ColumnKind.OTHER, S3CopySimulator.kindOf(null));
    }

    @Test
    void alignKinds_sizesTheResultToTheColumnListNotTheTable() {
        List<S3CopySimulator.ColumnInfo> catalog = List.of(
                new S3CopySimulator.ColumnInfo("id", null, CopyRecordTransformer.ColumnKind.OTHER),
                new S3CopySimulator.ColumnInfo("name", 10, CopyRecordTransformer.ColumnKind.TEXT),
                new S3CopySimulator.ColumnInfo("born", null, CopyRecordTransformer.ColumnKind.DATE));
        CopyStatementParser.S3CopyFrom shortList = new CopyStatementParser.S3CopyFrom(
                "t", List.of("id", "name"), "wh", "k", "|", 0, false, false, null, null);

        assertEquals(List.of(CopyRecordTransformer.ColumnKind.OTHER, CopyRecordTransformer.ColumnKind.TEXT),
                S3CopySimulator.alignKinds(shortList, catalog));
    }

    @Test
    void streamCopyInput_rewritesDatesWithTheColumnKindsOfTheCatalog() throws Exception {
        CopyStatementParser.CopyTransforms transforms = new CopyStatementParser.CopyTransforms(
                false, false, false, false, null, CopyTemporalFormat.parse("MM/DD/YYYY", false), null, false);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "people", List.of(), "wh", "p.txt", "|", 0, false, false, null, null,
                false, false, false, transforms);
        when(s3.getObject("wh", "p.txt")).thenReturn(new S3Object("wh", "p.txt",
                "1|03/31/2003\n".getBytes(StandardCharsets.UTF_8), "text/plain"));
        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("p.txt"), s3, null, null, null, null, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        S3CopySimulator.streamCopyInput(input, null, null,
                List.of(CopyRecordTransformer.ColumnKind.OTHER, CopyRecordTransformer.ColumnKind.DATE), out);

        assertEquals("1|2003-03-31\n", copyDataPayload(out.toByteArray()));
    }

    @Test
    void streamCopyInput_loadsEmptyNonCharacterAndTemporalFieldsAsNull() throws Exception {
        CopyStatementParser.CopyTransforms transforms = new CopyStatementParser.CopyTransforms(
                false, false, false, false, null, CopyTemporalFormat.parse("MM/DD/YYYY", false), null, false);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "people", List.of(), "wh", "p.txt", "|", 0, false, false, null, null,
                false, false, false, transforms);
        when(s3.getObject("wh", "p.txt")).thenReturn(new S3Object("wh", "p.txt",
                "1|\n|03/31/2003\n".getBytes(StandardCharsets.UTF_8), "text/plain"));
        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("p.txt"), s3, null, null, null, null, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        S3CopySimulator.streamCopyInput(input, null, null,
                List.of(CopyRecordTransformer.ColumnKind.OTHER, CopyRecordTransformer.ColumnKind.DATE), out);

        assertEquals("1|\\N\n\\N|2003-03-31\n", copyDataPayload(out.toByteArray()));
    }

    @Test
    void streamCopyInput_fillsShortRecordsWithTheColumnKindsOfTheCatalog() throws Exception {
        CopyStatementParser.CopyTransforms transforms = new CopyStatementParser.CopyTransforms(
                false, false, false, false, null, null, null, false, true);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "people", List.of(), "wh", "p.txt", "|", 0, false, false, null, null,
                false, false, false, transforms);
        when(s3.getObject("wh", "p.txt")).thenReturn(new S3Object("wh", "p.txt",
                "1\n2|b|7\n".getBytes(StandardCharsets.UTF_8), "text/plain"));
        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("p.txt"), s3, null, null, null, null, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        S3CopySimulator.streamCopyInput(input, null, null, List.of(CopyRecordTransformer.ColumnKind.OTHER,
                CopyRecordTransformer.ColumnKind.TEXT, CopyRecordTransformer.ColumnKind.OTHER), out);

        assertEquals("1||\\N\n2|b|7\n", copyDataPayload(out.toByteArray()));
    }

    @Test
    void streamCopyInput_withFillRecordAndNoCatalogFailsAndNamesSimpleQueryMode() {
        CopyStatementParser.CopyTransforms transforms = new CopyStatementParser.CopyTransforms(
                false, false, false, false, null, null, null, false, true);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, null, null, false, false, false, transforms);
        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("k"), s3, null, null, null, null, null);

        S3CopySimulator.S3TransferException failure = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.streamCopyInput(input, new ByteArrayOutputStream()));
        assertTrue(failure.getMessage().contains("preferQueryMode=simple"), failure.getMessage());
    }

    @Test
    void streamCopyInput_withDateFormatsAndNoCatalogFailsAndNamesSimpleQueryMode() {
        CopyStatementParser.CopyTransforms transforms = new CopyStatementParser.CopyTransforms(
                false, false, false, false, null, CopyTemporalFormat.parse("MM/DD/YYYY", false), null, false);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, null, null, false, false, false, transforms);
        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("k"), s3, null, null, null, null, null);

        S3CopySimulator.S3TransferException failure = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.streamCopyInput(input, new ByteArrayOutputStream()));
        assertTrue(failure.getMessage().contains("preferQueryMode=simple"), failure.getMessage());
    }

    @Test
    void streamCopyInput_withTruncateColumnsAndNoCatalogFailsAndNamesSimpleQueryMode() {
        CopyStatementParser.CopyTransforms transforms =
                new CopyStatementParser.CopyTransforms(false, false, false, true, null);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, null, null, false, false, false, transforms);
        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("k"), s3, null, null, null, null, null);

        S3CopySimulator.S3TransferException failure = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> S3CopySimulator.streamCopyInput(input, new ByteArrayOutputStream()));
        assertTrue(failure.getMessage().contains("preferQueryMode=simple"), failure.getMessage());
    }

    @Test
    void streamCopyInput_withFieldTransformOverTheObjectLimitFailsTheStatementAndReleasesTheBudget() {
        CopyStatementParser.CopyTransforms transforms =
                new CopyStatementParser.CopyTransforms(true, false, false, false, null);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, null, null, false, false, false, transforms);
        when(s3.getObject("wh", "k")).thenReturn(
                new S3Object("wh", "k", "1||x\n1||x\n".getBytes(StandardCharsets.UTF_8), "text/plain"));
        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("k"), s3, null, null, null, null, null);

        long saved = S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES;
        int availableBefore = S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits();
        S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES = 8;
        try {
            S3CopySimulator.S3TransferException failure = assertThrows(S3CopySimulator.S3TransferException.class,
                    () -> S3CopySimulator.streamCopyInput(input, new ByteArrayOutputStream()));
            assertTrue(failure.getMessage().contains("8-byte limit"), failure.getMessage());
            assertEquals(availableBefore, S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits());
        } finally {
            S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES = saved;
        }
    }

    @Test
    void streamCopyInput_withFillRecordOutputOverTheObjectLimitFailsTheStatementAndReleasesTheBudget() {
        CopyStatementParser.CopyTransforms transforms = new CopyStatementParser.CopyTransforms(
                false, false, false, false, null, null, null, false, true);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, null, null, false, false, false, transforms);
        when(s3.getObject("wh", "k")).thenReturn(
                new S3Object("wh", "k", "1\n2\n".getBytes(StandardCharsets.UTF_8), "text/plain"));
        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("k"), s3, null, null, null, null, null);

        long saved = S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES;
        int availableBefore = S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits();
        S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES = 16;
        List<CopyRecordTransformer.ColumnKind> kinds = List.of(
                CopyRecordTransformer.ColumnKind.OTHER,
                CopyRecordTransformer.ColumnKind.TEXT,
                CopyRecordTransformer.ColumnKind.OTHER,
                CopyRecordTransformer.ColumnKind.OTHER,
                CopyRecordTransformer.ColumnKind.OTHER,
                CopyRecordTransformer.ColumnKind.OTHER);
        try {
            S3CopySimulator.S3TransferException failure = assertThrows(S3CopySimulator.S3TransferException.class,
                    () -> S3CopySimulator.streamCopyInput(input, null, null, kinds, new ByteArrayOutputStream()));
            assertTrue(failure.getMessage().contains("16-byte limit"), failure.getMessage());
            assertEquals(availableBefore, S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits());
        } finally {
            S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES = saved;
        }
    }

    @Test
    void streamCopyInput_withFillRecordOutputExhaustingHeapBudgetFailsAndReleasesTheBudget() {
        CopyStatementParser.CopyTransforms transforms = new CopyStatementParser.CopyTransforms(
                false, false, false, false, null, null, null, false, true);
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "t", List.of(), "wh", "k", "|", 0, false, false, null, null, false, false, false, transforms);
        String inputData = "1\n".repeat(2000);
        when(s3.getObject("wh", "k")).thenReturn(
                new S3Object("wh", "k", inputData.getBytes(StandardCharsets.UTF_8), "text/plain"));
        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("k"), s3, null, null, null, null, null);

        List<CopyRecordTransformer.ColumnKind> kinds = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            kinds.add(CopyRecordTransformer.ColumnKind.OTHER);
        }

        int availableBefore = S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits();
        S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.acquireUninterruptibly(availableBefore - 1);
        try {
            S3CopySimulator.S3TransferException failure = assertThrows(S3CopySimulator.S3TransferException.class,
                    () -> S3CopySimulator.streamCopyInput(input, null, null, kinds, new ByteArrayOutputStream()));
            assertTrue(failure.getMessage().contains("memory budget exhausted"), failure.getMessage());
            assertEquals(1, S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits());
        } finally {
            S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.release(availableBefore - 1);
        }
        assertEquals(availableBefore, S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits());
    }

    @Test
    void copyBackendSql_quotesDiscoveredColumnIdentifiers() {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "orders", List.of(), "wh", "orders.csv", ",", 0, false, true, null, null);
        assertEquals("COPY orders (\"order\", \"user\", \"col\"\"name\") FROM STDIN WITH (FORMAT csv, DELIMITER ',')",
                S3CopySimulator.copyBackendSql(spec, List.of("order", "user", "col\"name")));
    }

    @Test
    void copyBackendSql_passesUserSuppliedColumnListThroughAsWritten() {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "orders", List.of("\"col one\"", "MixedCase", "\"User\""), "wh", "orders.csv", ",", 0, false, true, null, null);
        assertEquals("COPY orders (\"col one\", MixedCase, \"User\") FROM STDIN WITH (FORMAT csv, DELIMITER ',')",
                S3CopySimulator.copyBackendSql(spec));
    }

    @Test
    void copyBackendSql_withJsonAuto_forcesCommaDelimiter() {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "users", List.of("id"), "wh", "users.json", "\t", 0, false, false, null, null, true, false);

        assertEquals("COPY users (id) FROM STDIN WITH (FORMAT csv, DELIMITER ',')",
                S3CopySimulator.copyBackendSql(spec));
    }

    @Test
    void streamCopyInput_withJsonAuto_unquotesQuotedColumnIdentifiers() throws Exception {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "users", List.of("\"col one\"", "Id"), "wh", "users.json", null, 0, false, false, null, null, true, false);

        String ndjson = "{\"col one\": \"Alice\", \"id\": 10, \"Id\": 99}\n";
        S3Object dataObj = new S3Object("wh", "users.json", ndjson.getBytes(StandardCharsets.UTF_8), "application/json");
        when(s3.getObject("wh", "users.json")).thenReturn(dataObj);

        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("users.json"), s3, null, null, null, null, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        S3CopySimulator.streamCopyInput(input, out);

        byte[] rawBytes = out.toByteArray();
        assertTrue(rawBytes.length > 5);
        assertEquals('d', rawBytes[0]);
        String payload = new String(rawBytes, 5, rawBytes.length - 5, StandardCharsets.UTF_8);
        assertEquals("Alice,10\n", payload);
    }

    @Test
    void streamCopyInput_withJsonAutoAndGzip() throws Exception {
        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "users", List.of("id", "name"), "wh", "users.json.gz", null, 0, true, false, null, null, true, false);

        String ndjson = "{\"id\": 1, \"name\": \"Alice\"}\n";
        ByteArrayOutputStream gzippedOut = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzippedOut)) {
            gzip.write(ndjson.getBytes(StandardCharsets.UTF_8));
        }

        S3Object dataObj = new S3Object("wh", "users.json.gz", gzippedOut.toByteArray(), "application/gzip");
        when(s3.getObject("wh", "users.json.gz")).thenReturn(dataObj);

        S3CopySimulator.CopyInput input = new S3CopySimulator.CopyInput(spec, List.of("users.json.gz"), s3, null, null, null, null, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        S3CopySimulator.streamCopyInput(input, out);

        byte[] rawBytes = out.toByteArray();
        assertTrue(rawBytes.length > 0);
        assertEquals('d', rawBytes[0]);
    }

    @Test
    void runCopyFrom_withJsonAutoWithoutColumns_discoversSchemaAndCopies() throws Exception {
        String ndjson = "{\"id\": 10, \"name\": \"Alice\"}\n";
        S3Object dataObj = new S3Object("wh", "data.json", ndjson.getBytes(StandardCharsets.UTF_8), "application/json");
        when(s3.objectExists("wh", "data.json")).thenReturn(true);
        when(s3.getObject("wh", "data.json")).thenReturn(dataObj);

        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "public.items", List.of(), "wh", "data.json", null, 0, false, false, null, null, true, false);

        Thread backend = backendThread(() -> {
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            OutputStream out = testBackend.getOutputStream();

            PostgresWireDecoder.FrontendMessage q1 = in.nextMessage();
            assertEquals('Q', q1.type());
            assertTrue(q1.getSql().contains("pg_catalog.pg_attribute"));
            assertTrue(q1.getSql().contains("items"));

            writeSingleColumnDataRow(out, "id");
            writeSingleColumnDataRow(out, "name");
            writeCommandComplete(out, "SELECT 2");
            writeReadyForQuery(out, 'I');

            PostgresWireDecoder.FrontendMessage q2 = in.nextMessage();
            assertEquals('Q', q2.type());
            assertEquals("COPY public.items (\"id\", \"name\") FROM STDIN WITH (FORMAT csv, DELIMITER ',')", q2.getSql());

            out.write(new byte[]{'G', 0, 0, 0, 4});
            out.flush();

            PostgresWireDecoder.FrontendMessage d = in.nextMessage();
            assertEquals('d', d.type());

            PostgresWireDecoder.FrontendMessage c = in.nextMessage();
            assertEquals('c', c.type());

            writeCommandComplete(out, "COPY 1");
            writeReadyForQuery(out, 'I');
        });

        boolean handled = S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);
        assertTrue(handled);

        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClient.getInputStream());
        PostgresWireDecoder.FrontendMessage msg1 = clientIn.nextMessage();
        assertEquals('C', msg1.type());
        PostgresWireDecoder.FrontendMessage msg2 = clientIn.nextMessage();
        assertEquals('Z', msg2.type());
    }

    @Test
    void runCopyFrom_withAnotherNumberOfJsonPathsThanTableColumns_failsBeforeTheBackendCopy() throws Exception {
        when(s3.objectExists("wh", "data.json")).thenReturn(true);
        when(s3.openObject("wh", "paths.json", null)).thenReturn(CopyJobRunnerTest.jsonPathsFile("$.id"));
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY public.items FROM 's3://wh/data.json' JSON 's3://wh/paths.json'");

        Thread backend = backendThread(() -> {
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            OutputStream out = testBackend.getOutputStream();
            assertTrue(in.nextMessage().getSql().contains("pg_catalog.pg_attribute"));
            writeSingleColumnDataRow(out, "id");
            writeSingleColumnDataRow(out, "name");
            writeCommandComplete(out, "SELECT 2");
            writeReadyForQuery(out, 'I');
        });

        assertTrue(S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I'));
        joinBackend(backend);

        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClient.getInputStream());
        PostgresWireDecoder.FrontendMessage error = clientIn.nextMessage();
        assertEquals('E', error.type());
        assertEquals("XX000", PostgresWire.parseFields(error.body(), 0).get('C'));
        assertEquals('Z', clientIn.nextMessage().type());
    }

    @Test
    void runCopyFrom_withQuotedAndMixedCaseColumns_passesThroughToBackendAndMatchesJsonKeys() throws Exception {
        String ndjson = "{\"col one\": \"Alice\", \"mixedcase\": 10, \"MixedCase\": 99}\n";
        S3Object dataObj = new S3Object("wh", "users.json", ndjson.getBytes(StandardCharsets.UTF_8), "application/json");
        when(s3.objectExists("wh", "users.json")).thenReturn(true);
        when(s3.getObject("wh", "users.json")).thenReturn(dataObj);

        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "public.users", List.of("\"col one\"", "MixedCase"), "wh", "users.json", null, 0, false, false, null, null, true, false);

        ByteArrayOutputStream streamedData = new ByteArrayOutputStream();
        Thread backend = backendThread(() -> {
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            OutputStream out = testBackend.getOutputStream();

            PostgresWireDecoder.FrontendMessage q = in.nextMessage();
            assertEquals('Q', q.type());
            assertEquals("COPY public.users (\"col one\", MixedCase) FROM STDIN WITH (FORMAT csv, DELIMITER ',')", q.getSql());

            out.write(new byte[]{'G', 0, 0, 0, 4});
            out.flush();

            while (true) {
                PostgresWireDecoder.FrontendMessage m = in.nextMessage();
                if (m == null || m.type() == 'c') {
                    break;
                }
                if (m.type() == 'd') {
                    streamedData.write(m.body());
                }
            }

            writeCommandComplete(out, "COPY 1");
            writeReadyForQuery(out, 'I');
        });

        boolean handled = S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);
        assertTrue(handled);

        assertEquals("Alice,10\n", streamedData.toString(StandardCharsets.UTF_8));

        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClient.getInputStream());
        assertEquals('C', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());
    }

    @Test
    void runCopyFrom_withJsonAuto_releasesIamSessionEvenWhenCatalogDiscoveryFails() throws Exception {
        when(s3.objectExists("wh", "data.json")).thenReturn(true);
        IamService iamService = mock(IamService.class);
        IamRole role = heldRole("arn:aws:iam::000000000000:role/Role");
        when(role.getAssumeRolePolicyDocument()).thenReturn(
                "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"redshift.amazonaws.com\"}}]}");
        when(iamService.findRole("000000000000", "Role")).thenReturn(Optional.of(role));

        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "missing_table", List.of(), "wh", "data.json", null, 0, false, false, null,
                "arn:aws:iam::000000000000:role/Role", true, false);

        Thread backend = backendThread(() -> {
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            OutputStream out = testBackend.getOutputStream();

            PostgresWireDecoder.FrontendMessage q1 = in.nextMessage();
            assertEquals('Q', q1.type());
            writeCommandComplete(out, "SELECT 0");
            writeReadyForQuery(out, 'I');
        });

        boolean handled = S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, iamService, 'I');
        joinBackend(backend);
        assertTrue(handled);

        verify(iamService, times(1)).registerSessionForAccount(eq("000000000000"), any(), any(), any(), any(), any(), any());
        verify(iamService, times(1)).unregisterSession(eq("000000000000"), any());
    }

    @Test
    void runCopyFrom_withJsonAutoWithoutColumns_whenTableNotFound_sendsError() throws Exception {
        when(s3.objectExists("wh", "data.json")).thenReturn(true);

        CopyStatementParser.S3CopyFrom spec = new CopyStatementParser.S3CopyFrom(
                "missing_table", List.of(), "wh", "data.json", null, 0, false, false, null, null, true, false);

        Thread backend = backendThread(() -> {
            PostgresWireDecoder in = new PostgresWireDecoder(testBackend.getInputStream());
            OutputStream out = testBackend.getOutputStream();

            PostgresWireDecoder.FrontendMessage q1 = in.nextMessage();
            assertEquals('Q', q1.type());
            assertTrue(q1.getSql().contains("missing_table"));

            writeCommandComplete(out, "SELECT 0");
            writeReadyForQuery(out, 'I');
        });

        boolean handled = S3CopySimulator.runCopyFrom(simClient, simBackend, spec, s3, null, 'I');
        joinBackend(backend);
        assertTrue(handled);

        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClient.getInputStream());
        PostgresWireDecoder.FrontendMessage err = clientIn.nextMessage();
        assertEquals('E', err.type());
        PostgresWireDecoder.FrontendMessage ready = clientIn.nextMessage();
        assertEquals('Z', ready.type());
    }

    private static void writeSingleColumnDataRow(OutputStream out, String val) throws IOException {
        byte[] b = val.getBytes(StandardCharsets.UTF_8);
        int len = 4 + 2 + 4 + b.length;
        out.write('D');
        out.write(intBytes(len));
        out.write(new byte[]{0, 1});
        out.write(intBytes(b.length));
        out.write(b);
        out.flush();
    }

    private static void writeCommandComplete(OutputStream out, String tag) throws IOException {
        byte[] b = (tag + "\0").getBytes(StandardCharsets.US_ASCII);
        out.write('C');
        out.write(intBytes(4 + b.length));
        out.write(b);
        out.flush();
    }

    private static void writeReadyForQuery(OutputStream out, char status) throws IOException {
        out.write(new byte[]{'Z', 0, 0, 0, 5, (byte) status});
        out.flush();
    }
}

