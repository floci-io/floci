package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmContributor;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.sns.SnsService;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/** Publishes SNS actions once per state transition, independently of scaling action retries. */
@ApplicationScoped
public class AlarmSnsNotifier {

    private static final Logger LOG = Logger.getLogger(AlarmSnsNotifier.class);
    static final DateTimeFormatter TIMESTAMP_FORMAT = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.ROOT).withZone(ZoneOffset.UTC);
    private final SnsService snsService;
    private final ObjectMapper objectMapper;

    public AlarmSnsNotifier(SnsService snsService, ObjectMapper objectMapper) {
        this.snsService = snsService;
        this.objectMapper = objectMapper;
    }

    record Notification(String topicArn, String message, String subject, String region) {}

    List<Notification> prepareTransition(MetricAlarm alarm, String oldState) {
        if (!alarm.isActionsEnabled() || alarm.getStateValue().equals(oldState)) {
            return List.of();
        }
        return notifications(alarm, alarm.getStateValue(), () -> message(alarm, oldState));
    }

    /**
     * The notifications of a PromQL alarm's contributor that changed state from {@code oldState}: the guide's alarm
     * actions page says a PromQL alarm notifies at contributor level, with no state reason or state reason data, and
     * its sample carries the contributor's id and attributes after the old state.
     */
    List<Notification> prepareContributorTransition(MetricAlarm alarm, AlarmContributor contributor, String oldState) {
        if (!alarm.isActionsEnabled()) {
            return List.of();
        }
        return notifications(alarm, contributor.state(), () -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            AwsArnUtils.Arn arn = header(payload, alarm, contributor.state());
            payload.put("StateChangeTime", TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(contributor.transitionedAt())));
            footer(payload, alarm, arn, oldState);
            payload.put("AlarmContributorId", contributor.id());
            payload.put("AlarmContributorAttributes", contributor.attributes());
            actions(payload, alarm);
            return objectMapper.writeValueAsString(payload);
        });
    }

    /** One notification of {@code message} to each SNS topic among the actions of {@code state}. */
    private List<Notification> notifications(MetricAlarm alarm, String state, Supplier<String> message) {
        List<String> actions = switch (state) {
            case "ALARM" -> alarm.getAlarmActions();
            case "OK" -> alarm.getOkActions();
            case "INSUFFICIENT_DATA" -> alarm.getInsufficientDataActions();
            default -> List.of();
        };
        if (actions == null) {
            return List.of();
        }
        List<Notification> notifications = new ArrayList<>();
        for (String action : actions) {
            if (!AwsArnUtils.isArnFor(action, "sns")) {
                continue;
            }
            try {
                AwsArnUtils.Arn topic = AwsArnUtils.parse(action);
                String subject = state + ": \"" + alarm.getAlarmName() + "\"";
                if (subject.length() > 100) {
                    subject = subject.substring(0, 100);
                }
                notifications.add(new Notification(action, message.get(), subject, topic.region()));
            } catch (Exception e) {
                LOG.warnv(e, "Unable to publish alarm {0} state {1} to SNS action {2}",
                        alarm.getAlarmName(), state, action);
            }
        }
        return notifications;
    }

    void publish(List<Notification> notifications) {
        for (Notification notification : notifications) {
            try {
                snsService.publish(notification.topicArn(), null, notification.message(),
                        notification.subject(), notification.region());
            } catch (Exception error) {
                LOG.warnv(error, "Unable to publish alarm transition {0} to SNS action {1}",
                        notification.subject(), notification.topicArn());
            }
        }
    }

    private String message(MetricAlarm alarm, String oldState) {
        Map<String, Object> payload = new LinkedHashMap<>();
        AwsArnUtils.Arn arn = header(payload, alarm, alarm.getStateValue());
        payload.put("NewStateReason", alarm.getStateReason());
        payload.put("StateChangeTime", timestamp(alarm.getStateUpdatedTimestamp()));
        footer(payload, alarm, arn, oldState);
        actions(payload, alarm);
        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("MetricName", alarm.getMetricName());
        trigger.put("Namespace", alarm.getNamespace());
        if (alarm.getStatistic() == null && alarm.getExtendedStatistic() != null) {
            trigger.put("StatisticType", "ExtendedStatistic");
            trigger.put("ExtendedStatistic", alarm.getExtendedStatistic());
        } else {
            trigger.put("StatisticType", "Statistic");
            trigger.put("Statistic", alarm.getStatistic() != null
                    ? alarm.getStatistic().toUpperCase(Locale.ROOT) : null);
        }
        trigger.put("Unit", alarm.getUnit());
        trigger.put("Dimensions", alarm.getDimensions());
        trigger.put("Period", alarm.getPeriod());
        trigger.put("EvaluationPeriods", alarm.getEvaluationPeriods());
        if (alarm.getDatapointsToAlarm() != null) {
            trigger.put("DatapointsToAlarm", alarm.getDatapointsToAlarm());
        }
        trigger.put("ComparisonOperator", alarm.getComparisonOperator());
        trigger.put("Threshold", alarm.getThreshold());
        trigger.put("TreatMissingData", alarm.getTreatMissingData());
        trigger.put("EvaluateLowSampleCountPercentile", alarm.getEvaluateLowSampleCountPercentile() != null
                ? alarm.getEvaluateLowSampleCountPercentile() : "");
        payload.put("Trigger", trigger);
        return objectMapper.writeValueAsString(payload);
    }

    /** The members every notification opens with, up to the new state; the alarm's ARN, parsed. */
    private static AwsArnUtils.Arn header(Map<String, Object> payload, MetricAlarm alarm, String state) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(alarm.getAlarmArn());
        payload.put("AlarmName", alarm.getAlarmName());
        payload.put("AlarmDescription", alarm.getAlarmDescription());
        payload.put("AWSAccountId", arn.accountId());
        payload.put("AlarmConfigurationUpdatedTimestamp", TIMESTAMP_FORMAT.format(
                Instant.ofEpochSecond(alarm.getAlarmConfigurationUpdatedTimestamp())));
        payload.put("NewStateValue", state);
        return arn;
    }

    /** The region's name, the alarm's ARN and the old state, which follow the state change time. */
    private static void footer(Map<String, Object> payload, MetricAlarm alarm, AwsArnUtils.Arn arn, String oldState) {
        String regionName = AwsPartitions.forRegion(arn.region()).stream()
                .flatMap(partition -> partition.regions().stream())
                .filter(region -> region.id().equals(arn.region()))
                .map(AwsPartition.Region::description).findFirst().orElse(arn.region());
        payload.put("Region", regionName);
        payload.put("AlarmArn", alarm.getAlarmArn());
        payload.put("OldStateValue", oldState);
    }

    private static void actions(Map<String, Object> payload, MetricAlarm alarm) {
        payload.put("OKActions", alarm.getOkActions());
        payload.put("AlarmActions", alarm.getAlarmActions());
        payload.put("InsufficientDataActions", alarm.getInsufficientDataActions());
    }

    private String timestamp(long epochSeconds) {
        return TIMESTAMP_FORMAT.format(Instant.ofEpochSecond(epochSeconds));
    }
}
