package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EmulatorStorageSettingsTest {

    private static final String ACCOUNT = "000000000000";
    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};

    /** What a run that kept every service's state leaves, told apart by the modes of the run after it. */
    @ParameterizedTest
    @CsvSource({
            "memory, persistent, s3tables-buckets.json|rds-instances.json|queries.json|stack-sets.json|not a store",
            "persistent, memory, s3-objects.json|cwlogs-events.json|emr-serverless-runs.json|appconfig-profiles.json"})
    void theFilesOfServicesInMemoryAreToldByTheirNames(String mode, String ownMode, String inMemory,
                                                       @TempDir Path directory) throws IOException {
        StorageFactory earlier = StorageFactories.open(directory, "persistent", ACCOUNT);
        for (String store : List.of("s3-objects.json", "s3tables-buckets.json", "rds-instances.json", "queries.json",
                "cwlogs-events.json", "emr-serverless-runs.json")) {
            earlier.create("svc", store, TYPE).put("key", "value");
        }
        for (String store : List.of("appconfig-profiles.json", "stack-sets.json")) {
            earlier.createRegional("svc", store, TYPE, WriteProfile.DEFAULT, "us-east-1").put("us-east-1::key", "value");
        }
        earlier.shutdownAll();
        Files.createDirectory(directory.resolve(StorageFactory.REGIONAL_DIRECTORY).resolve("not a store"));

        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        when(config.storage().mode()).thenReturn(mode);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageModes()).thenReturn(Map.of("s3", ownMode, "cloudwatchlogs", ownMode, "emrserverless", ownMode,
                "appconfig", ownMode, "s3tables", mode, "rds", mode));

        Path regional = directory.resolve(StorageFactory.REGIONAL_DIRECTORY);
        Set<String> stores = new EmulatorStorageSettings(config, access).filesOfServicesInMemory().stream()
                .filter(file -> !file.getFileName().toString().startsWith("."))
                .map(file -> regional.equals(file.getParent())
                        ? StorageFactory.regionalFile(file.getFileName().toString()) : file.getFileName().toString())
                .collect(Collectors.toSet());
        assertEquals(Set.of(inMemory.split("\\|")), stores);
    }
}
