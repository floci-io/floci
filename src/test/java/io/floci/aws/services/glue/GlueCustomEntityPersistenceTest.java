package io.floci.aws.services.glue;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.testing.ParallelLocks;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.glue.GlueCustomEntityFixtures.json;
import static io.floci.aws.services.glue.GlueCustomEntityFixtures.named;
import static io.floci.aws.services.glue.GlueCustomEntityFixtures.pattern;
import static io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingFixtures.usingStorage;
import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(ParallelLocks.CONFIG_MAPPING)
class GlueCustomEntityPersistenceTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111111111111";
    private static final String TARGET = "arn:aws:glue:us-east-1:111111111111:customEntityType/target";

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void definitionsTagsAndDeletesSurviveCloseAndReload(String mode) {
        try (Stores stores = open(mode)) {
            stores.entities.create(json("""
                    {"Name":"target","RegexString":"[A-Z]+","ContextWords":["invoice","case"],"Tags":{"group":"kept"}}
                    """), REGION);
        }
        try (Stores stores = open(mode)) {
            assertEquals(Map.of("Name", "target", "RegexString", "[A-Z]+", "ContextWords", List.of("invoice", "case")),
                    stores.entities.get(named("target"), REGION));
            assertEquals(Map.of("group", "kept"), stores.tagging.storedTags(ACCOUNT, REGION, TARGET));
            assertEquals(1, ((List<?>) stores.entities.list(json("""
                    {"Tags":{"group":"kept"}}
                    """), REGION).get("CustomEntityTypes")).size());
            stores.entities.delete(named("target"), REGION);
        }
        try (Stores stores = open(mode)) {
            assertMissing(stores.entities);
            assertTrue(stores.tagging.storedTags(ACCOUNT, REGION, TARGET).isEmpty());
            stores.entities.create(pattern("target", "replacement"), REGION);
        }
        try (Stores stores = open(mode)) {
            assertEquals(Map.of("Name", "target", "RegexString", "replacement"), stores.entities.get(named("target"), REGION));
            assertTrue(stores.entities.getTags(TARGET, REGION).isEmpty());
        }
    }

    @Test
    void memoryTaggingOverrideClearsTagsButKeepsPersistentDefinition() {
        Map<String, String> modes = Map.of(
                "floci.storage.mode", "persistent",
                "floci.storage.services.tagging.mode", "memory");
        try (Stores stores = open(modes)) {
            stores.entities.create(json("""
                    {"Name":"target","RegexString":"invoice","Tags":{"group":"billing"}}
                    """), REGION);
            assertEquals(Map.of("group", "billing"), stores.entities.getTags(TARGET, REGION));
        }
        try (Stores stores = open(modes)) {
            assertEquals("invoice", stores.entities.get(named("target"), REGION).get("RegexString"));
            assertEquals(Map.of(), stores.entities.getTags(TARGET, REGION));
            assertEquals(List.of(), stores.entities.list(json("""
                    {"Tags":{"group":"billing"}}
                    """), REGION).get("CustomEntityTypes"));
        }
    }

    @Test
    void recreatingMemoryDefinitionReplacesTagsFromPersistentTagStore() {
        Map<String, String> modes = Map.of(
                "floci.storage.mode", "memory",
                "floci.storage.services.tagging.mode", "persistent");
        try (Stores stores = open(modes)) {
            stores.entities.create(json("""
                    {"Name":"target","RegexString":"invoice","Tags":{"group":"billing"}}
                    """), REGION);
        }
        try (Stores stores = open(modes)) {
            assertMissing(stores.entities);
            assertEquals(Map.of("group", "billing"), stores.tagging.storedTags(ACCOUNT, REGION, TARGET));
            stores.entities.create(pattern("target", "replacement"), REGION);
            assertEquals(Map.of(), stores.entities.getTags(TARGET, REGION));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "custom_entity_types.json, false", "custom_entity_types.json, true",
            "tagging-resource-mappings.json, false", "tagging-resource-mappings.json, true"
    })
    void refusedCreateOrDeletePreservesDefinitionsAndTags(String file, boolean deleting) throws IOException {
        try (Stores stores = open("persistent")) {
            stores.entities.create(pattern("sibling", "preserved"), REGION);
            if (deleting) {
                stores.entities.create(json("""
                        {"Name":"target","RegexString":"old","Tags":{"group":"old"}}
                        """), REGION);
            }
            Path blocked = Files.createDirectory(directory.resolve(file + ".tmp"));
            try {
                if (deleting) {
                    assertThrows(UncheckedIOException.class, () -> stores.entities.delete(named("target"), REGION));
                } else {
                    assertThrows(UncheckedIOException.class, () -> stores.entities.create(json("""
                            {"Name":"target","RegexString":"new","Tags":{"group":"new"}}
                            """), REGION));
                }
                assertPriorState(stores, deleting);
            } finally {
                Files.delete(blocked);
            }
            // Read the disk state before the original service flushes on shutdown. The original still owns the
            // data directory, so the reload opens a copy of its files in a directory of its own.
            try (Stores reloaded = open(Map.of("floci.storage.mode", "persistent"), copyOfTheDataFiles())) {
                assertPriorState(reloaded, deleting);
            }
        }
    }

    /** The store files in the data directory as they are on disk now, copied to a directory no factory owns. */
    private Path copyOfTheDataFiles() throws IOException {
        Path copy = Files.createDirectory(directory.resolve("on-disk"));
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().endsWith(".json")).toList()) {
                Files.copy(file, copy.resolve(file.getFileName()));
            }
        }
        return copy;
    }

    private static void assertPriorState(Stores stores, boolean deleting) {
        assertEquals("preserved", stores.entities.get(named("sibling"), REGION).get("RegexString"));
        if (deleting) {
            assertEquals("old", stores.entities.get(named("target"), REGION).get("RegexString"));
            assertEquals(Map.of("group", "old"), stores.tagging.storedTags(ACCOUNT, REGION, TARGET));
        } else {
            assertMissing(stores.entities);
            assertTrue(stores.tagging.storedTags(ACCOUNT, REGION, TARGET).isEmpty());
        }
    }

    private static void assertMissing(GlueCustomEntityService entities) {
        assertEquals("EntityNotFoundException", assertThrows(AwsException.class,
                () -> entities.get(named("target"), REGION)).getErrorCode());
    }

    private Stores open(String mode) {
        return open(Map.of("floci.storage.mode", mode));
    }

    private Stores open(Map<String, String> storageModes) {
        return open(storageModes, directory);
    }

    private Stores open(Map<String, String> storageModes, Path dataDirectory) {
        Map<String, String> settings = new HashMap<>(storageModes);
        settings.put("floci.default-account-id", ACCOUNT);
        settings.put("floci.storage.persistent-path", dataDirectory.toString());
        EmulatorConfig config = new SmallRyeConfigBuilder()
                .withSources(new PropertiesConfigSource(settings, "storage test", 300))
                .withMapping(EmulatorConfig.class)
                .build().getConfigMapping(EmulatorConfig.class);
        ServiceConfigAccess services = new ServiceConfigAccess(new ResolvedServiceCatalog(config), config);
        StorageFactory storage = new StorageFactory(config, services);
        ResourceGroupsTaggingService tagging = usingStorage(storage, new RegionResolver(REGION, ACCOUNT));
        GlueCustomEntityService entities = new GlueCustomEntityService(storage, new RegionResolver(REGION, ACCOUNT),
                JacksonConfig.jsonMapper(), tagging);
        return new Stores(storage, entities, tagging);
    }

    private record Stores(StorageFactory storage, GlueCustomEntityService entities,
                          ResourceGroupsTaggingService tagging) implements AutoCloseable {
        @Override
        public void close() {
            storage.shutdownAll();
        }
    }
}
