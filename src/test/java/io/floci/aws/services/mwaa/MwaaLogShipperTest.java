package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.LoggingConfiguration;
import io.floci.aws.services.mwaa.model.ModuleLoggingConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

class MwaaLogShipperTest {

    private static final String CONTAINER = "0123456789abcdef";

    /** What the shipper sent, as {@code group|stream without its time|message}. */
    private final List<String> sent = new ArrayList<>();
    private final Set<String> groups = new LinkedHashSet<>();
    private final List<String> groupKeys = new ArrayList<>();
    private final Set<String> streams = new LinkedHashSet<>();
    private final Environment environment = new Environment();
    private ContainerLogStreamer streamer;
    private MwaaLogShipper shipper;

    @BeforeEach
    void setUp() {
        streamer = Mockito.mock(ContainerLogStreamer.class);
        shipper = new MwaaLogShipper(streamer, new RecordingSink(), new RegionResolver("us-east-1", "000000000000"));
        environment.setName("my-env");
        environment.setAccountId("111111111111");
        environment.setArn("arn:aws-cn:airflow:cn-north-1:111111111111:environment/my-env");
        environment.setLoggingConfiguration(new LoggingConfiguration());
    }

    @Test
    void anEnabledLogTypeGetsItsGroupAndNamesIt() {
        environment.getLoggingConfiguration().setDagProcessingLogs(module(true, "INFO"));
        environment.getLoggingConfiguration().setWebserverLogs(module(true, "ERROR"));
        ModuleLoggingConfiguration disabled = module(false, "INFO");
        disabled.setCloudWatchLogGroupArn("arn:aws:logs:us-east-1:111111111111:log-group:from-the-request");
        environment.getLoggingConfiguration().setTaskLogs(disabled);

        shipper.configure(environment, null);

        assertEquals(Set.of("111111111111/cn-north-1/airflow-my-env-DAGProcessing",
                "111111111111/cn-north-1/airflow-my-env-WebServer"), groups);
        assertEquals("arn:aws-cn:logs:cn-north-1:111111111111:log-group:airflow-my-env-DAGProcessing:*",
                environment.getLoggingConfiguration().getDagProcessingLogs().getCloudWatchLogGroupArn());
        assertNull(disabled.getCloudWatchLogGroupArn());
        assertEquals(Arrays.asList(null, null), groupKeys);
    }

    @Test
    void aLogGroupIsEncryptedWithTheEnvironmentsKey() {
        environment.setKmsKey("11111111-2222-3333-4444-555555555555");
        environment.getLoggingConfiguration().setTaskLogs(module(true, "INFO"));

        shipper.configure(environment, null);

        assertEquals(List.of("arn:aws-cn:kms:cn-north-1:111111111111:key/11111111-2222-3333-4444-555555555555"),
                groupKeys);
    }

    @Test
    void eachComponentsLinesGoToItsGroup() {
        enableAll("INFO");
        Consumer<String> container = follow();

        container.accept("[scheduler] scheduling");
        container.accept("[triggerer] triggering");
        container.accept("[dag-processor] parsing");
        container.accept("[floci-step] webserver");
        container.accept("serving");
        container.accept("[log-file] {\"task\": true, \"stream\": \"dag_id=d/attempt=1.log\", \"message\": \"a\\nb\"}");
        container.accept("[log-file] {\"task\": false, \"stream\": \"scheduler_d.py.log\", \"message\": \"parsed\"}");

        assertEquals(List.of(
                "airflow-my-env-Scheduler|scheduler_0123456789ab|scheduling",
                "airflow-my-env-Scheduler|triggerer_0123456789ab|triggering",
                "airflow-my-env-DAGProcessing|dag-processor-manager.log|parsing",
                "airflow-my-env-WebServer|webserver_0123456789ab|serving",
                "airflow-my-env-Task|dag_id=d/attempt=1.log|a\nb",
                "airflow-my-env-DAGProcessing|scheduler_d.py.log|parsed"), sent);
    }

