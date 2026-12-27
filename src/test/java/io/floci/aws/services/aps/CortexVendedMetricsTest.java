package io.floci.aws.services.aps;

import io.floci.aws.services.aps.CortexSidecarManager.InUse;
import io.floci.aws.services.aps.CortexVendedMetrics.Reading;
import io.floci.aws.services.aps.CortexVendedMetrics.RuleGroup;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CortexVendedMetricsTest {

    private static final String TENANT = "000000000000_ws-1";
    private static final String URL = "http://cortex.test:9009";
    private static final InUse STARTED = new InUse(URL, 1, true);
    private static final long T0 = 1_735_689_661_000L;

    private final CortexAdminClient cortex = Mockito.mock(CortexAdminClient.class);
    private final CortexVendedMetrics reader = new CortexVendedMetrics(cortex);

    @Test
    void aCounterGivesTheMinuteItsIncreaseSummedOverTheLabelsTheMetricDoesNotKeepAndAGaugeItsValue() {
        String first = """
                # HELP cortex_alertmanager_alerts_received_total The total number of received alerts.
                # TYPE cortex_alertmanager_alerts_received_total counter
                cortex_alertmanager_alerts_received_total{status="firing",user="%1$s"} 4
                cortex_alertmanager_alerts_received_total{status="resolved",user="%1$s"} 1
                cortex_prometheus_rule_evaluations_total{rule_group="/data/ruler/%1$s/records;sums",user="%1$s"} 2
                cortex_prometheus_rule_group_last_duration_seconds{rule_group="/data/ruler/%1$s/records;sums",\
                user="%1$s"} 0.25
                cortex_ingester_usage_per_labelset{labelset="{team=\\"a\\"}",limit="max_series",user="%1$s"} 7
                """.formatted(TENANT);

        // Floci started this Cortex, so what it counted so far is all since it started.
        assertEquals(List.of(
                reading("RuleEvaluations", Map.of("RuleGroup", "records;sums"), "records", 2),
                reading("RuleGroupLastEvaluationDuration", Map.of("RuleGroup", "records;sums"), "records", 0.25),
                reading("AlertManagerAlertsReceived", Map.of(), null, 5),
                reading("ActiveSeriesPerLabelSet", Map.of("LabelSet", "{team=\"a\"}"), null, 7)),
                sorted(reader.readings(STARTED, first, T0)));

        String second = first.replace("} 4", "} 6").replace("sums\",user=\"" + TENANT + "\"} 2",
                "sums\",user=\"" + TENANT + "\"} 5");
        assertEquals(List.of(
                reading("RuleEvaluations", Map.of("RuleGroup", "records;sums"), "records", 3),
                reading("RuleGroupLastEvaluationDuration", Map.of("RuleGroup", "records;sums"), "records", 0.25),
                reading("AlertManagerAlertsReceived", Map.of(), null, 2),
                reading("ActiveSeriesPerLabelSet", Map.of("LabelSet", "{team=\"a\"}"), null, 7)),
                sorted(reader.readings(STARTED, second, T0 + 60_000)));
        // Nothing counted since: the page notes a missing metric is 0, so no count is sent; the gauges are.
        assertEquals(List.of("RuleGroupLastEvaluationDuration", "ActiveSeriesPerLabelSet"),
                sorted(reader.readings(STARTED, second, T0 + 120_000)).stream().map(Reading::metric).toList());
    }

    @Test
    void aCortexGivenByUrlHasItsCountsAtTheFirstReadTakenAsWhereTheyStand() {
        InUse given = new InUse(URL, 1, false);
        String first = "cortex_query_samples_scanned_total{source=\"api\",user=\"" + TENANT + "\"} 1000\n"
                + "cortex_ingester_limits_per_labelset{labelset=\"{}\",limit=\"max_series\",user=\"" + TENANT
                + "\"} 100\n";

        assertEquals(List.of(reading("ActiveSeriesLimitPerLabelSet", Map.of("LabelSet", "{}"), null, 100)),
                reader.readings(given, first, T0));
        assertEquals(List.of(reading("QuerySamplesProcessed", Map.of(), null, 250),
                        reading("ActiveSeriesLimitPerLabelSet", Map.of("LabelSet", "{}"), null, 100)),
                reader.readings(given, first.replace("} 1000", "} 1250"), T0 + 60_000));
    }

    @Test
    void aResetCounterCountsFromZeroAndAnotherCortexIsReadAsNew() {
        String series = "cortex_discarded_samples_total{reason=\"sample-out-of-order\",user=\"" + TENANT + "\"} ";
        Reading discarded = reading("DiscardedSamples", Map.of("Reason", "sample-out-of-order"), null, 0);

        reader.readings(STARTED, series + "10\n", T0);
        assertEquals(List.of(withValue(discarded, 3)), reader.readings(STARTED, series + "3\n", T0 + 60_000));
        // A replacement Floci started counted from zero; one it did not counted before it was read.
        assertEquals(List.of(withValue(discarded, 4)),
                reader.readings(new InUse(URL, 2, true), series + "4\n", T0 + 120_000));
        assertEquals(List.of(), reader.readings(new InUse(URL, 3, false), series + "9\n", T0 + 180_000));
        assertEquals(List.of(withValue(discarded, 1)),
                reader.readings(new InUse(URL, 3, false), series + "10\n", T0 + 240_000));
    }

    @Test
    void aRateIsTheIncreasePerSecondSinceTheLastRead() {
        String series = "cortex_distributor_received_samples_per_labelset_total{labelset=\"{env=\\\"prod\\\"}\","
                + "type=\"%s\",user=\"" + TENANT + "\"} %d\n";
        reader.readings(STARTED, series.formatted("float", 0) + series.formatted("histogram", 0), T0);

        List<Reading> readings = reader.readings(STARTED, series.formatted("float", 1100)
                + series.formatted("histogram", 100), T0 + 120_000);

        assertEquals(List.of(reading("IngestionRatePerLabelSet", Map.of("LabelSet", "{env=\"prod\"}"), null, 10)),
                readings);
    }

    @Test
    void aSampleWithoutItsTenantOrALabelTheMetricKeepsOrOfAnotherLimitCountsTowardsNothing() {
        String body = """
                cortex_discarded_samples_total{reason="rate_limited"} 5
                cortex_discarded_samples_total{user="%1$s"} 5
                cortex_ingester_usage_per_labelset{labelset="{}",limit="max_ingestion_rate",user="%1$s"} 9
                cortex_prometheus_rule_evaluations_total{rule_group="no-separator",user="%1$s"} 3
                cortex_prometheus_rule_group_last_duration_seconds{rule_group="/r/%1$s/n;g",user="%1$s"} NaN
                cortex_ingester_active_series{user="%1$s"} 12
                """.formatted(TENANT);

        assertEquals(List.of(), reader.readings(STARTED, body, T0));
    }

    @Test
    void aRuleGroupsLabelGivesItsPathEscapedNamespaceAndTheGroupsName() {
        assertEquals(Optional.of(new RuleGroup("a;b/c+d e", "group;one")),
                CortexVendedMetrics.ruleGroup("/data/ruler/" + TENANT + "/a%3Bb%2Fc+d%20e;group;one"));
        assertEquals(Optional.empty(), CortexVendedMetrics.ruleGroup("/data/ruler/" + TENANT + "/records"));
        assertEquals(Optional.empty(), CortexVendedMetrics.ruleGroup("/data/ruler/" + TENANT + "/;group"));
        assertEquals(Optional.empty(), CortexVendedMetrics.ruleGroup("/data/ruler/" + TENANT + "/bad%zz;group"));
    }

    @Test
    void noCortexInUseIsNotStartedAndOneThatDoesNotAnswerGivesNothing() {
        when(cortex.inUse()).thenReturn(Optional.empty());
        assertEquals(List.of(), reader.read(T0));
        verify(cortex, never()).metrics(anyString());

        when(cortex.inUse()).thenReturn(Optional.of(STARTED));
        when(cortex.metrics(URL)).thenReturn(Optional.empty());
        assertEquals(List.of(), reader.read(T0));

        when(cortex.metrics(URL)).thenReturn(Optional.of(
                "cortex_query_samples_scanned_total{source=\"api\",user=\"" + TENANT + "\"} 40\n"));
        assertEquals(List.of(reading("QuerySamplesProcessed", Map.of(), null, 40)), reader.read(T0 + 60_000));
    }

    @Test
    void aCortexReplacedWhileItWasReadGivesNothingAndItsReplacementIsReadAsNew() {
        String series = "cortex_query_samples_scanned_total{source=\"api\",user=\"" + TENANT + "\"} ";
        InUse replacement = new InUse(URL, 2, true);
        when(cortex.inUse()).thenReturn(Optional.of(STARTED));
        when(cortex.metrics(URL)).thenReturn(Optional.of(series + "10\n"));
        reader.read(T0);

        // The replacement, at the same address, answered the read begun against the one before it.
        when(cortex.inUse()).thenReturn(Optional.of(STARTED)).thenReturn(Optional.of(replacement));
        when(cortex.metrics(URL)).thenReturn(Optional.of(series + "25\n"));
        assertEquals(List.of(), reader.read(T0 + 60_000));
        when(cortex.inUse()).thenReturn(Optional.of(replacement));
        assertEquals(List.of(reading("QuerySamplesProcessed", Map.of(), null, 25)), reader.read(T0 + 120_000));
    }

    @Test
    void aSeriesCortexRemovedCountsFromZeroWhenItComesBack() {
        String series = "cortex_prometheus_rule_evaluations_total{rule_group=\"/data/ruler/" + TENANT
                + "/records;sums\",user=\"" + TENANT + "\"} ";
        String other = "cortex_query_samples_scanned_total{source=\"api\",user=\"" + TENANT + "\"} 1\n";
        reader.readings(STARTED, series + "100\n" + other, T0);
        reader.readings(STARTED, other, T0 + 60_000);

        assertEquals(List.of(reading("RuleEvaluations", Map.of("RuleGroup", "records;sums"), "records", 150)),
                reader.readings(STARTED, series + "150\n" + other, T0 + 120_000));
    }

    @Test
    void aCounterWhoseValueAReadCouldNotTakeIsCountedFromItsLastValue() {
        String series = "cortex_discarded_samples_total{reason=\"rate_limited\",user=\"" + TENANT + "\"} ";
        Reading discarded = reading("DiscardedSamples", Map.of("Reason", "rate_limited"), null, 0);
        reader.readings(STARTED, series + "100\n", T0);

        assertEquals(List.of(), reader.readings(STARTED, series + "NaN\n", T0 + 60_000));
        assertEquals(List.of(), reader.readings(STARTED, series + "garbled\n", T0 + 120_000));
        assertEquals(List.of(withValue(discarded, 30)), reader.readings(STARTED, series + "130\n", T0 + 180_000));
    }

    private static Reading reading(String metric, Map<String, String> dimensions, String namespace, double value) {
        return new Reading(TENANT, metric, dimensions, namespace, value);
    }

    private static Reading withValue(Reading reading, double value) {
        return new Reading(reading.tenant(), reading.metric(), reading.dimensions(), reading.namespace(), value);
    }

    // In the order CortexVendedMetrics.SOURCES lists the metrics.
    private static List<Reading> sorted(List<Reading> readings) {
        List<String> order = CortexVendedMetrics.SOURCES.stream().map(CortexVendedMetrics.Source::metric).toList();
        return readings.stream().sorted(Comparator.comparingInt(reading -> order.indexOf(reading.metric()))).toList();
    }
}
