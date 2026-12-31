package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.ParallelLocks;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Answers;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LambdaLayerCodePathIsolationTest {

    private static final String LAYER_NAME = "shared-layer";

    @Test
    void sameLayerVersionInDifferentRegionsUsesDifferentCodePaths(@TempDir Path baseDir) throws Exception {
        LambdaLayerStore store = new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111"));
        LambdaLayerService service = serviceFor(baseDir, "111111111111", store);

        LambdaLayerVersion east = service.publishLayerVersion("us-east-1", LAYER_NAME, request("east"));
        LambdaLayerVersion west = service.publishLayerVersion("eu-west-1", LAYER_NAME, request("west"));

        assertNotEquals(east.getCodeLocalPath(), west.getCodeLocalPath());
        assertEqualsContent(east.getCodeLocalPath(), "east");
        assertEqualsContent(west.getCodeLocalPath(), "west");
    }

    @Test
    void sameLayerVersionInDifferentAccountsUsesDifferentCodePaths(@TempDir Path baseDir) throws Exception {
        LambdaLayerVersion accountA = publish(serviceFor(baseDir, "111111111111"), "A");
        LambdaLayerVersion accountB = publish(serviceFor(baseDir, "222222222222"), "B");

        assertNotEquals(accountA.getCodeLocalPath(), accountB.getCodeLocalPath());
        assertEqualsContent(accountA.getCodeLocalPath(), "A");
        assertEqualsContent(accountB.getCodeLocalPath(), "B");
    }

    @Test
    void dotSegmentsInAccountAndRegionCannotEscapeTheirDirectories(@TempDir Path baseDir) throws Exception {
        LambdaLayerStore store = new LambdaLayerStore(AccountAwareStorageBackend.inMemory(".."));
        LambdaLayerVersion layer = serviceFor(baseDir, "..", store)
                .publishLayerVersion("..", "../" + LAYER_NAME, request("dots"));

        Path layerRoot = baseDir.resolve("layers").toAbsolutePath().normalize();
        Path extracted = Path.of(layer.getCodeLocalPath()).toAbsolutePath().normalize();
        assertTrue(extracted.startsWith(layerRoot), "extracted path escaped layer root: " + extracted);
        Path relative = layerRoot.relativize(extracted);
        assertEquals(4, relative.getNameCount(), "expected layers/<account>/<region>/<layer>/<version>: " + relative);
        relative.forEach(segment -> assertNotEquals("..", segment.toString(), "path segment escaped: " + relative));
        assertEqualsContent(layer.getCodeLocalPath(), "dots");
    }

    @Test
    void allDotPathSegmentsUseTheSameSafePlaceholderAsCodeStore(@TempDir Path baseDir) throws Exception {
        LambdaLayerVersion layer = serviceFor(baseDir, "...")
                .publishLayerVersion("...", "...", request("dots"));

        assertEquals(baseDir.resolve("layers/_/_/_/1").toAbsolutePath().normalize(),
                Path.of(layer.getCodeLocalPath()).toAbsolutePath().normalize());
    }

    @Test
    void deletingLayerVersionInOneRegionKeepsTheOtherRegionsCode(@TempDir Path baseDir) throws Exception {
        LambdaLayerStore store = new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111"));
        LambdaLayerService service = serviceFor(baseDir, "111111111111", store);
        LambdaLayerVersion east = service.publishLayerVersion("us-east-1", LAYER_NAME, request("east"));
        LambdaLayerVersion west = service.publishLayerVersion("eu-west-1", LAYER_NAME, request("west"));

        service.deleteLayerVersion("us-east-1", LAYER_NAME, east.getVersion());

        assertFalse(Files.exists(Path.of(east.getCodeLocalPath())));
        assertEqualsContent(west.getCodeLocalPath(), "west");
    }

    @Test
    void deletingLayerVersionInOneAccountKeepsTheOtherAccountsCode(@TempDir Path baseDir) throws Exception {
        LambdaLayerService serviceA = serviceFor(baseDir, "111111111111");
        LambdaLayerService serviceB = serviceFor(baseDir, "222222222222");
        LambdaLayerVersion accountA = publish(serviceA, "A");
        LambdaLayerVersion accountB = publish(serviceB, "B");

        serviceA.deleteLayerVersion("us-east-1", LAYER_NAME, accountA.getVersion());

        assertFalse(Files.exists(Path.of(accountA.getCodeLocalPath())));
        assertEqualsContent(accountB.getCodeLocalPath(), "B");
    }

    // Catches: a run in memory that writes over, or deletes, the content of the layer versions another run kept. It can
    // have their records too, as seeds.
    @Test
    void aRunInMemoryLeavesTheContentAnotherRunKept(@TempDir Path baseDir) throws Exception {
        LambdaLayerStore store = new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111"));
        LambdaLayerVersion kept = publish(serviceFor(baseDir, "111111111111", store), "kept");
        ServiceConfigAccess memory = mock(ServiceConfigAccess.class);
        when(memory.storageMode("lambda")).thenReturn("memory");

        LambdaLayerService fresh = serviceFor(baseDir, "111111111111",
                new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111")), null, memory);
        LambdaLayerVersion own = publish(fresh, "memory");
        assertEqualsContent(own.getCodeLocalPath(), "memory");
        fresh.deleteLayerVersion("us-east-1", LAYER_NAME, own.getVersion());
        serviceFor(baseDir, "111111111111", store, null, memory)
                .deleteLayerVersion("us-east-1", LAYER_NAME, kept.getVersion());

        assertEquals(kept.getVersion(), own.getVersion());
        assertFalse(Files.exists(Path.of(own.getCodeLocalPath())));
        assertEqualsContent(kept.getCodeLocalPath(), "kept");
    }

    // Catches: files kept without their record, or thrown away with the run while the record stays.
    @ParameterizedTest
    @ResourceLock(ParallelLocks.CONFIG_MAPPING)
    @CsvSource({"memory, persistent, true", "persistent, memory, false"})
    void filesGoWhereLambdasOwnStorageModePutsTheirRecords(String mode, String lambdaMode, boolean kept,
                                                           @TempDir Path directory) throws Exception {
        Path codePath = directory.resolve("code");
        EmulatorConfig config = new SmallRyeConfigBuilder()
                .withSources(new PropertiesConfigSource(Map.of("floci.storage.mode", mode,
                        "floci.storage.services.lambda.mode", lambdaMode,
                        "floci.storage.persistent-path", directory.toString(),
                        "floci.services.lambda.code-path", codePath.toString()), "storage modes", 300))
                .withMapping(EmulatorConfig.class)
                .build().getConfigMapping(EmulatorConfig.class);
        ServiceConfigAccess modes = new ServiceConfigAccess(new ResolvedServiceCatalog(config), config);
        RegionResolver regions = new RegionResolver("us-east-1", "111111111111");
        StorageFactory storage = new StorageFactory(config, modes);
        LambdaLayerVersion layer = publish(new LambdaLayerService(new LambdaLayerStore(storage), new ZipExtractor(),
                config, regions, null, modes), "content");
        storage.shutdownAll();
        StorageFactory restarted = new StorageFactory(config, modes);
        boolean recorded = new LambdaLayerStore(restarted).get("us-east-1", LAYER_NAME, layer.getVersion()).isPresent();
        restarted.shutdownAll();

        assertEquals(kept, recorded);
        Path root = kept ? codePath : codePath.resolve("@memory");
        assertTrue(Path.of(layer.getCodeLocalPath()).startsWith(kept ? root.resolve("layers") : root));
        assertTrue(new CodeStore(config, modes).getCodePath("111111111111", "us-east-1", "function")
                .startsWith(kept ? root.resolve("111111111111") : root));
    }

    @Test
    void restartedServiceUsesThePersistedCodePath(@TempDir Path baseDir) throws Exception {
        LambdaLayerStore store = new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111"));
        LambdaLayerVersion published = publish(serviceFor(baseDir, "111111111111", store), "persisted");

        LambdaLayerVersion restored = serviceFor(baseDir, "111111111111", store)
                .getLayerVersion("us-east-1", LAYER_NAME, published.getVersion());

        assertEquals(published.getCodeLocalPath(), restored.getCodeLocalPath());
        assertEqualsContent(restored.getCodeLocalPath(), "persisted");
    }

    @Test
    void publishLayerVersionRejectsBareStringCompatibilityLists(@TempDir Path baseDir) throws Exception {
        // Catches: a non-list CompatibleRuntimes/CompatibleArchitectures being ignored instead of rejected
        LambdaLayerService service = serviceFor(baseDir, "111111111111");
        Map<String, Object> runtimes = Map.of("Content", Map.of("ZipFile", zipBase64("r")),
                "CompatibleRuntimes", "python3.12");
        Map<String, Object> architectures = Map.of("Content", Map.of("ZipFile", zipBase64("a")),
                "CompatibleArchitectures", "x86_64");

        AwsException badRuntimes = assertThrows(AwsException.class,
                () -> service.publishLayerVersion("us-east-1", LAYER_NAME, runtimes));
        AwsException badArchitectures = assertThrows(AwsException.class,
                () -> service.publishLayerVersion("us-east-1", LAYER_NAME, architectures));

        assertEquals("SerializationException", badRuntimes.getErrorCode());
        assertEquals("SerializationException", badArchitectures.getErrorCode());
    }

    private static LambdaLayerVersion publish(LambdaLayerService service, String content) throws Exception {
        return service.publishLayerVersion("us-east-1", LAYER_NAME, request(content));
    }

    private static LambdaLayerService serviceFor(Path baseDir, String account) {
        return serviceFor(baseDir, account, new LambdaLayerStore(AccountAwareStorageBackend.inMemory(account)));
    }

    @Test
    void publishLayerVersion_licenseInfoLongerThan512_isRejected(@TempDir Path baseDir) throws Exception {
        // Catches: PublishLayerVersion storing a LicenseInfo over the model's 512-character maximum
        LambdaLayerService service = serviceFor(baseDir, "111111111111",
                new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111")));
        Map<String, Object> request = Map.of("Content", Map.of("ZipFile", zipBase64("layer")),
                "LicenseInfo", "l".repeat(513));

        AwsException error = assertThrows(AwsException.class,
                () -> service.publishLayerVersion("us-east-1", LAYER_NAME, request));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value at 'licenseInfo' failed to satisfy constraint: "
                + "Member must have length less than or equal to 512", error.getMessage());
    }

    @Test
    void pinnedS3ObjectVersionIsReadInsteadOfTheLatest(@TempDir Path baseDir) throws Exception {
        // Catches: resolveLayerContent ignoring S3ObjectVersion and fetching the latest object.
        S3Service s3Service = mock(S3Service.class);
        byte[] zip = zipBytes("pinned");
        S3Service.ObjectRead read = new S3Service.ObjectRead(inMemoryObject(zip), new ByteArrayInputStream(zip));
        when(s3Service.openObject("layers", "code.zip", "v1")).thenReturn(read);

        LambdaLayerService service = serviceFor(baseDir, "111111111111",
                new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111")), s3Service);
        service.publishLayerVersion("us-east-1", LAYER_NAME, Map.of("Content",
                Map.of("S3Bucket", "layers", "S3Key", "code.zip", "S3ObjectVersion", "v1")));

        verify(s3Service).openObject("layers", "code.zip", "v1");
    }

    @Test
    void unpinnedS3ContentReadsTheLatestObjectVersion(@TempDir Path baseDir) throws Exception {
        S3Service s3Service = mock(S3Service.class);
        byte[] zip = zipBytes("latest");
        S3Service.ObjectRead read = new S3Service.ObjectRead(inMemoryObject(zip), new ByteArrayInputStream(zip));
        when(s3Service.openObject("layers", "code.zip", null)).thenReturn(read);

        LambdaLayerService service = serviceFor(baseDir, "111111111111",
                new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111")), s3Service);
        service.publishLayerVersion("us-east-1", LAYER_NAME, Map.of("Content",
                Map.of("S3Bucket", "layers", "S3Key", "code.zip")));

        verify(s3Service).openObject("layers", "code.zip", null);
    }

    private static LambdaLayerService serviceFor(Path baseDir, String account, LambdaLayerStore store) {
        return serviceFor(baseDir, account, store, null);
    }

    private static LambdaLayerService serviceFor(Path baseDir, String account, LambdaLayerStore store, S3Service s3Service) {
        return serviceFor(baseDir, account, store, s3Service, mock(ServiceConfigAccess.class));
    }

    private static LambdaLayerService serviceFor(Path baseDir, String account, LambdaLayerStore store,
                                                 S3Service s3Service, ServiceConfigAccess serviceConfigAccess) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().lambda().codePath()).thenReturn(baseDir.toString());
        when(config.services().lambda().zipMaxEntries()).thenReturn(100_000);
        when(config.services().lambda().executor()).thenReturn("docker");
        return new LambdaLayerService(store, new ZipExtractor(), config,
                new RegionResolver("us-east-1", account), s3Service, serviceConfigAccess);
    }

    private static S3Object inMemoryObject(byte[] data) {
        S3Object object = mock(S3Object.class);
        when(object.getData()).thenReturn(data);
        return object;
    }

    private static Map<String, Object> request(String content) throws Exception {
        return Map.of("Content", Map.of("ZipFile", zipBase64(content)));
    }

    private static String zipBase64(String content) throws Exception {
        return Base64.getEncoder().encodeToString(zipBytes(content));
    }

    private static byte[] zipBytes(String content) {
        return LambdaCodeFixtures.nodeJsZip(content);
    }

    private static void assertEqualsContent(String path, String expected) throws Exception {
        assertEquals(expected, Files.readString(Path.of(path).resolve("index.js")));
    }
}
