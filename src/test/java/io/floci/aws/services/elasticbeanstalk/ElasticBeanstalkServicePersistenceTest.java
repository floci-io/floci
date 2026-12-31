package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplication;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplicationVersion;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import io.floci.aws.services.elasticbeanstalk.model.ConfigurationOptionSetting;
import io.floci.aws.services.elasticbeanstalk.model.ResourceLifecycle;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Verifies Elastic Beanstalk applications, versions, and environments survive a restart.
 * Two service instances share the same {@link StorageFactory} backend; the second simulates
 * a process restart reloading from disk.
 */
class ElasticBeanstalkServicePersistenceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String VERSIONS = "elasticbeanstalk-versions.json";

    @Test
    void applicationsVersionsAndEnvironmentsSurviveRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        ElasticBeanstalkService first = serviceWithStorage(storage);
        first.createApplication(REGION, "shop", "storefront", Map.of("team", "web"));
        first.createApplicationVersion(REGION, "shop", "v1", null, false, "bucket", "key", Map.of());
        BeanstalkEnvironment created = first.createEnvironment(REGION, "shop", "shop-prod",
                null, null, null, null, null, "v1", List.of(), List.of(), Map.of());

        ElasticBeanstalkService reloaded = serviceWithStorage(storage);

        List<BeanstalkApplication> apps = List.copyOf(reloaded.describeApplications(REGION, null));
        assertEquals(1, apps.size());
        assertEquals("shop", apps.getFirst().getApplicationName());
        assertEquals(List.of("v1"), apps.getFirst().getVersions());
        assertEquals(Map.of("team", "web"), apps.getFirst().getTags());

        List<BeanstalkApplicationVersion> versions =
                List.copyOf(reloaded.describeApplicationVersions(REGION, "shop", null));
        assertEquals(1, versions.size());
        assertEquals("v1", versions.getFirst().getVersionLabel());
        assertEquals("bucket", versions.getFirst().getSourceBundleBucket());

        List<BeanstalkEnvironment> envs = List.copyOf(
                reloaded.describeEnvironments(REGION, "shop", null, null, null, false));
        assertEquals(1, envs.size());
        assertEquals("shop-prod", envs.getFirst().getEnvironmentName());
        assertEquals(created.getEnvironmentId(), envs.getFirst().getEnvironmentId());
        assertEquals("Ready", envs.getFirst().getStatus());
    }

    @Test
    void updatesAndTerminationSurviveRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        ElasticBeanstalkService first = serviceWithStorage(storage);
        first.createApplication(REGION, "api", null, Map.of());
        first.updateApplication(REGION, "api", "updated description");
        first.createEnvironment(REGION, "api", "api-prod",
                null, null, null, null, null, null, List.of(), List.of(), Map.of());
        first.terminateEnvironment(REGION, "api-prod", null);

        ElasticBeanstalkService reloaded = serviceWithStorage(storage);

        List<BeanstalkApplication> apps = List.copyOf(reloaded.describeApplications(REGION, List.of("api")));
        assertEquals("updated description", apps.getFirst().getDescription());

        // Terminated environments are excluded by default but visible with includeDeleted.
        assertTrue(reloaded.describeEnvironments(REGION, "api", null, null, null, false).isEmpty());
        List<BeanstalkEnvironment> all = List.copyOf(
                reloaded.describeEnvironments(REGION, "api", null, null, null, true));
        assertEquals(1, all.size());
        assertEquals("Terminated", all.getFirst().getStatus());
    }

    @Test
    void templatesAndLifecycleSettingsSurviveRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();
        ResourceLifecycle lifecycle = new ResourceLifecycle("arn:aws:iam::000000000000:role/eb",
                new ResourceLifecycle.Rule(true, 3, false), null);

        ElasticBeanstalkService first = serviceWithStorage(storage);
        first.createApplication(REGION, "shop", null, Map.of(), lifecycle);
        first.createConfigurationTemplate(REGION, "shop", "base",
                new ElasticBeanstalkService.TemplateSource("stack", null, null, null, null), "saved",
                List.of(new ConfigurationOptionSetting("ns", "MinSize", null, "2")), Map.of("team", "web"));

        ElasticBeanstalkService reloaded = serviceWithStorage(storage);
        BeanstalkApplication app = reloaded.describeApplications(REGION, List.of("shop")).iterator().next();
        assertEquals(lifecycle, app.getResourceLifecycle());
        assertEquals(List.of("base"), reloaded.templateNames(REGION, app));
        ConfigurationSettings settings = reloaded.describeConfigurationSettings(REGION, "shop", null, "base");
        assertEquals("saved", settings.description());
        assertEquals("2", settings.optionSettings().getFirst().getValue());
        assertEquals(Map.of("team", "web"), reloaded.listTags(REGION,
                "arn:aws:elasticbeanstalk:us-east-1:000000000000:configurationtemplate/shop/base"));

        reloaded.deleteApplication(REGION, "shop", false);
        assertThrows(AwsException.class, () -> serviceWithStorage(storage).listTags(REGION,
                "arn:aws:elasticbeanstalk:us-east-1:000000000000:configurationtemplate/shop/base"));
    }

    @Test
    void theDefaultTemplateOnceListedWithoutBeingKeptIsListedNoMore() {
        SharedStorageFactory storage = new SharedStorageFactory();
        ElasticBeanstalkService service = serviceWithStorage(storage);
        BeanstalkApplication app = service.createApplication(REGION, "old", null, Map.of());
        app.getConfigurationTemplates().add("default");

        assertEquals(List.of(), service.templateNames(REGION, app));
    }

    @Test
    void deletionsDoNotReappearAfterRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        ElasticBeanstalkService first = serviceWithStorage(storage);
        first.createApplication(REGION, "batch", null, Map.of());
        first.createApplicationVersion(REGION, "batch", "v1", null, false, null, null, Map.of());
        first.deleteApplicationVersion(REGION, "batch", "v1");
        first.createApplication(REGION, "doomed", null, Map.of());
        first.deleteApplication(REGION, "doomed", false);

        ElasticBeanstalkService reloaded = serviceWithStorage(storage);

        assertTrue(reloaded.describeApplicationVersions(REGION, "batch", null).isEmpty());
        List<BeanstalkApplication> apps = List.copyOf(reloaded.describeApplications(REGION, null));
        assertEquals(1, apps.size());
        assertEquals("batch", apps.getFirst().getApplicationName());
        assertTrue(apps.getFirst().getVersions().isEmpty());
    }

    @Test
    void aVersionStoredBeforeAccountsUnderAKeyItsNamesNowEscapeMovesIntoItsAccount() {
        SharedStorageFactory storage = new SharedStorageFactory();
        OrderedStorage<BeanstalkApplicationVersion> raw = storage.raw(VERSIONS);
        raw.put(REGION + "::shop::web::v1", version("shop::web", "v1", "bucket"));
        ElasticBeanstalkService first = serviceWithStorage(storage);
        first.createApplication(REGION, "shop", null, Map.of());

        assertEquals(Set.of(ACCOUNT + "/" + REGION + "::shop%3A%3Aweb::v1"), raw.keys());
        first.deleteApplication(REGION, "shop", false);
        assertEquals(List.of("bucket"), bucketsOf(first, "shop::web"));
        first.deleteApplicationVersion(REGION, "shop::web", "v1");
        assertTrue(raw.keys().isEmpty());
        assertTrue(bucketsOf(serviceWithStorage(storage), "shop::web").isEmpty());
    }

    @Test
    void versionsWhoseOldKeysMeetEachKeepTheirOwn() {
        SharedStorageFactory storage = new SharedStorageFactory();
        OrderedStorage<BeanstalkApplicationVersion> raw = storage.raw(VERSIONS);
        // v:1's escaped key is v%3A1's old one; v:1 is read first, as a move that overwrote it would need.
        raw.put(ACCOUNT + "/" + REGION + "::app::v:1", version("app", "v:1", "colon"));
        raw.put(ACCOUNT + "/" + REGION + "::app::v%3A1", version("app", "v%3A1", "percent"));

        for (int restart = 0; restart < 2; restart++) {
            ElasticBeanstalkService reloaded = serviceWithStorage(storage);
            assertEquals(Set.of(ACCOUNT + "/" + REGION + "::app::v%3A1", ACCOUNT + "/" + REGION + "::app::v%253A1"),
                    raw.keys());
            assertEquals(List.of("colon"), bucketsOf(reloaded, "app", "v:1"));
            assertEquals(List.of("percent"), bucketsOf(reloaded, "app", "v%3A1"));
        }
    }

    @Test
    void aStartThatStopsBeforeTheMoveIsWrittenLosesNoVersion() {
        SharedStorageFactory storage = new SharedStorageFactory();
        OrderedStorage<BeanstalkApplicationVersion> raw = storage.raw(VERSIONS);
        raw.put(ACCOUNT + "/" + REGION + "::app::v:1", version("app", "v:1", "colon"));
        raw.put(ACCOUNT + "/" + REGION + "::app::v%3A1", version("app", "v%3A1", "percent"));

        raw.refuseWritesAfter(0);
        assertThrows(IllegalStateException.class, () -> serviceWithStorage(storage));
        assertEquals(Set.of(ACCOUNT + "/" + REGION + "::app::v:1", ACCOUNT + "/" + REGION + "::app::v%3A1"),
                raw.keys());

        // The move is one write; one made key by key would stop here between overwriting v%3A1 and moving it.
        raw.refuseWritesAfter(1);
        ElasticBeanstalkService restarted = serviceWithStorage(storage);
        assertEquals(List.of("colon"), bucketsOf(restarted, "app", "v:1"));
        assertEquals(List.of("percent"), bucketsOf(restarted, "app", "v%3A1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aVersionStoredInItsAccountAndFromBeforeAccountsMovesItsAccountsCopy(boolean accountCopyFirst) {
        SharedStorageFactory storage = new SharedStorageFactory();
        OrderedStorage<BeanstalkApplicationVersion> raw = storage.raw(VERSIONS);
        Map<String, BeanstalkApplicationVersion> copies = new LinkedHashMap<>();
        copies.put(ACCOUNT + "/" + REGION + "::app::v:1", version("app", "v:1", "current"));
        copies.put(REGION + "::app::v:1", version("app", "v:1", "stale"));
        List<String> order = new ArrayList<>(copies.keySet());
        if (!accountCopyFirst) {
            Collections.reverse(order);
        }
        order.forEach(key -> raw.put(key, copies.get(key)));

        ElasticBeanstalkService reloaded = serviceWithStorage(storage);

        assertEquals(Set.of(ACCOUNT + "/" + REGION + "::app::v%3A1"), raw.keys());
        assertEquals(List.of("current"), bucketsOf(reloaded, "app", "v:1"));
    }

    @Test
    void aMoveCutShortKeepsTheVersionAlreadyAtItsKey() {
        SharedStorageFactory storage = new SharedStorageFactory();
        OrderedStorage<BeanstalkApplicationVersion> raw = storage.raw(VERSIONS);
        raw.put(ACCOUNT + "/" + REGION + "::app::v:1", version("app", "v:1", "old"));
        raw.put(ACCOUNT + "/" + REGION + "::app::v%3A1", version("app", "v:1", "moved"));

        ElasticBeanstalkService reloaded = serviceWithStorage(storage);

        assertEquals(Set.of(ACCOUNT + "/" + REGION + "::app::v%3A1"), raw.keys());
        assertEquals(List.of("moved"), bucketsOf(reloaded, "app", "v:1"));
    }

    private static BeanstalkApplicationVersion version(String applicationName, String versionLabel, String bucket) {
        BeanstalkApplicationVersion version = new BeanstalkApplicationVersion();
        version.setApplicationName(applicationName);
        version.setVersionLabel(versionLabel);
        version.setSourceBundleBucket(bucket);
        return version;
    }

    private static List<String> bucketsOf(ElasticBeanstalkService service, String applicationName,
                                          String... versionLabels) {
        return service.describeApplicationVersions(REGION, applicationName, List.of(versionLabels)).stream()
                .map(BeanstalkApplicationVersion::getSourceBundleBucket).toList();
    }

    static ElasticBeanstalkService serviceWithStorage(StorageFactory storage) {
        ElasticBeanstalkService service = new ElasticBeanstalkService(
                new RegionResolver("us-east-1", "000000000000"), storage, mock(ElasticBeanstalkStorage.class));
        service.initializeStorage();
        return service;
    }

    static final class SharedStorageFactory extends StorageFactory {
        private final Map<String, OrderedStorage<?>> delegates = new HashMap<>();
        private final Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();

        SharedStorageFactory() {
            super(null, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName,
                                                    String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName,
                    ignored -> new AccountAwareStorageBackend<>(raw(fileName), null, ACCOUNT));
        }

        /** The store under {@code fileName} as its keys are kept, account prefix included. */
        @SuppressWarnings("unchecked")
        <V> OrderedStorage<V> raw(String fileName) {
            return (OrderedStorage<V>) delegates.computeIfAbsent(fileName, ignored -> new OrderedStorage<>());
        }
    }

    /**
     * A store that reads its keys back in the order they were first written, so a test can choose that order, and
     * applies a batch whole, as Floci's stores do. It can be told to refuse writes after a number of them.
     */
    static final class OrderedStorage<V> implements StorageBackend<String, V> {
        private final Map<String, V> entries = new LinkedHashMap<>();
        private int writesLeft = Integer.MAX_VALUE;

        synchronized void refuseWritesAfter(int writes) {
            writesLeft = writes;
        }

        private void write() {
            if (writesLeft <= 0) {
                throw new IllegalStateException("The store refuses writes");
            }
            writesLeft--;
        }

        @Override
        public synchronized void put(String key, V value) {
            write();
            entries.put(key, value);
        }

        @Override
        public synchronized void apply(StorageBatch<String, V> batch) {
            write();
            entries.putAll(batch.puts());
            batch.deletes().forEach(entries::remove);
        }

        @Override
        public synchronized Optional<V> get(String key) {
            return Optional.ofNullable(entries.get(key));
        }

        @Override
        public synchronized void delete(String key) {
            write();
            entries.remove(key);
        }

        @Override
        public synchronized List<V> scan(Predicate<String> keyFilter) {
            return entries.entrySet().stream().filter(entry -> keyFilter.test(entry.getKey()))
                    .map(Map.Entry::getValue).toList();
        }

        @Override
        public synchronized Set<String> keys() {
            return new LinkedHashSet<>(entries.keySet());
        }

        @Override
        public void flush() {
        }

        @Override
        public void load() {
        }

        @Override
        public synchronized void clear() {
            entries.clear();
        }
    }
}
