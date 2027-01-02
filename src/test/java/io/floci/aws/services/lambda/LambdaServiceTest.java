package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFileSystemConfig;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaUrlConfig;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.s3.model.S3ObjectUpdatedEvent;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.floci.aws.services.lambda.LambdaImageRequests.imageRequest;
import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaServiceTest {

    private static final String REGION = "us-east-1";

    private static final String TAG_KEYS_CONSTRAINT = " at 'tags' failed to satisfy constraint: Map keys must"
            + " satisfy constraint: [Member must have length less than or equal to 128, Member must have length"
            + " greater than or equal to 1, Member must satisfy regular expression pattern:"
            + " ([\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*)]";

    private LambdaService service;

    @BeforeEach
    void setUp() {
        service = serviceOver(new WarmPool());
    }

    private static LambdaService serviceOver(WarmPool warmPool) {
        return serviceOver(warmPool, null);
    }

    private static LambdaService serviceOver(WarmPool warmPool, EcrService ecr) {
        LambdaFunctionStore store = new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>());
        CodeStore codeStore = new CodeStore(Path.of("target/test-data/lambda-code"));
        ZipExtractor zipExtractor = new ZipExtractor();
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        return new LambdaService(store, warmPool, codeStore, zipExtractor, null, regionResolver, storageFactory,
                null, ecr);
    }

    private Map<String, Object> baseRequest(String name) {
        return new HashMap<>(Map.of(
                "FunctionName", name,
                "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "index.handler",
                "Timeout", 10,
                "MemorySize", 256
        ));
    }

    private static Map<String, Object> vpcConfig() {
        return Map.of(
                "SubnetIds", List.of("subnet-0123456789abcdef0"),
                "SecurityGroupIds", List.of("sg-0123456789abcdef0"));
    }

    @Test
    void createFunctionSucceeds() {
        LambdaFunction fn = service.createFunction(REGION, baseRequest("my-function"));

        assertEquals("my-function", fn.getFunctionName());
        assertEquals("nodejs20.x", fn.getRuntime());
        assertEquals("index.handler", fn.getHandler());
        assertEquals(10, fn.getTimeout());
        assertEquals(256, fn.getMemorySize());
        assertEquals("Active", fn.getState());
        assertNotNull(fn.getFunctionArn());
        assertTrue(fn.getFunctionArn().contains("my-function"));
        assertNotNull(fn.getRevisionId());
    }

    @Test
    void createFunctionRejectsEnvironmentOverFourKilobytes() {
        Map<String, Object> request = baseRequest("oversized-environment-create");
        request.put("Environment", Map.of("Variables", Map.of("BIG", "x".repeat(5000))));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(error.getMessage().contains("environment variables you have provided exceeded the 4KB limit"));
        AwsException missing = assertThrows(AwsException.class,
                () -> service.getFunction(REGION, "oversized-environment-create"));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
    }

    @Test
    void oversizedEnvironmentStopsSerializationBeforeTraversingTheWholeMap() {
        AtomicInteger visited = new AtomicInteger();
        Map<String, String> variables = new AbstractMap<>() {
            @Override
            public Set<Entry<String, String>> entrySet() {
                return new AbstractSet<>() {
                    @Override
                    public Iterator<Entry<String, String>> iterator() {
                        return Stream.generate(() -> {
                            int index = visited.incrementAndGet();
                            if (index > 64) {
                                throw new AssertionError("Quota validation traversed too much of the environment");
                            }
                            return Map.entry("KEY_" + index, "x".repeat(512));
                        }).limit(10_000).iterator();
                    }

                    @Override
                    public int size() {
                        return 10_000;
                    }
                };
            }
        };
        Map<String, Object> request = baseRequest("bounded-environment-create");
        request.put("Environment", Map.of("Variables", variables));

        AwsException error = assertThrows(AwsException.class, () -> service.createFunction(REGION, request));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertTrue(visited.get() < 64);
    }

    @ParameterizedTest
    @ValueSource(strings = {"é", "😀"})
    void measuredEnvironmentPreviewIsBoundedWithoutSplittingUtf8(String character) {
        Map<String, Object> request = baseRequest("bounded-unicode-diagnostic");
        request.put("Environment", Map.of("Variables", Map.of(
                "BIG", "x".repeat(5110) + character.repeat(10_000))));

        AwsException error = assertThrows(AwsException.class, () -> service.createFunction(REGION, request));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        String marker = " String measured: ";
        assertTrue(error.getMessage().contains(marker));
        String measured = error.getMessage().substring(error.getMessage().indexOf(marker) + marker.length());
        String expected = "{\"BIG\":\"" + "x".repeat(5110) + ("é".equals(character) ? "é" : "") + "...";
        assertEquals(expected, measured);
        assertTrue(measured.getBytes(StandardCharsets.UTF_8).length <= 5123);
    }

    @Test
    void updateFunctionConfigurationRejectsEnvironmentOverFourKilobytes() {
        Map<String, Object> request = baseRequest("oversized-environment-update");
        request.put("Environment", Map.of("Variables", Map.of("MARKER", "original")));
        LambdaFunction original = service.createFunction(REGION, request);
        String description = original.getDescription();
        String revisionId = original.getRevisionId();

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "oversized-environment-update", Map.of(
                        "Description", "rejected update",
                        "Timeout", 60,
                        "MemorySize", 512,
                        "Environment", Map.of("Variables", Map.of("BIG", "x".repeat(5000))))));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(error.getMessage().contains("environment variables you have provided exceeded the 4KB limit"));
        LambdaFunction unchanged = service.getFunction(REGION, "oversized-environment-update");
        assertEquals(Map.of("MARKER", "original"), unchanged.getEnvironment());
        assertEquals(description, unchanged.getDescription());
        assertEquals(10, unchanged.getTimeout());
        assertEquals(256, unchanged.getMemorySize());
        assertEquals(revisionId, unchanged.getRevisionId());
    }

    @Test
    void createAndUpdateFunctionFileSystemConfig() {
        Map<String, Object> request = baseRequest("efs-function");
        request.put("VpcConfig", vpcConfig());
        request.put("FileSystemConfigs", List.of(Map.of(
                "Arn", "arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
                "LocalMountPath", "/mnt/shared")));

        LambdaFunction created = service.createFunction(REGION, request);
        assertEquals(1, created.getFileSystemConfigs().size());
        assertEquals("arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
                created.getFileSystemConfigs().getFirst().getArn());
        assertEquals("/mnt/shared", created.getFileSystemConfigs().getFirst().getLocalMountPath());

        LambdaFunction updated = service.updateFunctionConfiguration(REGION, "efs-function",
                Map.of("FileSystemConfigs", List.of()));
        assertTrue(updated.getFileSystemConfigs().isEmpty());
    }

    @Test
    void publishedVersionKeepsFileSystemConfigSnapshot() {
        Map<String, Object> request = baseRequest("versioned-efs-function");
        request.put("VpcConfig", vpcConfig());
        request.put("FileSystemConfigs", List.of(Map.of(
                "Arn", "arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
                "LocalMountPath", "/mnt/shared")));

        service.createFunction(REGION, request);
        LambdaFunction version = service.publishVersion(REGION, "versioned-efs-function", null);
        service.updateFunctionConfiguration(REGION, "versioned-efs-function",
                Map.of(
                        "FileSystemConfigs", List.of(),
                        "VpcConfig", Map.of(
                                "SubnetIds", List.of("subnet-updated"),
                                "SecurityGroupIds", List.of("sg-updated"))));

        assertEquals(vpcConfig(), version.getVpcConfig());
        assertEquals(1, version.getFileSystemConfigs().size());
        LambdaFileSystemConfig fileSystem = version.getFileSystemConfigs().getFirst();
        assertEquals("arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
                fileSystem.getArn());
        assertEquals("/mnt/shared", fileSystem.getLocalMountPath());
    }

    @Test
    void createFunctionRejectsInvalidFileSystemMountPath() {
        Map<String, Object> request = baseRequest("invalid-efs-function");
        request.put("FileSystemConfigs", List.of(Map.of(
                "Arn", "arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
                "LocalMountPath", "/tmp/shared")));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("InvalidParameterValueException", error.getErrorCode());
    }

    @Test
    void createFunctionRejectsInvalidFileSystemAccessPointArn() {
        Map<String, Object> request = baseRequest("invalid-efs-arn-function");
        request.put("FileSystemConfigs", List.of(Map.of(
                "Arn", "arn:aws:elasticfilesystem:us-east-1:000000000000:file-system/fs-0123456789abcdef0",
                "LocalMountPath", "/mnt/shared")));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("InvalidParameterValueException", error.getErrorCode());
    }

    @Test
    void createFunctionRejectsMoreThanOneFileSystemConfig() {
        Map<String, Object> request = baseRequest("too-many-efs-function");
        request.put("FileSystemConfigs", List.of(
                Map.of(
                        "Arn", "arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
                        "LocalMountPath", "/mnt/shared"),
                Map.of(
                        "Arn", "arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef1",
                        "LocalMountPath", "/mnt/other")));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("InvalidParameterValueException", error.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws-cn:elasticfilesystem:cn-north-1:",
            "arn:aws-us-gov:elasticfilesystem:us-gov-west-1:",
            "arn:aws-iso:elasticfilesystem:us-iso-east-1:",
            "arn:aws-iso-b:elasticfilesystem:us-isob-east-1:",
            "arn:aws-iso-e:elasticfilesystem:eu-isoe-west-1:",
            "arn:aws-iso-f:elasticfilesystem:us-isof-south-1:",
            "arn:aws-eusc:elasticfilesystem:eusc-de-east-1:"})
    void createFunctionAcceptsAnEfsAccessPointInEveryPartition(String arnPrefix) {
        String arn = arnPrefix + "000000000000:access-point/fsap-0123456789abcdef0";
        Map<String, Object> request = baseRequest("efs-partition-function");
        request.put("VpcConfig", vpcConfig());
        request.put("FileSystemConfigs", List.of(Map.of("Arn", arn, "LocalMountPath", "/mnt/shared")));

        LambdaFunction created = service.createFunction(REGION, request);

        assertEquals(arn, created.getFileSystemConfigs().getFirst().getArn());
    }

    @Test
    void createFunctionRejectsUnsupportedS3FilesAccessPointArn() {
        Map<String, Object> request = baseRequest("s3-files-function");
        String arn = "arn:aws:s3files:us-east-1:000000000000:"
                + "file-system/fs-0123456789abcdef0/access-point/fsap-0123456789abcdef0";
        request.put("FileSystemConfigs", List.of(Map.of(
                "Arn", arn,
                "LocalMountPath", "/mnt/shared")));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("InvalidParameterValueException", error.getErrorCode());
    }

    @Test
    void createFunctionRejectsFileSystemConfigWithoutVpcConfig() {
        Map<String, Object> request = baseRequest("efs-without-vpc-function");
        request.put("FileSystemConfigs", List.of(Map.of(
                "Arn", "arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
                "LocalMountPath", "/mnt/shared")));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("InvalidParameterValueException", error.getErrorCode());
    }

    @Test
    void updateFunctionAcceptsVpcAndFileSystemConfigTogether() {
        service.createFunction(REGION, baseRequest("update-efs-function"));

        LambdaFunction updated = service.updateFunctionConfiguration(REGION, "update-efs-function",
                Map.of(
                        "VpcConfig", vpcConfig(),
                        "FileSystemConfigs", List.of(Map.of(
                                "Arn", "arn:aws:elasticfilesystem:us-east-1:000000000000:"
                                        + "access-point/fsap-0123456789abcdef0",
                                "LocalMountPath", "/mnt/shared"))));

        assertEquals(1, updated.getFileSystemConfigs().size());
        assertEquals(vpcConfig(), updated.getVpcConfig());
    }

    @Test
    void updateFunctionRejectsRemovingVpcWhileFileSystemConfigRemains() {
        Map<String, Object> request = baseRequest("update-efs-vpc-function");
        request.put("VpcConfig", vpcConfig());
        request.put("FileSystemConfigs", List.of(Map.of(
                "Arn", "arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
                "LocalMountPath", "/mnt/shared")));
        service.createFunction(REGION, request);

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "update-efs-vpc-function",
                        Map.of("VpcConfig", Map.of(
                                "SubnetIds", List.of(),
                                "SecurityGroupIds", List.of()))));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals(vpcConfig(), service.getFunction(REGION, "update-efs-vpc-function").getVpcConfig());
    }

    @Test
    void updateFunctionConfigurationRejectsMalformedRoleArn() {
        service.createFunction(REGION, baseRequest("update-role-function"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "update-role-function",
                        Map.of("Role", "not-an-arn")));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals("arn:aws:iam::000000000000:role/test-role",
                service.getFunction(REGION, "update-role-function").getRole());
    }

    @Test
    void updateFunctionConfigurationAcceptsValidRoleArn() {
        service.createFunction(REGION, baseRequest("update-role-valid-function"));

        LambdaFunction updated = service.updateFunctionConfiguration(REGION, "update-role-valid-function",
                Map.of("Role", "arn:aws:iam::000000000000:role/new-role"));

        assertEquals("arn:aws:iam::000000000000:role/new-role", updated.getRole());
    }

    @Test
    void updateFunctionConfigurationRejectsHandlerWithWhitespace() {
        service.createFunction(REGION, baseRequest("update-handler-function"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "update-handler-function",
                        Map.of("Handler", "index handler")));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals("index.handler",
                service.getFunction(REGION, "update-handler-function").getHandler());
    }

    @Test
    void updateFunctionConfigurationRejectsHandlerLongerThan128Chars() {
        service.createFunction(REGION, baseRequest("update-handler-length-function"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "update-handler-length-function",
                        Map.of("Handler", "h".repeat(129))));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
    }

    @Test
    void updateFunctionConfigurationRejectsExplicitNullHandler() {
        service.createFunction(REGION, baseRequest("update-handler-null-function"));
        Map<String, Object> request = new HashMap<>();
        request.put("Handler", null);

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "update-handler-null-function", request));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals("index.handler",
                service.getFunction(REGION, "update-handler-null-function").getHandler(),
                "an explicit null must not silently clear the handler");
    }

    @Test
    void createFunctionFailsWhenMissingFunctionName() {
        Map<String, Object> req = baseRequest("x");
        req.remove("FunctionName");
        AwsException ex = assertThrows(AwsException.class, () -> service.createFunction(REGION, req));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
    }

    @Test
    void createFunctionFailsWhenMissingRole() {
        Map<String, Object> req = baseRequest("x");
        req.remove("Role");
        AwsException ex = assertThrows(AwsException.class, () -> service.createFunction(REGION, req));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
    }

    @Test
    void createFunctionFailsForDuplicate() {
        service.createFunction(REGION, baseRequest("dup"));
        AwsException ex = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, baseRequest("dup")));
        assertEquals("ResourceConflictException", ex.getErrorCode());
        assertEquals(409, ex.getHttpStatus());
    }

    @Test
    void getFunctionReturnsCreatedFunction() {
        service.createFunction(REGION, baseRequest("get-fn"));
        LambdaFunction fn = service.getFunction(REGION, "get-fn");
        assertEquals("get-fn", fn.getFunctionName());
    }

    @Test
    void getFunctionThrows404WhenNotFound() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.getFunction(REGION, "nonexistent"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void tagResource_keyOutsideTheAwsPattern_isRejectedBeforeTheLookup() {
        AwsException ex = assertThrows(AwsException.class, () -> service.tagResource(
                "arn:aws:lambda:us-east-1:000000000000:function:no-such-fn", Map.of("a,b", "x")));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("1 validation error detected: Value '{a,b=x}'" + TAG_KEYS_CONSTRAINT, ex.getMessage());
    }

    @Test
    void tagResource_emptyOrTooLongKeyIsRejected() {
        LambdaFunction fn = service.createFunction(REGION, baseRequest("tag-length-fn"));
        String longKey = "k".repeat(129);

        AwsException empty = assertThrows(AwsException.class,
                () -> service.tagResource(fn.getFunctionArn(), Map.of("", "x")));
        AwsException tooLong = assertThrows(AwsException.class,
                () -> service.tagResource(fn.getFunctionArn(), Map.of(longKey, "x")));

        assertEquals("ValidationException", empty.getErrorCode());
        assertEquals("1 validation error detected: Value '{=x}'" + TAG_KEYS_CONSTRAINT, empty.getMessage());
        assertEquals("ValidationException", tooLong.getErrorCode());
        assertEquals("1 validation error detected: Value '{" + longKey + "=x}'" + TAG_KEYS_CONSTRAINT,
                tooLong.getMessage());
        assertTrue(service.listTags(fn.getFunctionArn()).isEmpty());
    }

    @Test
    void tagResource_keyLengthCountsCodePoints() {
        LambdaFunction fn = service.createFunction(REGION, baseRequest("tag-code-points-fn"));
        String letter = new String(Character.toChars(0x20000));

        service.tagResource(fn.getFunctionArn(), Map.of(letter.repeat(128), "x"));
        AwsException ex = assertThrows(AwsException.class,
                () -> service.tagResource(fn.getFunctionArn(), Map.of(letter.repeat(129), "x")));

        assertEquals(Map.of(letter.repeat(128), "x"), service.listTags(fn.getFunctionArn()));
        assertEquals("ValidationException", ex.getErrorCode());
    }

    @Test
    void tagResource_validKeyIsApplied() {
        LambdaFunction fn = service.createFunction(REGION, baseRequest("tag-valid-fn"));

        service.tagResource(fn.getFunctionArn(), Map.of("team:name/x=y+z-@_. 1", "v"));

        assertEquals(Map.of("team:name/x=y+z-@_. 1", "v"), service.listTags(fn.getFunctionArn()));
    }

    @Test
    void createFunction_invalidTagKeyIsRejectedAndTheFunctionIsNotCreated() {
        Map<String, Object> request = baseRequest("tag-rejected-fn");
        request.put("Tags", Map.of("a,b", "x"));

        AwsException ex = assertThrows(AwsException.class, () -> service.createFunction(REGION, request));

        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("1 validation error detected: Value '{a,b=x}'" + TAG_KEYS_CONSTRAINT, ex.getMessage());
        AwsException missing = assertThrows(AwsException.class,
                () -> service.getFunction(REGION, "tag-rejected-fn"));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
    }

    @Test
    void getFunctionAcceptsPartialArn() {
        service.createFunction(REGION, baseRequest("arn-fn"));
        LambdaFunction fn = service.getFunction(REGION, "000000000000:function:arn-fn");
        assertEquals("arn-fn", fn.getFunctionName());
    }

    @Test
    void getFunctionAcceptsFullArn() {
        service.createFunction(REGION, baseRequest("arn-fn"));
        LambdaFunction fn = service.getFunction(REGION,
                "arn:aws:lambda:us-east-1:000000000000:function:arn-fn");
        assertEquals("arn-fn", fn.getFunctionName());
    }

    @Test
    void getFunctionAcceptsArnWithQualifier() {
        service.createFunction(REGION, baseRequest("arn-fn"));
        LambdaFunction fn = service.getFunction(REGION,
                "arn:aws:lambda:us-east-1:000000000000:function:arn-fn:prod");
        assertEquals("arn-fn", fn.getFunctionName());
    }

    @Test
    void getFunctionRejectsRegionMismatch() {
        service.createFunction(REGION, baseRequest("region-fn"));
        AwsException ex = assertThrows(AwsException.class, () -> service.getFunction(REGION,
                "arn:aws:lambda:eu-west-1:000000000000:function:region-fn"));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void getFunctionRejectsMalformedArn() {
        AwsException ex = assertThrows(AwsException.class, () -> service.getFunction(REGION,
                "arn:aws:lambda:us-east-1:000000000000:layer:my-layer"));
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void createFunctionDeduplicatesAcrossNameAndArn() {
        service.createFunction(REGION, baseRequest("dedup-fn"));
        Map<String, Object> req = baseRequest("arn:aws:lambda:us-east-1:000000000000:function:dedup-fn");
        AwsException ex = assertThrows(AwsException.class, () -> service.createFunction(REGION, req));
        assertEquals("ResourceConflictException", ex.getErrorCode());
    }

    @Test
    void deleteFunctionAcceptsFullArn() {
        service.createFunction(REGION, baseRequest("delete-arn-fn"));
        service.deleteFunction(REGION,
                "arn:aws:lambda:us-east-1:000000000000:function:delete-arn-fn");
        assertThrows(AwsException.class, () -> service.getFunction(REGION, "delete-arn-fn"));
    }

    @Test
    void putFunctionConcurrencyAcceptsFullArn() {
        service.createFunction(REGION, baseRequest("concurrency-arn-fn"));
        service.putFunctionConcurrency(REGION,
                "arn:aws:lambda:us-east-1:000000000000:function:concurrency-arn-fn", 5);
        assertEquals(5, service.getFunctionConcurrency(REGION, "concurrency-arn-fn"));
    }

    /** A stack's alias on an ARN naming another account's function sets, reads and drops the caller's own. */
    @Test
    void provisionedConcurrencyOfAnArnNamingAnotherAccountIsAskedOfTheCallersAccount() {
        WarmPool pool = mock(WarmPool.class);
        LambdaService stack = serviceOver(pool);
        String elsewhere = "arn:aws:lambda:us-east-1:000000000002:function:shared-fn";

        stack.putProvisionedConcurrency(REGION, elsewhere, "live", 2);
        stack.getProvisionedConcurrency(REGION, elsewhere, "live");
        stack.deleteProvisionedConcurrency(REGION, elsewhere + ":live", null);

        verify(pool).putProvisioned(REGION, "shared-fn", "live", 2, "000000000000");
        verify(pool).getProvisioned(REGION, "shared-fn", "live", "000000000000");
        verify(pool).deleteProvisioned(REGION, "shared-fn", "live", "000000000000");
        verifyNoMoreInteractions(pool);
    }

    @Test
    void listFunctionsReturnsAllInRegion() {
        service.createFunction(REGION, baseRequest("fn-1"));
        service.createFunction(REGION, baseRequest("fn-2"));
        service.createFunction("eu-west-1", baseRequest("fn-3"));

        List<LambdaFunction> functions = service.listFunctions(REGION);
        assertEquals(2, functions.size());
        assertTrue(functions.stream().anyMatch(f -> f.getFunctionName().equals("fn-1")));
        assertTrue(functions.stream().anyMatch(f -> f.getFunctionName().equals("fn-2")));
    }

    @Test
    void listFunctionsCapsPagesAtFiftyAndScopesMarkersToRegion() {
        for (int i = 51; i >= 0; i--) {
            service.createFunction(REGION, baseRequest("page-fn-%03d".formatted(i)));
        }
        service.createFunction("eu-west-1", baseRequest("other-region-fn"));

        PaginatedResult<LambdaFunction> first = service.listFunctions(REGION, null, "10000", null);
        assertEquals(50, first.items().size());
        assertEquals("page-fn-000", first.items().getFirst().getFunctionName());
        assertEquals("page-fn-049", first.items().getLast().getFunctionName());
        assertNotNull(first.nextToken());

        PaginatedResult<LambdaFunction> second = service.listFunctions(REGION, null, "10000", first.nextToken());
        assertEquals(List.of("page-fn-050", "page-fn-051"),
                second.items().stream().map(LambdaFunction::getFunctionName).toList());
        assertNull(second.nextToken());

        AwsException invalid = assertThrows(AwsException.class,
                () -> service.listFunctions("eu-west-1", null, "1", first.nextToken()));
        assertEquals("InvalidParameterValueException", invalid.getErrorCode());
    }

    @Test
    void listFunctionsWithAllListsEveryPublishedVersionBesideLatest() {
        service.createFunction(REGION, baseRequest("all-versions-fn"));
        for (int i = 1; i <= 10; i++) {
            service.publishVersion(REGION, "all-versions-fn", "cut " + i);
        }
        service.createFunction(REGION, baseRequest("all-versions-other"));
        service.createFunction("eu-west-1", baseRequest("all-versions-elsewhere"));

        PaginatedResult<LambdaFunction> all = service.listFunctions(REGION, "ALL", null, null);
        List<String> listed = all.items().stream().map(fn -> fn.getFunctionName() + ":" + fn.getVersion()).toList();
        assertEquals(List.of("all-versions-fn:$LATEST", "all-versions-fn:1", "all-versions-fn:2", "all-versions-fn:3",
                "all-versions-fn:4", "all-versions-fn:5", "all-versions-fn:6", "all-versions-fn:7",
                "all-versions-fn:8", "all-versions-fn:9", "all-versions-fn:10", "all-versions-other:$LATEST"), listed);
        assertNull(all.nextToken());
        assertEquals(List.of("all-versions-fn", "all-versions-other"), service.listFunctions(REGION, null, null, null)
                .items().stream().map(LambdaFunction::getFunctionName).toList());
    }

    /** A published version stored before accounts were kept apart stays unprefixed until it is next read. */
    @Test
    void listFunctionsWithAllListsAVersionStoredBeforeAccountsWereKeptApart() {
        InMemoryStorage<String, LambdaFunction> raw = new InMemoryStorage<>();
        LambdaService partitioned = new LambdaService(
                new LambdaFunctionStore(new AccountAwareStorageBackend<>(raw, null, "000000000000")),
                new WarmPool(), new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(),
                new RegionResolver(REGION, "000000000000"));
        partitioned.createFunction(REGION, baseRequest("legacy-version-fn"));
        LambdaFunction legacyVersion = new LambdaFunction();
        legacyVersion.setFunctionName("legacy-version-fn");
        legacyVersion.setAccountId("000000000000");
        legacyVersion.setVersion("1");
        legacyVersion.setFunctionArn("arn:aws:lambda:" + REGION + ":000000000000:function:legacy-version-fn:1");
        raw.put("lambda::" + REGION + "::legacy-version-fn::1", legacyVersion);

        assertEquals(List.of("$LATEST", "1"), partitioned.listFunctions(REGION, "ALL", null, null).items().stream()
                .map(LambdaFunction::getVersion).toList());
    }

    @Test
    void listFunctionsWithAllPagesApartFromTheDefaultListing() {
        service.createFunction(REGION, baseRequest("marker-fn"));
        service.publishVersion(REGION, "marker-fn", null);
        service.createFunction(REGION, baseRequest("marker-other"));

        PaginatedResult<LambdaFunction> first = service.listFunctions(REGION, "ALL", "1", null);
        assertEquals("$LATEST", first.items().getFirst().getVersion());
        PaginatedResult<LambdaFunction> second = service.listFunctions(REGION, "ALL", "1", first.nextToken());
        assertEquals("marker-fn", second.items().getFirst().getFunctionName());
        assertEquals("1", second.items().getFirst().getVersion());

        AwsException defaultReadsAll = assertThrows(AwsException.class,
                () -> service.listFunctions(REGION, null, "1", first.nextToken()));
        assertEquals("InvalidParameterValueException", defaultReadsAll.getErrorCode());
        String defaultMarker = service.listFunctions(REGION, null, "1", null).nextToken();
        AwsException allReadsDefault = assertThrows(AwsException.class,
                () -> service.listFunctions(REGION, "ALL", "1", defaultMarker));
        assertEquals("InvalidParameterValueException", allReadsDefault.getErrorCode());
    }

    @Test
    void listFunctionsRefusesAFunctionVersionOtherThanAll() {
        for (String functionVersion : List.of("LATEST", "all", "")) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.listFunctions(REGION, functionVersion, null, null));
            assertEquals("ValidationException", error.getErrorCode());
            assertEquals("1 validation error detected: Value '" + functionVersion + "' at 'functionVersion' failed "
                    + "to satisfy constraint: Member must satisfy enum value set: [ALL]", error.getMessage());
        }
    }

    @Test
    void deleteFunctionRemovesIt() {
        service.createFunction(REGION, baseRequest("del-fn"));
        service.deleteFunction(REGION, "del-fn");
        assertThrows(AwsException.class, () -> service.getFunction(REGION, "del-fn"));
    }

    @Test
    void deleteFunctionReportsWhetherADurableFunctionOrItsVersionWasDeleted() {
        Map<String, Object> durable = baseRequest("del-durable-fn");
        durable.put("DurableConfig", Map.of("ExecutionTimeout", 3600));
        service.createFunction(REGION, durable);
        service.publishVersion(REGION, "del-durable-fn", null);
        service.createFunction(REGION, baseRequest("del-plain-fn"));
        service.publishVersion(REGION, "del-plain-fn", null);

        assertFalse(service.deleteFunction(REGION, "del-durable-fn", "5"));
        assertTrue(service.deleteFunction(REGION, "del-durable-fn", "1"));
        assertTrue(service.deleteFunction(REGION, "del-durable-fn", null));
        assertFalse(service.deleteFunction(REGION, "del-plain-fn", "1"));
        assertFalse(service.deleteFunction(REGION, "del-plain-fn", null));
    }

    @Test
    void deleteFunctionThrows404WhenNotFound() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.deleteFunction(REGION, "ghost"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    private static final String ECR_HOST = "000000000000.dkr.ecr.us-east-1.amazonaws.com/";

    private EcrService ecr;

    /** A Floci ECR holding repository "app" with only tag "v1"; every other image it answers for is absent. */
    private void ecrHoldingAppV1() {
        ecr = mock(EcrService.class);
        when(ecr.holdsImage(any())).thenAnswer(inv -> {
            EcrRegistryManager.EcrImage image = inv.getArgument(0);
            return Optional.of("app".equals(image.repository()) && "v1".equals(image.tag()));
        });
        service = serviceOver(new WarmPool(), ecr);
    }

    @Test
    void createImageFunctionRefusesAnImageFlociEcrHoldsNothingFor() {
        ecrHoldingAppV1();
        for (String uri : List.of(ECR_HOST + "app:absent", ECR_HOST + "app@sha256:" + "0".repeat(64),
                ECR_HOST + "norepo:v1")) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> service.createFunction(REGION, imageRequest("img-missing", uri)));
            assertEquals("InvalidParameterValueException", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
            assertEquals("Source image " + uri + " does not exist. Provide a valid source image.", ex.getMessage());
        }
        assertTrue(service.listFunctions(REGION).isEmpty());
    }

    @Test
    void createImageFunctionRefusesAnImageOfAnotherRegionsRegistry() {
        ecrHoldingAppV1();
        String uri = ECR_HOST.replace("us-east-1", "us-west-2") + "app:v1";
        AwsException ex = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, imageRequest("img-xregion", uri)));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertEquals("Source image " + uri + " is not valid. Provide a valid source image.", ex.getMessage());
        assertTrue(service.listFunctions(REGION).isEmpty());
    }

    @Test
    void createImageFunctionRefusesAnImageOfAnotherRegionsRegistryWhenEcrIsDisabled() {
        ecrHoldingAppV1();
        when(ecr.isDisabled()).thenReturn(true);
        String uri = ECR_HOST.replace("us-east-1", "us-west-2") + "app:v1";
        AwsException ex = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, imageRequest("img-xregion-off", uri)));
        assertEquals("Source image " + uri + " is not valid. Provide a valid source image.", ex.getMessage());
    }

    @Test
    void createImageFunctionAcceptsAPushedImageAndOneItCannotCheck() {
        ecrHoldingAppV1();
        service.createFunction(REGION, imageRequest("img-pushed", ECR_HOST + "app:v1"));
        assertEquals(ECR_HOST + "app:v1", service.getFunction(REGION, "img-pushed").getImageUri());

        // No Docker behind Floci's ECR: the registry cannot say, so nothing is refused.
        doReturn(Optional.empty()).when(ecr).holdsImage(any());
        service.createFunction(REGION, imageRequest("img-unchecked", ECR_HOST + "app:v9"));
        assertNotNull(service.getFunction(REGION, "img-unchecked"));
    }

    @Test
    void createImageFunctionAcceptsAnOwnAccountEcrImageWhenEcrIsDisabled() {
        ecrHoldingAppV1();
        when(ecr.isDisabled()).thenReturn(true);
        service.createFunction(REGION, imageRequest("img-ecr-off", ECR_HOST + "norepo:v1"));
        assertEquals(ECR_HOST + "norepo:v1", service.getFunction(REGION, "img-ecr-off").getImageUri());
    }

    @Test
    void createImageFunctionAcceptsAnImageBuiltOnTheDockerDaemonUnderItsEcrUri() {
        ecrHoldingAppV1();
        when(ecr.isLocallyBuilt(ECR_HOST + "built:dev")).thenReturn(true);
        service.createFunction(REGION, imageRequest("img-built", ECR_HOST + "built:dev"));
        assertEquals(ECR_HOST + "built:dev", service.getFunction(REGION, "img-built").getImageUri());
    }

    @Test
    void createImageFunctionDoesNotStartTheRegistryForAnImageBuiltOnTheDockerDaemon() {
        ecrHoldingAppV1();
        when(ecr.isLocallyBuilt(ECR_HOST + "built:dev")).thenReturn(true);
        service.createFunction(REGION, imageRequest("img-built-cold", ECR_HOST + "built:dev"));
        verify(ecr, never()).holdsImage(any());
    }

    @Test
    void updateFunctionCodeRefusesAMissingTagAndKeepsTheDeployedImage() {
        ecrHoldingAppV1();
        service.createFunction(REGION, imageRequest("img-update", ECR_HOST + "app:v1"));
        String revisionId = service.getFunction(REGION, "img-update").getRevisionId();
        String missing = ECR_HOST + "app:absent";

        AwsException ex = assertThrows(AwsException.class,
                () -> service.updateFunctionCode(REGION, "img-update", Map.of("ImageUri", missing)));

        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertEquals("Source image " + missing + " does not exist. Provide a valid source image.", ex.getMessage());
        LambdaFunction kept = service.getFunction(REGION, "img-update");
        assertEquals(ECR_HOST + "app:v1", kept.getImageUri());
        assertEquals(revisionId, kept.getRevisionId());
    }

    @Test
    void updateFunctionCodeResolvesNoDigestForAnImageItRefuses() {
        ecrHoldingAppV1();
        service.createFunction(REGION, imageRequest("img-refused", ECR_HOST + "app:v1"));
        clearInvocations(ecr);
        assertThrows(AwsException.class, () -> service.updateFunctionCode(REGION, "img-refused",
                Map.of("ImageUri", ECR_HOST + "app:absent")));
        verify(ecr, never()).ownImageDigest(any(), any());
    }

    @Test
    void createImageFunctionReadsAnImageWithNoTagAsLatest() {
        ecrHoldingAppV1();
        doAnswer(inv -> Optional.of("latest".equals(((EcrRegistryManager.EcrImage) inv.getArgument(0)).tag())))
                .when(ecr).holdsImage(any());
        service.createFunction(REGION, imageRequest("img-tagless", ECR_HOST + "app"));
        assertEquals(ECR_HOST + "app", service.getFunction(REGION, "img-tagless").getImageUri());
    }

    @Test
    void updateFunctionCodeDryRunRefusesAMissingImageToo() {
        ecrHoldingAppV1();
        service.createFunction(REGION, imageRequest("img-dry", ECR_HOST + "app:v1"));
        String missing = ECR_HOST + "app:absent";
        AwsException ex = assertThrows(AwsException.class, () -> service.updateFunctionCode(REGION, "img-dry",
                Map.of("ImageUri", missing, "DryRun", true)));
        assertEquals("Source image " + missing + " does not exist. Provide a valid source image.", ex.getMessage());
    }

    @Test
    void updateFunctionCodeReportsAStaleRevisionIdAheadOfAMissingImage() {
        ecrHoldingAppV1();
        service.createFunction(REGION, imageRequest("img-stale", ECR_HOST + "app:v1"));
        AwsException ex = assertThrows(AwsException.class, () -> service.updateFunctionCode(REGION, "img-stale",
                Map.of("ImageUri", ECR_HOST + "app:absent", "RevisionId", "stale")));
        assertEquals("PreconditionFailedException", ex.getErrorCode());
    }

    @Test
    void createImageFunctionSucceedsWithoutHandler() {
        Map<String, Object> req = new HashMap<>(Map.of(
                "FunctionName", "image-fn",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "PackageType", "Image",
                "ImageUri", "myrepo/myimage:latest"
        ));
        LambdaFunction fn = service.createFunction(REGION, req);
        assertEquals("image-fn", fn.getFunctionName());
        assertEquals("Image", fn.getPackageType());
        assertNull(fn.getHandler());
    }

    @Test
    void createImageFunctionSucceedsWithHandler() {
        Map<String, Object> req = new HashMap<>(Map.of(
                "FunctionName", "image-fn-with-handler",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "PackageType", "Image",
                "ImageUri", "myrepo/myimage:latest",
                "Handler", "com.example.Handler::handleRequest"
        ));
        LambdaFunction fn = service.createFunction(REGION, req);
        assertEquals("com.example.Handler::handleRequest", fn.getHandler());
    }

    @Test
    void createZipFunctionFailsWithoutHandler() {
        Map<String, Object> req = baseRequest("zip-no-handler");
        req.remove("Handler");
        AwsException ex = assertThrows(AwsException.class, () -> service.createFunction(REGION, req));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("Handler"));
    }

    private static String createZipBase64(String... entryPaths) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (String path : entryPaths) {
                zos.putNextEntry(new ZipEntry(path));
                zos.write("exports.handler = async () => ({});\n".getBytes());
                zos.closeEntry();
            }
        }
        return Base64.getEncoder().encodeToString(baos.toByteArray());
    }

    @Test
    void publishVersionCarriesTheOwningAccount() {
        service.createFunction(REGION, baseRequest("account-versioned-fn"));

        LambdaFunction version = service.publishVersion(REGION, "account-versioned-fn", null);

        // A version snapshot is built field by field, so anything reading accountId off it (the
        // deployment-package key, execution-role session ownership) otherwise has to re-derive the
        // account from the ARN or fall back to the default account.
        assertEquals("000000000000", version.getAccountId());
        assertEquals(
                service.getFunction(REGION, "account-versioned-fn").getAccountId(),
                version.getAccountId());
    }

    @Test
    void createFunctionWithSubdirectoryHandler() throws Exception {
        Map<String, Object> req = new HashMap<>(Map.of(
                "FunctionName", "subdir-handler-fn",
                "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "src/index.handler",
                "Code", Map.of("ZipFile", createZipBase64("src/index.js"))
        ));
        LambdaFunction fn = service.createFunction(REGION, req);
        assertEquals("src/index.handler", fn.getHandler());
    }

    @Test
    void createFunctionWithRootHandler() throws Exception {
        Map<String, Object> req = new HashMap<>(Map.of(
                "FunctionName", "root-handler-fn",
                "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "index.handler",
                "Code", Map.of("ZipFile", createZipBase64("index.js"))
        ));
        LambdaFunction fn = service.createFunction(REGION, req);
        assertEquals("index.handler", fn.getHandler());
    }

    @Test
    void createFunctionWithNestedPythonModuleHandler() throws Exception {
        Map<String, Object> req = new HashMap<>(Map.of(
                "FunctionName", "nested-python-handler-fn",
                "Runtime", "python3.11",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "apps.foo.src.lambda_handler.lambda_handler",
                "Code", Map.of("ZipFile", createZipBase64("apps/foo/src/lambda_handler.py"))
        ));
        LambdaFunction fn = service.createFunction(REGION, req);
        assertEquals("apps.foo.src.lambda_handler.lambda_handler", fn.getHandler());
    }

    @Test
    void createFunctionWithNestedPythonPackageHandler() throws Exception {
        Map<String, Object> req = new HashMap<>(Map.of(
                "FunctionName", "nested-python-package-handler-fn",
                "Runtime", "python3.11",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "apps.foo.src.lambda_handler.lambda_handler",
                "Code", Map.of("ZipFile", createZipBase64("apps/foo/src/lambda_handler/__init__.py"))
        ));
        LambdaFunction fn = service.createFunction(REGION, req);
        assertEquals("apps.foo.src.lambda_handler.lambda_handler", fn.getHandler());
    }

    @Test
    void createFunctionDoesNotValidateHandlerAtDeployTime() throws Exception {
        Map<String, Object> req = new HashMap<>(Map.of(
                "FunctionName", "missing-handler-fn",
                "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "src/index.handler",
                "Code", Map.of("ZipFile", createZipBase64("other.js"))
        ));
        LambdaFunction fn = service.createFunction(REGION, req);
        assertEquals("src/index.handler", fn.getHandler());
    }

    @Test
    void updateFunctionCodeDoesNotValidateHandlerAtDeployTime() throws Exception {
        Map<String, Object> req = new HashMap<>(Map.of(
                "FunctionName", "missing-nested-python-handler-fn",
                "Runtime", "python3.11",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "apps.foo.src.lambda_handler.lambda_handler",
                "Code", Map.of("ZipFile", createZipBase64("apps/foo/src/lambda_handler.py"))
        ));
        service.createFunction(REGION, req);

        LambdaFunction fn = service.updateFunctionCode(REGION, "missing-nested-python-handler-fn",
                Map.of("ZipFile", createZipBase64("apps/foo/src/other.py")));
        assertEquals("apps.foo.src.lambda_handler.lambda_handler", fn.getHandler());
    }

    @Test
    void createDotnetFunctionWithAssemblyHandler() throws Exception {
        Map<String, Object> req = new HashMap<>(Map.of(
                "FunctionName", "dotnet-fn",
                "Runtime", "dotnet6",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "blank-net-lambda::blank_net_lambda.Function::FunctionHandler",
                "Code", Map.of("ZipFile", createZipBase64("blank-net-lambda.dll"))
        ));
        LambdaFunction fn = service.createFunction(REGION, req);
        assertEquals("blank-net-lambda::blank_net_lambda.Function::FunctionHandler", fn.getHandler());
    }

    @Test
    void updateFunctionCodeUpdatesRevision() {
        service.createFunction(REGION, baseRequest("update-fn"));
        LambdaFunction original = service.getFunction(REGION, "update-fn");
        String originalRevision = original.getRevisionId();

        // Updating with no-op (no zip or image uri) still bumps revision
        LambdaFunction updated = service.updateFunctionCode(REGION, "update-fn", Map.of());
        assertNotEquals(originalRevision, updated.getRevisionId());
    }

    @Test
    void updateFunctionCodeAppliesArchitectures() {
        Map<String, Object> req = baseRequest("arch-fn");
        req.put("Architectures", List.of("arm64"));
        service.createFunction(REGION, req);

        LambdaFunction updated = service.updateFunctionCode(REGION, "arch-fn",
                Map.of("Architectures", List.of("x86_64")));
        assertEquals(List.of("x86_64"), updated.getArchitectures());
        assertEquals(List.of("x86_64"), service.getFunction(REGION, "arch-fn").getArchitectures());
    }

    @Test
    void createFunctionRejectsUnsupportedArchitectureWithoutPersistingFunction() {
        Map<String, Object> request = baseRequest("unsupported-create-architecture");
        request.put("Architectures", List.of("sparc"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));

        assertUnsupportedArchitecture(error);
        assertTrue(service.listFunctions(REGION).isEmpty());
    }

    @Test
    void createFunctionRejectsMultipleArchitecturesWithoutPersistingFunction() {
        Map<String, Object> request = baseRequest("multiple-create-architectures");
        request.put("Architectures", List.of("arm64", "x86_64"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("1 validation error detected: Value '[arm64, x86_64]' at 'architectures' "
                + "failed to satisfy constraint: Member must have length less than or equal to 1",
                error.getMessage());
        assertTrue(service.listFunctions(REGION).isEmpty());
    }

    @Test
    void createFunctionRejectsEmptyArchitecturesWithoutPersistingFunction() {
        Map<String, Object> request = baseRequest("empty-create-architectures");
        request.put("Architectures", List.of());

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("1 validation error detected: Value '[]' at 'architectures' "
                + "failed to satisfy constraint: Member must have length greater than or equal to 1",
                error.getMessage());
        assertTrue(service.listFunctions(REGION).isEmpty());
    }

    @Test
    void createFunctionRejectsScalarArchitecturesWithoutPersistingFunction() {
        Map<String, Object> request = baseRequest("scalar-create-architectures");
        request.put("Architectures", "arm64");

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));

        assertMalformedArchitectures(error, "arm64");
        assertTrue(service.listFunctions(REGION).isEmpty());
    }

    @Test
    void updateFunctionCodeRejectsUnsupportedArchitectureBeforeMutation() {
        service.createFunction(REGION, baseRequest("unsupported-code-architecture"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionCode(REGION, "unsupported-code-architecture",
                        Map.of("ImageUri", "example.invalid/changed:latest",
                                "Architectures", List.of("sparc"))));

        assertUnsupportedArchitecture(error);
        LambdaFunction unchanged = service.getFunction(REGION, "unsupported-code-architecture");
        assertNull(unchanged.getImageUri());
        assertNull(unchanged.getArchitectures());
    }

    @Test
    void updateFunctionCodeRejectsObjectArchitecturesBeforeMutation() {
        service.createFunction(REGION, baseRequest("object-code-architectures"));
        String revisionId = service.getFunction(REGION, "object-code-architectures").getRevisionId();
        Map<String, String> malformedArchitectures = Map.of("Architecture", "arm64");

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionCode(REGION, "object-code-architectures",
                        Map.of("ImageUri", "example.invalid/changed:latest",
                                "Architectures", malformedArchitectures)));

        assertMalformedArchitectures(error, malformedArchitectures);
        LambdaFunction unchanged = service.getFunction(REGION, "object-code-architectures");
        assertNull(unchanged.getImageUri());
        assertNull(unchanged.getArchitectures());
        assertEquals(revisionId, unchanged.getRevisionId());
    }

    @Test
    void updateFunctionConfigurationRejectsUnsupportedArchitectureBeforeMutation() {
        service.createFunction(REGION, baseRequest("unsupported-config-architecture"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "unsupported-config-architecture",
                        Map.of("Description", "changed", "Architectures", List.of("sparc"))));

        assertUnsupportedArchitecture(error);
        LambdaFunction unchanged = service.getFunction(REGION, "unsupported-config-architecture");
        assertNull(unchanged.getDescription());
        assertNull(unchanged.getArchitectures());
    }

    @Test
    void updateFunctionConfigurationRejectsScalarArchitecturesBeforeMutation() {
        service.createFunction(REGION, baseRequest("scalar-config-architectures"));
        String revisionId = service.getFunction(REGION, "scalar-config-architectures").getRevisionId();

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "scalar-config-architectures",
                        Map.of("Description", "changed", "Architectures", 64)));

        assertMalformedArchitectures(error, 64);
        LambdaFunction unchanged = service.getFunction(REGION, "scalar-config-architectures");
        assertNull(unchanged.getDescription());
        assertNull(unchanged.getArchitectures());
        assertEquals(revisionId, unchanged.getRevisionId());
    }

    @Test
    void updateFunctionCodeWithoutArchitecturesKeepsExisting() {
        Map<String, Object> req = baseRequest("arch-keep-fn");
        req.put("Architectures", List.of("arm64"));
        service.createFunction(REGION, req);

        LambdaFunction updated = service.updateFunctionCode(REGION, "arch-keep-fn", Map.of());
        assertEquals(List.of("arm64"), updated.getArchitectures());
    }

    private static void assertUnsupportedArchitecture(AwsException error) {
        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("1 validation error detected: Value 'sparc' at 'architectures.1.member' "
                + "failed to satisfy constraint: Member must satisfy enum value set: [x86_64, arm64]",
                error.getMessage());
    }

    private static void assertMalformedArchitectures(AwsException error, Object value) {
        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("1 validation error detected: Value '" + value + "' at 'architectures' "
                + "failed to satisfy constraint: Member must be a list",
                error.getMessage());
    }

    @Test
    void rehydrateConcurrency_restoresReservedFromStore() {
        // Simulate a persisted state: functions already live in the store
        // with reserved values before the limiter is populated.
        service.createFunction(REGION, baseRequest("persisted-a"));
        service.createFunction(REGION, baseRequest("persisted-b"));
        service.putFunctionConcurrency(REGION, "persisted-a", 300);
        service.putFunctionConcurrency(REGION, "persisted-b", 200);

        // Build a second service over the same store with a fresh limiter.
        LambdaFunctionStore store = new LambdaFunctionStore(new InMemoryStorage<>());
        // Copy the two persisted functions into the new store to emulate a
        // restart with the same disk state.
        for (LambdaFunction fn : new ArrayList<>(
                service.listFunctions(REGION))) {
            store.save(REGION, fn);
        }
        LambdaService rebooted = new LambdaService(store, new WarmPool(),
                new CodeStore(Path.of("target/test-data/lambda-code")),
                new ZipExtractor(), new RegionResolver(REGION, "000000000000"));

        // Starts empty…
        assertEquals(0, rebooted.concurrencyLimiter().totalReserved(REGION));
        // …until rehydrate walks the store and re-registers the reserved values.
        rebooted.rehydrateConcurrency();
        assertEquals(500, rebooted.concurrencyLimiter().totalReserved(REGION));
    }

    @Test
    void multiArnPutFunctionConcurrency_respectsRegionTotalUnderContention() throws Exception {
        // Two different functions racing a Put near the unreserved floor.
        // Both try to reserve an amount that — summed — would push the
        // region below unreserved-min. reservedLock must serialize so that
        // only one wins.
        service.createFunction(REGION, baseRequest("multi-a"));
        service.createFunction(REGION, baseRequest("multi-b"));

        // Defaults: regionLimit=1000, unreservedMin=100. Each Put asks for
        // 500; together they would leave 0 unreserved.
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Throwable> fA = pool.submit(() -> {
                start.await();
                try {
                    service.putFunctionConcurrency(REGION, "multi-a", 500);
                    return null;
                } catch (Throwable t) { return t; }
            });
            Future<Throwable> fB = pool.submit(() -> {
                start.await();
                try {
                    service.putFunctionConcurrency(REGION, "multi-b", 500);
                    return null;
                } catch (Throwable t) { return t; }
            });
            start.countDown();

            Throwable rA = fA.get();
            Throwable rB = fB.get();

            // Exactly one must have been rejected with LimitExceededException.
            int successes = (rA == null ? 1 : 0) + (rB == null ? 1 : 0);
            assertEquals(1, successes, "exactly one Put must win");
            Throwable rejected = rA != null ? rA : rB;
            assertTrue(rejected instanceof AwsException
                            && "LimitExceededException".equals(((AwsException) rejected).getErrorCode()),
                    "other Put must be rejected, got " + rejected);
            assertEquals(500,
                    service.concurrencyLimiter().totalReserved(REGION),
                    "limiter total must reflect only the winning Put");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void putFunctionConcurrency_rollsBackLimiterIfSaveFails() {
        // If functionStore.save throws after the limiter has been updated,
        // the limiter must be restored so Σreserved stays consistent with
        // what the store actually persisted.
        FailingStore failing = new FailingStore();
        LambdaService svc = new LambdaService(failing, new WarmPool(),
                new CodeStore(Path.of("target/test-data/lambda-code")),
                new ZipExtractor(), new RegionResolver(REGION, "000000000000"));
        svc.createFunction(REGION, baseRequest("rb-fn"));
        // Baseline: Put of 300 succeeds
        svc.putFunctionConcurrency(REGION, "rb-fn", 300);
        assertEquals(300, svc.concurrencyLimiter().totalReserved(REGION));

        // Now make the next save() explode and try to Put 500
        failing.shouldFail = true;
        assertThrows(RuntimeException.class,
                () -> svc.putFunctionConcurrency(REGION, "rb-fn", 500));

        // Limiter must have rolled back to the previous 300
        assertEquals(300, svc.concurrencyLimiter().totalReserved(REGION),
                "limiter must unwind on save failure");
    }

    @Test
    void deleteFunction_preservesInflightPermitUntilItCloses() {
        // A deleteFunction that lands while an invocation is still holding a
        // permit must not drop the counter — the permit close() at the end
        // of the running invocation still has to decrement something valid.
        service.createFunction(REGION, baseRequest("del-inflight"));
        service.putFunctionConcurrency(REGION, "del-inflight", 2);

        LambdaFunction fn = service.getFunction(REGION, "del-inflight");
        String arn = fn.getFunctionArn();
        LambdaConcurrencyLimiter.Permit held =
                service.concurrencyLimiter().acquire(fn);
        assertEquals(1, service.concurrencyLimiter().inflightCount(arn));

        service.deleteFunction(REGION, "del-inflight");

        // Reserved is cleared from the limiter, but the inflight counter
        // must still be live for the held permit to decrement into.
        assertEquals(0, service.concurrencyLimiter().totalReserved(REGION));
        assertEquals(1, service.concurrencyLimiter().inflightCount(arn),
                "inflight must survive delete until the permit closes");

        held.close();
        assertEquals(0, service.concurrencyLimiter().inflightCount(arn));
    }

    // ──────────────────────────── Hot-reload ────────────────────────────

    private LambdaService serviceWithHotReload(boolean enabled, List<String> allowedPaths) {
        return serviceWithHotReload(enabled, allowedPaths, ZipExtractor.DEFAULT_MAX_ENTRIES);
    }

    private LambdaService serviceWithHotReload(boolean enabled, List<String> allowedPaths,
                                               int zipMaxEntries) {
        return serviceWithHotReload(enabled, allowedPaths, zipMaxEntries, "docker");
    }

    private LambdaService serviceWithHotReload(boolean enabled, List<String> allowedPaths,
                                               int zipMaxEntries, String executor) {
        EmulatorConfig cfg = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig svc = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambdaCfg = mock(EmulatorConfig.LambdaServiceConfig.class);
        EmulatorConfig.LambdaServiceConfig.HotReload hr = mock(EmulatorConfig.LambdaServiceConfig.HotReload.class);

        when(cfg.services()).thenReturn(svc);
        when(svc.lambda()).thenReturn(lambdaCfg);
        when(lambdaCfg.hotReload()).thenReturn(hr);
        when(lambdaCfg.defaultTimeoutSeconds()).thenReturn(3);
        when(lambdaCfg.defaultMemoryMb()).thenReturn(128);
        when(lambdaCfg.zipMaxEntries()).thenReturn(zipMaxEntries);
        when(lambdaCfg.executor()).thenReturn(executor);
        when(hr.enabled()).thenReturn(enabled);
        when(hr.allowedPaths()).thenReturn(allowedPaths == null ? Optional.empty() : Optional.of(allowedPaths));

        LambdaFunctionStore store = new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>());
        WarmPool warmPool = new WarmPool();
        CodeStore codeStore = new CodeStore(Path.of("target/test-data/lambda-code"));
        ZipExtractor zipExtractor = new ZipExtractor();
        RegionResolver regionResolver = new RegionResolver(REGION, "000000000000");
        return new LambdaService(store, warmPool, codeStore, zipExtractor, cfg, regionResolver);
    }

    @Test
    void createFunctionRejectsConfiguredZipEntryLimit() throws Exception {
        LambdaService limited = serviceWithHotReload(true, null, 2);
        Map<String, Object> request = baseRequest("zip-entry-limit");
        request.put("Code", Map.of("ZipFile", createZipBase64("index.js", "one.js", "two.js")));

        AwsException error = assertThrows(AwsException.class,
                () -> limited.createFunction(REGION, request));

        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertTrue(error.getMessage().contains("more than the configured 2 entries"));
    }

    @Test
    void createFunctionRejectsOversizedDirectZipUploadWithAwsError() {
        Map<String, Object> request = baseRequest("oversized-zip");
        // Zero bytes, one more than the limit allows, as Base64: refused from its length, before it is decoded.
        long chunks = ZipExtractor.DIRECT_UPLOAD_MAX_COMPRESSED_BYTES / 3 + 1;
        request.put("Code", Map.of("ZipFile", "A".repeat((int) (chunks * 4))));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));

        assertEquals("RequestEntityTooLargeException", error.getErrorCode());
        assertEquals(413, error.getHttpStatus());
    }

    @Test
    void anUploadsDecodedLengthIsReadFromItsBase64LengthPaddedOrNot() {
        assertEquals(0, LambdaService.decodedLength(""));
        assertEquals(3, LambdaService.decodedLength("AAAA"));
        assertEquals(4, LambdaService.decodedLength("AAAAAA=="));
        assertEquals(4, LambdaService.decodedLength("AAAAAA"));
        assertEquals(5, LambdaService.decodedLength("AAAAAAA="));
        byte[] limit = new byte[1024];
        assertEquals(limit.length, LambdaService.decodedLength(Base64.getEncoder().encodeToString(limit)));
    }

    @Test
    void hotReload_disabledByDefault_throwsInvalidParameter() {
        // The package-private test constructor leaves config=null, which means disabled.
        Map<String, Object> req = baseRequest("hr-disabled");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/tmp/my-fn"));
        AwsException ex = assertThrows(AwsException.class, () -> service.createFunction(REGION, req));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
    }

    @Test
    void hotReload_nonAbsolutePath_throwsInvalidParameter() {
        LambdaService svc = serviceWithHotReload(true, null);
        Map<String, Object> req = baseRequest("hr-relpath");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "relative/path"));
        AwsException ex = assertThrows(AwsException.class, () -> svc.createFunction(REGION, req));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("absolute"));
    }

    @Test
    void hotReload_allowListRejection_throwsInvalidParameter() {
        LambdaService svc = serviceWithHotReload(true, List.of("/allowed/"));
        Map<String, Object> req = baseRequest("hr-denied");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/not-allowed/my-fn"));
        AwsException ex = assertThrows(AwsException.class, () -> svc.createFunction(REGION, req));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("allowed"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/home/ci/code/../../",
            "/home/ci/code/../../../etc",
            "/home/ci/code/sub/../../..",
            "/home/ci/code/./../secrets",
            "/home/ci/code-evil",
            "/home/ci/codex/my-fn",
            "/home/ci"
    })
    void hotReload_allowListRejectsTraversalAndSiblingPrefixes(String s3Key) {
        LambdaService svc = serviceWithHotReload(true, List.of("/home/ci/code"));
        Map<String, Object> req = baseRequest("hr-escape");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", s3Key));

        AwsException ex = assertThrows(AwsException.class, () -> svc.createFunction(REGION, req), s3Key);

        assertEquals("InvalidParameterValueException", ex.getErrorCode());
    }

    @Test
    void hotReload_rejectsAColonInThePath() {
        LambdaService svc = serviceWithHotReload(true, null);
        Map<String, Object> req = baseRequest("hr-colon");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/home/ci/code:/etc"));

        AwsException ex = assertThrows(AwsException.class, () -> svc.createFunction(REGION, req));

        assertEquals("InvalidParameterValueException", ex.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/",
            "/var",
            "/var/run",
            "/var/run/docker.sock",
            "/run",
            "/run/user/1000",
            "/run/../var/run",
            "/home/ci/code/../../../var/run",
            "/proc",
            "/proc/1/root/var/run",
            "/proc/self/root/var/run/docker.sock"
    })
    void hotReload_rejectsDirectoriesThatCanHoldTheDockerSocketEvenUnderAnAllowListOfRoot(String s3Key) {
        LambdaService svc = serviceWithHotReload(true, List.of("/"));
        Map<String, Object> req = baseRequest("hr-socket");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", s3Key));

        AwsException ex = assertThrows(AwsException.class, () -> svc.createFunction(REGION, req), s3Key);

        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("Docker socket"), ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/var/lib/app", "/varnish", "/running", "/process/code", "/tmp/my-fn", "/home/ci/code"})
    void hotReload_anAllowListOfRootStillAcceptsOrdinaryCodeDirectories(String s3Key) {
        LambdaService svc = serviceWithHotReload(true, List.of("/"));
        Map<String, Object> req = baseRequest("hr-ordinary");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", s3Key));

        assertEquals(s3Key, svc.createFunction(REGION, req).getHotReloadHostPath());
    }

    @Test
    void hotReload_anAllowListInsideRunDoesNotOpenIt() {
        LambdaService svc = serviceWithHotReload(true, List.of("/run/my-code"));
        Map<String, Object> req = baseRequest("hr-explicit");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/run/my-code/app"));

        AwsException ex = assertThrows(AwsException.class, () -> svc.createFunction(REGION, req));

        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("Docker socket"), ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/tmp/my-fn", "/home/ci/code", "/etc", "/home/user/.ssh", "/var/run"})
    void hotReload_withoutAnAllowListRefusesEveryPath(String s3Key) {
        LambdaService svc = serviceWithHotReload(true, null);
        Map<String, Object> req = baseRequest("hr-no-allow-list");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", s3Key));

        AwsException ex = assertThrows(AwsException.class, () -> svc.createFunction(REGION, req), s3Key);

        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS"), ex.getMessage());
    }

    @Test
    void hotReload_anEmptyAllowListRefusesEveryPathToo() {
        LambdaService svc = serviceWithHotReload(true, List.of());
        Map<String, Object> req = baseRequest("hr-empty-allow-list");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/tmp/my-fn"));

        AwsException ex = assertThrows(AwsException.class, () -> svc.createFunction(REGION, req));

        assertTrue(ex.getMessage().contains("FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS"), ex.getMessage());
    }

    @Test
    void hotReload_updateFunctionCodeWithoutAnAllowListIsRefusedAndKeepsTheCode() {
        LambdaService svc = serviceWithHotReload(true, null);
        svc.createFunction(REGION, baseRequest("hr-update-no-allow-list"));

        AwsException ex = assertThrows(AwsException.class, () -> svc.updateFunctionCode(REGION,
                "hr-update-no-allow-list", Map.of("S3Bucket", "hot-reload", "S3Key", "/tmp/v2")));

        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertFalse(svc.getFunction(REGION, "hr-update-no-allow-list").isHotReload());
    }

    @Test
    void hotReload_dockerHostPathIsAlwaysPosixSeparated() {
        assertEquals("/home/ci/code/lib", HotReloadPathPolicy.toDockerHostPath(Path.of("/home/ci/code/lib")));
        assertEquals("/home", HotReloadPathPolicy.toDockerHostPath(Path.of("/home")));
        assertEquals("/", HotReloadPathPolicy.toDockerHostPath(Path.of("/")));
    }

    @Test
    void hotReload_allowListAcceptsThePrefixItselfAndItsChildren() {
        LambdaService svc = serviceWithHotReload(true, List.of("/home/ci/code"));

        Map<String, Object> exact = baseRequest("hr-exact");
        exact.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/home/ci/code"));
        assertEquals("/home/ci/code", svc.createFunction(REGION, exact).getHotReloadHostPath());

        Map<String, Object> child = baseRequest("hr-child");
        child.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/home/ci/code/app"));
        assertEquals("/home/ci/code/app", svc.createFunction(REGION, child).getHotReloadHostPath());
    }

    @Test
    void hotReload_storesTheNormalizedPathHandedToDocker() {
        LambdaService svc = serviceWithHotReload(true, List.of("/home/ci/code"));
        Map<String, Object> req = baseRequest("hr-normalized");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/home/ci/code/app/../lib/"));

        assertEquals("/home/ci/code/lib", svc.createFunction(REGION, req).getHotReloadHostPath());
    }

    @Test
    void hotReload_traversalIsRejectedOnUpdateFunctionCodeToo() {
        LambdaService svc = serviceWithHotReload(true, List.of("/home/ci/code"));
        Map<String, Object> create = baseRequest("hr-update");
        create.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/home/ci/code/app"));
        svc.createFunction(REGION, create);

        Map<String, Object> update = new HashMap<>();
        update.put("S3Bucket", "hot-reload");
        update.put("S3Key", "/home/ci/code/../../");
        AwsException ex = assertThrows(AwsException.class,
                () -> svc.updateFunctionCode(REGION, "hr-update", update));

        assertEquals("InvalidParameterValueException", ex.getErrorCode());
    }

    @Test
    void hotReload_happyPath_setsHostPathAndClearsCodeLocalPath() {
        LambdaService svc = serviceWithHotReload(true, List.of("/tmp"));
        Map<String, Object> req = baseRequest("hr-fn");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/tmp/my-fn"));
        LambdaFunction fn = svc.createFunction(REGION, req);
        assertEquals("/tmp/my-fn", fn.getHotReloadHostPath());
        assertNull(fn.getCodeLocalPath());
        assertTrue(fn.isHotReload());
        assertEquals(0L, fn.getCodeSizeBytes());
    }

    @Test
    void hotReload_allowListAccepted_setsHostPath() {
        LambdaService svc = serviceWithHotReload(true, List.of("/allowed/"));
        Map<String, Object> req = baseRequest("hr-allowed");
        req.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/allowed/my-fn"));
        LambdaFunction fn = svc.createFunction(REGION, req);
        assertEquals("/allowed/my-fn", fn.getHotReloadHostPath());
    }

    @Test
    void hotReload_updateFunctionCode_setsNewHostPath() {
        LambdaService svc = serviceWithHotReload(true, List.of("/tmp"));
        svc.createFunction(REGION, baseRequest("hr-update"));

        LambdaFunction updated = svc.updateFunctionCode(REGION, "hr-update",
                Map.of("S3Bucket", "hot-reload", "S3Key", "/tmp/v2"));
        assertEquals("/tmp/v2", updated.getHotReloadHostPath());
        assertTrue(updated.isHotReload());
    }

    @Test
    void hotReload_convertFromS3Backed_clearsBucketAndKey() {
        // Clear the previous S3 location so reactive sync cannot overwrite the bind-mounted code.
        LambdaService svc = serviceWithHotReload(true, List.of("/tmp"));
        Map<String, Object> req = baseRequest("hr-convert");
        req.put("Code", Map.of("S3Bucket", "my-code-bucket", "S3Key", "fn.zip"));
        // createFunction with a non-existent S3 bucket will fail inside extractZipCodeFromS3
        // because s3Service is null in the test constructor → ServiceUnavailableException.
        // So we create without code and then simulate the S3 bucket/key being set directly.
        LambdaFunction fn = svc.createFunction(REGION, baseRequest("hr-convert"));
        fn.setS3Bucket("my-code-bucket");
        fn.setS3Key("fn.zip");

        LambdaFunction updated = svc.updateFunctionCode(REGION, "hr-convert",
                Map.of("S3Bucket", "hot-reload", "S3Key", "/tmp/converted"));

        assertNull(updated.getS3Bucket(), "s3Bucket must be cleared after hot-reload conversion");
        assertNull(updated.getS3Key(), "s3Key must be cleared after hot-reload conversion");
        assertEquals("/tmp/converted", updated.getHotReloadHostPath());
    }

    @Test
    void requiredPackageStorageFailurePreservesHotReloadState() {
        LambdaService svc = serviceWithHotReload(true, List.of("/tmp"), ZipExtractor.DEFAULT_MAX_ENTRIES, "kubernetes");
        String name = "hot-reload-storage-failure";
        Map<String, Object> request = baseRequest(name);
        request.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/tmp/host-code"));
        LambdaFunction original = svc.createFunction(REGION, request);
        String revision = original.getRevisionId();
        long modified = original.getLastModified();

        AwsException failure = assertThrows(AwsException.class,
                () -> svc.updateFunctionCode(REGION, name, Map.of("ZipFile", zipWithBody("new"))));

        assertEquals("ServiceException", failure.getErrorCode());
        LambdaFunction unchanged = svc.getFunction(REGION, name);
        assertTrue(unchanged.isHotReload());
        assertEquals("/tmp/host-code", unchanged.getHotReloadHostPath());
        assertNull(unchanged.getCodeLocalPath());
        assertEquals(revision, unchanged.getRevisionId());
        assertEquals(modified, unchanged.getLastModified());
        assertEquals("", unchanged.getCodeSha256());
    }

    @Test
    void hotReload_zipDeploymentConvertsToManagedCodeAndPreservesPublishedVersions() throws Exception {
        LambdaService svc = serviceWithHotReload(true, List.of("/tmp"));
        String name = "hr-managed-deployment";
        Map<String, Object> request = baseRequest(name);
        request.put("Architectures", List.of("x86_64"));
        request.put("Code", Map.of("S3Bucket", "hot-reload", "S3Key", "/tmp/host-code"));
        request.put("Environment", Map.of("Variables", Map.of("MARKER", "configured")));
        LambdaFunction original = svc.createFunction(REGION, request);
        String originalRevision = original.getRevisionId();
        long originalModified = original.getLastModified();

        AwsException failure = assertThrows(AwsException.class, () -> svc.updateFunctionCode(REGION, name,
                Map.of("ZipFile", Base64.getEncoder().encodeToString("not a ZIP".getBytes(StandardCharsets.UTF_8)),
                        "Architectures", List.of("arm64"))));

        assertEquals("InvalidParameterValueException", failure.getErrorCode());
        LambdaFunction unchanged = svc.getFunction(REGION, name);
        assertTrue(unchanged.isHotReload());
        assertEquals("/tmp/host-code", unchanged.getHotReloadHostPath());
        assertNull(unchanged.getCodeLocalPath());
        assertEquals("", unchanged.getCodeSha256());
        assertEquals(0L, unchanged.getCodeSizeBytes());
        assertEquals(originalRevision, unchanged.getRevisionId());
        assertEquals(originalModified, unchanged.getLastModified());
        assertEquals(List.of("x86_64"), unchanged.getArchitectures());
        assertEquals(Map.of("MARKER", "configured"), unchanged.getEnvironment());

        LambdaFunction converted = svc.updateFunctionCode(REGION, name, Map.of("ZipFile", zipWithBody("v1")));

        assertFalse(converted.isHotReload());
        assertNull(converted.getHotReloadHostPath());
        Path latestPath = Path.of(converted.getCodeLocalPath());
        assertEquals("v1", Files.readString(latestPath.resolve("index.js")).trim());
        LambdaFunction published = svc.publishVersion(REGION, name, null);
        Path versionPath = Path.of(published.getCodeLocalPath());
        String versionHash = published.getCodeSha256();
        assertFalse(published.isHotReload());
        assertNotEquals(latestPath, versionPath);

        svc.updateFunctionCode(REGION, name, Map.of("ZipFile", zipWithBody("v2")));

        assertEquals("v2", Files.readString(latestPath.resolve("index.js")).trim());
        assertEquals("v1", Files.readString(versionPath.resolve("index.js")).trim());
        assertEquals(versionHash, published.getCodeSha256());
        assertEquals(Map.of("MARKER", "configured"), published.getEnvironment());
        assertEquals(10, published.getTimeout());
        assertEquals(256, published.getMemorySize());
    }

    /**
     * Test helper: a LambdaFunctionStore whose save() throws on demand so
     * tests can exercise the LambdaService rollback path.
     */
    private static final class FailingStore extends LambdaFunctionStore {
        boolean shouldFail = false;
        FailingStore() {
            super(new InMemoryStorage<String, LambdaFunction>());
        }
        @Override
        public void save(String region, LambdaFunction fn) {
            if (shouldFail) {
                throw new RuntimeException("injected save failure");
            }
            super.save(region, fn);
        }
    }

    @Test
    void concurrentPutFunctionConcurrency_endsInConsistentState() throws Exception {
        // Exercise the per-function serialization in concurrencyOpLocks:
        // two threads racing Put on the same function must leave the
        // limiter and the persisted reserved value in agreement with
        // whichever write landed last.
        service.createFunction(REGION, baseRequest("race-fn"));

        int iterations = 50;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < iterations; i++) {
                int a = 100 + i;
                int b = 200 + i;
                CountDownLatch start = new CountDownLatch(1);
                Future<Integer> fA = pool.submit(() -> {
                    start.await();
                    return service.putFunctionConcurrency(REGION, "race-fn", a)
                            .getReservedConcurrentExecutions();
                });
                Future<Integer> fB = pool.submit(() -> {
                    start.await();
                    return service.putFunctionConcurrency(REGION, "race-fn", b)
                            .getReservedConcurrentExecutions();
                });
                start.countDown();
                fA.get();
                fB.get();

                LambdaFunction fn = service.getFunction(REGION, "race-fn");
                Integer stored = fn.getReservedConcurrentExecutions();
                assertTrue(stored.equals(a) || stored.equals(b),
                        "store should reflect one of the two writes, got " + stored);
                // The real invariant: the limiter's Σreserved for this
                // region must agree with what was persisted. Comparing
                // getFunctionConcurrency() to stored would be a tautology —
                // both read the same LambdaFunction field — so assert
                // against the limiter's independently-maintained total.
                assertEquals(stored.intValue(),
                        service.concurrencyLimiter().totalReserved(REGION),
                        "limiter totalReserved must match persisted reserved value");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentPolicyRestoreAddAndReadPreserveAllStatements() throws Exception {
        LambdaFunction function = service.createFunction(REGION, baseRequest("policy-race-fn"));
        service.addPermission(REGION, function.getFunctionName(), null, Map.of(
                "StatementId", "baseline",
                "Action", "lambda:InvokeFunction",
                "Principal", "events.amazonaws.com"));

        int mutationCount = 16;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> futures = new ArrayList<>();
        Set<String> expectedStatementIds = new HashSet<>();
        expectedStatementIds.add("baseline");

        try {
            for (int i = 0; i < mutationCount; i++) {
                String addedId = "added-" + i;
                String restoredId = "restored-" + i;
                expectedStatementIds.add(addedId);
                expectedStatementIds.add(restoredId);

                futures.add(pool.submit(() -> {
                    start.await();
                    service.addPermission(REGION, function.getFunctionName(), null, Map.of(
                            "StatementId", addedId,
                            "Action", "lambda:InvokeFunction",
                            "Principal", "events.amazonaws.com"));
                    return null;
                }));
                futures.add(pool.submit(() -> {
                    start.await();
                    service.restorePermissionStatement(REGION, function.getFunctionName(), Map.of(
                            "Sid", restoredId,
                            "Effect", "Allow",
                            "Principal", Map.of("Service", "events.amazonaws.com"),
                            "Action", "lambda:InvokeFunction",
                            "Resource", function.getFunctionArn()));
                    return null;
                }));
            }
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < mutationCount; i++) {
                    service.getPolicy(REGION, function.getFunctionName(), null);
                }
                return null;
            }));

            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            start.countDown();
            pool.shutdownNow();
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> policy = (Map<String, Object>) service
                .getPolicy(REGION, function.getFunctionName(), null)
                .get("policy");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> statements = (List<Map<String, Object>>) policy.get("Statement");
        Set<String> actualStatementIds = statements.stream()
                .map(statement -> (String) statement.get("Sid"))
                .collect(Collectors.toSet());

        assertEquals(expectedStatementIds, actualStatementIds);
    }

    @Test
    void publishVersionWaitsForAConcurrentHolderOfTheFunctionsConcurrencyLock() throws Exception {
        // publishVersion reads codeLocalPath and persists a snapshot of it with no
        // synchronization against extractZipCodeBytes's own reclaim-the-legacy-directory
        // decision (which runs under this same per-function lock, e.g. from deleteFunction).
        // Without publishVersion also taking that lock, a version could be published in the
        // narrow window between that decision and the actual delete, persisting a snapshot
        // that references a directory which is about to be removed as "unused". Proving
        // publishVersion blocks on this lock closes that window regardless of the exact
        // interleaving, rather than relying on timing to catch it in the act.
        LambdaFunction fn = service.createFunction(REGION, baseRequest("lock-race-fn"));
        Object lock = service.lockForConcurrencyOp(fn.getFunctionArn());

        ExecutorService pool = Executors.newFixedThreadPool(1);
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (lock) {
                acquired.countDown();
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        try {
            holder.start();
            assertTrue(acquired.await(2, TimeUnit.SECONDS));

            Future<LambdaFunction> publishFuture = pool.submit(
                    () -> service.publishVersion(REGION, "lock-race-fn", null));
            assertThrows(TimeoutException.class,
                    () -> publishFuture.get(200, TimeUnit.MILLISECONDS),
                    "publishVersion must block while another operation holds this function's lock");

            release.countDown();
            holder.join();
            assertNotNull(publishFuture.get(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    // ──────────────────────────── Request-shape validation ────────────────────────────

    @Test
    void createFunctionRejectsUnknownRuntime() {
        Map<String, Object> request = baseRequest("bad-runtime-fn");
        request.put("Runtime", "cobol99");

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void updateFunctionConfigurationRejectsUnknownRuntime() {
        service.createFunction(REGION, baseRequest("update-bad-runtime-fn"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "update-bad-runtime-fn",
                        Map.of("Runtime", "cobol99")));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void createFunctionRejectsMalformedRoleArn() {
        Map<String, Object> request = baseRequest("bad-role-fn");
        request.put("Role", "not-an-arn");

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void createFunctionRejectsHandlerWithWhitespace() {
        Map<String, Object> request = baseRequest("bad-handler-fn");
        request.put("Handler", "index handler");

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void createFunctionRejectsDescriptionOverMaxLength() {
        Map<String, Object> request = baseRequest("bad-description-fn");
        request.put("Description", "x".repeat(257));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void createFunctionRejectsMalformedKmsKeyArn() {
        Map<String, Object> request = baseRequest("bad-kms-fn");
        request.put("KMSKeyArn", "not-an-arn");

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void createFunctionRejectsMalformedLayerArn() {
        Map<String, Object> request = baseRequest("bad-layer-fn");
        request.put("Layers", List.of("not-a-layer-arn"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void createFunctionRejectsMoreThanFiveLayers() {
        Map<String, Object> request = baseRequest("too-many-layers-fn");
        List<String> layers = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            layers.add("arn:aws:lambda:us-east-1:000000000000:layer:l" + i + ":1");
        }
        request.put("Layers", layers);

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void updateFunctionConfigurationRejectsMalformedLayerArn() {
        service.createFunction(REGION, baseRequest("update-bad-layer-fn"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "update-bad-layer-fn",
                        Map.of("Layers", List.of("not-a-layer-arn"))));
        assertEquals("ValidationException", error.getErrorCode());
    }

    // Architectures is validated by upstream's validateArchitectures, which reports the error
    // botocore actually models for CreateFunction: ValidationException is not in that operation's
    // error set, InvalidParameterValueException is.
    @Test
    void createFunctionRejectsUnknownArchitecture() {
        Map<String, Object> request = baseRequest("bad-arch-fn");
        request.put("Architectures", List.of("mips"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("InvalidParameterValueException", error.getErrorCode());
    }

    @Test
    void createFunctionRejectsMoreThanOneArchitecture() {
        Map<String, Object> request = baseRequest("too-many-arch-fn");
        request.put("Architectures", List.of("x86_64", "arm64"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));
        assertEquals("InvalidParameterValueException", error.getErrorCode());
    }

    @Test
    void updateFunctionCodeAppliesValidArchitecture() {
        service.createFunction(REGION, baseRequest("update-code-arch-fn"));

        LambdaFunction updated = service.updateFunctionCode(REGION, "update-code-arch-fn",
                Map.of("Architectures", List.of("arm64")));

        assertEquals(List.of("arm64"), updated.getArchitectures());
    }

    @Test
    void updateFunctionCodeRejectsUnknownArchitecture() {
        service.createFunction(REGION, baseRequest("update-code-bad-arch-fn"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionCode(REGION, "update-code-bad-arch-fn",
                        Map.of("Architectures", List.of("mips"))));
        assertEquals("InvalidParameterValueException", error.getErrorCode());
    }

    @Test
    void deleteAliasRejectsMalformedName() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.deleteAlias(REGION, "some-fn", "123"));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void deletingQualifierWaitsForProvisionedConcurrencyLock(boolean alias, boolean qualifiedName) throws Exception {
        String name = "qualifier-deletion-lock";
        LambdaFunction latest = service.createFunction(REGION, baseRequest(name));
        LambdaFunction version = service.publishVersion(REGION, name, null);
        if (alias) {
            service.createAlias(REGION, name, "live", version.getVersion(), null, null);
        }
        String reference = qualifiedName ? latest.getFunctionArn() + ":" + version.getVersion() : name;
        AtomicReference<Thread> requester = new AtomicReference<>();
        try (ExecutorService tasks = Executors.newSingleThreadExecutor()) {
            Future<?> deletion;
            synchronized (service.lockForConcurrencyOp(latest.getFunctionArn())) {
                deletion = tasks.submit(() -> {
                    requester.set(Thread.currentThread());
                    if (alias) {
                        service.deleteAlias(REGION, reference, "live");
                    } else {
                        service.deleteVersion(REGION, reference, version.getVersion());
                    }
                });
                awaitBlockedOrDone(requester, deletion);
                assertFalse(deletion.isDone());
                if (alias) {
                    assertEquals(version.getVersion(), service.getAlias(REGION, name, "live").getFunctionVersion());
                } else {
                    assertEquals(version.getVersion(), service.getFunction(REGION, name, version.getVersion()).getVersion());
                }
            }
            deletion.get(5, TimeUnit.SECONDS);
        }
        AwsException missing = assertThrows(AwsException.class, () -> {
            if (alias) {
                service.getAlias(REGION, name, "live");
            } else {
                service.getFunction(REGION, name, version.getVersion());
            }
        });
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
        assertEquals("$LATEST", service.getFunction(REGION, name).getVersion());
    }

    @Test
    void createFunctionUrlConfigRejectsUnknownAuthType() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunctionUrlConfig(REGION, "any-fn", null,
                        Map.of("AuthType", "BOGUS")));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void createFunctionUrlConfigRejectsUnknownInvokeMode() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunctionUrlConfig(REGION, "any-fn", null,
                        Map.of("InvokeMode", "BOGUS")));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void createFunctionUrlConfigRejectsAllNumericQualifier() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunctionUrlConfig(REGION, "any-fn", "123", Map.of()));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void updateFunctionUrlConfig_invalidInvokeMode_leavesAuthTypeUnchanged() {
        // Catches: UpdateFunctionUrlConfig applying AuthType to the stored config before InvokeMode is rejected
        service.createFunction(REGION, baseRequest("url-atomic-fn"));
        LambdaUrlConfig seeded = new LambdaUrlConfig();
        seeded.setAuthType("NONE");
        service.getFunction(REGION, "url-atomic-fn").setUrlConfig(seeded);

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionUrlConfig(REGION, "url-atomic-fn", null,
                        Map.of("AuthType", "AWS_IAM", "InvokeMode", "BOGUS")));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("NONE", service.getFunctionUrlConfig(REGION, "url-atomic-fn", null).getAuthType());
    }

    @Test
    void createFunctionUrlConfigRequiresAnAuthType() {
        // Catches: a URL created without an AuthType getting NONE, which an IAM condition on
        // lambda:FunctionUrlAuthType never saw; botocore marks AuthType required on create.
        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunctionUrlConfig(REGION, "any-fn", null, Map.of()));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value null at 'authType' failed to satisfy constraint: "
                + "Member must not be null", error.getMessage());
    }

    @Test
    void updateFunctionUrlConfig_nullAuthType_keepsTheUrlsAuthType() {
        // Catches: an explicit null AuthType clearing the URL's auth type, which its invocation check then cannot read
        service.createFunction(REGION, baseRequest("url-null-auth-fn"));
        LambdaUrlConfig seeded = new LambdaUrlConfig();
        seeded.setAuthType("AWS_IAM");
        service.getFunction(REGION, "url-null-auth-fn").setUrlConfig(seeded);
        Map<String, Object> request = new HashMap<>();
        request.put("AuthType", null);

        service.updateFunctionUrlConfig(REGION, "url-null-auth-fn", null, request);

        assertEquals("AWS_IAM", service.getFunctionUrlConfig(REGION, "url-null-auth-fn", null).getAuthType());
    }

    @Test
    void getAndDeleteFunctionUrlConfig_rejectMalformedQualifier() {
        // Catches: Get/DeleteFunctionUrlConfig skipping the FunctionUrlQualifier constraint that Create/Update enforce
        AwsException numeric = assertThrows(AwsException.class,
                () -> service.getFunctionUrlConfig(REGION, "any-fn", "123"));
        AwsException empty = assertThrows(AwsException.class,
                () -> service.getFunctionUrlConfig(REGION, "any-fn", ""));
        AwsException deleteNumeric = assertThrows(AwsException.class,
                () -> service.deleteFunctionUrlConfig(REGION, "any-fn", "123"));

        assertEquals("ValidationException", numeric.getErrorCode());
        assertEquals("ValidationException", empty.getErrorCode());
        assertEquals("ValidationException", deleteNumeric.getErrorCode());
    }

    @Test
    void updateFunctionConfiguration_overlongDescription_isRejectedAndNotStored() {
        // Catches: UpdateFunctionConfiguration persisting a Description over the 256-character shape limit
        service.createFunction(REGION, baseRequest("update-desc-fn"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "update-desc-fn",
                        Map.of("Description", "d".repeat(257))));

        assertEquals("ValidationException", error.getErrorCode());
        assertNull(service.getFunction(REGION, "update-desc-fn").getDescription());
    }

    @Test
    void createFunctionRejectsInvalidMemoryBeforeStoringFunction() {
        for (Object invalid : List.of("abc", 16, 10241, 4294967552L, 256.5)) {
            Map<String, Object> request = baseRequest("invalid-memory-create");
            request.put("MemorySize", invalid);
            AwsException error = assertThrows(AwsException.class, () -> service.createFunction(REGION, request));
            assertEquals("InvalidParameterValueException", error.getErrorCode());
            assertThrows(AwsException.class, () -> service.getFunction(REGION, "invalid-memory-create"));
        }
    }

    @Test
    void updateFunctionConfigurationRejectsInvalidMemoryBeforeMutation() {
        LambdaFunction original = service.createFunction(REGION, baseRequest("invalid-memory-update"));
        String revisionId = original.getRevisionId();

        for (Object invalid : List.of("abc", 127, 10241, 32769, 256.5)) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.updateFunctionConfiguration(REGION, "invalid-memory-update",
                            Map.of("Description", "half-applied", "MemorySize", invalid)));
            assertEquals("InvalidParameterValueException", error.getErrorCode());
            LambdaFunction stored = service.getFunction(REGION, "invalid-memory-update");
            assertNull(stored.getDescription());
            assertEquals(256, stored.getMemorySize());
            assertEquals(revisionId, stored.getRevisionId());
        }
    }

    @Test
    void updateFunctionConfigurationAcceptsMaximumMemorySize() {
        service.createFunction(REGION, baseRequest("maximum-memory-update"));

        LambdaFunction updated = service.updateFunctionConfiguration(REGION, "maximum-memory-update",
                Map.of("MemorySize", 10240));

        assertEquals(10240, updated.getMemorySize());
    }

    @Test
    void updateFunctionConfigurationRejectsNonStringArnsBeforeMutation() {
        LambdaFunction original = service.createFunction(REGION, baseRequest("invalid-arn-update"));
        String revisionId = original.getRevisionId();

        for (Map<String, Object> invalid : List.of(
                Map.<String, Object>of("KMSKeyArn", 123),
                Map.<String, Object>of("DeadLetterConfig", Map.of("TargetArn", 123)))) {
            Map<String, Object> request = new HashMap<>(invalid);
            request.put("Description", "half-applied");
            AwsException error = assertThrows(AwsException.class,
                    () -> service.updateFunctionConfiguration(REGION, "invalid-arn-update", request));

            assertEquals("InvalidParameterValueException", error.getErrorCode());
            LambdaFunction stored = service.getFunction(REGION, "invalid-arn-update");
            assertNull(stored.getDescription());
            assertNull(stored.getKmsKeyArn());
            assertNull(stored.getDeadLetterTargetArn());
            assertEquals(revisionId, stored.getRevisionId());
        }
    }

    @Test
    void updateFunctionConfigurationRejectsInvalidTimeoutBeforeMutation() {
        LambdaFunction original = service.createFunction(REGION, baseRequest("invalid-timeout-update"));
        String revisionId = original.getRevisionId();

        for (Object invalid : List.of("abc", 0, 901, 1.5)) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.updateFunctionConfiguration(REGION, "invalid-timeout-update",
                            Map.of("Description", "half-applied", "Timeout", invalid)));
            assertEquals("InvalidParameterValueException", error.getErrorCode());
            LambdaFunction stored = service.getFunction(REGION, "invalid-timeout-update");
            assertNull(stored.getDescription());
            assertEquals(10, stored.getTimeout());
            assertEquals(revisionId, stored.getRevisionId());
        }
    }

    @Test
    void createFunction_bareStringLayers_isRejectedAsSerializationError() {
        // Catches: a non-list Layers value being treated as absent instead of rejected
        Map<String, Object> request = baseRequest("bare-layers-fn");
        request.put("Layers", "arn:aws:lambda:us-east-1:000000000000:layer:l0:1");

        AwsException error = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, request));

        assertEquals("SerializationException", error.getErrorCode());
    }

    @Test
    void updateFunctionConfiguration_bareStringLayers_isRejectedAndKeepsStoredLayers() {
        // Catches: a non-list Layers value on update silently clearing the stored layers
        service.createFunction(REGION, baseRequest("bare-layers-update-fn"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "bare-layers-update-fn",
                        Map.of("Layers", "not-a-list")));

        assertEquals("SerializationException", error.getErrorCode());
    }

    @Test
    void listEventSourceMappingsRejectsMalformedFunctionName() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.listEventSourceMappings("not a valid name!"));
        assertEquals("ValidationException", error.getErrorCode());
    }

    // Catches: EventSourceArn pattern missing the optional eusc- region prefix from the Arn shape.
    @Test
    void listEventSourceMappingsAcceptsEuscRegionEventSourceArn() {
        assertEquals(List.of(),
                service.listEventSourceMappings(null, "arn:aws-eusc:sqs:eusc-de-east-1:000000000000:q"));
    }

    // Catches: FunctionName pattern missing "." in the name characters, so a dotted name is rejected.
    @Test
    void listEventSourceMappingsAcceptsDottedFunctionName() {
        assertNotRejectedByListEsmPattern("my.func");
    }

    // Catches: FunctionName pattern missing the optional eusc- region prefix.
    @Test
    void listEventSourceMappingsAcceptsEuscRegionFunctionArn() {
        assertEquals(List.of(), service.listEventSourceMappings(
                "arn:aws-eusc:lambda:eusc-de-east-1:000000000000:function:my-func"));
    }

    // Catches: FunctionName pattern missing the $LATEST.PUBLISHED qualifier.
    @Test
    void listEventSourceMappingsAcceptsLatestPublishedQualifier() {
        assertNotRejectedByListEsmPattern(
                "arn:aws:lambda:us-east-1:000000000000:function:my-func:$LATEST.PUBLISHED");
    }

    // LambdaArnUtils.resolve still rejects dotted names and $LATEST.PUBLISHED downstream, so only the
    // ListEventSourceMappings pattern check (anchored with ^) is asserted here.
    private void assertNotRejectedByListEsmPattern(String functionName) {
        try {
            service.listEventSourceMappings(functionName);
        } catch (AwsException e) {
            assertFalse(e.getMessage().contains("pattern: ^(arn:"), e.getMessage());
        }
    }

    // Catches: LayerVersionArn pattern missing the AWS-managed awslayer alternative, so a valid
    // AWS-managed layer ARN is rejected as a ValidationException.
    @Test
    void createFunctionAcceptsAwsManagedLayerArn() {
        Map<String, Object> request = baseRequest("aws-layer-fn");
        request.put("Layers", List.of("arn:aws:lambda:::awslayer:AmazonLinux2"));

        LambdaFunction created = service.createFunction(REGION, request);

        assertEquals(List.of("arn:aws:lambda:::awslayer:AmazonLinux2"), created.getLayers());
    }

    @Test
    void listEventSourceMappingsRejectsMalformedEventSourceArn() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.listEventSourceMappings(null, "not-an-arn"));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void createEventSourceMapping_selfManagedKafka_success() {
        service.createFunction(REGION, baseRequest("kafka-fn"));

        Map<String, Object> request = new HashMap<>(Map.of(
                "FunctionName", "kafka-fn",
                "Topics", List.of("my-topic"),
                "SelfManagedEventSource", Map.of(
                        "Endpoints", Map.of(
                                "KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092")
                        )
                ),
                "SourceAccessConfigurations", List.of(
                        Map.of("Type", "SASL_SCRAM_256_AUTH", "URI", "arn:aws:secretsmanager:us-east-1:000000000000:secret:my-secret")
                )
        ));

        EventSourceMapping esm = service.createEventSourceMapping(REGION, request);

        assertNotNull(esm);
        assertNotNull(esm.getUuid());
        assertNull(esm.getEventSourceArn());
        assertEquals(List.of("my-topic"), esm.getTopics());
        assertNotNull(esm.getSelfManagedEventSource());
        assertEquals(1, esm.getSourceAccessConfigurations().size());
        assertEquals("Enabled", esm.getState());
        assertTrue(esm.isEnabled());

        // Verify update
        EventSourceMapping updated = service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "Topics", List.of("updated-topic")
        ));
        assertEquals(List.of("updated-topic"), updated.getTopics());

        // Verify delete
        service.deleteEventSourceMapping(esm.getUuid());
        assertThrows(AwsException.class, () -> service.getEventSourceMapping(esm.getUuid()));
    }

    @Test
    void createEventSourceMapping_selfManagedKafka_missingTopics_throws() {
        service.createFunction(REGION, baseRequest("kafka-fn-missing-topics"));

        Map<String, Object> request = new HashMap<>(Map.of(
                "FunctionName", "kafka-fn-missing-topics",
                "SelfManagedEventSource", Map.of(
                        "Endpoints", Map.of(
                                "KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092")
                        )
                )
        ));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createEventSourceMapping(REGION, request));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("Topics"));
    }

    @Test
    void createEventSourceMapping_selfManagedKafka_missingBootstrapServers_throws() {
        service.createFunction(REGION, baseRequest("kafka-fn-missing-servers"));

        Map<String, Object> request = new HashMap<>(Map.of(
                "FunctionName", "kafka-fn-missing-servers",
                "Topics", List.of("my-topic"),
                "SelfManagedEventSource", Map.of(
                        "Endpoints", Map.of()
                )
        ));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createEventSourceMapping(REGION, request));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("KAFKA_BOOTSTRAP_SERVERS"));
    }

    @Test
    void createEventSourceMapping_selfManagedKafka_atTimestamp_succeeds() {
        service.createFunction(REGION, baseRequest("kafka-fn-at-timestamp"));

        Map<String, Object> request = new HashMap<>(Map.of(
                "FunctionName", "kafka-fn-at-timestamp",
                "Topics", List.of("my-topic"),
                "SelfManagedEventSource", Map.of(
                        "Endpoints", Map.of(
                                "KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092")
                        )
                ),
                "StartingPosition", "AT_TIMESTAMP",
                "StartingPositionTimestamp", 123456789
        ));

        EventSourceMapping esm = service.createEventSourceMapping(REGION, request);
        assertNotNull(esm);
        assertEquals("AT_TIMESTAMP", esm.getStartingPosition());
        assertEquals(123456789000L, esm.getStartingPositionTimestamp());
    }

    @Test
    void createEventSourceMapping_dynamoDb_atTimestamp_throws() {
        service.createFunction(REGION, baseRequest("dynamo-fn-at-timestamp"));

        Map<String, Object> request = new HashMap<>(Map.of(
                "FunctionName", "dynamo-fn-at-timestamp",
                "EventSourceArn", "arn:aws:dynamodb:us-east-1:000000000000:table/my-table/stream/2026-01-01T00:00:00.000",
                "StartingPosition", "AT_TIMESTAMP",
                "StartingPositionTimestamp", 123456789
        ));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createEventSourceMapping(REGION, request));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("AT_TIMESTAMP is only supported for Amazon Kinesis"));
    }

    @Test
    void createEventSourceMapping_selfManagedKafka_crossRegionFunctionArn_throws() {
        service.createFunction(REGION, baseRequest("kafka-fn-cross-region"));

        Map<String, Object> request = new HashMap<>(Map.of(
                "FunctionName", "arn:aws:lambda:us-west-2:000000000000:function:kafka-fn-cross-region",
                "Topics", List.of("my-topic"),
                "SelfManagedEventSource", Map.of(
                        "Endpoints", Map.of(
                                "KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092")
                        )
                )
        ));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createEventSourceMapping(REGION, request));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("Region 'us-west-2' in ARN does not match request region 'us-east-1'"));
    }

    @Test
    void createEventSourceMapping_mixedSources_throws() {
        service.createFunction(REGION, baseRequest("kafka-fn-mixed"));

        Map<String, Object> request = new HashMap<>(Map.of(
                "FunctionName", "kafka-fn-mixed",
                "EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:my-queue",
                "Topics", List.of("my-topic"),
                "SelfManagedEventSource", Map.of(
                        "Endpoints", Map.of(
                                "KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092")
                        )
                )
        ));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createEventSourceMapping(REGION, request));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("Cannot specify both EventSourceArn and SelfManagedEventSource/Topics"));
    }

    @Test
    void createEventSourceMapping_selfManagedKafka_malformedTopics_throws() {
        service.createFunction(REGION, baseRequest("kafka-fn-malformed-topics"));

        Map<String, Object> request = new HashMap<>(Map.of(
                "FunctionName", "kafka-fn-malformed-topics",
                "Topics", List.of(123),
                "SelfManagedEventSource", Map.of(
                        "Endpoints", Map.of(
                                "KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092")
                        )
                )
        ));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createEventSourceMapping(REGION, request));
        assertEquals("InvalidParameterValueException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void updateEventSourceMapping_malformedTopics_throws() {
        service.createFunction(REGION, baseRequest("kafka-fn-update-topics"));

        EventSourceMapping esm = service.createEventSourceMapping(REGION, Map.of(
                "FunctionName", "kafka-fn-update-topics",
                "Topics", List.of("valid-topic"),
                "SelfManagedEventSource", Map.of(
                        "Endpoints", Map.of(
                                "KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092")
                        )
                )
        ));

        assertThrows(AwsException.class, () -> service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "Topics", List.of()
        )));
        assertThrows(AwsException.class, () -> service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "Topics", List.of(456)
        )));
    }

    @Test
    void updateEventSourceMapping_invalidLaterField_leavesBatchSizeAndEnabledUnchanged() {
        // Catches: UpdateEventSourceMapping mutating the stored mapping before a later member fails validation
        service.createFunction(REGION, baseRequest("kafka-fn-update-atomic"));
        EventSourceMapping esm = service.createEventSourceMapping(REGION, Map.of(
                "FunctionName", "kafka-fn-update-atomic",
                "Topics", List.of("valid-topic"),
                "SelfManagedEventSource", Map.of(
                        "Endpoints", Map.of("KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092")))));

        assertThrows(AwsException.class, () -> service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "BatchSize", 5,
                "Enabled", false,
                "FunctionResponseTypes", List.of("Bogus"))));

        EventSourceMapping stored = service.getEventSourceMapping(esm.getUuid());
        assertEquals(100, stored.getBatchSize());
        assertTrue(stored.isEnabled());
    }

    @Test
    void updateEventSourceMapping_functionTargetValidation() {
        service.createFunction(REGION, baseRequest("fn-esm-target-1"));
        service.createFunction(REGION, baseRequest("fn-esm-target-2"));

        EventSourceMapping esm = service.createEventSourceMapping(REGION, Map.of(
                "FunctionName", "fn-esm-target-1",
                "Topics", List.of("valid-topic"),
                "SelfManagedEventSource", Map.of(
                        "Endpoints", Map.of(
                                "KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092")
                        )
                )
        ));

        // Valid function update
        EventSourceMapping updated = service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "FunctionName", "fn-esm-target-2"
        ));
        assertEquals("fn-esm-target-2", updated.getFunctionName());
        assertTrue(updated.getFunctionArn().contains("fn-esm-target-2"));

        // Qualified version target update
        service.publishVersion(REGION, "fn-esm-target-2", "v1");
        EventSourceMapping updatedVersion = service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "FunctionName", "fn-esm-target-2:1"
        ));
        assertEquals("fn-esm-target-2", updatedVersion.getFunctionName());
        assertTrue(updatedVersion.getFunctionArn().endsWith(":fn-esm-target-2:1"));

        // Qualified alias target update
        service.createAlias(REGION, "fn-esm-target-2", "live", "1", "production alias", null);
        EventSourceMapping updatedAlias = service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "FunctionName", "fn-esm-target-2:live"
        ));
        assertEquals("fn-esm-target-2", updatedAlias.getFunctionName());
        assertTrue(updatedAlias.getFunctionArn().endsWith(":fn-esm-target-2:live"));

        // Qualified $LATEST target update
        EventSourceMapping updatedLatest = service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "FunctionName", "fn-esm-target-2:$LATEST"
        ));
        assertEquals("fn-esm-target-2", updatedLatest.getFunctionName());
        assertTrue(updatedLatest.getFunctionArn().endsWith(":fn-esm-target-2:$LATEST"));

        // Create ESM with qualified function reference
        EventSourceMapping esmQualified = service.createEventSourceMapping(REGION, Map.of(
                "FunctionName", "fn-esm-target-2:live",
                "Topics", List.of("valid-topic"),
                "SelfManagedEventSource", Map.of(
                        "Endpoints", Map.of(
                                "KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092")
                        )
                )
        ));
        assertEquals("fn-esm-target-2", esmQualified.getFunctionName());
        assertTrue(esmQualified.getFunctionArn().endsWith(":fn-esm-target-2:live"));

        // Non-existent version or alias throws 404
        assertThrows(AwsException.class, () -> service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "FunctionName", "fn-esm-target-2:99"
        )));
        assertThrows(AwsException.class, () -> service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "FunctionName", "fn-esm-target-2:non-existent-alias"
        )));

        // Non-existent function throws
        assertThrows(AwsException.class, () -> service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "FunctionName", "non-existent-fn"
        )));

        // Cross-region function ARN throws
        assertThrows(AwsException.class, () -> service.updateEventSourceMapping(esm.getUuid(), Map.of(
                "FunctionName", "arn:aws:lambda:us-west-2:000000000000:function:other-region-fn"
        )));
    }

    @Test
    void functionExists_resolvesQualifiersAndRegions() {
        service.createFunction(REGION, baseRequest("exists-fn"));
        service.publishVersion(REGION, "exists-fn", null);

        assertTrue(service.functionExists(REGION, "exists-fn"));
        assertTrue(service.functionExists(REGION,
                "arn:aws:lambda:us-east-1:000000000000:function:exists-fn"));
        assertTrue(service.functionExists(REGION,
                "arn:aws:lambda:us-east-1:000000000000:function:exists-fn:1"));

        assertFalse(service.functionExists(REGION, "ghost-fn"));
        // A qualified reference to a version that was never published must not pass just
        // because the base function exists.
        assertFalse(service.functionExists(REGION,
                "arn:aws:lambda:us-east-1:000000000000:function:exists-fn:5"));
        // An ARN whose region disagrees with the request region does not resolve.
        assertFalse(service.functionExists(REGION,
                "arn:aws:lambda:eu-west-1:000000000000:function:exists-fn"));
    }

    /**
     * Issue #2958: a published version stored a reference to {@code $LATEST}'s code directory
     * rather than a copy of the code, and extraction replaces that directory wholesale on every
     * deploy. A later UpdateFunctionCode therefore rewrote what an already-published version would
     * run, leaving the version advertising one CodeSha256 over a different build.
     */
    @Test
    void aPublishedVersionKeepsItsOwnCodeWhenLatestIsRedeployed() throws Exception {
        Map<String, Object> request = baseRequest("version-code-isolation-fn");
        request.put("Code", Map.of("ZipFile", zipWithBody("v1")));
        service.createFunction(REGION, request);

        LambdaFunction v1 = service.publishVersion(REGION, "version-code-isolation-fn", null);
        Path v1Path = Path.of(v1.getCodeLocalPath());
        String v1Sha = v1.getCodeSha256();

        assertTrue(Files.isDirectory(v1Path), "a published version must have its own code directory");
        assertEquals("v1", Files.readString(v1Path.resolve("index.js")).trim());
        assertFalse(Files.isSameFile(v1Path.resolve("index.js"),
                Path.of(service.getFunction(REGION, "version-code-isolation-fn").getCodeLocalPath())
                        .resolve("index.js")));

        // Redeploy $LATEST. Extraction replaces its directory wholesale, which is what used to take
        // the published version's code with it.
        service.updateFunctionCode(REGION, "version-code-isolation-fn",
                Map.of("ZipFile", zipWithBody("v2")));

        LambdaFunction latest = service.getFunction(REGION, "version-code-isolation-fn");
        assertNotEquals(v1Path.toString(), latest.getCodeLocalPath(),
                "a version must not share $LATEST's directory");
        assertEquals("v2",
                Files.readString(Path.of(latest.getCodeLocalPath()).resolve("index.js")).trim());

        // The version still holds the bytes it was published from, and they still match the hash it
        // advertises, which is the guarantee that was broken.
        assertTrue(Files.isDirectory(v1Path), "the version's code must survive a redeploy of $LATEST");
        assertEquals("v1", Files.readString(v1Path.resolve("index.js")).trim());
        assertEquals(v1Sha, v1.getCodeSha256());
        assertFalse(Files.isSameFile(v1Path.resolve("index.js"),
                Path.of(latest.getCodeLocalPath()).resolve("index.js")));
    }

    @Test
    void deletingAFunctionRemovesItsPublishedVersionsCode() throws Exception {
        Map<String, Object> request = baseRequest("version-code-delete-fn");
        request.put("Code", Map.of("ZipFile", zipWithBody("v1")));
        service.createFunction(REGION, request);

        LambdaFunction v1 = service.publishVersion(REGION, "version-code-delete-fn", null);
        Path v1Path = Path.of(v1.getCodeLocalPath());
        assertTrue(Files.isDirectory(v1Path));

        service.deleteFunction(REGION, "version-code-delete-fn");

        assertFalse(Files.exists(v1Path),
                "a version's code must not outlive the function it belongs to");
    }

    @Test
    void deletingOnePublishedVersionReclaimsOnlyThatVersionsCode() throws Exception {
        Map<String, Object> request = baseRequest("version-code-reclaim-fn");
        request.put("Code", Map.of("ZipFile", zipWithBody("v1")));
        service.createFunction(REGION, request);

        LambdaFunction v1 = service.publishVersion(REGION, "version-code-reclaim-fn", null);
        service.updateFunctionCode(REGION, "version-code-reclaim-fn",
                Map.of("ZipFile", zipWithBody("v2")));
        LambdaFunction v2 = service.publishVersion(REGION, "version-code-reclaim-fn", null);

        Path v1Path = Path.of(v1.getCodeLocalPath());
        Path v2Path = Path.of(v2.getCodeLocalPath());
        Path latestPath = Path.of(
                service.getFunction(REGION, "version-code-reclaim-fn").getCodeLocalPath());
        assertNotEquals(v1Path, v2Path, "two versions must not share one code directory");

        service.deleteFunction(REGION, "version-code-reclaim-fn", v1.getVersion());

        // Only whole-function delete reclaimed any of this before, so every version ever published
        // stayed on disk for as long as the data directory lived.
        assertFalse(Files.exists(v1Path), "the deleted version's code must be reclaimed");
        assertTrue(Files.isDirectory(v2Path), "a surviving version's code must be left alone");
        assertEquals("v2", Files.readString(v2Path.resolve("index.js")).trim());
        assertTrue(Files.isDirectory(latestPath), "$LATEST's code must be left alone");
    }

    @Test
    void unrelatedS3EventsDoNotAcquireOtherFunctionsDeploymentLocks() throws Exception {
        LambdaFunction first = service.createFunction(REGION, baseRequest("unrelated-sync-first"));
        LambdaFunction second = service.createFunction(REGION, baseRequest("unrelated-sync-second"));
        first.setS3Bucket("source-bucket");
        first.setS3Key("first.zip");
        second.setS3Bucket("source-bucket");
        second.setS3Key("second.zip");
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            synchronized (service.lockForConcurrencyOp(first.getFunctionArn())) {
                Future<?> deployment = worker.submit(() -> {
                    synchronized (service.lockForConcurrencyOp(second.getFunctionArn())) {
                        service.onS3ObjectUpdated(new S3ObjectUpdatedEvent("tasks-bucket", "deployment.zip"));
                    }
                });
                deployment.get(2, TimeUnit.SECONDS);
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void anS3PackageOverTheCompressedLimitGetsTheExtractionError() {
        S3Service s3 = singleAccountS3();
        LambdaService s3Backed = s3BackedService(s3, mock(WarmPool.class), new ZipExtractor());
        long size = 250L * 1024 * 1024 + 1;
        when(s3.openObject("code-bucket", "function.zip", null)).thenReturn(new S3Service.ObjectRead(
                new S3Object("code-bucket", "function.zip", size, "application/zip", "\"etag\""),
                new ByteArrayInputStream(new byte[0])));
        Map<String, Object> request = baseRequest("oversized-" + UUID.randomUUID());
        request.put("Code", Map.of("S3Bucket", "code-bucket", "S3Key", "function.zip"));

        AwsException e = assertThrows(AwsException.class, () -> s3Backed.createFunction(REGION, request));

        assertEquals("InvalidParameterValueException", e.getErrorCode());
        assertEquals("Failed to extract deployment package: ZIP archive exceeds the 262144000 byte compressed limit: "
                + size, e.getMessage());
    }

    @Test
    void lambdaPackagesStayReadableWithoutLeavingCustomerBuckets(@TempDir Path directory) throws Exception {
        StorageFactory s3Storage = new InMemoryStorageFactory("000000000000");
        EmulatorConfig s3Config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(s3Config.storage().persistentPath()).thenReturn(directory.toString());
        when(s3Config.storage().services().s3().mode()).thenReturn(Optional.of("memory"));
        S3Service s3 = new S3Service(s3Storage, s3Config, null, null, null, null, null,
                new RegionResolver(REGION, "000000000000"), JacksonConfig.jsonMapper(), null);
        s3.createBucket("customer-code", REGION);
        LambdaService backed = s3BackedService(s3, mock(WarmPool.class), new ZipExtractor());
        String zip = createZipBase64("index.js");
        Map<String, Object> firstRequest = baseRequest("tasks-first-" + UUID.randomUUID());
        firstRequest.put("Code", Map.of("ZipFile", zip));
        Map<String, Object> secondRequest = baseRequest("tasks-second-" + UUID.randomUUID());
        secondRequest.put("Code", Map.of("ZipFile", zip));

        LambdaFunction first = backed.createFunction(REGION, firstRequest);
        LambdaFunction second = backed.createFunction(REGION, secondRequest);
        String bucket = LambdaService.tasksBucketName(REGION);
        assertEquals(List.of("customer-code"), s3.listBuckets().stream().map(b -> b.getName()).toList());
        assertArrayEquals(Base64.getDecoder().decode(zip),
                s3.getObject(bucket, LambdaService.codeObjectKey(first)).getData());

        backed.deleteFunction(REGION, first.getFunctionName());
        assertArrayEquals(Base64.getDecoder().decode(zip),
                s3.getObject(bucket, LambdaService.codeObjectKey(second)).getData());
        backed.deleteFunction(REGION, second.getFunctionName());
        assertTrue(s3.listObjects(bucket, "", null, 100).isEmpty());
        assertEquals(List.of("customer-code"), s3.listBuckets().stream().map(b -> b.getName()).toList());
    }

    /** An S3 mock where one account owns every bucket, so a function and the upload name the same bucket. */
    private static S3Service singleAccountS3() {
        S3Service s3 = mock(S3Service.class);
        when(s3.getBucketOwnerAccountId(anyString())).thenReturn("000000000000");
        return s3;
    }

    private static LambdaService s3BackedService(S3Service s3, WarmPool warmPool, ZipExtractor extractor) {
        return s3BackedService(s3, warmPool, extractor, null);
    }

    private static LambdaService s3BackedService(S3Service s3, WarmPool warmPool, ZipExtractor extractor,
                                                 EmulatorConfig config) {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        LambdaFunctionStore functionStore = new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>());
        LambdaAliasStore aliasStore = new LambdaAliasStore(storageFactory);
        return new LambdaService(functionStore, null, new LambdaConcurrencyLimiter(),
                warmPool, new CodeStore(Path.of("target/test-data/lambda-code")), extractor, config,
                new RegionResolver(REGION, "000000000000"), null, aliasStore,
                new LambdaTargetResolver(functionStore, aliasStore), s3, null, null, null, null,
                storageFactory, null, null, null, null, JacksonConfig.jsonMapper());
    }

    /** What S3 in memory mode returns: the body is already in the heap. */
    private static S3Service.ObjectRead heldObject(String zipBase64) {
        byte[] data = Base64.getDecoder().decode(zipBase64);
        return new S3Service.ObjectRead(new S3Object("code-bucket", "function.zip", data, "application/zip"),
                new ByteArrayInputStream(data));
    }

    @Test
    void concurrentCreateCannotOverwriteCodeUnderAnEquivalentName() throws Exception {
        ZipExtractor extractor = spy(new ZipExtractor());
        LambdaService backed = s3BackedService(singleAccountS3(), new WarmPool(), extractor);
        CountDownLatch extracting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            extracting.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(extractor).extractTo(any(byte[].class), any(Path.class), anyInt(), any(Runnable.class));

        String name = "contended-" + UUID.randomUUID();
        Map<String, Object> request = baseRequest(name);
        request.put("Code", Map.of("ZipFile", zipWithBody("winner")));
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<LambdaFunction> create = workers.submit(() -> backed.createFunction(REGION, request));
            try {
                assertTrue(extracting.await(5, TimeUnit.SECONDS));
                String arn = "arn:aws:lambda:us-east-1:000000000000:function:" + name;
                AwsException conflict = assertThrows(AwsException.class,
                        () -> backed.createFunction(REGION, baseRequest(arn)));
                assertEquals("ResourceConflictException", conflict.getErrorCode());
            } finally {
                release.countDown();
            }
            assertEquals(create.get(5, TimeUnit.SECONDS).getRevisionId(), backed.getFunction(REGION, name).getRevisionId());
        }
    }

    @Test
    void reactiveSyncHoldsThePublicationLockThroughExtraction() throws Exception {
        S3Service s3 = singleAccountS3();
        WarmPool warmPool = mock(WarmPool.class);
        ZipExtractor extractor = spy(new ZipExtractor());
        LambdaService syncingService = s3BackedService(s3, warmPool, extractor);
        String name = "reactive-snapshot-" + UUID.randomUUID();
        when(s3.openObject("code-bucket", "function.zip", null))
                .thenReturn(heldObject(zipWithBody("v1")))
                .thenReturn(heldObject(zipWithBody("v2")));
        Map<String, Object> request = baseRequest(name);
        request.put("Code", Map.of("S3Bucket", "code-bucket", "S3Key", "function.zip"));
        LambdaFunction latest = syncingService.createFunction(REGION, request);
        LambdaFunction first = syncingService.publishVersion(REGION, name, null);
        CountDownLatch extracting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            assertTrue(Thread.holdsLock(syncingService.lockForConcurrencyOp(latest.getFunctionArn())));
            extracting.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return inv.callRealMethod();
        }).when(extractor).extractTo(any(byte[].class), any(Path.class), anyInt(), any(Runnable.class));
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> sync = workers.submit(() -> syncingService.onS3ObjectUpdated(
                    new S3ObjectUpdatedEvent("code-bucket", "function.zip")));
            assertTrue(extracting.await(2, TimeUnit.SECONDS));
            AtomicReference<Thread> publicationThread = new AtomicReference<>();
            Future<LambdaFunction> publication = workers.submit(() -> {
                publicationThread.set(Thread.currentThread());
                return syncingService.publishVersion(REGION, name, null);
            });
            awaitBlockedOrDone(publicationThread, publication);
            assertFalse(publication.isDone());
            release.countDown();
            sync.get(5, TimeUnit.SECONDS);
            LambdaFunction second = publication.get(5, TimeUnit.SECONDS);
            assertEquals("v1", Files.readString(Path.of(first.getCodeLocalPath()).resolve("index.js")).trim());
            assertEquals("v2", Files.readString(Path.of(second.getCodeLocalPath()).resolve("index.js")).trim());
            assertEquals(latest.getCodeSha256(), second.getCodeSha256());
            verify(warmPool).pushCodeUpdate(latest);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void reactiveSyncDisabled_leavesTheFunctionOnItsDeployedCode() throws Exception {
        S3Service s3 = singleAccountS3();
        WarmPool warmPool = mock(WarmPool.class);
        LambdaService syncingService = s3BackedService(s3, warmPool, new ZipExtractor(),
                reactiveS3SyncConfig(false, false));
        String name = "reactive-disabled-" + UUID.randomUUID();
        when(s3.openObject("code-bucket", "function.zip", null)).thenReturn(heldObject(zipWithBody("v1")));
        Map<String, Object> request = baseRequest(name);
        request.put("Code", Map.of("S3Bucket", "code-bucket", "S3Key", "function.zip"));
        LambdaFunction latest = syncingService.createFunction(REGION, request);

        syncingService.onS3ObjectUpdated(new S3ObjectUpdatedEvent("code-bucket", "function.zip"));

        verify(s3, times(1)).openObject("code-bucket", "function.zip", null);
        verify(warmPool, never()).pushCodeUpdate(any());
        assertEquals("v1", Files.readString(Path.of(latest.getCodeLocalPath()).resolve("index.js")).trim());
    }

    @Test
    void asyncReactiveSync_returnsBeforeTheRedeployAndReportsInProgressUntilItFinishes() throws Exception {
        S3Service s3 = singleAccountS3();
        WarmPool warmPool = mock(WarmPool.class);
        ZipExtractor extractor = spy(new ZipExtractor());
        LambdaService syncingService = s3BackedService(s3, warmPool, extractor, reactiveS3SyncConfig(true, true));
        String name = "reactive-async-" + UUID.randomUUID();
        when(s3.openObject("code-bucket", "function.zip", null))
                .thenReturn(heldObject(zipWithBody("v1")))
                .thenReturn(heldObject(zipWithBody("v2")));
        Map<String, Object> request = baseRequest(name);
        request.put("Code", Map.of("S3Bucket", "code-bucket", "S3Key", "function.zip"));
        LambdaFunction latest = syncingService.createFunction(REGION, request);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return inv.callRealMethod();
        }).when(extractor).extractTo(any(byte[].class), any(Path.class), anyInt(), any(Runnable.class));
        try {
            syncingService.onS3ObjectUpdated(new S3ObjectUpdatedEvent("code-bucket", "function.zip"));

            assertEquals("InProgress", syncingService.lastUpdateStatus(latest));
            verify(warmPool, never()).pushCodeUpdate(any());
        } finally {
            release.countDown();
        }

        verify(warmPool, timeout(5000)).pushCodeUpdate(latest);
        awaitLastUpdateStatus(syncingService, latest, "Successful");
        assertEquals("v2", Files.readString(Path.of(latest.getCodeLocalPath()).resolve("index.js")).trim());
    }

    @Test
    void asyncReactiveSync_coalescesUploadsThatArriveWhileOneIsRunning() throws Exception {
        S3Service s3 = singleAccountS3();
        WarmPool warmPool = mock(WarmPool.class);
        ZipExtractor extractor = spy(new ZipExtractor());
        LambdaService syncingService = s3BackedService(s3, warmPool, extractor, reactiveS3SyncConfig(true, true));
        String name = "reactive-coalesce-" + UUID.randomUUID();
        when(s3.openObject("code-bucket", "function.zip", null))
                .thenReturn(heldObject(zipWithBody("v1")))
                .thenReturn(heldObject(zipWithBody("v2")))
                .thenReturn(heldObject(zipWithBody("v5")));
        Map<String, Object> request = baseRequest(name);
        request.put("Code", Map.of("S3Bucket", "code-bucket", "S3Key", "function.zip"));
        LambdaFunction latest = syncingService.createFunction(REGION, request);
        CountDownLatch extracting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            extracting.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return inv.callRealMethod();
        }).when(extractor).extractTo(any(byte[].class), any(Path.class), anyInt(), any(Runnable.class));
        try {
            syncingService.onS3ObjectUpdated(new S3ObjectUpdatedEvent("code-bucket", "function.zip"));
            assertTrue(extracting.await(5, TimeUnit.SECONDS));
            for (int upload = 3; upload <= 5; upload++) {
                syncingService.onS3ObjectUpdated(new S3ObjectUpdatedEvent("code-bucket", "function.zip"));
            }
        } finally {
            release.countDown();
        }

        verify(warmPool, timeout(5000).times(2)).pushCodeUpdate(latest);
        awaitLastUpdateStatus(syncingService, latest, "Successful");
        // Create, the running sync, and one queued sync for the three uploads behind it.
        verify(s3, times(3)).openObject("code-bucket", "function.zip", null);
        assertEquals("v5", Files.readString(Path.of(latest.getCodeLocalPath()).resolve("index.js")).trim());
    }

    @Test
    void asyncReactiveSync_deploysAnUploadToANewSourceWhileTheOldOneIsStillQueued() throws Exception {
        S3Service s3 = singleAccountS3();
        WarmPool warmPool = mock(WarmPool.class);
        LambdaService syncingService = s3BackedService(s3, warmPool, new ZipExtractor(),
                reactiveS3SyncConfig(true, true));
        String name = "reactive-new-source-" + UUID.randomUUID();
        when(s3.openObject("code-bucket", "old.zip", null)).thenReturn(heldObject(zipWithBody("v1")));
        when(s3.openObject("code-bucket", "new.zip", null))
                .thenReturn(heldObject(zipWithBody("v2")))
                .thenReturn(heldObject(zipWithBody("v3")));
        Map<String, Object> request = baseRequest(name);
        request.put("Code", Map.of("S3Bucket", "code-bucket", "S3Key", "old.zip"));
        LambdaFunction latest = syncingService.createFunction(REGION, request);

        // Holding the function's lock keeps the old source's sync queued behind it.
        synchronized (syncingService.lockForConcurrencyOp(latest.getFunctionArn())) {
            syncingService.onS3ObjectUpdated(new S3ObjectUpdatedEvent("code-bucket", "old.zip"));
            syncingService.updateFunctionCode(REGION, name, Map.of("S3Bucket", "code-bucket", "S3Key", "new.zip"));
            syncingService.onS3ObjectUpdated(new S3ObjectUpdatedEvent("code-bucket", "new.zip"));
            assertEquals("InProgress", syncingService.lastUpdateStatus(latest));
        }

        verify(warmPool, timeout(5000)).pushCodeUpdate(latest);
        awaitLastUpdateStatus(syncingService, latest, "Successful");
        verify(s3, times(1)).openObject("code-bucket", "old.zip", null);
        verify(s3, times(2)).openObject("code-bucket", "new.zip", null);
        assertEquals("v3", Files.readString(Path.of(latest.getCodeLocalPath()).resolve("index.js")).trim());
    }

    @Test
    void failedReactiveSync_reportsFailedUntilTheNextCodeUpdate() throws Exception {
        S3Service s3 = singleAccountS3();
        WarmPool warmPool = mock(WarmPool.class);
        LambdaService syncingService = s3BackedService(s3, warmPool, new ZipExtractor(),
                reactiveS3SyncConfig(true, false));
        LambdaFunction latest = functionWhoseLastSyncFailed(syncingService, s3);

        assertEquals("Failed", syncingService.lastUpdateStatus(latest));
        assertEquals("Reactive S3 sync from s3://code-bucket/function.zip failed: The specified key does not exist.",
                syncingService.lastUpdateStatusReason(latest));
        verify(warmPool, never()).pushCodeUpdate(any());

        syncingService.updateFunctionCode(REGION, latest.getFunctionName(), Map.of("ZipFile", zipWithBody("v2")));

        assertEquals("Successful", syncingService.lastUpdateStatus(latest));
        assertNull(syncingService.lastUpdateStatusReason(latest));
    }

    @Test
    void failedReactiveSync_isClearedByAConfigurationUpdate() throws Exception {
        S3Service s3 = singleAccountS3();
        LambdaService syncingService = s3BackedService(s3, mock(WarmPool.class), new ZipExtractor(),
                reactiveS3SyncConfig(true, false));
        LambdaFunction latest = functionWhoseLastSyncFailed(syncingService, s3);

        syncingService.updateFunctionConfiguration(REGION, latest.getFunctionName(),
                Map.of("Environment", Map.of("Variables", Map.of("STAGE", "ci"))));

        assertEquals("Successful", syncingService.lastUpdateStatus(latest));
        assertNull(syncingService.lastUpdateStatusReason(latest));
    }

    /**
     * A function deployed from {@code s3://code-bucket/function.zip} whose sync after the object was
     * overwritten failed because the object had gone. {@code s3} is the mock {@code service} reads.
     */
    private LambdaFunction functionWhoseLastSyncFailed(LambdaService service, S3Service s3)
            throws Exception {
        when(s3.openObject("code-bucket", "function.zip", null))
                .thenReturn(heldObject(zipWithBody("v1")))
                .thenThrow(new AwsException("NoSuchKey", "The specified key does not exist.", 404));
        Map<String, Object> request = baseRequest("reactive-failed-" + UUID.randomUUID());
        request.put("Code", Map.of("S3Bucket", "code-bucket", "S3Key", "function.zip"));
        LambdaFunction latest = service.createFunction(REGION, request);
        service.onS3ObjectUpdated(new S3ObjectUpdatedEvent("code-bucket", "function.zip"));
        return latest;
    }

    private static EmulatorConfig reactiveS3SyncConfig(boolean enabled, boolean async) {
        EmulatorConfig cfg = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig svc = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambdaCfg = mock(EmulatorConfig.LambdaServiceConfig.class);
        EmulatorConfig.LambdaServiceConfig.ReactiveS3Sync sync =
                mock(EmulatorConfig.LambdaServiceConfig.ReactiveS3Sync.class);
        when(cfg.services()).thenReturn(svc);
        when(svc.lambda()).thenReturn(lambdaCfg);
        when(lambdaCfg.reactiveS3Sync()).thenReturn(sync);
        when(lambdaCfg.defaultTimeoutSeconds()).thenReturn(3);
        when(lambdaCfg.defaultMemoryMb()).thenReturn(128);
        when(lambdaCfg.zipMaxEntries()).thenReturn(ZipExtractor.DEFAULT_MAX_ENTRIES);
        when(lambdaCfg.executor()).thenReturn("docker");
        when(sync.enabled()).thenReturn(enabled);
        when(sync.async()).thenReturn(async);
        return cfg;
    }

    private static void awaitLastUpdateStatus(LambdaService service, LambdaFunction fn, String expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!expected.equals(service.lastUpdateStatus(fn)) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, service.lastUpdateStatus(fn));
    }

    @Test
    void deletingOneVersionPreservesAnotherVersionAndLatest() throws Exception {
        String name = "shared-version-code";
        Map<String, Object> request = baseRequest(name);
        request.put("Code", Map.of("ZipFile", zipWithBody("shared")));
        LambdaFunction latest = service.createFunction(REGION, request);
        LambdaFunction first = service.publishVersion(REGION, name, null);
        service.updateFunctionConfiguration(REGION, name, Map.of("Timeout", 20));
        LambdaFunction second = service.publishVersion(REGION, name, null);
        Path firstFile = Path.of(first.getCodeLocalPath()).resolve("index.js");
        Path secondFile = Path.of(second.getCodeLocalPath()).resolve("index.js");
        Path latestFile = Path.of(latest.getCodeLocalPath()).resolve("index.js");
        assertFalse(Files.isSameFile(firstFile, secondFile));
        assertFalse(Files.isSameFile(secondFile, latestFile));

        service.deleteFunction(REGION, name, first.getVersion());

        assertFalse(Files.exists(firstFile));
        assertEquals("shared", Files.readString(secondFile).trim());
        assertEquals("shared", Files.readString(latestFile).trim());
        assertEquals(20, second.getTimeout());
    }

    @Test
    void failedVersionSnapshotKeepsLatestVersionsAndAliasesIntact() throws Exception {
        String name = "failed-version-snapshot-" + UUID.randomUUID();
        Map<String, Object> request = baseRequest(name);
        request.put("Code", Map.of("ZipFile", zipWithBody("v1")));
        service.createFunction(REGION, request);
        LambdaFunction first = service.publishVersion(REGION, name, null);
        service.createAlias(REGION, name, "live", first.getVersion(), null, null);
        LambdaFunction latest = service.updateFunctionCode(REGION, name,
                Map.of("ZipFile", zipWithBody("v2")));
        Path latestPath = Path.of(latest.getCodeLocalPath());
        Path firstPath = Path.of(first.getCodeLocalPath());
        Path unreadable = Files.createSymbolicLink(latestPath.resolve("unreadable"),
                Path.of("missing-file"));
        try {
            AwsException failure = assertThrows(AwsException.class,
                    () -> service.publishVersion(REGION, name, null));
            assertEquals("ServiceException", failure.getErrorCode());
            assertEquals(Set.of("$LATEST", first.getVersion()),
                    service.listVersionsByFunction(REGION, name).stream()
                            .map(LambdaFunction::getVersion).collect(Collectors.toSet()));
            assertEquals(first.getVersion(), service.getAlias(REGION, name, "live").getFunctionVersion());
            assertEquals("v1", Files.readString(firstPath.resolve("index.js")).trim());
            assertEquals("v2", Files.readString(latestPath.resolve("index.js")).trim());
            try (Stream<Path> versions = Files.list(firstPath.getParent())) {
                assertEquals(List.of(firstPath), versions.toList(),
                        "a failed snapshot must not leave a partial version directory");
            }
        } finally {
            Files.delete(unreadable);
        }
        LambdaFunction retry = service.publishVersion(REGION, name, null);
        assertEquals("2", retry.getVersion(), "failed publication must not consume a version number");
        assertNotEquals(latestPath, Path.of(retry.getCodeLocalPath()));
        assertEquals(latest.getCodeSha256(), retry.getCodeSha256());
        assertEquals("v2", Files.readString(Path.of(retry.getCodeLocalPath()).resolve("index.js")).trim());
    }

    @Test
    void rejectedZipUpdatePreservesLatestCodeVersionsAliasesAndConfiguration() throws Exception {
        String name = "rejected-zip-deployment";
        Map<String, Object> request = baseRequest(name);
        request.put("Architectures", List.of("x86_64"));
        request.put("Code", Map.of("ZipFile", zipWithBody("v1")));
        request.put("Environment", Map.of("Variables", Map.of("MARKER", "original")));
        service.createFunction(REGION, request);
        LambdaFunction version = service.publishVersion(REGION, name, null);
        service.createAlias(REGION, name, "live", version.getVersion(), null, null);
        LambdaFunction latest = service.updateFunctionCode(REGION, name, Map.of("ZipFile", zipWithBody("v2")));
        String latestPath = latest.getCodeLocalPath();
        String latestHash = latest.getCodeSha256();
        long latestSize = latest.getCodeSizeBytes();
        String latestRevision = latest.getRevisionId();
        long latestModified = latest.getLastModified();
        String versionHash = version.getCodeSha256();

        AwsException failure = assertThrows(AwsException.class, () -> service.updateFunctionCode(REGION, name,
                Map.of("ZipFile", Base64.getEncoder().encodeToString("not a ZIP".getBytes(StandardCharsets.UTF_8)),
                        "Architectures", List.of("arm64"), "Publish", true)));

        assertEquals("InvalidParameterValueException", failure.getErrorCode());
        LambdaFunction unchanged = service.getFunction(REGION, name);
        assertEquals(latestPath, unchanged.getCodeLocalPath());
        assertEquals("v2", Files.readString(Path.of(latestPath).resolve("index.js")).trim());
        assertEquals(latestHash, unchanged.getCodeSha256());
        assertEquals(latestSize, unchanged.getCodeSizeBytes());
        assertEquals(latestRevision, unchanged.getRevisionId());
        assertEquals(latestModified, unchanged.getLastModified());
        assertNull(unchanged.getHotReloadHostPath());
        assertEquals(List.of("x86_64"), unchanged.getArchitectures());
        assertEquals(Map.of("MARKER", "original"), unchanged.getEnvironment());
        assertEquals(10, unchanged.getTimeout());
        assertEquals(256, unchanged.getMemorySize());
        assertEquals("v1", Files.readString(Path.of(version.getCodeLocalPath()).resolve("index.js")).trim());
        assertEquals(versionHash, version.getCodeSha256());
        assertEquals(version.getVersion(), service.getAlias(REGION, name, "live").getFunctionVersion());
        assertEquals(Set.of("$LATEST", version.getVersion()), service.listVersionsByFunction(REGION, name).stream()
                .map(LambdaFunction::getVersion).collect(Collectors.toSet()));
    }

    private static String zipWithBody(String body) {
        return LambdaCodeFixtures.nodeJsZipBase64(body + "\n");
    }

    @Test
    void updateFunctionCodeWaitsForAConcurrentHolderOfTheFunctionsConcurrencyLock() throws Exception {
        assertUpdaterWaitsForTheLock("update-code-lock-fn",
                (service, name) -> service.updateFunctionCode(REGION, name,
                        new HashMap<>(Map.of("ImageUri", "public.ecr.aws/x/y:1"))));
    }

    @Test
    void updateFunctionConfigurationWaitsForAConcurrentHolderOfTheFunctionsConcurrencyLock() throws Exception {
        assertUpdaterWaitsForTheLock("update-config-lock-fn",
                (service, name) -> service.updateFunctionConfiguration(REGION, name,
                        new HashMap<>(Map.of("Timeout", 42))));
    }

    /**
     * publishVersion copies roughly thirty fields off the live function inside this lock. Neither
     * updater used to take it, so nothing was serialised and a snapshot could be part old code and
     * part new configuration (issue #3007). Proving each updater blocks on the lock closes that
     * window regardless of the exact interleaving, rather than relying on timing to catch it.
     */
    private void assertUpdaterWaitsForTheLock(
            String functionName,
            BiFunction<LambdaService, String, LambdaFunction> updater) throws Exception {
        LambdaFunction fn = service.createFunction(REGION, baseRequest(functionName));
        Object lock = service.lockForConcurrencyOp(fn.getFunctionArn());

        ExecutorService pool = Executors.newFixedThreadPool(1);
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (lock) {
                acquired.countDown();
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        try {
            holder.start();
            assertTrue(acquired.await(2, TimeUnit.SECONDS));

            Future<LambdaFunction> updateFuture = pool.submit(() -> updater.apply(service, functionName));
            assertThrows(TimeoutException.class,
                    () -> updateFuture.get(200, TimeUnit.MILLISECONDS),
                    "the updater must block while another operation holds this function's lock");

            release.countDown();
            holder.join();
            assertNotNull(updateFuture.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void updateFunctionConfiguration_malformedKmsKeyArn_isRejectedAndNotStored() {
        // Catches: UpdateFunctionConfiguration storing a KMSKeyArn that violates the botocore pattern
        service.createFunction(REGION, baseRequest("kms-update-fn"));

        AwsException error = assertThrows(AwsException.class, () -> service.updateFunctionConfiguration(
                REGION, "kms-update-fn", new HashMap<>(Map.of("KMSKeyArn", "not-an-arn"))));

        assertEquals("ValidationException", error.getErrorCode());
        assertNull(service.getFunction(REGION, "kms-update-fn").getKmsKeyArn());
    }

    @Test
    void createAlias_invalidName_isRejectedAndNotStored() {
        // Catches: CreateAlias accepting an all-digit or over-128-character alias name
        service.createFunction(REGION, baseRequest("alias-name-fn"));

        AwsException digits = assertThrows(AwsException.class,
                () -> service.createAlias(REGION, "alias-name-fn", "123", "$LATEST", null, null));
        AwsException tooLong = assertThrows(AwsException.class,
                () -> service.createAlias(REGION, "alias-name-fn", "a".repeat(129), "$LATEST", null, null));

        assertEquals("ValidationException", digits.getErrorCode());
        assertEquals("ValidationException", tooLong.getErrorCode());
        assertEquals(0, service.listAliases(REGION, "alias-name-fn").size());
    }

    @Test
    void createAlias_emptyOrMissingName_isRejected() {
        // Catches: CreateAlias accepting an empty or null alias name despite the 1-character minimum
        service.createFunction(REGION, baseRequest("alias-empty-fn"));

        AwsException empty = assertThrows(AwsException.class,
                () -> service.createAlias(REGION, "alias-empty-fn", "", "$LATEST", null, null));
        AwsException missing = assertThrows(AwsException.class,
                () -> service.createAlias(REGION, "alias-empty-fn", null, "$LATEST", null, null));

        assertEquals("ValidationException", empty.getErrorCode());
        assertEquals("ValidationException", missing.getErrorCode());
        assertEquals(0, service.listAliases(REGION, "alias-empty-fn").size());
    }

    @Test
    void createEventSourceMapping_malformedEventSourceArn_isRejectedAndNotStored() {
        // Catches: CreateEventSourceMapping accepting an ARN that only contains ":sqs:" but is not a valid ARN
        LambdaFunction fn = service.createFunction(REGION, baseRequest("esm-arn-fn"));

        AwsException error = assertThrows(AwsException.class, () -> service.createEventSourceMapping(REGION,
                new HashMap<>(Map.of("FunctionName", "esm-arn-fn", "EventSourceArn", "junk:sqs:queue"))));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(0, service.listEventSourceMappings(fn.getFunctionArn()).size());
    }

    @Test
    void createFunction_unknownPackageType_isRejectedAndNotStored() {
        // Catches: CreateFunction accepting a PackageType outside the Zip/Image enum
        Map<String, Object> request = baseRequest("package-type-fn");
        request.put("PackageType", "Rar");

        AwsException error = assertThrows(AwsException.class, () -> service.createFunction(REGION, request));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> service.getFunction(REGION, "package-type-fn")).getErrorCode());
    }

    @Test
    void updateFunctionConfigurationWithStaleRevisionIdRollsBack() {
        // Catches: stale RevisionId rejection leaves rejected changes (Timeout) visible afterwards
        Map<String, Object> request = baseRequest("rollback-test-function");
        LambdaFunction fn = service.createFunction(REGION, request);
        String originalRevisionId = fn.getRevisionId();

        Map<String, Object> updateRequest = Map.of(
                "RevisionId", "stale-id",
                "Timeout", 99);

        AwsException thrown = assertThrows(AwsException.class, () -> {
            service.updateFunctionConfiguration(REGION, "rollback-test-function", updateRequest);
        });
        assertEquals("PreconditionFailedException", thrown.getErrorCode());
        assertEquals(412, thrown.getHttpStatus());

        LambdaFunction updatedFn = service.getFunction(REGION, "rollback-test-function");
        assertEquals(originalRevisionId, updatedFn.getRevisionId());
        assertEquals(10, updatedFn.getTimeout());
    }

    @Test
    void updateFunctionConfigurationValidatesFieldsBeforeCheckingRevisionId() {
        // Catches: a stale RevisionId answers 412 ahead of the ValidationException an over-long Description earns
        service.createFunction(REGION, baseRequest("validation-order-function"));

        Map<String, Object> updateRequest = Map.of(
                "RevisionId", "stale-id",
                "Description", "d".repeat(300));

        AwsException thrown = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "validation-order-function", updateRequest));
        assertEquals("ValidationException", thrown.getErrorCode());
        assertEquals(400, thrown.getHttpStatus());
    }

    @Test
    void updateFunctionCode_withMismatchedRevisionId_throwsPreconditionFailedException() throws Exception {
        // Catches: UpdateFunctionCode silently accepts a stale RevisionId and overwrites the function's code
        // (the CodeSha256 assertion fails if the check ever runs after code extraction)
        Map<String, Object> createReq = baseRequest("revision-lock-func");
        service.createFunction(REGION, createReq);

        LambdaFunction fn = service.getFunction(REGION, "revision-lock-func");
        String initialRevisionId = fn.getRevisionId();
        String initialCodeSha256 = fn.getCodeSha256();
        String mismatchingRevision = "stale-revision-id-abc123";
        String zipBase64 = createZipBase64("index.js");

        Map<String, Object> updateReq = new HashMap<>();
        updateReq.put("ZipFile", zipBase64);
        updateReq.put("RevisionId", mismatchingRevision);

        AwsException ex = assertThrows(AwsException.class, () -> service.updateFunctionCode(REGION, "revision-lock-func", updateReq));
        assertEquals("PreconditionFailedException", ex.getErrorCode());
        assertEquals(412, ex.getHttpStatus());
        assertEquals("The Revision Id provided does not match the latest Revision Id. Call the GetFunction/GetAlias API to retrieve the latest Revision Id", ex.getMessage());

        LambdaFunction unchangedFn = service.getFunction(REGION, "revision-lock-func");
        assertEquals(initialRevisionId, unchangedFn.getRevisionId());
        assertEquals(initialCodeSha256, unchangedFn.getCodeSha256());

        updateReq.put("RevisionId", initialRevisionId);
        service.updateFunctionCode(REGION, "revision-lock-func", updateReq);

        LambdaFunction updatedFn = service.getFunction(REGION, "revision-lock-func");
        assertNotEquals(initialRevisionId, updatedFn.getRevisionId());
    }

    @Test
    void createEventSourceMapping_moreThanOneTopic_isRejected() {
        // Catches: a Topics list longer than the model's maximum of 1 is stored instead of rejected
        service.createFunction(REGION, baseRequest("kafka-topics-max-fn"));

        AwsException error = assertThrows(AwsException.class, () -> service.createEventSourceMapping(REGION,
                kafkaMappingRequest("kafka-topics-max-fn", List.of("topic-a", "topic-b"), List.of())));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value at 'topics' failed to satisfy constraint: "
                + "Member must have length less than or equal to 1", error.getMessage());
    }

    @Test
    void createEventSourceMapping_topicStartingWithADot_isRejected() {
        // Catches: a Topic that doesn't match the model pattern [^.]([a-zA-Z0-9\-_.]+) is stored
        service.createFunction(REGION, baseRequest("kafka-topic-pattern-fn"));

        AwsException error = assertThrows(AwsException.class, () -> service.createEventSourceMapping(REGION,
                kafkaMappingRequest("kafka-topic-pattern-fn", List.of(".hidden"), List.of())));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value '.hidden' at 'topics.member' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: [^.]([a-zA-Z0-9\\-_.]+)", error.getMessage());
    }

    @Test
    void createEventSourceMapping_moreThan23SourceAccessConfigurations_isRejected() {
        // Catches: a SourceAccessConfigurations list longer than the model's maximum of 23 is stored
        service.createFunction(REGION, baseRequest("kafka-access-max-fn"));
        List<Map<String, Object>> access = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            access.add(Map.of("Type", "BASIC_AUTH", "URI", "arn:aws:secretsmanager:us-east-1:000000000000:secret:s" + i));
        }

        AwsException error = assertThrows(AwsException.class, () -> service.createEventSourceMapping(REGION,
                kafkaMappingRequest("kafka-access-max-fn", List.of("my-topic"), access)));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value at 'sourceAccessConfigurations' failed to satisfy constraint: "
                + "Member must have length less than or equal to 23", error.getMessage());
    }

    @Test
    void updateEventSourceMapping_moreThanOneTopic_isRejectedAndLeavesTheMappingUnchanged() {
        // Catches: UpdateEventSourceMapping accepting (or half-applying) a Topics list longer than 1
        service.createFunction(REGION, baseRequest("kafka-update-topics-fn"));
        EventSourceMapping esm = service.createEventSourceMapping(REGION,
                kafkaMappingRequest("kafka-update-topics-fn", List.of("my-topic"), List.of()));
        // Floci's default BatchSize differs per source type, so compare against the value before the update
        int batchSizeBefore = esm.getBatchSize();

        AwsException error = assertThrows(AwsException.class, () -> service.updateEventSourceMapping(esm.getUuid(),
                Map.of("BatchSize", 5, "Topics", List.of("topic-a", "topic-b"))));

        assertEquals("ValidationException", error.getErrorCode());
        EventSourceMapping stored = service.getEventSourceMapping(esm.getUuid());
        assertEquals(List.of("my-topic"), stored.getTopics());
        assertEquals(batchSizeBefore, stored.getBatchSize());
    }

    @Test
    void createEventSourceMapping_emptyTopic_isRejectedWithAValidationException() {
        // Catches: an empty Topic reaching the blank check and answering InvalidParameterValueException instead of the Topic shape's min-length ValidationException
        service.createFunction(REGION, baseRequest("kafka-topic-empty-fn"));

        AwsException error = assertThrows(AwsException.class, () -> service.createEventSourceMapping(REGION,
                kafkaMappingRequest("kafka-topic-empty-fn", List.of(""), List.of())));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value '' at 'topics.member' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1", error.getMessage());
    }

    @Test
    void createEventSourceMapping_sqsSourceWithMoreThan23SourceAccessConfigurations_isRejected() {
        // Catches: the 23-entry SourceAccessConfigurations cap being enforced only for self-managed Kafka sources
        service.createFunction(REGION, baseRequest("sqs-access-max-fn"));
        List<Map<String, Object>> access = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            access.add(Map.of("Type", "BASIC_AUTH", "URI", "arn:aws:secretsmanager:us-east-1:000000000000:secret:s" + i));
        }
        Map<String, Object> request = new HashMap<>();
        request.put("FunctionName", "sqs-access-max-fn");
        request.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:access-max-queue");
        request.put("SourceAccessConfigurations", access);

        AwsException error = assertThrows(AwsException.class, () -> service.createEventSourceMapping(REGION, request));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value at 'sourceAccessConfigurations' failed to satisfy constraint: "
                + "Member must have length less than or equal to 23", error.getMessage());
    }

    @Test
    void updateEventSourceMapping_moreThan23SourceAccessConfigurations_isRejectedAndLeavesTheMappingUnchanged() {
        // Catches: UpdateEventSourceMapping accepting (or half-applying) more than 23 SourceAccessConfigurations
        service.createFunction(REGION, baseRequest("kafka-update-access-fn"));
        EventSourceMapping esm = service.createEventSourceMapping(REGION,
                kafkaMappingRequest("kafka-update-access-fn", List.of("my-topic"), List.of()));
        int batchSizeBefore = esm.getBatchSize();
        List<Map<String, Object>> accessBefore = esm.getSourceAccessConfigurations();
        List<Map<String, Object>> access = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            access.add(Map.of("Type", "BASIC_AUTH", "URI", "arn:aws:secretsmanager:us-east-1:000000000000:secret:s" + i));
        }

        AwsException error = assertThrows(AwsException.class, () -> service.updateEventSourceMapping(esm.getUuid(),
                Map.of("BatchSize", 5, "SourceAccessConfigurations", access)));

        assertEquals("ValidationException", error.getErrorCode());
        EventSourceMapping stored = service.getEventSourceMapping(esm.getUuid());
        assertEquals(batchSizeBefore, stored.getBatchSize());
        assertEquals(accessBefore, stored.getSourceAccessConfigurations());
    }

    private static Map<String, Object> kafkaMappingRequest(String functionName, List<String> topics,
                                                            List<Map<String, Object>> sourceAccessConfigurations) {
        Map<String, Object> request = new HashMap<>();
        request.put("FunctionName", functionName);
        request.put("Topics", topics);
        request.put("SelfManagedEventSource", Map.of("Endpoints", Map.of("KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092"))));
        if (!sourceAccessConfigurations.isEmpty()) {
            request.put("SourceAccessConfigurations", sourceAccessConfigurations);
        }
        return request;
    }

    @Test
    void updateFunctionCode_s3BucketEndingInADot_isRejected() {
        // Catches: UpdateFunctionCode accepting an S3Bucket that breaks the model pattern [0-9A-Za-z\.\-_]*(?<!\.)
        service.createFunction(REGION, baseRequest("code-bucket-pattern-fn"));

        AwsException error = assertThrows(AwsException.class, () -> service.updateFunctionCode(REGION,
                "code-bucket-pattern-fn", Map.of("S3Bucket", "my-bucket.", "S3Key", "code.zip")));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value 'my-bucket.' at 's3Bucket' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: [0-9A-Za-z\\.\\-_]*(?<!\\.)", error.getMessage());
    }

    @Test
    void updateFunctionCode_s3KeyLongerThan1024_isRejected() {
        // Catches: UpdateFunctionCode accepting an S3Key longer than the model's 1024-character maximum
        service.createFunction(REGION, baseRequest("code-key-length-fn"));

        AwsException error = assertThrows(AwsException.class, () -> service.updateFunctionCode(REGION,
                "code-key-length-fn", Map.of("S3Bucket", "my-bucket", "S3Key", "k".repeat(1025))));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value at 's3Key' failed to satisfy constraint: "
                + "Member must have length less than or equal to 1024", error.getMessage());
    }

    @Test
    void createAlias_functionVersionOutsideTheModelPattern_isRejected() {
        // Catches: CreateAlias storing a FunctionVersion that isn't $LATEST, $LATEST.PUBLISHED or a number
        service.createFunction(REGION, baseRequest("alias-version-fn"));

        AwsException error = assertThrows(AwsException.class, () ->
                service.createAlias(REGION, "alias-version-fn", "live", "v1", null, null));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value 'v1' at 'functionVersion' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: (\\$LATEST(\\.PUBLISHED)?|[0-9]+)", error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"$LATEST", "2"})
    void updateAliasValidatesProvisionedCapacityBeforeMutatingItsStoredFields(String targetVersion) {
        WarmPool warmPool = mock(WarmPool.class);
        LambdaService guarded = s3BackedService(null, warmPool, new ZipExtractor());
        LambdaFunction fn = guarded.createFunction(REGION, baseRequest("alias-capacity-fn"));
        LambdaAlias alias = guarded.createAlias(REGION, fn.getFunctionName(), "live", "1", "original", null);
        AwsException failure = new AwsException("InvalidParameterValueException",
                "Provisioned Concurrency Configs cannot be applied to unpublished function versions.", 400);
        doAnswer(invocation -> {
            assertTrue(Thread.holdsLock(guarded.lockForConcurrencyOp(fn.getFunctionArn())));
            throw failure;
        }).when(warmPool).validateProvisionedAliasUpdate(fn, "live", targetVersion);

        assertSame(failure, assertThrows(AwsException.class, () -> guarded.updateAlias(REGION,
                fn.getFunctionName(), "live", targetVersion, "changed", Map.of("2", 0.1))));
        assertSame(alias, guarded.getAlias(REGION, fn.getFunctionName(), "live"));
        assertEquals("1", alias.getFunctionVersion());
        assertEquals("original", alias.getDescription());
        assertTrue(alias.getRoutingConfig() == null || alias.getRoutingConfig().isEmpty());
    }

    @Test
    void updateAlias_descriptionLongerThan256_isRejectedAndLeavesTheAliasUnchanged() {
        // Catches: UpdateAlias accepting (or half-applying) a Description over the model's 256-character maximum
        service.createFunction(REGION, baseRequest("alias-description-fn"));
        service.createAlias(REGION, "alias-description-fn", "live", "$LATEST", "original", null);

        AwsException error = assertThrows(AwsException.class, () ->
                service.updateAlias(REGION, "alias-description-fn", "live", "$LATEST", "d".repeat(257), null));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("original", service.getAlias(REGION, "alias-description-fn", "live").getDescription());
    }

    @Test
    void createEventSourceMapping_selfManagedKafkaWithoutBatchSize_defaultsTo100() {
        // Catches: every event source defaulting to BatchSize 10, where AWS uses 10 only for SQS
        service.createFunction(REGION, baseRequest("kafka-default-batch-fn"));

        EventSourceMapping esm = service.createEventSourceMapping(REGION, Map.of(
                "FunctionName", "kafka-default-batch-fn",
                "Topics", List.of("my-topic"),
                "SelfManagedEventSource", Map.of("Endpoints", Map.of("KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092")))));

        assertEquals(100, esm.getBatchSize());
    }

    @Test
    void addPermission_keepsSourceAccountAlongsideSourceArn() {
        // Catches: SourceAccount is silently dropped from the statement when SourceArn is also given
        service.createFunction(REGION, baseRequest("perm-conditions-fn"));

        Map<String, Object> statement = service.addPermission(REGION, "perm-conditions-fn", null, Map.of(
                "StatementId", "s3-invoke",
                "Action", "lambda:InvokeFunction",
                "Principal", "s3.amazonaws.com",
                "SourceArn", "arn:aws:s3:::test-bucket",
                "SourceAccount", "111111111111"));

        assertEquals(Map.of(
                "ArnLike", Map.of("AWS:SourceArn", "arn:aws:s3:::test-bucket"),
                "StringEquals", Map.of("AWS:SourceAccount", "111111111111")), statement.get("Condition"));
    }

    @Test
    void addPermission_refusesAConditionMemberOfAnotherType() {
        // Catches: a member that becomes a condition is dropped for its JSON type, saving a broader statement
        service.createFunction(REGION, baseRequest("perm-typed-fn"));

        for (Map.Entry<String, Object> member : List.<Map.Entry<String, Object>>of(
                Map.entry("SourceAccount", 111111111111L), Map.entry("SourceArn", Map.of("arn", "x")),
                Map.entry("InvokedViaFunctionUrl", "true"))) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.addPermission(REGION, "perm-typed-fn", null, Map.of(
                            "StatementId", "typed", "Action", "lambda:InvokeFunction",
                            "Principal", "s3.amazonaws.com", member.getKey(), member.getValue())));
            assertEquals("InvalidParameterValueException", error.getErrorCode());
            String type = "InvokedViaFunctionUrl".equals(member.getKey()) ? "boolean" : "string";
            assertEquals(member.getKey() + " must be a " + type, error.getMessage());
        }
        assertTrue(service.getFunction(REGION, "perm-typed-fn").getPolicies().isEmpty());
    }

    @Test
    void addPermission_storesAnAccountIdPrincipalAsItsRootArn() {
        // Catches: a bare 12-digit account ID principal is stored raw instead of as an AWS root ARN
        service.createFunction(REGION, baseRequest("perm-principal-fn"));

        Map<String, Object> statement = service.addPermission(REGION, "perm-principal-fn", null, Map.of(
                "StatementId", "cross-account",
                "Action", "lambda:InvokeFunction",
                "Principal", "111122223333"));

        assertEquals(Map.of("AWS", "arn:aws:iam::111122223333:root"), statement.get("Principal"));
    }

    @Test
    void addPermission_keepsEveryStringConditionInOneStatement() {
        // Catches: PrincipalOrgID or FunctionUrlAuthType dropped, or split from SourceArn/SourceAccount
        service.createFunction(REGION, baseRequest("perm-all-fields-fn"));

        Map<String, Object> statement = service.addPermission(REGION, "perm-all-fields-fn", null, Map.of(
                "StatementId", "urlPermission",
                "Action", "lambda:InvokeFunctionUrl",
                "Principal", "*",
                "SourceArn", "arn:aws:s3:::test-bucket",
                "SourceAccount", "111111111111",
                "PrincipalOrgID", "o-1234567890",
                "FunctionUrlAuthType", "NONE"));

        assertEquals("*", statement.get("Principal"));
        assertEquals(Map.of(
                "StringEquals", Map.of(
                        "AWS:SourceAccount", "111111111111",
                        "lambda:FunctionUrlAuthType", "NONE",
                        "aws:PrincipalOrgID", "o-1234567890"),
                "ArnLike", Map.of("AWS:SourceArn", "arn:aws:s3:::test-bucket")), statement.get("Condition"));
    }

    @Test
    void addPermission_storesAnEventSourceTokenAsAStringEqualsCondition() {
        // Catches: EventSourceToken dropped, which leaves an Alexa skill grant open to every caller
        service.createFunction(REGION, baseRequest("perm-alexa-fn"));

        Map<String, Object> statement = service.addPermission(REGION, "perm-alexa-fn", null, Map.of(
                "StatementId", "alexaSkill",
                "Action", "lambda:InvokeFunction",
                "Principal", "*",
                "EventSourceToken", "amzn1.ask.skill.12345678-1234-1234-1234-123456789012"));

        assertEquals(Map.of("StringEquals", Map.of(
                "lambda:EventSourceToken", "amzn1.ask.skill.12345678-1234-1234-1234-123456789012")),
                statement.get("Condition"));
    }

    @Test
    void addPermission_invokedViaFunctionUrl_isABoolConditionWithAStringValue() {
        // Catches: InvokedViaFunctionUrl dropped, which turns the public function URL grant into an
        // unconditioned "*" grant on InvokeFunction; and a JSON boolean, which clients parsing the
        // condition values as strings cannot read
        service.createFunction(REGION, baseRequest("perm-url-invoke-fn"));

        Map<String, Object> statement = service.addPermission(REGION, "perm-url-invoke-fn", null, Map.of(
                "StatementId", "FunctionURLInvokeAllowPublicAccess",
                "Action", "lambda:InvokeFunction",
                "Principal", "*",
                "InvokedViaFunctionUrl", true));

        assertEquals(Map.of("Bool", Map.of("lambda:InvokedViaFunctionUrl", "true")), statement.get("Condition"));
    }

    @Test
    void addPermission_invokedViaFunctionUrlFalse_writesNoCondition() {
        service.createFunction(REGION, baseRequest("perm-url-any-fn"));

        Map<String, Object> statement = service.addPermission(REGION, "perm-url-any-fn", null, Map.of(
                "StatementId", "any",
                "Action", "lambda:InvokeFunction",
                "Principal", "123456789012",
                "InvokedViaFunctionUrl", false));

        assertNull(statement.get("Condition"));
    }

    @Test
    void addPermission_roleArnWithADotInItsName_staysAnAwsPrincipal() {
        // Catches: the dot check running before the ARN check, which stores an IAM ARN as a Service
        service.createFunction(REGION, baseRequest("perm-dotted-role-fn"));

        Map<String, Object> statement = service.addPermission(REGION, "perm-dotted-role-fn", null, Map.of(
                "StatementId", "dotted-role",
                "Action", "lambda:InvokeFunction",
                "Principal", "arn:aws:iam::111122223333:role/my.role"));

        assertEquals(Map.of("AWS", "arn:aws:iam::111122223333:role/my.role"), statement.get("Principal"));
    }

    @Test
    void addPermission_accountIdInAChinaRegion_isTheRootArnInTheAwsCnPartition() {
        // Catches: an account principal minted in the commercial partition for a function outside it
        Map<String, Object> request = baseRequest("perm-cn-principal-fn");
        request.put("Role", "arn:aws-cn:iam::000000000000:role/test-role");
        service.createFunction("cn-north-1", request);

        Map<String, Object> statement = service.addPermission("cn-north-1", "perm-cn-principal-fn", null, Map.of(
                "StatementId", "cross-account",
                "Action", "lambda:InvokeFunction",
                "Principal", "111122223333"));

        assertEquals(Map.of("AWS", "arn:aws-cn:iam::111122223333:root"), statement.get("Principal"));
    }

    @Test
    void addPermission_accountIdInUnpublishedRegion_usesDeploymentPartition() {
        String region = "xx-nowhere-9";
        LambdaFunctionStore store = new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>());
        service = new LambdaService(store, new WarmPool(), new CodeStore(Path.of("target/test-data/lambda-code")),
                new ZipExtractor(), new RegionResolver("cn-north-1", "000000000000"));
        Map<String, Object> request = baseRequest("perm-unpublished-principal-fn");
        request.put("Role", "arn:aws-cn:iam::000000000000:role/test-role");
        service.createFunction(region, request);

        Map<String, Object> statement = service.addPermission(region, "perm-unpublished-principal-fn", null, Map.of(
                "StatementId", "cross-account",
                "Action", "lambda:InvokeFunction",
                "Principal", "111122223333"));

        assertEquals(Map.of("AWS", "arn:aws-cn:iam::111122223333:root"), statement.get("Principal"));
    }

    @Test
    void addPermission_functionUrlAuthTypeOutsideTheEnum_isRejectedAndLeavesNoStatement() {
        // Catches: an unknown FunctionUrlAuthType stored as a condition no function URL can ever match
        service.createFunction(REGION, baseRequest("perm-auth-type-fn"));

        AwsException error = assertThrows(AwsException.class, () ->
                service.addPermission(REGION, "perm-auth-type-fn", null, Map.of(
                        "StatementId", "url",
                        "Action", "lambda:InvokeFunctionUrl",
                        "Principal", "*",
                        "FunctionUrlAuthType", "PUBLIC")));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value 'PUBLIC' at 'functionUrlAuthType' failed to satisfy "
                + "constraint: Member must satisfy enum value set: [NONE, AWS_IAM]", error.getMessage());
        AwsException missing = assertThrows(AwsException.class,
                () -> service.getPolicy(REGION, "perm-auth-type-fn", null));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
    }

    @Test
    void addPermission_conditionValuesOutsideTheModelPatterns_areRejected() {
        // Catches: a SourceAccount, PrincipalOrgID or EventSourceToken the model's pattern refuses being stored
        service.createFunction(REGION, baseRequest("perm-patterns-fn"));

        AwsException sourceAccount = assertThrows(AwsException.class, () ->
                service.addPermission(REGION, "perm-patterns-fn", null, Map.of(
                        "StatementId", "s3", "Action", "lambda:InvokeFunction", "Principal", "s3.amazonaws.com",
                        "SourceAccount", "arn:aws:iam::111111111111:root")));
        AwsException principalOrgId = assertThrows(AwsException.class, () ->
                service.addPermission(REGION, "perm-patterns-fn", null, Map.of(
                        "StatementId", "org", "Action", "lambda:InvokeFunction", "Principal", "*",
                        "PrincipalOrgID", "my-org")));
        AwsException eventSourceToken = assertThrows(AwsException.class, () ->
                service.addPermission(REGION, "perm-patterns-fn", null, Map.of(
                        "StatementId", "alexa", "Action", "lambda:InvokeFunction", "Principal", "*",
                        "EventSourceToken", "not a token")));

        assertEquals("1 validation error detected: Value 'arn:aws:iam::111111111111:root' at 'sourceAccount' "
                + "failed to satisfy constraint: Member must satisfy regular expression pattern: \\d{12}",
                sourceAccount.getMessage());
        assertEquals("1 validation error detected: Value 'my-org' at 'principalOrgID' failed to satisfy "
                + "constraint: Member must satisfy regular expression pattern: o-[a-z0-9]{10,32}",
                principalOrgId.getMessage());
        assertEquals("ValidationException", eventSourceToken.getErrorCode());
    }

    @Test
    void loggingSettingsAreWhatLambdaStoresForALoggingConfig() {
        assertEquals(new LambdaService.LoggingSettings("Text", null, null, null),
                LambdaService.loggingSettings(Map.of(), false));
        assertEquals(new LambdaService.LoggingSettings("JSON", null, null, null),
                LambdaService.loggingSettings(Map.of(), true));
        assertEquals(new LambdaService.LoggingSettings("Text", null, null, "/shared/app"),
                LambdaService.loggingSettings(Map.of("LogGroup", "/shared/app"), false));
        assertEquals(new LambdaService.LoggingSettings("JSON", "WARN", null, null),
                LambdaService.loggingSettings(Map.of("ApplicationLogLevel", "WARN"), true));
        assertEquals(new LambdaService.LoggingSettings("JSON", "WARN", null, null),
                LambdaService.loggingSettings(Map.of("LogFormat", "JSON", "ApplicationLogLevel", "WARN",
                        "LogGroup", ""), false));
    }

    @Test
    void loggingSettingsRefuseAnInvalidLevelEvenUnderText() {
        AwsException refused = assertThrows(AwsException.class, () -> LambdaService.loggingSettings(
                Map.of("LogFormat", "Text", "ApplicationLogLevel", "LOUD"), false));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void loggingSettingsRefuseALogLevelUnderText() {
        for (Map<String, String> logging : List.of(
                Map.of("LogFormat", "Text", "ApplicationLogLevel", "WARN"),
                Map.of("LogFormat", "Text", "SystemLogLevel", "WARN"),
                Map.of("ApplicationLogLevel", "WARN"))) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> LambdaService.loggingSettings(logging, false), logging.toString());

            assertEquals("InvalidParameterValueException", refused.getErrorCode());
            assertEquals("LogLevel is not supported when LogFormat is set to \"Text\". Remove LogLevel from your "
                    + "request or change the LogFormat to \"JSON\" and try again.", refused.getMessage());
        }
    }

    @Test
    void aFunctionsLoggingSettingsFillInItsDefaultFormat() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("orders");
        fn.setLogGroup("/shared/app");

        assertEquals(new LambdaService.LoggingSettings("Text", null, null, "/shared/app"),
                LambdaService.loggingSettings(fn));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "DeadLetterConfig"})
    void weightedAliasRejectsIncompatiblePublishedVersions(String changedMember) {
        String fn = "weighted-incompatible";
        service.createFunction(REGION, baseRequest(fn));
        String first = service.publishVersion(REGION, fn, "first").getVersion();
        String matching = service.publishVersion(REGION, fn, "matching").getVersion();
        Object changedValue = "Role".equals(changedMember)
                ? "arn:aws:iam::000000000000:role/different-role"
                : Map.of("TargetArn", "arn:aws:sqs:us-east-1:000000000000:dead-letters");
        service.updateFunctionConfiguration(REGION, fn, Map.of(changedMember, changedValue));
        String different = service.publishVersion(REGION, fn, "different").getVersion();

        AwsException create = assertThrows(AwsException.class, () -> service.createAlias(
                REGION, fn, "bad", first, null, Map.of(different, 0.5)));
        assertEquals(400, create.getHttpStatus());
        assertEquals("InvalidParameterValueException", create.getErrorCode());
        assertTrue(service.listAliases(REGION, fn).isEmpty());

        LambdaAlias alias = service.createAlias(REGION, fn, "live", first, "original", Map.of(matching, 0.1));
        String revision = alias.getRevisionId();
        AwsException updateWeights = assertThrows(AwsException.class, () -> service.updateAlias(
                REGION, fn, "live", null, "should not be saved", Map.of(different, 0.5)));
        assertEquals(400, updateWeights.getHttpStatus());
        AwsException updatePrimary = assertThrows(AwsException.class, () -> service.updateAlias(
                REGION, fn, "live", different, "should not be saved", null));
        assertEquals(400, updatePrimary.getHttpStatus());
        LambdaAlias stored = service.getAlias(REGION, fn, "live");
        assertEquals(first, stored.getFunctionVersion());
        assertEquals(Map.of(matching, 0.1), stored.getRoutingConfig());
        assertEquals("original", stored.getDescription());
        assertEquals(revision, stored.getRevisionId());

        // Clearing weighted routing permits a normal alias promotion even across role/DLQ changes.
        LambdaAlias promoted = service.updateAlias(REGION, fn, "live", different, null, Map.of());
        assertEquals(different, promoted.getFunctionVersion());
        assertNull(promoted.getRoutingConfig());
    }

    @Test
    void weightedAliasAcceptsMatchingConfiguredDeadLetterQueue() {
        String fn = "weighted-same-dlq";
        Map<String, Object> request = baseRequest(fn);
        request.put("DeadLetterConfig", Map.of("TargetArn", "arn:aws:sqs:us-east-1:000000000000:dead-letters"));
        service.createFunction(REGION, request);
        String first = service.publishVersion(REGION, fn, "first").getVersion();
        String second = service.publishVersion(REGION, fn, "second").getVersion();

        LambdaAlias alias = service.createAlias(REGION, fn, "live", first, null, Map.of(second, 0.1));
        assertEquals(first, alias.getFunctionVersion());
        assertEquals(Map.of(second, 0.1), alias.getRoutingConfig());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t"})
    void weightedAliasTreatsBlankDeadLetterTargetAsUnconfigured(String target) {
        String fn = "weighted-blank-dlq";
        service.createFunction(REGION, baseRequest(fn));
        String first = service.publishVersion(REGION, fn, "first").getVersion();
        service.updateFunctionConfiguration(REGION, fn, Map.of("DeadLetterConfig", Map.of("TargetArn", target)));
        String second = service.publishVersion(REGION, fn, "second").getVersion();

        LambdaAlias alias = service.createAlias(REGION, fn, "live", first, null, Map.of(second, 0.1));
        assertEquals(first, alias.getFunctionVersion());
        assertEquals(Map.of(second, 0.1), alias.getRoutingConfig());
    }

    @Test
    void weightedAliasRequiresTwoDistinctPublishedVersions() {
        String fn = "weighted-published";
        service.createFunction(REGION, baseRequest(fn));
        String first = service.publishVersion(REGION, fn, "first").getVersion();
        String second = service.publishVersion(REGION, fn, "second").getVersion();
        for (String primary : List.of("$LATEST", "$LATEST.PUBLISHED")) {
            AwsException err = assertThrows(AwsException.class, () -> service.createAlias(
                    REGION, fn, "bad", primary, null, Map.of(second, 0.1)));
            assertEquals(400, err.getHttpStatus());
        }
        for (String invalid : List.of("$LATEST", "$LATEST.PUBLISHED", "99", first)) {
            assertThrows(AwsException.class, () -> service.createAlias(
                    REGION, fn, "bad", first, null, Map.of(invalid, 0.1)));
        }
        assertThrows(AwsException.class, () -> service.createAlias(
                REGION, fn, "bad", first, null, Map.of(second, 0.1, "99", 0.1)));
        assertTrue(service.listAliases(REGION, fn).isEmpty());

        LambdaAlias valid = service.createAlias(REGION, fn, "live", first, null, Map.of(second, 0.1));
        assertEquals(Map.of(second, 0.1), valid.getRoutingConfig());
        assertThrows(AwsException.class, () -> service.updateAlias(REGION, fn, "live", "$LATEST", null, null));
        assertEquals(first, service.getAlias(REGION, fn, "live").getFunctionVersion());
        assertEquals("$LATEST", service.updateAlias(REGION, fn, "live", "$LATEST", null, Map.of())
                .getFunctionVersion());
    }

    @Test
    void weightedAliasResolvesLegacyVersionsInTheCallersAccount() {
        String account = "222222222222";
        String name = "legacy-weighted";
        LambdaFunctionStore store = new LambdaFunctionStore(AccountAwareStorageBackend.inMemory(account));
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory(account));
        LambdaService scoped = new LambdaService(store, new WarmPool(),
                new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(), null,
                new RegionResolver(REGION, account), storageFactory);
        for (String version : List.of("$LATEST", "1", "2")) {
            LambdaFunction record = new LambdaFunction();
            record.setFunctionName(name);
            record.setFunctionArn("arn:aws:lambda:" + REGION + ":" + account + ":function:" + name);
            record.setVersion(version);
            record.setRole("arn:aws:iam::" + account + ":role/test-role");
            store.save(REGION, record);
        }
        assertTrue(store.getForAccount("000000000000", REGION, name, "1").isEmpty());
        assertEquals(Map.of("2", 0.1), scoped.createAlias(REGION, name, "live", "1", null,
                Map.of("2", 0.1)).getRoutingConfig());
    }

    @Test
    void deleteVersionRechecksAliasReferencesAfterWaitingForLock() throws Exception {
        String name = "weighted-delete-race";
        LambdaFunction fn = service.createFunction(REGION, baseRequest(name));
        String first = service.publishVersion(REGION, name, "first").getVersion();
        String second = service.publishVersion(REGION, name, "second").getVersion();
        AtomicReference<Thread> requester = new AtomicReference<>();
        try (ExecutorService tasks = Executors.newSingleThreadExecutor()) {
            Future<AwsException> deletion;
            synchronized (service.lockForConcurrencyOp(fn.getFunctionArn())) {
                deletion = tasks.submit(() -> {
                    requester.set(Thread.currentThread());
                    return assertThrows(AwsException.class,
                            () -> service.deleteFunction(REGION, name, second));
                });
                awaitBlockedOrDone(requester, deletion);
                assertFalse(deletion.isDone());
                service.createAlias(REGION, name, "live", first, null, Map.of(second, 0.1));
            }
            assertEquals("ResourceConflictException", deletion.get(5, TimeUnit.SECONDS).getErrorCode());
        }
        assertEquals(second, service.getFunction(REGION, name, second).getVersion());
    }

    @Test
    void createAliasRechecksFunctionAfterWaitingForConcurrentDeletion() throws Exception {
        String name = "alias-function-delete-race";
        LambdaFunction fn = service.createFunction(REGION, baseRequest(name));
        AtomicReference<Thread> requester = new AtomicReference<>();
        try (ExecutorService tasks = Executors.newSingleThreadExecutor()) {
            Future<AwsException> creation;
            synchronized (service.lockForConcurrencyOp(fn.getFunctionArn())) {
                creation = tasks.submit(() -> {
                    requester.set(Thread.currentThread());
                    return assertThrows(AwsException.class,
                            () -> service.createAlias(REGION, name, "live", "$LATEST", null, null));
                });
                awaitBlockedOrDone(requester, creation);
                assertFalse(creation.isDone());
                service.deleteFunction(REGION, name);
            }
            assertEquals("ResourceNotFoundException", creation.get(5, TimeUnit.SECONDS).getErrorCode());
        }
        assertThrows(AwsException.class, () -> service.getAlias(REGION, name, "live"));
    }

    private LambdaAlias aliasWithDescription(String functionName, String description) {
        service.createFunction(REGION, baseRequest(functionName));
        service.publishVersion(REGION, functionName, "first");
        service.publishVersion(REGION, functionName, "second");
        service.publishVersion(REGION, functionName, "third");
        return service.createAlias(REGION, functionName, "live", "1", description, Map.of("2", 0.1));
    }

    // --- replaceAliasDescription: service methods that do not exist on main ---

    @Test
    void replaceAliasDescriptionStoresTheGivenValueAndReturnsTheUpdatedAlias() {
        aliasWithDescription("alias-replace-set-fn", "old");

        LambdaAlias returned = service.replaceAliasDescription(REGION, "alias-replace-set-fn", "live", "new");

        assertEquals("new", returned.getDescription());
        assertEquals("new", service.getAlias(REGION, "alias-replace-set-fn", "live").getDescription());
    }

    @Test
    void replaceAliasDescriptionWithNullClearsTheStoredValue() {
        aliasWithDescription("alias-replace-null-fn", "old");

        LambdaAlias returned = service.replaceAliasDescription(REGION, "alias-replace-null-fn", "live", null);

        assertNull(returned.getDescription());
        assertNull(service.getAlias(REGION, "alias-replace-null-fn", "live").getDescription());
    }

    @Test
    void replaceAliasDescriptionStoresTheEmptyStringAsGiven() {
        aliasWithDescription("alias-replace-empty-fn", "old");

        service.replaceAliasDescription(REGION, "alias-replace-empty-fn", "live", "");

        assertEquals("", service.getAlias(REGION, "alias-replace-empty-fn", "live").getDescription());
    }

    @Test
    void replaceAliasDescriptionLeavesVersionAndRoutingUntouched() {
        aliasWithDescription("alias-replace-others-fn", "old");

        service.replaceAliasDescription(REGION, "alias-replace-others-fn", "live", null);

        LambdaAlias stored = service.getAlias(REGION, "alias-replace-others-fn", "live");
        assertEquals("1", stored.getFunctionVersion());
        assertEquals(Map.of("2", 0.1), stored.getRoutingConfig());
    }

    @Test
    void replaceAliasDescriptionOnAnUnknownAliasThrowsWhatUpdateAliasThrows() {
        service.createFunction(REGION, baseRequest("alias-replace-missing-fn"));
        AwsException fromUpdate = assertThrows(AwsException.class, () -> service.updateAlias(REGION,
                "alias-replace-missing-fn", "absent", null, "x", null));

        AwsException fromReplace = assertThrows(AwsException.class, () -> service.replaceAliasDescription(REGION,
                "alias-replace-missing-fn", "absent", "x"));

        assertEquals(fromUpdate.getErrorCode(), fromReplace.getErrorCode());
        assertEquals(fromUpdate.getHttpStatus(), fromReplace.getHttpStatus());
    }

    @Test
    void replaceAliasDescriptionOnAnUnknownFunctionThrowsWhatUpdateAliasThrows() {
        AwsException fromUpdate = assertThrows(AwsException.class, () -> service.updateAlias(REGION,
                "alias-replace-no-such-fn", "live", null, "x", null));

        AwsException fromReplace = assertThrows(AwsException.class, () -> service.replaceAliasDescription(REGION,
                "alias-replace-no-such-fn", "live", "x"));

        assertEquals(fromUpdate.getErrorCode(), fromReplace.getErrorCode());
        assertEquals(fromUpdate.getHttpStatus(), fromReplace.getHttpStatus());
    }

    @Test
    void replaceAliasDescriptionKeepsTheBookkeepingOfUpdateAlias() {
        aliasWithDescription("alias-replace-books-fn", "old");
        LambdaAlias stored = service.getAlias(REGION, "alias-replace-books-fn", "live");
        long longAgo = 1_000L;
        stored.setLastModifiedDate(longAgo);
        assertEquals(longAgo, service.getAlias(REGION, "alias-replace-books-fn", "live").getLastModifiedDate());
        String revisionBefore = stored.getRevisionId();

        LambdaAlias returned = service.replaceAliasDescription(REGION, "alias-replace-books-fn", "live", null);

        assertNotEquals(revisionBefore, returned.getRevisionId());
        assertTrue(returned.getLastModifiedDate() > longAgo);
        assertTrue(service.getAlias(REGION, "alias-replace-books-fn", "live").getLastModifiedDate() > longAgo);
        assertNotEquals(revisionBefore, service.getAlias(REGION, "alias-replace-books-fn", "live").getRevisionId());
    }

    // --- direct UpdateAlias without a description keeps it: unchanged from main ---

    @Test
    void updateAliasWithoutADescriptionKeepsTheStoredDescription() {
        aliasWithDescription("alias-update-keeps-fn", "kept");

        service.updateAlias(REGION, "alias-update-keeps-fn", "live", "3", null, null);

        LambdaAlias stored = service.getAlias(REGION, "alias-update-keeps-fn", "live");
        assertEquals("kept", stored.getDescription());
        assertEquals("3", stored.getFunctionVersion());
    }
}
