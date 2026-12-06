package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.testing.PerServicePersistentStorageProfile;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.WalDialect;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A per-service storage mode takes effect: with the test default, memory, for storage as a whole
 * and ACM's own mode set to persistent, an ACM store writes through to its file.
 *
 * <p>The ACM override comes from {@link PerServicePersistentStorageProfile}, which also puts
 * DynamoDB and S3 on disk for the other classes on it. This class creates only the ACM store, so
 * those two never reach it. It creates that store on a factory of its own, built from the
 * application's configuration, so the application never holds it and no later flush of the
 * application's stores writes the file back after the test deletes it.
 */
@QuarkusTest
@TestProfile(PerServicePersistentStorageProfile.class)
class StorageFactoryServiceCatalogIntegrationTest {

    private static final String FILE_NAME = "acm-test.json";

    @Inject
    EmulatorConfig config;

    @Inject
    ServiceConfigAccess serviceConfigAccess;

    @TempDir
    Path directory;

    @Test
    void acmStorageOverrideIsApplied() throws IOException {
        // The application's factory holds the data-directory lock of its storage directory, so this one writes to a directory of
        // its own; the storage modes still come from the application's configuration.
        StorageSettings application = new EmulatorStorageSettings(config, serviceConfigAccess);
        StorageSettings settings = new StorageSettings() {
            @Override
            public String persistentPath() {
                return directory.toString();
            }

            @Override
            public String mode() {
                return application.mode();
            }

            @Override
            public Optional<String> serviceMode(String service) {
                return application.serviceMode(service);
            }

            @Override
            public Optional<Duration> serviceFlushInterval(String service) {
                return application.serviceFlushInterval(service);
            }

            @Override
            public long walCompactionIntervalMs() {
                return application.walCompactionIntervalMs();
            }

            @Override
            public WalDialect walDialect() {
                return application.walDialect();
            }

            @Override
            public String configPrefix() {
                return application.configPrefix();
            }
        };
        Path file = directory.resolve(FILE_NAME);
        StorageFactory factory = StorageFactoryProducer.accountScoped(settings, null,
                config.defaultAccountId());
        try {
            StorageBackend<String, String> backend = factory.create(
                    "acm",
                    FILE_NAME,
                    new TypeReference<Map<String, String>>() {}
            );
            backend.put("probe", "persisted");

            // A store in the test default mode, memory, never writes the file.
            assertTrue(Files.exists(file), "the ACM store should write through to " + file);
        } finally {
            factory.shutdownAll();
        }
    }
}
