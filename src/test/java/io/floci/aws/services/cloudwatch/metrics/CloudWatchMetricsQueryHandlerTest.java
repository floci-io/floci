package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmMetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStream;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamFilter;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamStatisticsConfiguration;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamStatisticsConfiguration.IncludeMetric;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The JSON 1.0 handler defaults {@code ActionsEnabled} to {@code true} when omitted, matching
 * AWS's documented default for {@code PutMetricAlarm}. This handler must do the same over the
 * Query protocol — a mismatch here would silently disable {@link AlarmEvaluator} dispatch for
 * any hand-created alarm (e.g. behind a StepScaling policy) that doesn't explicitly pass the
 * parameter, since {@code Boolean.parseBoolean(null)} defaults to {@code false}.
 */
class CloudWatchMetricsQueryHandlerTest {

    private static final String REGION = "us-east-1";

    private final CloudWatchMetricsService metricsService = mock(CloudWatchMetricsService.class);
    private final CloudWatchMetricStreamsService metricStreamsService = mock(CloudWatchMetricStreamsService.class);
    // The alarm cases below never reach a dashboard operation; the handler simply routes both.
    private final CloudWatchMetricsQueryHandler handler = new CloudWatchMetricsQueryHandler(
            metricsService, mock(CloudWatchDashboardsService.class), metricStreamsService,
                    null, null, null, null, null);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLargeMixedBatchDoesNotRescanEveryFormFieldForEachDatum(boolean weighted) {
        MultivaluedMap<String, String> params = spy(new MultivaluedHashMap<String, String>());
        params.putSingle("Namespace", "LargeBatch");
        params.putSingle("StrictEntityValidation", "false");
        for (String list : List.of("MetricData", "EntityMetricData.member.1.MetricData")) {
            for (int index = 1; index <= 500; index++) {
                String prefix = list + ".member." + index + ".";
                params.putSingle(prefix + "MetricName", "Metric" + index);
                if (weighted) {
                    params.putSingle(prefix + "Values.member.1", Integer.toString(index));
                    params.putSingle(prefix + "Counts.member.1", "2");
                } else {
                    params.putSingle(prefix + "Value", Integer.toString(index));
                }
            }
        }

        handler.handle("PutMetricData", params, REGION);

        ArgumentCaptor<List<MetricDatum>> datums = ArgumentCaptor.forClass(List.class);
        verify(metricsService).putMetricData(eq("LargeBatch"), datums.capture(), eq(REGION));
        assertEquals(1000, datums.getValue().size());
        assertEquals(500.0, datums.getValue().getLast().getValue());
        if (weighted) {
            assertEquals(2.0, datums.getValue().getLast().getSampleCount());
            assertEquals(1000.0, datums.getValue().getLast().getSum());
        }
        // Bound whole-map scans independently of the number of datums; no timing assertion.
        verify(params, atMost(3)).keySet();
        verify(params, atMost(3)).entrySet();
    }

    @ParameterizedTest
    @ValueSource(strings = {"MetricData", "EntityMetricData.member.1.MetricData"})
    void anUnknownStatisticMemberStillRequiresTheCompleteStatisticSet(String list) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        String prefix = list + ".member.1.";
        params.putSingle("Namespace", "InvalidValues");
        params.putSingle("StrictEntityValidation", "false");
        params.putSingle(prefix + "MetricName", "Partial");
        params.putSingle(prefix + "StatisticValues.Unknown", "1");

        AwsException error = assertThrows(AwsException.class,
                () -> handler.handle("PutMetricData", params, REGION));

