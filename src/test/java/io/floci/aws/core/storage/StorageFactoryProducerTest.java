package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StorageFactoryProducerTest {

    private static final String ACCOUNT = "000000000000";
    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};

    @TempDir
    Path directory;

    @Test
    void aStoreThatOpensAfterAResetLeavesItsSeedFileToTheNextStart() {
        StorageFactory earlier = start("persistent");
        for (String file : List.of("ssm-parameters.json", "sqs-queues.json")) {
            earlier.create("svc", file, TYPE).put("key", "seed");
        }
        earlier.shutdownAll();

        StorageFactory run = start("memory");
        StorageBackend<String, String> used = run.create("svc", "ssm-parameters.json", TYPE);
        assertEquals(Optional.of("seed"), used.get("key"));
        run.clearAll(Set.of(directory.resolve("ssm-parameters.json"), directory.resolve("sqs-queues.json")));
        assertEquals(Optional.empty(), used.get("key"));
        assertEquals(Optional.empty(), run.create("svc", "sqs-queues.json", TYPE).get("key"));
        run.shutdownAll();

        StorageFactory next = start("memory");
        assertEquals(Optional.of("seed"), next.create("svc", "ssm-parameters.json", TYPE).get("key"));
        assertEquals(Optional.of("seed"), next.create("svc", "sqs-queues.json", TYPE).get("key"));
        next.shutdownAll();
    }

    private StorageFactory start(String mode) {
        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        when(config.storage().memory().loadOnStart()).thenReturn(true);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode("svc")).thenReturn(mode);
        return StorageFactoryProducer.accountScoped(new EmulatorStorageSettings(config, access), null, ACCOUNT);
    }
}
