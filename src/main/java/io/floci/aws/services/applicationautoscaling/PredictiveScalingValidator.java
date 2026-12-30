package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.CustomizedMetric;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.Metric;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.MetricDataQuery;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.MetricDimension;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.MetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.MetricStat;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration.PredefinedMetric;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Checks a predictive scaling configuration: first the constraints its API model declares, answered together, then
 * the rules the API reference states in prose. AWS does not publish the messages of the second group.
 */
public final class PredictiveScalingValidator {

    private static final String INCREASE_MAX_CAPACITY = "IncreaseMaxCapacity";
    private static final List<String> MODES = List.of("ForecastOnly", "ForecastAndScale");
    private static final List<String> BREACH_BEHAVIORS = List.of("HonorMaxCapacity", INCREASE_MAX_CAPACITY);
    private static final Set<String> ECS_METRICS = Set.of(
            "ECSServiceAverageCPUUtilization", "ECSServiceAverageMemoryUtilization",
            "ECSServiceCPUUtilization", "ECSServiceMemoryUtilization",
            "ECSServiceTotalCPUUtilization", "ECSServiceTotalMemoryUtilization",
            "ALBRequestCount", "ALBRequestCountPerTarget", "TotalALBRequestCount");
    private static final Pattern QUERY_ID = Pattern.compile("[a-z][A-Za-z0-9_]*");

    /**
     * The API a configuration is sent to: what it calls the configuration and its refusals, and the metric types it
     * takes for a pair, a scaling metric and a load metric. The model of Application Auto Scaling does not tell which
     * type goes where.
     */
    public enum Api {
        APPLICATION_AUTO_SCALING("PredictiveScalingPolicyConfiguration", "ValidationException",
                PredictiveScalingValidator.ECS_METRICS, PredictiveScalingValidator.ECS_METRICS,
                PredictiveScalingValidator.ECS_METRICS),
        EC2_AUTO_SCALING("PredictiveScalingConfiguration", "ValidationError",
                Set.of("ASGCPUUtilization", "ASGNetworkIn", "ASGNetworkOut", "ALBRequestCount"),
                Set.of("ASGAverageCPUUtilization", "ASGAverageNetworkIn", "ASGAverageNetworkOut",
                        "ALBRequestCountPerTarget"),
                Set.of("ASGTotalCPUUtilization", "ASGTotalNetworkIn", "ASGTotalNetworkOut",
                        "ALBTargetGroupRequestCount"));

        private final String configuration;
        private final String root;
        private final String errorCode;
        private final Set<String> pairs;
        private final Set<String> scalingMetrics;
        private final Set<String> loadMetrics;

        Api(String configuration, String errorCode, Set<String> pairs, Set<String> scalingMetrics,
            Set<String> loadMetrics) {
            this.configuration = configuration;
            this.root = Character.toLowerCase(configuration.charAt(0)) + configuration.substring(1);
            this.errorCode = errorCode;
            this.pairs = pairs;
            this.scalingMetrics = scalingMetrics;
            this.loadMetrics = loadMetrics;
        }
    }

    private final Api api;
    private final List<String> violations = new ArrayList<>();

    private PredictiveScalingValidator(Api api) {
        this.api = api;
    }

    /** Checks the configuration of a policy that is a predictive one or not, null for none. */
    public static void validate(boolean predictive, PredictiveScalingConfiguration config, Api api) {
        PredictiveScalingValidator validator = new PredictiveScalingValidator(api);
        if (predictive != (config != null)) {
            throw validator.invalid(api.configuration + " must be specified for the PredictiveScaling policy type, "
                    + "and only for it.");
        }
        if (config == null) {
            return;
        }
        validator.checkModel(config);
        if (!validator.violations.isEmpty()) {
            throw validator.invalid(SmithyValidationErrors.message(validator.violations));
        }
        validator.checkRules(config);
    }

    private void checkModel(PredictiveScalingConfiguration config) {
        each(api.root + ".metricSpecifications", config.metricSpecifications(), true, this::checkSpecification);
        if (config.mode() != null && !MODES.contains(config.mode())) {
            add(SmithyValidationErrors.notInEnum(config.mode(), api.root + ".mode", MODES));
        }
        range(api.root + ".schedulingBufferTime", config.schedulingBufferTime(), 3600);
        String behavior = config.maxCapacityBreachBehavior();
        if (behavior != null && !BREACH_BEHAVIORS.contains(behavior)) {
            add(SmithyValidationErrors.notInEnum(behavior, api.root + ".maxCapacityBreachBehavior", BREACH_BEHAVIORS));
        }
        range(api.root + ".maxCapacityBuffer", config.maxCapacityBuffer(), 100);
    }

    private void checkSpecification(String path, MetricSpecification spec) {
        required(path + ".targetValue", spec.targetValue());
        checkPredefined(path + ".predefinedMetricPairSpecification", spec.predefinedMetricPairSpecification());
        checkPredefined(path + ".predefinedScalingMetricSpecification", spec.predefinedScalingMetricSpecification());
        checkPredefined(path + ".predefinedLoadMetricSpecification", spec.predefinedLoadMetricSpecification());
        checkCustomized(path + ".customizedScalingMetricSpecification", spec.customizedScalingMetricSpecification());
        checkCustomized(path + ".customizedLoadMetricSpecification", spec.customizedLoadMetricSpecification());
        checkCustomized(path + ".customizedCapacityMetricSpecification", spec.customizedCapacityMetricSpecification());
    }

    private void checkPredefined(String path, PredefinedMetric metric) {
        if (metric != null) {
            text(path + ".predefinedMetricType", metric.predefinedMetricType(), true, 128);
            text(path + ".resourceLabel", metric.resourceLabel(), false, 1023);
        }
    }

