package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.eventbridge.model.Archive;
import io.floci.aws.services.eventbridge.model.ArchivedEvent;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.eventbridge.model.Replay;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.config.CoreJacksonConfig;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EventBridgeSchedulerIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private Vertx vertx;
    private EventBridgeService eventBridgeService;
    private RuleScheduler scheduler;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        StorageBackend<String, EventBus> busStore = new InMemoryStorage<>();
        StorageBackend<String, Rule> ruleStore = new InMemoryStorage<>();
        StorageBackend<String, List<Target>> targetStore = new InMemoryStorage<>();

        EventBridgeInvoker invoker = new EventBridgeInvoker(null, null, null, JacksonConfig.jsonMapper(), createConfig());
        TargetDispatcher dispatcher = new TargetDispatcher(invoker, null, "http://localhost:4566", Clock.systemUTC(), null);
        scheduler = new RuleScheduler(vertx, createConfig(), JacksonConfig.jsonMapper(), dispatcher);

        ReplayDispatcher replayDispatcher = new ReplayDispatcher(vertx);
        eventBridgeService = new EventBridgeService(
                busStore, ruleStore, targetStore,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT),
                JacksonConfig.jsonMapper(), scheduler, dispatcher, replayDispatcher,
                new ResourceGroupsTaggingService(null, new RegionResolver(REGION, ACCOUNT)),
                mock(AppSyncTargetValidator.class), null);
    }

    @AfterEach
    void tearDown() {
        vertx.close();
    }

    @Nested
    @DisplayName("Rate expression lifecycle")
    class RateLifecycle {

        @Test
        void putRuleWithScheduleStartsScheduler() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-rule", "default", null, "rate(1 minute)",
                    RuleState.ENABLED, null, null, null, REGION);

            assertTrue(scheduler.isRunning(rule.getArn()));
        }

        @Test
        void rejectedRateUpdateLeavesTheOriginalTimerRunning() {
            Rule rule = eventBridgeService.putRule(
                    "preserved-timer", "default", null, "rate(5 minutes)",
                    RuleState.ENABLED, null, null, null, REGION);

            assertThrows(AwsException.class, () -> eventBridgeService.putRule(
                    "preserved-timer", "default", null, "rate(1 minutes)",
                    RuleState.DISABLED, null, null, null, REGION));

            assertTrue(scheduler.isRunning(rule.getArn()));
            assertEquals("rate(5 minutes)", rule.getScheduleExpression());
            assertEquals(RuleState.ENABLED, rule.getState());
        }

        @Test
        void deleteRuleStopsScheduler() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-rule", "default", null, "rate(1 minute)",
                    RuleState.ENABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertTrue(scheduler.isRunning(arn));

            eventBridgeService.deleteRule("test-rule", "default", REGION);

            assertFalse(scheduler.isRunning(arn));
        }

        @Test
        void disableRuleStopsScheduler() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-rule", "default", null, "rate(1 minute)",
                    RuleState.ENABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertTrue(scheduler.isRunning(arn));

            eventBridgeService.disableRule("test-rule", "default", REGION);

            assertFalse(scheduler.isRunning(arn));
        }

        @Test
        void enableRuleStartsScheduler() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-rule", "default", null, "rate(1 minute)",
                    RuleState.DISABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertFalse(scheduler.isRunning(arn));

            eventBridgeService.enableRule("test-rule", "default", REGION);

            assertTrue(scheduler.isRunning(arn));
        }

        @Test
        void putRuleDisablingScheduleStopsTimer() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-rule", "default", null, "rate(1 minute)",
                    RuleState.ENABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertTrue(scheduler.isRunning(arn));

            eventBridgeService.putRule(
                    "test-rule", "default", null, "rate(1 minute)",
                    RuleState.DISABLED, null, null, null, REGION);

            assertFalse(scheduler.isRunning(arn));
        }

        @Test
        void putRuleRemovingScheduleStopsTimer() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-rule", "default", null, "rate(1 minute)",
                    RuleState.ENABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertTrue(scheduler.isRunning(arn));

            eventBridgeService.putRule(
                    "test-rule", "default", "{\"source\":[\"my.app\"]}", null,
                    RuleState.ENABLED, null, null, null, REGION);

            assertFalse(scheduler.isRunning(arn));
        }

        @Test
        void changingCronToRateRestartsScheduler() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-rule", "default", null, "cron(0/1 * * * ? *)",
                    RuleState.ENABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertTrue(scheduler.isRunning(arn));

            eventBridgeService.putRule(
                    "test-rule", "default", null, "rate(1 minute)",
                    RuleState.ENABLED, null, null, null, REGION);

            assertTrue(scheduler.isRunning(arn));
        }

        @Test
        void changingRateToCronRestartsScheduler() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-rule", "default", null, "rate(1 minute)",
                    RuleState.ENABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertTrue(scheduler.isRunning(arn));

            eventBridgeService.putRule(
                    "test-rule", "default", null, "cron(0/1 * * * ? *)",
                    RuleState.ENABLED, null, null, null, REGION);

            assertTrue(scheduler.isRunning(arn));
        }
    }

    @Nested
    @DisplayName("Cron expression lifecycle")
    class CronLifecycle {

        @Test
        void putRuleWithScheduleStartsScheduler() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-cron-rule", "default", null, "cron(0/1 * * * ? *)",
                    RuleState.ENABLED, null, null, null, REGION);

            assertTrue(scheduler.isRunning(rule.getArn()));
        }

        @Test
        void deleteRuleStopsScheduler() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-cron-rule", "default", null, "cron(0/1 * * * ? *)",
                    RuleState.ENABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertTrue(scheduler.isRunning(arn));

            eventBridgeService.deleteRule("test-cron-rule", "default", REGION);

            assertFalse(scheduler.isRunning(arn));
        }

        @Test
        void disableRuleStopsScheduler() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-cron-rule", "default", null, "cron(0/1 * * * ? *)",
                    RuleState.ENABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertTrue(scheduler.isRunning(arn));

            eventBridgeService.disableRule("test-cron-rule", "default", REGION);

            assertFalse(scheduler.isRunning(arn));
        }

        @Test
        void enableRuleStartsScheduler() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-cron-rule", "default", null, "cron(0/1 * * * ? *)",
                    RuleState.DISABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertFalse(scheduler.isRunning(arn));

            eventBridgeService.enableRule("test-cron-rule", "default", REGION);

            assertTrue(scheduler.isRunning(arn));
        }

        @Test
        void putRuleDisablingScheduleStopsTimer() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-cron-rule", "default", null, "cron(0/1 * * * ? *)",
                    RuleState.ENABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertTrue(scheduler.isRunning(arn));

            eventBridgeService.putRule(
                    "test-cron-rule", "default", null, "cron(0/1 * * * ? *)",
                    RuleState.DISABLED, null, null, null, REGION);

            assertFalse(scheduler.isRunning(arn));
        }

        @Test
        void putRuleRemovingScheduleStopsTimer() {
            eventBridgeService.getOrCreateDefaultBus(REGION);
            Rule rule = eventBridgeService.putRule(
                    "test-cron-rule", "default", null, "cron(0/1 * * * ? *)",
                    RuleState.ENABLED, null, null, null, REGION);
            String arn = rule.getArn();

            assertTrue(scheduler.isRunning(arn));

            eventBridgeService.putRule(
                    "test-cron-rule", "default", "{\"source\":[\"my.app\"]}", null,
                    RuleState.ENABLED, null, null, null, REGION);

            assertFalse(scheduler.isRunning(arn));
        }
    }

    private EmulatorConfig createConfig() {
        return new EmulatorConfig() {
            @Override
            public int port() { return 4566; }
            @Override
            public String baseUrl() { return "http://localhost:4566"; }
            @Override
            public Optional<String> hostname() { return Optional.empty(); }
            @Override
            public String defaultRegion() { return REGION; }
            @Override
            public String defaultAvailabilityZone() { return REGION + "a"; }
            @Override
            public String defaultAccountId() { return ACCOUNT; }
            @Override
            public PartitionsConfig partitions() {
                return new PartitionsConfig() {
                    @Override
                    public Optional<String> id() { return Optional.empty(); }
                    @Override
                    public boolean allowUnknownRegions() { return false; }
                    @Override
                    public boolean strict() { return false; }
                };
            }
            @Override
            public Optional<String> aiMockConfigFile() { return Optional.empty(); }
            @Override
            public StorageConfig storage() { return null; }
            @Override
            public NetworkConfig network() { return null; }
            @Override
            public DnsConfig dns() {
                return new DnsConfig() {
                    @Override
                    public Optional<List<String>> extraSuffixes() { return Optional.empty(); }
                    @Override
                    public boolean containerFallbackEnabled() { return true; }
                    @Override
                    public List<String> containerFallbackServers() { return List.of("8.8.8.8", "8.8.4.4"); }
                    @Override
                    public boolean spoofAwsEndpoints() { return false; }
                    @Override
                    public OptionalInt hostPort() { return OptionalInt.empty(); }
                    @Override
                    public boolean bridgeListenerEnabled() { return true; }
                };
            }
            @Override
            public AuthConfig auth() { return null; }
            @Override
            public SecurityConfig security() { return null; }
            @Override
            public ServicesConfig services() { return null; }
            @Override
            public DockerConfig docker() { return null; }
            @Override
            public EmulatorConfig.InitHooksConfig initHooks() { return null; }
            @Override
            public RequestLogConfig requestLog() { return null; }
            @Override
            public ProtocolsConfig protocols() {
                return new ProtocolsConfig() {
                    @Override public int maxRequestSize() { return 512; }
                    @Override public boolean strictClaiming() { return false; }
                    @Override public boolean rejectUnknownServiceScope() { return true; }
                };
            }
            @Override
            public CoreJacksonConfig jackson() { return () -> 100_000_000; }
            @Override
            public TlsConfig tls() {
                return new TlsConfig() {
                    @Override public boolean enabled() { return false; }
                    @Override public Optional<String> certPath() { return Optional.empty(); }
                    @Override public Optional<String> keyPath() { return Optional.empty(); }
                    @Override public Optional<String> extraCaPath() { return Optional.empty(); }
                    @Override public boolean selfSigned() { return true; }
                    @Override public int httpsPort() { return 443; }
                };
            }
        };
    }
}