        assertEquals("MissingParameter", error.getErrorCode());
        assertEquals("The parameter " + prefix + "StatisticValues.SampleCount is required.", error.getMessage());
        verify(metricsService, never()).putMetricData(anyString(), any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"MetricData", "EntityMetricData.member.1.MetricData"})
    void aGapInTheMemberIndexesIsAnEmptyMemberThatFailsTheWholeBatch(String list) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "SparseBatch");
        params.putSingle("StrictEntityValidation", "false");
        for (int index : new int[]{12, 3, 1}) {
            params.putSingle(list + ".member." + index + ".MetricName", "Metric" + index);
            params.putSingle(list + ".member." + index + ".Value", "1");
        }

        AwsException error = putMetricDataRefusal(params);

        assertEquals("MissingParameter", error.getErrorCode());
        assertEquals("The parameter " + list + ".member.2.MetricName is required.", error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"MetricData", "EntityMetricData.member.1.MetricData"})
    void invalidStatisticsAfterAGapRejectTheWholeBatch(String list) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "SparseBatch");
        params.putSingle("StrictEntityValidation", "false");
        params.putSingle(list + ".member.1.MetricName", "Good");
        params.putSingle(list + ".member.1.Value", "1");
        params.putSingle(list + ".member.2.MetricName", "Filler");
        params.putSingle(list + ".member.2.Value", "1");
        String prefix = list + ".member.3.";
        params.putSingle(prefix + "MetricName", "Invalid");
        params.putSingle(prefix + "StatisticValues.SampleCount", "2");
        params.putSingle(prefix + "StatisticValues.Sum", "six");
        params.putSingle(prefix + "StatisticValues.Minimum", "1");
        params.putSingle(prefix + "StatisticValues.Maximum", "2");

        AwsException error = assertThrows(AwsException.class,
                () -> handler.handle("PutMetricData", params, REGION));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        verify(metricsService, never()).putMetricData(anyString(), any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"MetricData", "EntityMetricData.member.1.MetricData"})
    void aMissingMetricNameAfterAGapRejectsTheWholeBatch(String list) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "SparseBatch");
        params.putSingle("StrictEntityValidation", "false");
        params.putSingle(list + ".member.1.MetricName", "Good");
        params.putSingle(list + ".member.1.Value", "1");
        params.putSingle(list + ".member.2.MetricName", "Filler");
        params.putSingle(list + ".member.2.Value", "1");
        params.putSingle(list + ".member.3.Value", "2");

        AwsException error = assertThrows(AwsException.class,
                () -> handler.handle("PutMetricData", params, REGION));

        assertEquals("MissingParameter", error.getErrorCode());
        assertEquals("The parameter " + list + ".member.3.MetricName is required.", error.getMessage());
        verify(metricsService, never()).putMetricData(anyString(), any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"MetricData.member.9999999999", "EntityMetricData.member.2.MetricData.member.9999999999",
            "EntityMetricData.member.9999999999.MetricData.member.1"})
    void oversizedMemberIndexesRejectTheWholeBatchWithoutIntegerOverflow(String prefix) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "SparseBatch");
        params.putSingle("StrictEntityValidation", "false");
        params.putSingle("MetricData.member.1.MetricName", "Good");
        params.putSingle("MetricData.member.1.Value", "1");
        params.putSingle(prefix + ".MetricName", "TooLarge");
        params.putSingle(prefix + ".Value", "2");

        AwsException error = putMetricDataRefusal(params);

        assertEquals("MalformedInput", error.getErrorCode());
        assertEquals("Index 9999999999 is illegal", error.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "MetricData.member.0.Value;MetricData.member.1.Value | 0 is not a valid index",
        "EntityMetricData.member.0.MetricData.member.1.Value | 0 is not a valid index",
        "MetricData.member.1.MetricName;EntityMetricData.member.0.MetricData.member.1.Value | 0 is not a valid index",
        "EntityMetricData.member.1.MetricData.member.0.Value | 0 is not a valid index",
        "MetricData.member.11.Value | The parameter MetricData.member.1.MetricName is required.",
        "MetricData.member.12.Value | Excessively sparse input would skip 11 list elements",
        "MetricData.member.1.Value;MetricData.member.13.Value | Excessively sparse input would skip 12 list elements",
        "EntityMetricData.member.12.MetricData.member.1.Value | Excessively sparse input would skip 11 list elements",
        "EntityMetricData.member.1.MetricData.member.12.Value | Excessively sparse input would skip 11 list elements",
        "MetricData.member.214748369.Value | Excessively sparse input would skip 214,748,368 list elements",
        "MetricData.member.214748370.Value | Index 214748370 is illegal",
        "MetricData.member.12.Value;EntityMetricData.member.0.MetricData.member.1.Value | 0 is not a valid index",
        "MetricData.member.0.Value;EntityMetricData.member.12.MetricData.member.1.Value"
                + " | Excessively sparse input would skip 11 list elements",
        "EntityMetricData.member.12.MetricData.member.1.Value;EntityMetricData.member.1.MetricData.member.0.Value"
                + " | 0 is not a valid index",
        "EntityMetricData.member.1.Entity.KeyAttributes.entry.1.key;EntityMetricData.member.2.MetricData.member.0.Value"
                + " | 0 is not a valid index"
    })
    void memberIndexesAreCheckedBeforeTheRequest(String keys, String message) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "MalformedIndexes");
        for (String key : keys.split(";")) {
            params.putSingle(key, "1");
        }

        AwsException error = putMetricDataRefusal(params);

        assertEquals(message, error.getMessage());
    }

    private static MultivaluedMap<String, String> statisticRequest() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "InvalidValues");
        params.putSingle("MetricData.member.1.MetricName", "First");
        params.putSingle("MetricData.member.1.Value", "1");
        params.putSingle("MetricData.member.2.MetricName", "Invalid");
        params.putSingle("MetricData.member.2.StatisticValues.SampleCount", "2");
        params.putSingle("MetricData.member.2.StatisticValues.Sum", "6");
        params.putSingle("MetricData.member.2.StatisticValues.Minimum", "2");
        params.putSingle("MetricData.member.2.StatisticValues.Maximum", "4");
        return params;
    }

    @ParameterizedTest
    @ValueSource(strings = {"SampleCount", "Sum", "Minimum", "Maximum"})
    void incompleteStatisticsRejectTheWholeBatch(String missing) {
        MultivaluedMap<String, String> params = statisticRequest();
        String path = "MetricData.member.2.StatisticValues." + missing;
        params.remove(path);

        AwsException error = assertThrows(AwsException.class,
                () -> handler.handle("PutMetricData", params, REGION));

        assertEquals("MissingParameter", error.getErrorCode());
        assertEquals("The parameter " + path + " is required.", error.getMessage());
        verify(metricsService, never()).putMetricData(anyString(), any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "not-a-number", "NaN", "Infinity", "1e109", "-1e109"})
    void malformedNumericValuesAreNotStoredAsZero(String value) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "InvalidValues");
        params.putSingle("MetricData.member.1.MetricName", "Invalid");
        params.putSingle("MetricData.member.1.Value", value);

        AwsException error = assertThrows(AwsException.class,
                () -> handler.handle("PutMetricData", params, REGION));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        verify(metricsService, never()).putMetricData(anyString(), any(), anyString());
    }

    @Test
    void scalarAndStatisticsAreNotSilentlyReducedToStatistics() {
        MultivaluedMap<String, String> params = statisticRequest();
        params.putSingle("MetricData.member.2.Value", "7");

        AwsException error = assertThrows(AwsException.class,
                () -> handler.handle("PutMetricData", params, REGION));

        assertEquals("InvalidParameterCombination", error.getErrorCode());
        assertEquals("InvalidParameterCombinationException", error.jsonType());
        verify(metricsService, never()).putMetricData(anyString(), any(), anyString());
    }

    @Test
    void putMetricAlarmDefaultsActionsEnabledToTrueWhenOmitted() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("AlarmName", "TestAlarm");
        params.putSingle("MetricName", "M");
        params.putSingle("Namespace", "NS");

        handler.handle("PutMetricAlarm", params, REGION);

        ArgumentCaptor<MetricAlarm> captor = ArgumentCaptor.forClass(MetricAlarm.class);
        verify(metricsService).putMetricAlarm(captor.capture(), anyString(), any(CloudWatchMetricsService.AlarmEvaluation.class));
        assertTrue(captor.getValue().isActionsEnabled());
    }

    @Test
    void putMetricAlarmRespectsExplicitActionsEnabledFalse() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("AlarmName", "TestAlarm");
        params.putSingle("MetricName", "M");
        params.putSingle("Namespace", "NS");
        params.putSingle("ActionsEnabled", "false");

        handler.handle("PutMetricAlarm", params, REGION);

        ArgumentCaptor<MetricAlarm> captor = ArgumentCaptor.forClass(MetricAlarm.class);
        verify(metricsService).putMetricAlarm(captor.capture(), anyString(), any(CloudWatchMetricsService.AlarmEvaluation.class));
        assertFalse(captor.getValue().isActionsEnabled());
    }

    // Terraform's provider speaks the Query protocol to CloudWatch, so this is the path that
    // decides whether a re-plan reports drift. An alarm created without DatapointsToAlarm must
    // come back without it. floci-io/floci#3660 is what echoing EvaluationPeriods here costs.
    @Test
    void putMetricAlarmLeavesDatapointsToAlarmUnsetWhenOmitted() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("AlarmName", "TestAlarm");
        params.putSingle("MetricName", "M");
        params.putSingle("Namespace", "NS");
        params.putSingle("EvaluationPeriods", "3");

        handler.handle("PutMetricAlarm", params, REGION);

        ArgumentCaptor<MetricAlarm> captor = ArgumentCaptor.forClass(MetricAlarm.class);
        verify(metricsService).putMetricAlarm(captor.capture(), anyString(), any(CloudWatchMetricsService.AlarmEvaluation.class));
        assertEquals(3, captor.getValue().getEvaluationPeriods());
        assertNull(captor.getValue().getDatapointsToAlarm());
    }

    @Test
    void putMetricAlarmKeepsAnExplicitDatapointsToAlarm() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("AlarmName", "TestAlarm");
        params.putSingle("MetricName", "M");
        params.putSingle("Namespace", "NS");
        params.putSingle("EvaluationPeriods", "3");
        params.putSingle("DatapointsToAlarm", "2");

        handler.handle("PutMetricAlarm", params, REGION);

        ArgumentCaptor<MetricAlarm> captor = ArgumentCaptor.forClass(MetricAlarm.class);
        verify(metricsService).putMetricAlarm(captor.capture(), anyString(), any(CloudWatchMetricsService.AlarmEvaluation.class));
        assertEquals(2, captor.getValue().getDatapointsToAlarm());
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"abc, TestAlarm", "60.0, TestAlarm", "' ', TestAlarm", "abc, -"})
    void aValueThatIsNoIntegerIsAnInvalidParameterValue(String interval, String name) {
        MultivaluedMap<String, String> params = alarmParams(name, interval);

        AwsException refused = assertThrows(AwsException.class,
                () -> handler.handle("PutMetricAlarm", params, REGION));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        verify(metricsService, never()).putMetricAlarm(any(), anyString(), any(CloudWatchMetricsService.AlarmEvaluation.class));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"-, -", "'', -", "60, 60", "' 60 ', 60",
            "99999999999999999999, 99999999999999999999"})
    void anIntegerReachesTheServiceAndAnEmptyValueIsNone(String interval, String expected) {
        handler.handle("PutMetricAlarm", alarmParams("TestAlarm", interval), REGION);

        ArgumentCaptor<CloudWatchMetricsService.AlarmEvaluation> evaluation =
                ArgumentCaptor.forClass(CloudWatchMetricsService.AlarmEvaluation.class);
        verify(metricsService).putMetricAlarm(any(MetricAlarm.class), eq(REGION), evaluation.capture());
        assertEquals(expected == null ? null : new BigInteger(expected), evaluation.getValue().interval());
        assertEquals(Set.of("MetricName", "Namespace"), evaluation.getValue().members());
    }

    private static MultivaluedMap<String, String> alarmParams(String name, String interval) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        if (name != null) {
            params.putSingle("AlarmName", name);
        }
        params.putSingle("MetricName", "M");
        params.putSingle("Namespace", "NS");
        if (interval != null) {
            params.putSingle("EvaluationInterval", interval);
        }
        return params;
    }

    // The JSON handler forwards the Unit filter now; this pins the Query path to the same
    // contract so the two protocols cannot drift apart again.
    @Test
    void getMetricStatisticsForwardsTheUnitFilterToTheService() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "NS");
        params.putSingle("MetricName", "M");
        params.putSingle("Period", "60");
        params.putSingle("Statistics.member.1", "Sum");
        params.putSingle("Unit", "Count");

        when(metricsService.getMetricStatistics(any(), any(), any(), any(), any(),
                anyInt(), any(), any(), any())).thenReturn(List.of());

        handler.handle("GetMetricStatistics", params, REGION);

        ArgumentCaptor<String> unitCaptor = ArgumentCaptor.forClass(String.class);
        verify(metricsService).getMetricStatistics(any(), any(), any(), any(), any(),
                anyInt(), any(), unitCaptor.capture(), any());
        assertEquals("Count", unitCaptor.getValue());
    }

    // The Query serialization of EntityMetricData nests each datum two lists deep;
    // floci-io/floci#6066 is the JSON-side report of the same dropped datums.
    @Test
    void putMetricDataStoresTopLevelAndEntityMetricDataUnderTheRequestNamespace() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "CWAgent");
        params.putSingle("MetricData.member.1.MetricName", "TopLevel");
        params.putSingle("MetricData.member.1.Value", "1");
        params.putSingle("EntityMetricData.member.1.Entity.KeyAttributes.entry.1.key", "Type");
        params.putSingle("EntityMetricData.member.1.Entity.KeyAttributes.entry.1.value", "AWS::Resource");
        params.putSingle("EntityMetricData.member.1.MetricData.member.1.MetricName", "mem_used_percent");
        params.putSingle("EntityMetricData.member.1.MetricData.member.1.Value", "6.5");
        params.putSingle("EntityMetricData.member.1.MetricData.member.1.Unit", "Percent");
        params.putSingle("EntityMetricData.member.1.MetricData.member.1.Dimensions.member.1.Name", "host");
        params.putSingle("EntityMetricData.member.1.MetricData.member.1.Dimensions.member.1.Value", "h1");
        params.putSingle("EntityMetricData.member.2.MetricData.member.1.MetricName", "disk_used_percent");
        params.putSingle("EntityMetricData.member.2.MetricData.member.1.Value", "0.75");
        params.putSingle("StrictEntityValidation", "false");

        handler.handle("PutMetricData", params, REGION);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> captor = ArgumentCaptor.forClass(List.class);
        verify(metricsService).putMetricData(eq("CWAgent"), captor.capture(), eq(REGION));
        List<MetricDatum> datums = captor.getValue();
        assertEquals(List.of("TopLevel", "mem_used_percent", "disk_used_percent"),
                datums.stream().map(MetricDatum::getMetricName).toList());
        MetricDatum entityDatum = datums.get(1);
        assertEquals(6.5, entityDatum.getValue());
        assertEquals("Percent", entityDatum.getUnit());
        assertEquals("host", entityDatum.getDimensions().get(0).name());
        assertEquals("h1", entityDatum.getDimensions().get(0).value());
    }

    @Test
    void putMetricDataRejectsAMemberWithoutMetricNameBeforeStoringAnything() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "NS");
        params.putSingle("MetricData.member.1.Value", "1");
        params.putSingle("MetricData.member.2.MetricName", "Valid");
        params.putSingle("MetricData.member.2.Value", "2");

        AwsException e = assertThrows(AwsException.class,
                () -> handler.handle("PutMetricData", params, REGION));
        assertEquals("MissingParameter", e.getErrorCode());
        assertEquals("MissingRequiredParameterException", e.jsonType());
        assertEquals(400, e.getHttpStatus());
        assertEquals("The parameter MetricData.member.1.MetricName is required.", e.getMessage());
        verify(metricsService, never()).putMetricData(any(), any(), any());
    }

    @Test
    void putMetricDataRejectsANestedMemberWithoutMetricNameBeforeStoringAnything() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "NS");
        params.putSingle("StrictEntityValidation", "false");
        params.putSingle("MetricData.member.1.MetricName", "TopLevel");
        params.putSingle("MetricData.member.1.Value", "1");
        params.putSingle("EntityMetricData.member.1.MetricData.member.1.Unit", "Percent");
        params.putSingle("EntityMetricData.member.1.MetricData.member.2.MetricName", "Valid");

        AwsException e = assertThrows(AwsException.class,
                () -> handler.handle("PutMetricData", params, REGION));
        assertEquals("The parameter EntityMetricData.member.1.MetricData.member.1.MetricName is required.",
                e.getMessage());
        verify(metricsService, never()).putMetricData(any(), any(), any());
    }

    private AwsException putMetricDataRefusal(MultivaluedMap<String, String> params) {
        AwsException error = assertThrows(AwsException.class,
                () -> handler.handle("PutMetricData", params, REGION));
        verify(metricsService, never()).putMetricData(any(), any(), any());
        return error;
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "MetricData", "EntityMetricData"})
    void putMetricDataWithNoDatumIsRefusedBeforeTheNamespaceCheck(String emptyKey) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        if (!emptyKey.isEmpty()) {
            params.putSingle(emptyKey, "");
        }

        AwsException error = putMetricDataRefusal(params);

        assertEquals("MissingParameter", error.getErrorCode());
        assertEquals("MissingRequiredParameterException", error.jsonType());
        assertEquals("At least one MetricDatum object must be present in the request.", error.getMessage());
    }

    @Test
    void putMetricDataWithOnlyANamespaceIsRefused() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "NS");

        AwsException error = putMetricDataRefusal(params);

        assertEquals("At least one MetricDatum object must be present in the request.", error.getMessage());
    }

    @Test
    void anEmptyEntityMetricDataListWinsOverABadDatumAndTheOtherChecks() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("EntityMetricData.member.1.MetricData.member.1.Value", "1");
        params.putSingle("EntityMetricData.member.2.MetricData", "");

        AwsException error = putMetricDataRefusal(params);

        assertEquals("MissingParameter", error.getErrorCode());
        assertEquals("MissingRequiredParameterException", error.jsonType());
        assertEquals("The parameter EntityMetricData.member.2.MetricData is required.", error.getMessage());
    }

    @Test
    void entityMetricDataWithoutStrictEntityValidationIsRefusedBeforeTheNamespaceCheck() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("EntityMetricData.member.1.MetricData.member.1.Value", "1");

        AwsException error = putMetricDataRefusal(params);

        assertEquals("InvalidParameterCombination", error.getErrorCode());
        assertEquals("InvalidParameterCombinationException", error.jsonType());
        assertEquals("Field StrictEntityValidation is required when setting EntityMetricData",
                error.getMessage());
    }

    @Test
    void aDatumWithoutNamespaceIsRefusedBeforeTheDatumWalk() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("MetricData.member.1.Value", "1");

        AwsException error = putMetricDataRefusal(params);

        assertEquals("MissingParameter", error.getErrorCode());
        assertEquals("The parameter Namespace is required.", error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"MetricData", "EntityMetricData.member.1.MetricData"})
    void aDatumWithValueAndStatisticValuesIsRefused(String list) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        String prefix = list + ".member.1.";
        params.putSingle("Namespace", "NS");
        params.putSingle("StrictEntityValidation", "false");
        params.putSingle(prefix + "MetricName", "Both");
        params.putSingle(prefix + "Value", "7");
        params.putSingle(prefix + "StatisticValues.SampleCount", "2");
        params.putSingle(prefix + "StatisticValues.Sum", "6");
        params.putSingle(prefix + "StatisticValues.Minimum", "2");
        params.putSingle(prefix + "StatisticValues.Maximum", "4");

        AwsException error = putMetricDataRefusal(params);

        assertEquals("InvalidParameterCombination", error.getErrorCode());
        assertEquals("InvalidParameterCombinationException", error.jsonType());
        assertEquals("The parameters " + list + ".member.1.Value and " + list
                + ".member.1.StatisticValues are mutually exclusive and you have specified both.",
                error.getMessage());
    }

    @Test
    void aTopLevelDatumAtAHigherIndexLeavesMemberOneEmpty() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "NS");
        params.putSingle("MetricData.member.3.Value", "1");

        AwsException error = putMetricDataRefusal(params);

        assertEquals("The parameter MetricData.member.1.MetricName is required.", error.getMessage());
    }

    @Test
    void anEntityDatumAtAHigherIndexLeavesItsMemberOneEmpty() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "NS");
        params.putSingle("StrictEntityValidation", "false");
        params.putSingle("EntityMetricData.member.1.MetricData.member.2.Value", "1");

        AwsException error = putMetricDataRefusal(params);

        assertEquals("The parameter EntityMetricData.member.1.MetricData.member.1.MetricName is required.",
                error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"EntityMetricData.member.2.MetricData.member.1.Value", "EntityMetricData.member.2.MetricData"})
    void anEntityEntryAtAHigherIndexLeavesEntryOneEmpty(String key) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "NS");
        params.putSingle("StrictEntityValidation", "false");
        params.putSingle(key, key.endsWith("Value") ? "1" : "");

        AwsException error = putMetricDataRefusal(params);

        assertEquals("MissingParameter", error.getErrorCode());
        assertEquals("The parameter EntityMetricData.member.1.MetricData is required.", error.getMessage());
    }

    @Test
    void anEmptyNamespaceIsMissing() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "");
        params.putSingle("MetricData.member.1.Value", "1");

        AwsException error = putMetricDataRefusal(params);

        assertEquals("The parameter Namespace is required.", error.getMessage());
    }

    @Test
    void putMetricDataRejectsAnEmptyMetricNameButAcceptsWhitespace() {
        MultivaluedMap<String, String> empty = new MultivaluedHashMap<>();
        empty.putSingle("Namespace", "NS");
        empty.putSingle("MetricData.member.1.MetricName", "");
        empty.putSingle("MetricData.member.1.Value", "1");

        AwsException e = assertThrows(AwsException.class,
                () -> handler.handle("PutMetricData", empty, REGION));
        assertEquals("The parameter MetricData.member.1.MetricName is required.", e.getMessage());
        verify(metricsService, never()).putMetricData(any(), any(), any());

        MultivaluedMap<String, String> whitespace = new MultivaluedHashMap<>();
        whitespace.putSingle("Namespace", "NS");
        whitespace.putSingle("MetricData.member.1.MetricName", " ");
        whitespace.putSingle("MetricData.member.1.Value", "1");

        handler.handle("PutMetricData", whitespace, REGION);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> captor = ArgumentCaptor.forClass(List.class);
        verify(metricsService).putMetricData(eq("NS"), captor.capture(), eq(REGION));
        assertEquals(List.of(" "), captor.getValue().stream().map(MetricDatum::getMetricName).toList());
    }

    @Test
    void aListIsReadPastAGapInItsIndexes() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("AlarmNames.member.1", "first");
        params.putSingle("AlarmNames.member.3", "third");

        handler.handle("DeleteAlarms", params, REGION);

        verify(metricsService).deleteAlarms(List.of("first", "third"), REGION);
    }

    @Test
    void aDatumsDimensionsAreReadPastAGapInTheirIndexes() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Namespace", "NS");
        params.putSingle("MetricData.member.1.MetricName", "M");
        params.putSingle("MetricData.member.1.Value", "1");
        params.putSingle("MetricData.member.1.Dimensions.member.1.Name", "Queue");
        params.putSingle("MetricData.member.1.Dimensions.member.1.Value", "orders");
        params.putSingle("MetricData.member.1.Dimensions.member.3.Name", "Stage");
        params.putSingle("MetricData.member.1.Dimensions.member.3.Value", "prod");

        handler.handle("PutMetricData", params, REGION);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MetricDatum>> captor = ArgumentCaptor.forClass(List.class);
        verify(metricsService).putMetricData(eq("NS"), captor.capture(), eq(REGION));
        assertEquals(List.of(new Dimension("Queue", "orders"), new Dimension("Stage", "prod")),
                captor.getValue().getFirst().getDimensions());
    }

    @Test
    void getMetricDataReadsEveryQueryAndItsDimensionsPastAGapInTheirIndexes() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("StartTime", "2026-12-04T10:00:00Z");
        params.putSingle("EndTime", "2026-12-04T11:00:00Z");
        params.putSingle("MetricDataQueries.member.1.Id", "q1");
        params.putSingle("MetricDataQueries.member.1.MetricStat.Metric.Namespace", "NS");
        params.putSingle("MetricDataQueries.member.1.MetricStat.Metric.MetricName", "M");
        params.putSingle("MetricDataQueries.member.1.MetricStat.Metric.Dimensions.member.2.Name", "Queue");
        params.putSingle("MetricDataQueries.member.1.MetricStat.Metric.Dimensions.member.2.Value", "orders");
        params.putSingle("MetricDataQueries.member.1.MetricStat.Period", "60");
        params.putSingle("MetricDataQueries.member.1.MetricStat.Stat", "Sum");
        params.putSingle("MetricDataQueries.member.3.Id", "q3");
        params.putSingle("MetricDataQueries.member.3.Expression", "q1 * 2");
        when(metricsService.getMetricData(any(), any(), any(), isNull(), isNull(), isNull(), eq(REGION)))
                .thenReturn(new PaginatedResult<>(List.of(), null));

        handler.handle("GetMetricData", params, REGION);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<CloudWatchMetricsService.MetricDataQuery>> captor = ArgumentCaptor.forClass(List.class);
        verify(metricsService).getMetricData(captor.capture(), any(), any(), isNull(), isNull(), isNull(),
                eq(REGION));
        assertEquals(List.of("q1", "q3"),
                captor.getValue().stream().map(CloudWatchMetricsService.MetricDataQuery::id).toList());
        assertEquals(List.of(new Dimension("Queue", "orders")),
                captor.getValue().getFirst().metricStat().dimensions());
    }

    @Test
    void anAlarmsMetricsActionsAndTagsAreReadPastAGapInTheirIndexes() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("AlarmName", "gapped");
        params.putSingle("EvaluationPeriods", "1");
        params.putSingle("Threshold", "1");
        params.putSingle("ComparisonOperator", "GreaterThanThreshold");
        params.putSingle("Metrics.member.2.Id", "m1");
        params.putSingle("Metrics.member.2.MetricStat.Metric.Namespace", "NS");
        params.putSingle("Metrics.member.2.MetricStat.Metric.MetricName", "M");
        params.putSingle("Metrics.member.2.MetricStat.Metric.Dimensions.member.2.Name", "Queue");
        params.putSingle("Metrics.member.2.MetricStat.Metric.Dimensions.member.2.Value", "orders");
        params.putSingle("Metrics.member.2.MetricStat.Period", "60");
        params.putSingle("Metrics.member.2.MetricStat.Stat", "Sum");
        params.putSingle("Metrics.member.2.ReturnData", "false");
        params.putSingle("Metrics.member.5.Id", "e1");
        params.putSingle("Metrics.member.5.Expression", "m1 * 2");
        params.putSingle("AlarmActions.member.2", "arn:aws:sns:us-east-1:000000000000:alerts");
        params.putSingle("Tags.member.3.Key", "team");
        params.putSingle("Tags.member.3.Value", "platform");

        handler.handle("PutMetricAlarm", params, REGION);

        ArgumentCaptor<MetricAlarm> captor = ArgumentCaptor.forClass(MetricAlarm.class);
        verify(metricsService).putMetricAlarm(captor.capture(), eq(REGION),
                any(CloudWatchMetricsService.AlarmEvaluation.class));
        MetricAlarm alarm = captor.getValue();
        assertEquals(List.of("m1", "e1"), alarm.getMetrics().stream().map(AlarmMetricDataQuery::id).toList());
        assertEquals(List.of(new AlarmMetricDataQuery.MetricDimension("Queue", "orders")),
                alarm.getMetrics().getFirst().metricStat().metric().dimensions());
        assertEquals(List.of("arn:aws:sns:us-east-1:000000000000:alerts"), alarm.getAlarmActions());
        assertEquals(Map.of("team", "platform"), alarm.getTags());
    }

    @Test
    void aMetricStreamsFiltersAndStatisticsConfigurationsAreReadPastAGapInTheirIndexes() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Name", "gapped");
        params.putSingle("FirehoseArn", "arn:aws:firehose:us-east-1:000000000000:deliverystream/s");
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/r");
        params.putSingle("OutputFormat", "json");
        params.putSingle("IncludeFilters.member.3.Namespace", "B");
        params.putSingle("IncludeFilters.member.1.Namespace", "A");
        params.putSingle("IncludeFilters.member.1.MetricNames.member.4", "m4");
        params.putSingle("IncludeFilters.member.1.MetricNames.member.1", "m1");
        params.putSingle("ExcludeFilters.member.2.Namespace", "C");
        params.putSingle("ExcludeFilters.member.2.MetricNames.member.3", "x");
        params.putSingle("StatisticsConfigurations.member.4.IncludeMetrics.member.5.Namespace", "B");
        params.putSingle("StatisticsConfigurations.member.4.IncludeMetrics.member.5.MetricName", "m2");
        params.putSingle("StatisticsConfigurations.member.4.IncludeMetrics.member.2.Namespace", "A");
        params.putSingle("StatisticsConfigurations.member.4.IncludeMetrics.member.2.MetricName", "m1");
        params.putSingle("StatisticsConfigurations.member.4.AdditionalStatistics.member.3", "p99");
        params.putSingle("StatisticsConfigurations.member.4.AdditionalStatistics.member.1", "p50");
        params.putSingle("StatisticsConfigurations.member.2.IncludeMetrics.member.3.Namespace", "C");
        params.putSingle("StatisticsConfigurations.member.2.IncludeMetrics.member.3.MetricName", "m3");
        params.putSingle("StatisticsConfigurations.member.2.AdditionalStatistics.member.2", "tm90");
        MetricStream stored = new MetricStream();
        stored.setArn("arn:aws:cloudwatch:us-east-1:000000000000:metric-stream/gapped");
        when(metricStreamsService.putMetricStream(any(MetricStream.class), eq(REGION))).thenReturn(stored);

        handler.handle("PutMetricStream", params, REGION);

        ArgumentCaptor<MetricStream> captor = ArgumentCaptor.forClass(MetricStream.class);
        verify(metricStreamsService).putMetricStream(captor.capture(), eq(REGION));
        MetricStream stream = captor.getValue();
        assertEquals(List.of("A", "B"),
                stream.getIncludeFilters().stream().map(MetricStreamFilter::getNamespace).toList());
        assertEquals(List.of("m1", "m4"), stream.getIncludeFilters().getFirst().getMetricNames());
        assertEquals(List.of("C"), stream.getExcludeFilters().stream().map(MetricStreamFilter::getNamespace).toList());
        assertEquals(List.of("x"), stream.getExcludeFilters().getFirst().getMetricNames());
        List<MetricStreamStatisticsConfiguration> configurations = stream.getStatisticsConfigurations();
        assertEquals(List.of(List.of(new IncludeMetric("C", "m3")),
                        List.of(new IncludeMetric("A", "m1"), new IncludeMetric("B", "m2"))),
                configurations.stream().map(MetricStreamStatisticsConfiguration::getIncludeMetrics).toList());
        assertEquals(List.of(List.of("tm90"), List.of("p50", "p99")),
                configurations.stream().map(MetricStreamStatisticsConfiguration::getAdditionalStatistics).toList());
    }

    @Test
    void describeAlarmsReturnsEmptyCompositeAndLogAlarmCollections() {
        when(metricsService.describeAlarms(any(CloudWatchMetricsService.AlarmFilter.class), isNull(), isNull(),
                eq(REGION))).thenReturn(new CloudWatchMetricsService.DescribedAlarms(List.of(), List.of(), null));

        String xml = (String) handler.handle("DescribeAlarms", new MultivaluedHashMap<>(), REGION).getEntity();

        assertTrue(xml.contains("<MetricAlarms></MetricAlarms>"), xml);
        assertTrue(xml.contains("<CompositeAlarms></CompositeAlarms>"), xml);
        assertTrue(xml.contains("<LogAlarms></LogAlarms>"), xml);
    }
}