    private void checkCustomized(String path, CustomizedMetric metric) {
        if (metric != null) {
            each(path + ".metricDataQueries", metric.metricDataQueries(), true, this::checkQuery);
        }
    }

    private void checkQuery(String path, MetricDataQuery query) {
        text(path + ".id", query.id(), true, 255);
        text(path + ".expression", query.expression(), false, 2048);
        MetricStat stat = query.metricStat();
        if (stat == null) {
            return;
        }
        required(path + ".metricStat.metric", stat.metric());
        required(path + ".metricStat.stat", stat.stat());
        text(path + ".metricStat.unit", stat.unit(), false, 1023);
        Metric metric = stat.metric();
        if (metric != null) {
            each(path + ".metricStat.metric.dimensions", metric.dimensions(), false, this::checkDimension);
            text(path + ".metricStat.metric.metricName", metric.metricName(), false, 255);
            text(path + ".metricStat.metric.namespace", metric.namespace(), false, 255);
        }
    }

    private void checkDimension(String path, MetricDimension dimension) {
        text(path + ".name", dimension.name(), true, 255);
        text(path + ".value", dimension.value(), true, 1024);
    }

    private <T> void each(String path, List<T> members, boolean required, BiConsumer<String, T> check) {
        if (members == null) {
            if (required) {
                required(path, null);
            }
            return;
        }
        for (int i = 0; i < members.size(); i++) {
            String member = path + "." + (i + 1) + ".member";
            required(member, members.get(i));
            if (members.get(i) != null) {
                check.accept(member, members.get(i));
            }
        }
    }

    private void required(String path, Object value) {
        if (value == null) {
            add(SmithyValidationErrors.notNull(path));
        }
    }

    private void text(String path, String value, boolean required, int max) {
        if (value != null) {
            add(SmithyValidationErrors.lengthOutOfRange(path, value, 1, max));
        } else if (required) {
            required(path, null);
        }
    }

    private void range(String path, Integer value, int max) {
        if (value != null) {
            add(SmithyValidationErrors.outOfRange(path, value, 0, max));
        }
    }

    private void add(String violation) {
        if (violation != null) {
            violations.add(violation);
        }
    }

    private void checkRules(PredictiveScalingConfiguration config) {
        if (config.metricSpecifications().size() != 1) {
            throw invalid("A predictive scaling policy must have exactly one metric specification.");
        }
        MetricSpecification spec = config.metricSpecifications().getFirst();
        if (!(spec.targetValue() > 0)) {
            throw invalid("TargetValue must be greater than 0.");
        }
        checkMetrics(spec);
        boolean increases = INCREASE_MAX_CAPACITY.equals(config.maxCapacityBreachBehavior());
        if (increases && config.maxCapacityBuffer() == null) {
            throw invalid("MaxCapacityBuffer is required when MaxCapacityBreachBehavior is IncreaseMaxCapacity.");
        }
        if (!increases && config.maxCapacityBuffer() != null) {
            throw invalid("MaxCapacityBuffer can only be used when MaxCapacityBreachBehavior is IncreaseMaxCapacity.");
        }
    }

    private void checkMetrics(MetricSpecification spec) {
        long scaling = count(spec.predefinedScalingMetricSpecification(), spec.customizedScalingMetricSpecification());
        long load = count(spec.predefinedLoadMetricSpecification(), spec.customizedLoadMetricSpecification());
        boolean pair = spec.predefinedMetricPairSpecification() != null;
        if (pair ? scaling + load > 0 : scaling != 1 || load != 1) {
            throw invalid("You must specify either a metric pair, or one load metric and one scaling metric.");
        }
        checkType(spec.predefinedMetricPairSpecification(), api.pairs);
        checkType(spec.predefinedScalingMetricSpecification(), api.scalingMetrics);
        checkType(spec.predefinedLoadMetricSpecification(), api.loadMetrics);
        Stream.of(spec.customizedScalingMetricSpecification(), spec.customizedLoadMetricSpecification(),
                        spec.customizedCapacityMetricSpecification())
                .filter(Objects::nonNull)
                .forEach(metric -> checkQueries(metric.metricDataQueries()));
    }

    private void checkType(PredefinedMetric metric, Set<String> supported) {
        if (metric != null && !supported.contains(metric.predefinedMetricType())) {
            throw invalid("Unsupported predefined metric type for predictive scaling: "
                    + metric.predefinedMetricType());
        }
    }

    /** Checks the queries of one metric. AWS's own example gives a query of two metrics the same ID. */
    private void checkQueries(List<MetricDataQuery> queries) {
        if (queries.isEmpty()) {
            throw invalid("MetricDataQueries must have at least one metric data query.");
        }
        Set<String> ids = new HashSet<>();
        for (MetricDataQuery query : queries) {
            if (!QUERY_ID.matcher(query.id()).matches()) {
                throw invalid("The metric data query ID " + query.id() + " must start with a lowercase letter and "
                        + "have only letters, numbers and underscores.");
            }
            if (!ids.add(query.id())) {
                throw invalid("The metric data query ID " + query.id() + " is used more than once.");
            }
            if ((query.expression() == null) == (query.metricStat() == null)) {
                throw invalid("The metric data query " + query.id()
                        + " must have either Expression or MetricStat, but not both.");
            }
        }
        if (queries.stream().filter(query -> !Boolean.FALSE.equals(query.returnData())).count() != 1) {
            throw invalid("Exactly one metric data query of a metric must return data. "
                    + "ReturnData must be false for all the others.");
        }
    }

    private static long count(Object... specifications) {
        return Stream.of(specifications).filter(Objects::nonNull).count();
    }

    private AwsException invalid(String message) {
        return new AwsException(api.errorCode, message, 400);
    }
}