    @Test
    void theStartupScriptAndTheRequirementsGoToEveryComponentThatRunsThemWhateverTheLevel() {
        enableAll("CRITICAL");
        environment.getLoggingConfiguration().setWorkerLogs(module(false, "INFO"));
        Consumer<String> container = follow();

        container.accept("before the first step");
        container.accept("[floci-step] startup-script");
        container.accept("hello");
        container.accept("[floci-step] requirements");
        container.accept("Collecting x");
        container.accept("[floci-step] bootstrap");
        container.accept("Database migrating done!");

        assertEquals(List.of(
                "airflow-my-env-Scheduler|startup_script_execution_0123456789ab|hello",
                "airflow-my-env-WebServer|startup_script_execution_0123456789ab|hello",
                "airflow-my-env-Scheduler|requirements_install_0123456789ab|Collecting x",
                "airflow-my-env-WebServer|requirements_install_0123456789ab|Collecting x"), sent);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            [2025-01-01 00:00:00 +0000] {manager.py:12} INFO - fine            | false
            [2025-01-01 00:00:00 +0000] {manager.py:12} WARNING - look         | true
            [2025-01-01 00:00:00 +0000] {manager.py:12} ERROR - broken         | true
            2026-05-06T01:00:14.610844Z [info     ] fine                       | false
            2026-05-06T01:00:14.610844Z [error    ] broken                     | true
            {"timestamp":"2026-05-06T01:00:14Z","level":"info","event":"[error]"} | false
            {"timestamp":"2026-05-06T01:00:14Z","level":"critical","event":"x"}   | true
            a line that names no level                                         | false
            """)
    void aLineBelowTheLevelIsNotSent(String line, boolean expected) {
        enableAll("WARNING");

        follow().accept("[scheduler] " + line);

        assertEquals(expected, sent.size() == 1, sent::toString);
        assertEquals(expected, !streams.isEmpty(), "a stream exists for lines that are sent only");
    }

    @Test
    void aTracebackHasTheLevelOfTheLineBeforeIt() {
        enableAll("ERROR");
        Consumer<String> container = follow();

        container.accept("[scheduler] [2025-01-01] {a.py:1} ERROR - broken");
        container.accept("[scheduler] Traceback (most recent call last):");
        container.accept("[scheduler] [2025-01-01] {a.py:1} INFO - fine");
        container.accept("[scheduler]   continued");

        assertEquals(2, sent.size(), sent::toString);
    }

    @Test
    void aChangedConfigurationAppliesToTheNextLine() {
        enableAll("INFO");
        Consumer<String> container = follow();
        container.accept("[scheduler] first");

        environment.setLoggingConfiguration(new LoggingConfiguration());
        environment.getLoggingConfiguration().setSchedulerLogs(module(false, "INFO"));
        shipper.configure(environment, null);
        container.accept("[scheduler] second");

        assertEquals(List.of("airflow-my-env-Scheduler|scheduler_0123456789ab|first"), sent);
    }

    @Test
    void aDeletedStreamIsMadeAgainAndTheReaderGoesOn() {
        enableAll("INFO");
        Consumer<String> container = follow();
        container.accept("[scheduler] first");
        streams.clear();

        container.accept("[scheduler] second");

        assertEquals(List.of("airflow-my-env-Scheduler|scheduler_0123456789ab|first",
                "airflow-my-env-Scheduler|scheduler_0123456789ab|second"), sent);
    }

    @Test
    void aDeletedGroupIsMadeAgainOnlyWhenItsLogTypeIsEnabledAnew() {
        enableAll("INFO");
        Consumer<String> container = follow();
        groups.clear();
        streams.clear();
        LoggingConfiguration previous = environment.getLoggingConfiguration();
        String schedulerGroup = previous.getSchedulerLogs().getCloudWatchLogGroupArn();
        previous.setTaskLogs(module(false, "INFO"));
        environment.setLoggingConfiguration(new LoggingConfiguration());
        enableAll("ERROR");

        shipper.configure(environment, previous);
        container.accept("[scheduler] [2025-01-01] {a.py:1} ERROR - nowhere to go");

        assertEquals(Set.of("111111111111/cn-north-1/airflow-my-env-Task"), groups);
        assertEquals(schedulerGroup,
                environment.getLoggingConfiguration().getSchedulerLogs().getCloudWatchLogGroupArn());
        assertEquals(List.of(), sent);
    }

    @Test
    void anEventInPartsIsJoinedAndHasTheLevelOfTheWhole() {
        enableAll("ERROR");
        Consumer<String> container = follow();

        container.accept(part(true, true, "{\\\"event\\\": \\\"cut off by a restart"));
        container.accept(part(true, true, "{\\\"event\\\": \\\"boom\\\", "));
        container.accept("[scheduler] in between");
        container.accept(part(false, false, "\\\"level\\\": \\\"error\\\"}"));

        assertEquals(List.of("airflow-my-env-Task|dag_id=d/attempt=1.log|{\"event\": \"boom\", \"level\": \"error\"}"),
                sent);
    }

    @Test
    void aMessageLongerThanAnEventTakesSeveral() {
        enableAll("INFO");
        String message = "a" + "\uD83D\uDE00".repeat(50_000);

        follow().accept("[scheduler] " + message);

        String prefix = "airflow-my-env-Scheduler|scheduler_0123456789ab|";
        assertEquals(2, sent.size());
        assertTrue(sent.stream().allMatch(event -> event.getBytes(StandardCharsets.UTF_8).length < 256 * 1024));
        assertEquals(message, sent.get(0).substring(prefix.length()) + sent.get(1).substring(prefix.length()));
    }

    private static String part(boolean first, boolean more, String message) {
        return "[log-file] {\"task\": true, \"stream\": \"dag_id=d/attempt=1.log\", \"first\": " + first
                + ", \"more\": " + more + ", \"message\": \"" + message + "\"}";
    }

    @Test
    void aContainerThatOutlivedFlociIsReadOnFromTheStepItIsAt() {
        enableAll("INFO");
        Instant since = Instant.parse("2025-01-01T00:00:00Z");
        shipper.followSince(environment, CONTAINER, since, "requirements");

        ArgumentCaptor<Consumer<String>> observer = ArgumentCaptor.captor();
        verify(streamer).observePolledSince(eq(CONTAINER), observer.capture(), eq(since));
        observer.getValue().accept("Collecting x");
        observer.getValue().accept("[floci-step] webserver");
        observer.getValue().accept("serving");

        assertEquals(List.of("airflow-my-env-Scheduler|requirements_install_0123456789ab|Collecting x",
                "airflow-my-env-WebServer|requirements_install_0123456789ab|Collecting x",
                "airflow-my-env-Worker|requirements_install_0123456789ab|Collecting x",
                "airflow-my-env-WebServer|webserver_0123456789ab|serving"), sent);
    }

    @Test
    void requirementsInstalledAgainAreSentAsAtTheStart() {
        enableAll("INFO");
        environment.setAirflowContainerId(CONTAINER);
        shipper.configure(environment, null);

        shipper.requirementsInstalled(environment, "Collecting y\n\nInstalled y\n");

        assertEquals(6, sent.size(), sent::toString);
        assertEquals("airflow-my-env-Worker|requirements_install_0123456789ab|Installed y", sent.getLast());
    }

    @Test
    void airflowLogsAtDebugOnlyWhenAnEnabledTypeAsks() {
        assertFalse(MwaaLogShipper.wantsDebug(new Environment()));
        environment.getLoggingConfiguration().setTaskLogs(module(false, "DEBUG"));
        assertEquals(List.of("AIRFLOW__LOGGING__COLORED_CONSOLE_LOG=False"),
                MwaaEnvironmentManager.loggingEnv(environment));

        environment.getLoggingConfiguration().setTaskLogs(module(true, "DEBUG"));
        assertEquals(List.of("AIRFLOW__LOGGING__COLORED_CONSOLE_LOG=False", "AIRFLOW__LOGGING__LOGGING_LEVEL=DEBUG"),
                MwaaEnvironmentManager.loggingEnv(environment));

        environment.setAirflowConfigurationOptions(
                Map.of("logging.logging_level", "ERROR", "logging.colored_console_log", "True"));
        assertEquals(List.of(), MwaaEnvironmentManager.loggingEnv(environment));
    }

    private Consumer<String> follow() {
        shipper.follow(environment, CONTAINER);
        ArgumentCaptor<Consumer<String>> observer = ArgumentCaptor.captor();
        verify(streamer).observePolled(eq(CONTAINER), observer.capture());
        return observer.getValue();
    }

    private void enableAll(String level) {
        LoggingConfiguration logging = environment.getLoggingConfiguration();
        logging.setDagProcessingLogs(module(true, level));
        logging.setSchedulerLogs(module(true, level));
        logging.setTaskLogs(module(true, level));
        logging.setWebserverLogs(module(true, level));
        logging.setWorkerLogs(module(true, level));
    }

    private static ModuleLoggingConfiguration module(boolean enabled, String level) {
        ModuleLoggingConfiguration module = new ModuleLoggingConfiguration();
        module.setEnabled(enabled);
        module.setLogLevel(level);
        return module;
    }

    private final class RecordingSink implements ContainerLogSink {
        @Override
        public void ensureGroup(String accountId, String logGroup, String kmsKeyArn, String region) {
            groups.add(accountId + "/" + region + "/" + logGroup);
            groupKeys.add(kmsKeyArn);
        }

        @Override
        public void ensureStream(String accountId, String logGroup, String logStream, String region) {
            if (groups.contains(accountId + "/" + region + "/" + logGroup)) {
                streams.add(logGroup + "|" + logStream);
            }
        }

        @Override
        public void putEvents(String accountId, String logGroup, String logStream, List<Event> events, String region) {
            if (!streams.contains(logGroup + "|" + logStream)) {
                throw new AwsException("ResourceNotFoundException", "The specified log stream does not exist.", 400);
            }
            for (Event event : events) {
                sent.add(logGroup + "|" + logStream.replaceFirst("_\\d{10}\\.log$", "") + "|" + event.message());
            }
        }
    }
}
