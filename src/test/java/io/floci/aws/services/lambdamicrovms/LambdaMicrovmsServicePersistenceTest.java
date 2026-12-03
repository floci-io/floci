package io.floci.aws.services.lambdamicrovms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MicroVM state survives a restart. Each {@link #process()} call is a separate Floci process over
 * the same storage directory, so a later one reads what an earlier one wrote back rather than
 * sharing its objects.
 *
 * <p>CloudFormation stacks persist across restarts, so state held only in memory left a restarted
 * Floci with stacks pointing at images and connectors that no longer existed, and DeleteStack then
 * failed on the 404.
 */
class LambdaMicrovmsServicePersistenceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";

    @TempDir
    Path storageDir;

    /** A fresh process reading the storage directory from disk. */
    private LambdaMicrovmsService process() {
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        LambdaMicrovmsService service =
                new LambdaMicrovmsService(regionResolver, new FileStorageFactory(storageDir));
        service.initializeStorage();
        return service;
    }

    private LambdaMicrovmsService.MicrovmImage createImage(LambdaMicrovmsService service, String name) {
        return service.createImage(REGION, ACCOUNT_ID, name,
                "arn:aws:lambda:us-east-1::microvm-image/al2023-1", "arn:aws:iam::000000000000:role/build",
                "s3://bucket/artifact.zip", "an image");
    }

    @Test
    void imagesAndTheirVersionsSurviveARestart() {
        createImage(process(), "probe-image");

        LambdaMicrovmsService reloaded = process();
        LambdaMicrovmsService.MicrovmImage image = reloaded.getImage(REGION, "probe-image");
        assertEquals("CREATED", image.state);
        assertEquals("1.0", image.latestActiveImageVersion);
        assertEquals(1, image.versions.size());
        assertEquals(2, image.versions.get(0).builds.size(), "both Graviton builds must round-trip");
        assertNotNull(image.createdAt, "Instant fields must round-trip");
        assertEquals(1, reloaded.listImages(REGION).size());
    }

    @Test
    void requestedImageConfigurationAndTagsSurviveARestart() {
        LambdaMicrovmsService first = process();
        LambdaMicrovmsService.RuntimeSettings settings = new LambdaMicrovmsService.RuntimeSettings(
                List.of("connector-one"), "/aws/lambda-microvms/persisted", false,
                Map.of("STAGE", "one"), List.of("ALL"), List.of("ARM_64"));
        first.createImage(REGION, ACCOUNT_ID, "configured-image",
                "arn:aws:lambda:us-east-1::microvm-image/al2023-1", "arn:aws:iam::000000000000:role/build",
                "s3://bucket/artifact.zip", null, "9", settings, Map.of("owner", "image-fields"));
        first.updateImage(REGION, "configured-image", "arn:aws:lambda:us-east-1::microvm-image/al2023-1",
                "arn:aws:iam::000000000000:role/build", "s3://bucket/next.zip", null, "10",
                new LambdaMicrovmsService.RuntimeSettings(null, null, true, Map.of("STAGE", "two"),
                        List.of(), List.of()));

        LambdaMicrovmsService.MicrovmImage image = process().getImage(REGION, "configured-image");
        assertEquals("10", image.baseImageVersion);
        assertEquals(Map.of("owner", "image-fields"), image.tags);
        assertEquals(settings, image.versions.get(0).runtimeSettings);
        assertEquals(Map.of("STAGE", "two"), image.runtimeSettings.environmentVariables());
        assertTrue(image.versions.get(1).runtimeSettings.loggingDisabled());
        assertEquals(image.runtimeSettings, image.versions.get(1).runtimeSettings);
    }

    @Test
    void buildInputsRemainVersionSpecificAfterReload() {
        createAndUpdateVersionedImage();
        LambdaMicrovmsService reloaded = process();

        assertBuildInputs(versionResponse(reloaded, "1.0"), "original", "1.0");
        assertBuildInputs(versionResponse(reloaded, "2.0"), "replacement", "2.0");
        assertEquals("s3://artifacts/replacement.zip", reloaded.getImage(REGION, "versioned-image").codeArtifactUri);
    }

    @Test
    void legacyVersionsUseLastKnownInputsWithoutRewritingStorage() throws IOException {
        createAndUpdateVersionedImage();
        Path file = storageDir.resolve("lambda-microvm-images.json");
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        JsonNode stored = mapper.readTree(file.toFile());
        for (JsonNode versions : stored.findValues("versions")) {
            for (JsonNode version : versions) {
                ((ObjectNode) version).remove("buildSpec");
            }
        }
        mapper.writeValue(file.toFile(), stored);
        String beforeRead = Files.readString(file);

        JsonNode response = versionResponse(process(), "1.0");
        assertEquals("1.0", response.path("imageVersion").asString());
        assertBuildInputs(response, "replacement", "2.0");
        assertEquals(beforeRead, Files.readString(file));
    }

    @Test
    void versionUpdateTimeSurvivesReloadWithoutChangingOtherVersionsOrTheParent() {
        createAndUpdateVersionedImage();
        LambdaMicrovmsService first = process();
        Instant otherVersionTime = first.getVersion(REGION, "versioned-image", "2.0").updatedAt;
        Instant parentTime = first.getImage(REGION, "versioned-image").updatedAt;
        Instant changed = first.updateVersionStatus(REGION, "versioned-image", "1.0", "INACTIVE").updatedAt;

        LambdaMicrovmsService reloaded = process();
        assertNotNull(changed);
        assertEquals(changed, reloaded.getVersion(REGION, "versioned-image", "1.0").updatedAt);
        assertEquals(otherVersionTime, reloaded.getVersion(REGION, "versioned-image", "2.0").updatedAt);
        assertEquals(parentTime, reloaded.getImage(REGION, "versioned-image").updatedAt);
        assertThrows(AwsException.class,
                () -> reloaded.updateVersionStatus(REGION, "versioned-image", "1.0", "INVALID"));
        assertEquals(changed, process().getVersion(REGION, "versioned-image", "1.0").updatedAt);
    }

    @Test
    void legacyVersionTimeStaysAtCreationAfterParentUpdateAndReload() throws IOException {
        createAndUpdateVersionedImage();
        Path file = storageDir.resolve("lambda-microvm-images.json");
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        JsonNode stored = mapper.readTree(file.toFile());
        for (JsonNode versions : stored.findValues("versions")) {
            for (JsonNode version : versions) {
                ((ObjectNode) version).remove("updatedAt");
            }
        }
        mapper.writeValue(file.toFile(), stored);
        String beforeRead = Files.readString(file);
        JsonNode initial = versionResponse(process(), "1.0");
        assertEquals(initial.path("createdAt"), initial.path("updatedAt"));
        assertEquals(beforeRead, Files.readString(file));

        LambdaMicrovmsService reloaded = process();
        reloaded.updateImage(REGION, "versioned-image",
                "arn:aws:lambda:us-east-1:aws:microvm-image:replacement",
                "arn:aws:iam::000000000000:role/replacement", "s3://artifacts/newest.zip", null,
                "3.0", LambdaMicrovmsService.RuntimeSettings.defaults());
        String afterUpdate = Files.readString(file);
        LambdaMicrovmsService restarted = process();
        assertNull(restarted.getVersion(REGION, "versioned-image", "1.0").updatedAt);
        assertEquals(initial.path("createdAt"), versionResponse(restarted, "1.0").path("updatedAt"));
        assertEquals(initial.path("createdAt"), versionResponse(process(), "1.0").path("updatedAt"));
        assertEquals(afterUpdate, Files.readString(file));
    }

    private void createAndUpdateVersionedImage() {
        LambdaMicrovmsService service = process();
        service.createImage(REGION, ACCOUNT_ID, "versioned-image",
                "arn:aws:lambda:us-east-1:aws:microvm-image:original",
                "arn:aws:iam::000000000000:role/original", "s3://artifacts/original.zip", null,
                "1.0", LambdaMicrovmsService.RuntimeSettings.defaults(), Map.of());
        service.updateImage(REGION, "versioned-image",
                "arn:aws:lambda:us-east-1:aws:microvm-image:replacement",
                "arn:aws:iam::000000000000:role/replacement", "s3://artifacts/replacement.zip", null,
                "2.0", LambdaMicrovmsService.RuntimeSettings.defaults());
    }

    private static JsonNode versionResponse(LambdaMicrovmsService service, String version) {
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.resolveRegion(null)).thenReturn(REGION);
        LambdaMicrovmsController controller = new LambdaMicrovmsController(service, resolver, JacksonConfig.jsonMapper());
        return (JsonNode) controller.getVersion(null, "versioned-image", version).getEntity();
    }

    private static void assertBuildInputs(JsonNode response, String label, String baseVersion) {
        assertAll(
                () -> assertEquals("arn:aws:lambda:us-east-1:aws:microvm-image:" + label,
                        response.path("baseImageArn").asString()),
                () -> assertEquals(baseVersion, response.path("baseImageVersion").asString()),
                () -> assertEquals("arn:aws:iam::000000000000:role/" + label,
                        response.path("buildRoleArn").asString()),
                () -> assertEquals("s3://artifacts/" + label + ".zip", response.path("codeArtifact").path("uri").asString()));
    }

    @Test
    void anInPlaceUpdateReachesTheBackend() {
        // updateImage mutates the stored image rather than replacing it, so without an explicit
        // write-back the change never reaches the backend and is lost on restart.
        LambdaMicrovmsService first = process();
        createImage(first, "probe-image");
        first.updateImage(REGION, "probe-image", "arn:aws:lambda:us-east-1::microvm-image/al2023-1",
                "arn:aws:iam::000000000000:role/other", "s3://bucket/next.zip", "updated");

        LambdaMicrovmsService.MicrovmImage image = process().getImage(REGION, "probe-image");
        assertEquals("UPDATED", image.state);
        assertEquals("updated", image.description);
        assertEquals("s3://bucket/next.zip", image.codeArtifactUri);
        assertEquals("2.0", image.latestActiveImageVersion);
    }

    @Test
    void requestedMicrovmRunSettingsSurviveARestart() {
        LambdaMicrovmsService first = process();
        createImage(first, "run-image");
        first.updateImage(REGION, "run-image", "arn:aws:lambda:us-east-1::microvm-image/al2023-1",
                "arn:aws:iam::000000000000:role/build", "s3://bucket/next.zip", null);
        LambdaMicrovmsService.RunSettings settings = new LambdaMicrovmsService.RunSettings(
                "1.0", "arn:aws:iam::000000000000:role/runtime", List.of("ingress"), List.of("egress"),
                3600, false, 60, 0, "arn:aws:kms:us-east-1:000000000000:key/run-key");
        LambdaMicrovmsService.Microvm created = first.runMicrovm(REGION, ACCOUNT_ID, "run-image", settings);
        assertEquals("PENDING", created.state);
        assertEquals(settings, created.runSettings);

        LambdaMicrovmsService.Microvm reloaded = process().getMicrovm(REGION, created.microvmId);
        assertEquals("RUNNING", reloaded.state);
        assertEquals("1.0", reloaded.imageVersion);
        assertEquals(settings, reloaded.runSettings);
    }

    @Test
    void tagMutationsReachTheBackend() {
        LambdaMicrovmsService first = process();
        String arn = createImage(first, "probe-image").imageArn;
        first.tagResource(REGION, arn, Map.of("owner", "platform", "tier", "gold"));
        first.untagResource(REGION, arn, List.of("tier"));

        assertEquals(Map.of("owner", "platform"), process().getImage(REGION, "probe-image").tags);
    }

    @Test
    void versionStatusChangesReachTheBackend() {
        LambdaMicrovmsService first = process();
        createImage(first, "probe-image");
        first.updateVersionStatus(REGION, "probe-image", "1.0", "INACTIVE");

        assertEquals("INACTIVE", process().getVersion(REGION, "probe-image", "1.0").status);
    }

    @Test
    void microvmsAndConnectorsSurviveARestart() {
        LambdaMicrovmsService first = process();
        String imageArn = createImage(first, "probe-image").imageArn;
        String vmId = first.runMicrovm(REGION, ACCOUNT_ID, imageArn).microvmId;
        String connectorId = first.createConnector(REGION, ACCOUNT_ID, "probe-connector",
                List.of("subnet-1"), List.of("sg-1"), "arn:aws:iam::000000000000:role/operator",
                "token-1", List.of("LAMBDA"), "VPC_EGRESS").id;

        LambdaMicrovmsService reloaded = process();
        assertEquals("RUNNING", reloaded.getMicrovm(REGION, vmId).state,
                "the instant settle must be written back, not applied to a detached copy");
        assertEquals("ACTIVE", reloaded.getConnector(REGION, connectorId).state);
        assertEquals(List.of("subnet-1"), reloaded.getConnector(REGION, connectorId).subnetIds);

        reloaded.terminateMicrovm(REGION, vmId);
        assertEquals("TERMINATED", process().getMicrovm(REGION, vmId).state);
    }

    @Test
    void deletesSurviveARestart() {
        LambdaMicrovmsService first = process();
        createImage(first, "probe-image");
        first.deleteImage(REGION, "probe-image");

        LambdaMicrovmsService reloaded = process();
        assertThrows(RuntimeException.class, () -> reloaded.getImage(REGION, "probe-image"));
        assertTrue(reloaded.listImages(REGION).isEmpty());
    }

    @Test
    void oneRegionDoesNotSeeAnother() {
        LambdaMicrovmsService service = process();
        createImage(service, "probe-image");
        service.createImage("eu-west-1", ACCOUNT_ID, "other-image",
                "arn:aws:lambda:eu-west-1::microvm-image/al2023-1",
                "arn:aws:iam::000000000000:role/build", "s3://bucket/artifact.zip", null);

        LambdaMicrovmsService reloaded = process();
        assertEquals(List.of("probe-image"),
                reloaded.listImages(REGION).stream().map(i -> i.name).toList());
        assertEquals(List.of("other-image"),
                reloaded.listImages("eu-west-1").stream().map(i -> i.name).toList());
    }

    /**
     * Backed by real files rather than {@code InMemoryStorage}, because an in-memory store hands
     * back the same object reference, so a restart would observe an in-place mutation that never
     * reached the backend. Only a JSON round trip separates state that was written from state that
     * was merely mutated.
     */
    @Test
    void connectorVersionsSurviveARestart() {
        LambdaMicrovmsService first = process();
        String connectorId = createConnector(first);
        first.updateConnector(REGION, connectorId, List.of("subnet-2"), null, null, null, null);

        LambdaMicrovmsService reloaded = process();
        assertEquals(2, reloaded.getConnector(REGION, connectorId).latestVersion);
        assertEquals(List.of("subnet-1"),
                reloaded.getConnectorVersion(REGION, connectorId + ":1").version().subnetIds);
    }

    @Test
    void aConnectorStoredBeforeVersionsIsItsFirstVersion() throws IOException {
        String connectorId = createConnector(process());
        Path file = storageDir.resolve("lambda-network-connectors.json");
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        JsonNode stored = mapper.readTree(file.toFile());
        stored.findParents("versions").forEach(node -> ((ObjectNode) node).remove(List.of("versions", "latestVersion")));
        mapper.writeValue(file.toFile(), stored);

        LambdaMicrovmsService.NetworkConnectorVersion first =
                process().getConnectorVersion(REGION, connectorId + ":1").version();
        assertEquals(List.of("subnet-1"), first.subnetIds);
    }

    private static String createConnector(LambdaMicrovmsService service) {
        return service.createConnector(REGION, ACCOUNT_ID, "probe-connector",
                List.of("subnet-1"), List.of("sg-1"), "arn:aws:iam::000000000000:role/operator",
                "token-1", List.of("WebFunction"), "IPv4").id;
    }

    private static final class FileStorageFactory extends StorageFactory {
        private final Map<String, StorageBackend<String, ?>> stores = new HashMap<>();
        private final Path directory;

        private FileStorageFactory(Path directory) {
            super(null, null);
            this.directory = directory;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName,
                                                    String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
            // Wrap like the production factory does so the tests exercise the
            // account-prefixed key space, not a bare backend.
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName, ignored -> {
                PersistentStorage<String, V> inner =
                        new PersistentStorage<>(directory.resolve(fileName), typeReference);
                inner.load();
                return new AccountAwareStorageBackend<V>(inner, null, ACCOUNT_ID);
            });
        }
    }
}
