package io.floci.aws.services.mwaa;

import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.mwaa.model.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MwaaMetricsPublisherTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "eu-west-1";
    private static final Instant TICK = Instant.parse("2026-01-01T00:02:01Z");
    private static final long MINUTE = Instant.parse("2026-01-01T00:01:00Z").getEpochSecond();

    private final MwaaService service = Mockito.mock(MwaaService.class);
    private final MwaaEnvironmentManager manager = Mockito.mock(MwaaEnvironmentManager.class);
    private final CloudWatchMetricsService metrics = Mockito.mock(CloudWatchMetricsService.class);
    private final MwaaMetricsPublisher publisher = new MwaaMetricsPublisher(service, manager, metrics, true, 0);
    private final Environment environment = new Environment();

    @BeforeEach
    void anEnvironment() {
        environment.setName("etl");
        environment.setArn("arn:aws:airflow:" + REGION + ":" + ACCOUNT + ":environment/etl");
        environment.setAirflowVersion("2.11.2");
        environment.setAirflowContainerId("airflow");
        environment.setDbContainerId("db");
        when(service.metricTargets()).thenReturn(List.of(new MwaaService.MetricTarget(environment, ACCOUNT, REGION)));
        when(manager.readDatabaseActivity(environment))
                .thenReturn(new MwaaEnvironmentManager.DatabaseActivity(7, 2, 3, 12.5));
        when(manager.sampleContainers(environment)).thenReturn(Map.of(
                "airflow", List.of(stats("00:00:00", 0, 0, 0, 0), stats("00:00:02", 100, 400, 2000, 600)),
                "db", List.of(stats("00:00:00", 0, 0, 0, 0), stats("00:00:02", 40, 400, 200, 100))));
    }

    /** The names are those a real Airflow sent, and the dimensions those of the user guide's tables. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            executor.running_tasks|RunningTasks|Count|Function=Executor
            scheduler_heartbeat|SchedulerHeartbeat|Count|Function=Scheduler
            job_start|JobStart|Count|Job=job
            local_task_job_heartbeat_failure|JobHeartbeatFailure|Count|Job=local_task_job
            ti.finish.etl.group.load.success|TaskInstanceFinished|Count|DAG=etl,Task=group.load,State=success
            ti.start.etl.load|StartedTaskInstances|Count|DAG=All,Task=All
            operator_failures_BashOperator|OperatorFailures|Count|Operator=BashOperator
            task_instance_created_BashOperator|TaskInstanceCreatedUsingOperator|Count|Operator=BashOperator
            asset.updates|Updates|Count|Function=Scheduler
            triggers.running.host.local|TriggersRunning|Count|Function=Trigger,HostName=host.local
            dag.etl.group.load.duration|TaskInstanceDuration|Milliseconds|DAG=etl,Task=group.load
            dag.etl.load.queued_duration|TaskInstanceQueuedDuration|Milliseconds|DAG=etl,Task=load
            dag.etl.load.scheduled_duration|TaskInstanceScheduledDuration|Milliseconds|DAG=etl,Task=load
            dagrun.duration.success.my.etl|DAGDurationSuccess|Milliseconds|DAG=my.etl
            dag_processing.last_duration.dags-folder.etl|DAGFileProcessingLastDuration|Seconds|DAG Filename=etl
            dagrun.etl.first_task_scheduling_delay|FirstTaskSchedulingDelay|Milliseconds|DAG=etl
            task.cpu_usage.etl.load|TaskCpuUsage|Percent|DAG=etl,Task=load
            pool.open_slots.default_pool|PoolOpenSlots|Count|Pool=default_pool
            """)
    void anAirflowMetricHasItsCloudWatchNameAndDimensions(String name, String metric, String unit, String dimensions) {
        MetricDatum datum = MwaaAirflowMetrics.datum(gauge(name, 1), environment).orElseThrow();

        assertEquals(metric, datum.getMetricName());
        assertEquals(unit, datum.getUnit());
        assertEquals(dimensions + ",Environment=etl", dimensionsOf(datum));
    }

    @ParameterizedTest
    @CsvSource({"pool.open_slots", "ti.finish", "scheduler.executor_heartbeat_duration", "my.own.metric"})
    void aMetricTheGuideDoesNotListIsNotPublished(String name) {
        assertTrue(MwaaAirflowMetrics.datum(gauge(name, 1), environment).isEmpty());
    }

    /** The guide has it in seconds. Airflow 2 sends 417 for a file that took 417 ms, and Airflow 3 sends 0.417. */
    @ParameterizedTest
    @CsvSource({"2.11.2,417", "3.3.1,0.417"})
    void aFileProcessingTimeIsInSeconds(String airflowVersion, double sent) {
        environment.setAirflowVersion(airflowVersion);
        MetricDatum datum = MwaaAirflowMetrics.datum(new MwaaStatsdCollector.Sample(MINUTE,
                "dag_processing.last_duration.etl", MwaaStatsdCollector.Kind.TIMER, 1, sent, sent, sent), environment)
                .orElseThrow();

        assertEquals("Seconds", datum.getUnit());
        assertEquals(0.417, datum.getSum(), 1e-9);
        assertEquals(0.417, datum.getMaximum(), 1e-9);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            metrics.metrics_allow_list|scheduler, executor|executor.open_slots|true
            metrics.metrics_allow_list|scheduler, executor|dagrun.duration|false
            metrics.metrics_block_list|scheduler|scheduler_heartbeat|false
            metrics.metrics_block_list|scheduler|executor.open_slots|true
            metrics.statsd_block_list|executor|executor.open_slots|false
            metrics.statsd_on|False|executor.open_slots|false
            core.parallelism|4|executor.open_slots|true
            """)
    void theOptionsChooseTheMetrics(String option, String value, String name, boolean allowed) {
        assertEquals(allowed, MwaaAirflowMetrics.allowed(name, Map.of(option, value)));
    }

    @Test
    void theAllowListComesBeforeTheBlockList() {
        assertTrue(MwaaAirflowMetrics.allowed("executor.open_slots", Map.of(
                "metrics.metrics_allow_list", "executor", "metrics.metrics_block_list", "executor")));
        assertTrue(MwaaAirflowMetrics.allowed("executor.open_slots", null));
    }

    @Test
    void theCollectorsAnswerKeepsEachMinuteAndKind() {
        List<MwaaStatsdCollector.Sample> samples = MwaaStatsdCollector.parse("{\"60\": {"
                + "\"airflow.ti_successes\": [\"c\", 3, 5.0, 1.0, 3.0], \"other.metric\": [\"c\", 1, 1.0, 1.0, 1.0]}, "
                + "\"120\": {\"airflow.executor.open_slots\": [\"g\", 2, 60.0, 28.0, 32.0]}}");

        assertEquals(List.of(
                new MwaaStatsdCollector.Sample(60, "ti_successes", MwaaStatsdCollector.Kind.COUNTER, 3, 5, 1, 3),
                new MwaaStatsdCollector.Sample(120, "executor.open_slots", MwaaStatsdCollector.Kind.GAUGE, 2, 60, 28,
                        32)), samples);
        assertThrows(IllegalStateException.class, () -> MwaaStatsdCollector.parse("Traceback"));
    }

    @Test
    void airflowsMetricsGoToTheEnvironmentsAccountInTheMinuteTheyWereSent() {
        environment.setAirflowConfigurationOptions(Map.of("metrics.metrics_block_list", "scheduler"));
        when(manager.readAirflowMetrics(environment)).thenReturn(List.of(
                gauge("executor.open_slots", MINUTE - 600), gauge("scheduler_heartbeat", MINUTE)));

        publisher.publish(TICK);

        List<MetricDatum> datums = published("AmazonMWAA");
        assertEquals(List.of("OpenSlots"), datums.stream().map(MetricDatum::getMetricName).toList());
        assertEquals(MINUTE - 600, datums.getFirst().getTimestamp());
        assertEquals(2, datums.getFirst().getSampleCount());
        assertEquals(28, datums.getFirst().getMinimum());
    }

    @Test
    void theContainersQueueAndDatabaseAreMeasured() {
        publisher.publish(TICK);

        Map<String, Double> values = published(MwaaMetricsPublisher.NAMESPACE).stream().collect(Collectors.toMap(
                datum -> datum.getMetricName() + " " + dimensionsOf(datum), MetricDatum::getValue));
        assertEquals(25, values.get("CPUUtilization Cluster=BaseWorker,Environment=etl"));
        assertEquals(20, values.get("MemoryUtilization Cluster=Scheduler,Environment=etl"));
        assertEquals(300, values.get("NetworkRxBytes Cluster=WebServer,Environment=etl"));
        assertEquals(10, values.get("CPUUtilization DatabaseRole=WRITER,Environment=etl"));
        assertEquals(9800, values.get("FreeableMemory DatabaseRole=WRITER,Environment=etl"));
        assertEquals(7, values.get("DatabaseConnections DatabaseRole=WRITER,Environment=etl"));
        assertEquals(2, values.get("RunningTasks Environment=etl"));
        assertEquals(3, values.get("QueuedTasks Environment=etl"));
        assertEquals(12.5, values.get("ApproximateAgeOfOldestTask Environment=etl"));
        assertFalse(values.keySet().stream().anyMatch(name -> name.contains("Additional")));
    }

    @Test
    void aDatabaseThatDoesNotAnswerLeavesTheContainersMetrics() {
        when(manager.readDatabaseActivity(environment)).thenThrow(new IllegalStateException("starting up"));

        publisher.publish(TICK);

        List<String> names = published(MwaaMetricsPublisher.NAMESPACE).stream().map(MetricDatum::getMetricName).toList();
        assertTrue(names.contains("CPUUtilization"));
        assertFalse(names.contains("RunningTasks"));
    }

    /** The slow one is first, and answers only once the other has been read. */
    @Test
    void aSlowEnvironmentDoesNotHoldUpAnother() {
        CountDownLatch otherRead = new CountDownLatch(1);
        Environment slow = new Environment();
        slow.setName("slow");
        slow.setAirflowVersion("3.3.1");
        when(service.metricTargets()).thenReturn(List.of(new MwaaService.MetricTarget(slow, "222222222222", REGION),
                new MwaaService.MetricTarget(environment, ACCOUNT, REGION)));
        when(manager.readAirflowMetrics(slow)).thenAnswer(call -> {
            assertTrue(otherRead.await(10, TimeUnit.SECONDS));
            return List.of(gauge("executor.open_slots", MINUTE));
        });
        when(manager.readAirflowMetrics(environment)).thenAnswer(call -> {
            otherRead.countDown();
            return List.of(gauge("executor.open_slots", MINUTE));
        });

        publisher.publish(TICK);

        verify(metrics).putVendedMetricData(eq("222222222222"), eq("AmazonMWAA"), any(), eq(REGION), any());
        assertEquals(1, published("AmazonMWAA").size());
    }

    @ParameterizedTest
    @CsvSource({"false,true,true", "true,true,false", "false,false,false"})
    void mockModeAndTheSettingTurnPublishingOff(boolean mock, boolean setting, boolean enabled) {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().mwaa().enabled()).thenReturn(true);
        when(config.services().mwaa().mock()).thenReturn(mock);
        when(config.services().mwaa().cloudwatchMetricsEnabled()).thenReturn(setting);
        when(config.services().cloudwatchmetrics().enabled()).thenReturn(true);

        assertEquals(enabled, MwaaMetricsPublisher.isEnabled(config));
    }

    @Test
    void noEnvironmentPublishesNothing() {
        when(service.metricTargets()).thenReturn(List.of());

        publisher.publish(TICK);

        verify(metrics, never()).putVendedMetricData(any(), any(), any(), any(), any());
    }

    @SuppressWarnings("unchecked")
    private List<MetricDatum> published(String namespace) {
        ArgumentCaptor<List<MetricDatum>> datums = ArgumentCaptor.forClass(List.class);
        verify(metrics).putVendedMetricData(eq(ACCOUNT), eq(namespace), datums.capture(), eq(REGION), any());
        return datums.getValue();
    }

    private static MwaaStatsdCollector.Sample gauge(String name, long minute) {
        return new MwaaStatsdCollector.Sample(minute, name, MwaaStatsdCollector.Kind.GAUGE, 2, 60, 28, 32);
    }

    private static String dimensionsOf(MetricDatum datum) {
        return datum.getDimensions().stream().map(MwaaMetricsPublisherTest::text).collect(Collectors.joining(","));
    }

    private static String text(Dimension dimension) {
        return dimension.name() + "=" + dimension.value();
    }

    private static Statistics stats(String time, long cpu, long machine, long memory, long received) {
        return JacksonConfig.jsonMapper().readValue(("{'read':'2026-01-01T" + time + "Z',"
                + "'cpu_stats':{'cpu_usage':{'total_usage':" + cpu + "},'system_cpu_usage':" + machine
                + ",'online_cpus':4},'memory_stats':{'usage':" + memory + ",'limit':10000},"
                + "'networks':{'eth0':{'rx_bytes':" + received + ",'tx_bytes':0}}}").replace('\'', '"'),
                Statistics.class);
    }
}
