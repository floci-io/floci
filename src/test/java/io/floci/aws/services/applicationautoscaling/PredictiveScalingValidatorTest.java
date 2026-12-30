package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PredictiveScalingValidatorTest {

    private static final String PAIR =
            "'TargetValue': 40, 'PredefinedMetricPairSpecification': {'PredefinedMetricType': 'ECSServiceCPUUtilization'}";
    private static final String SCALING =
            "'PredefinedScalingMetricSpecification': {'PredefinedMetricType': 'ECSServiceAverageCPUUtilization'}";
    private static final String STAT =
            "'MetricStat': {'Metric': {'MetricName': 'm', 'Namespace': 'n'}, 'Stat': 'Sum'}";

    private final ObjectMapper mapper = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(strings = {
            "{'MetricSpecifications': [{" + PAIR + "}]}",
            // The user guide's own example gives the whole hour.
            "{'MetricSpecifications': [{" + PAIR + "}], 'SchedulingBufferTime': 3600, 'Mode': 'ForecastOnly'}",
            "{'MetricSpecifications': [{" + PAIR + "}], 'MaxCapacityBreachBehavior': 'IncreaseMaxCapacity',"
                    + " 'MaxCapacityBuffer': 0}",
            "{'MetricSpecifications': [{'TargetValue': 1, " + SCALING + ", 'CustomizedLoadMetricSpecification':"
                    + " {'MetricDataQueries': [{'Id': 'load', " + STAT + ", 'ReturnData': false},"
                    + " {'Id': 'sum', 'Expression': 'SUM(load)'}]}}]}",
            // The user guide's blue/green example gives the load and the scaling metric a query of the same ID.
            "{'MetricSpecifications': [{'TargetValue': 25, 'CustomizedScalingMetricSpecification':"
                    + " {'MetricDataQueries': [{'Id': 'load_sum', " + STAT + "}]}, 'CustomizedLoadMetricSpecification':"
                    + " {'MetricDataQueries': [{'Id': 'load_sum', " + STAT + "}]}}]}"})
    void acceptsWhatTheReferenceDescribes(String config) {
        assertDoesNotThrow(() -> validate(config));
    }

    @Test
    void answersEveryModelViolationTogether() {
        AwsException e = refused("{'MetricSpecifications': [{'PredefinedMetricPairSpecification': {}}],"
                + " 'Mode': 'Always', 'SchedulingBufferTime': 3601, 'MaxCapacityBuffer': 101}");

        assertThat(e.getMessage(), containsString("5 validation errors detected"));
        assertThat(e.getMessage(), containsString(
                "'predictiveScalingPolicyConfiguration.metricSpecifications.1.member.targetValue'"));
        assertThat(e.getMessage(), containsString("[ForecastOnly, ForecastAndScale]"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "{}|metricSpecifications",
            "{'MetricSpecifications': []}|exactly one metric specification",
            "{'MetricSpecifications': [{" + PAIR + "}, {" + PAIR + "}]}|exactly one metric specification",
            "{'MetricSpecifications': [{'TargetValue': 0}]}|greater than 0",
            "{'MetricSpecifications': [{'TargetValue': 1}]}|either a metric pair",
            "{'MetricSpecifications': [{'TargetValue': 1, " + SCALING + "}]}|either a metric pair",
            "{'MetricSpecifications': [{" + PAIR + ", " + SCALING + "}]}|either a metric pair",
            "{'MetricSpecifications': [{'TargetValue': 1, 'PredefinedMetricPairSpecification':"
                    + " {'PredefinedMetricType': 'ASGCPUUtilization'}}]}|ASGCPUUtilization",
            "{'MetricSpecifications': [{" + PAIR + "}], 'MaxCapacityBuffer': 10}|can only be used",
            "{'MetricSpecifications': [{" + PAIR + "}], 'MaxCapacityBreachBehavior': 'IncreaseMaxCapacity'}|is required",
            "{'MetricSpecifications': [{'TargetValue': 1, " + SCALING + ", 'CustomizedLoadMetricSpecification':"
                    + " {'MetricDataQueries': []}}]}|at least one metric data query",
            "{'MetricSpecifications': [{'TargetValue': 1, " + SCALING + ", 'CustomizedLoadMetricSpecification':"
                    + " {'MetricDataQueries': [{'Id': 'Load', " + STAT + "}]}}]}|lowercase letter",
            "{'MetricSpecifications': [{'TargetValue': 1, " + SCALING + ", 'CustomizedLoadMetricSpecification':"
                    + " {'MetricDataQueries': [{'Id': 'a', " + STAT + "}, {'Id': 'a', " + STAT + "}]}}]}|more than once",
            "{'MetricSpecifications': [{'TargetValue': 1, " + SCALING + ", 'CustomizedLoadMetricSpecification':"
                    + " {'MetricDataQueries': [{'Id': 'a', " + STAT + "}, {'Id': 'b', " + STAT + "}]}}]}|ReturnData",
            "{'MetricSpecifications': [{'TargetValue': 1, " + SCALING + ", 'CustomizedLoadMetricSpecification':"
                    + " {'MetricDataQueries': [{'Id': 'a', " + STAT + ", 'ReturnData': false}]}}]}|ReturnData",
            "{'MetricSpecifications': [{'TargetValue': 1, " + SCALING + ", 'CustomizedLoadMetricSpecification':"
                    + " {'MetricDataQueries': [{'Id': 'a'}]}}]}|either Expression or MetricStat"})
    void refusesWhatTheReferenceRulesOut(String config, String message) {
        assertThat(refused(config).getMessage(), containsString(message));
    }

    private AwsException refused(String config) {
        AwsException e = assertThrows(AwsException.class, () -> validate(config));
        assertEquals("ValidationException", e.getErrorCode());
        return e;
    }

    private void validate(String config) {
        PredictiveScalingValidator.validate(true, ScalingConfigurationParser.parsePredictiveScaling(
                mapper.readTree(config.replace('\'', '"')), mapper),
                PredictiveScalingValidator.Api.APPLICATION_AUTO_SCALING);
    }
}
