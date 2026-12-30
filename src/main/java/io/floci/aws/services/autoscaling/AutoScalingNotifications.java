package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.sns.SnsService;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** The SNS topics a group tells of its launches and terminations, and the messages it sends them. */
@ApplicationScoped
public class AutoScalingNotifications {

    private static final Logger LOG = Logger.getLogger(AutoScalingNotifications.class);
    private static final int MAX_TOPICS = 10;
    private static final int MAX_WAITING_MESSAGES = 1000;
    private static final int MAX_SUBJECT_LENGTH = 100;
    private static final String SERVICE = "AWS Auto Scaling";
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    /** A notification type, in the order DescribeAutoScalingNotificationTypes lists them. */
    enum Type {
        LAUNCH("autoscaling:EC2_INSTANCE_LAUNCH", "launch"),
        LAUNCH_ERROR("autoscaling:EC2_INSTANCE_LAUNCH_ERROR", "launch error"),
        TERMINATE("autoscaling:EC2_INSTANCE_TERMINATE", "termination"),
        TERMINATE_ERROR("autoscaling:EC2_INSTANCE_TERMINATE_ERROR", "termination error"),
        TEST("autoscaling:TEST_NOTIFICATION", "test notification");

        private final String event;
        private final String subject;

        Type(String event, String subject) {
            this.event = event;
            this.subject = subject;
        }

        String event() {
            return event;
        }
    }

    /** One row of DescribeNotificationConfigurations. */
    record Configuration(String group, String topicArn, String type) {
    }

    private final AutoScalingService groups;
    private final Ec2Service ec2;
    private final SnsService sns;
    private final AutoScalingTopicAccess access;
    private final ObjectMapper objectMapper;
    // A group is changed under its lock, which a slow subscriber must not hold: messages leave from here.
    private final ExecutorService sender = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(MAX_WAITING_MESSAGES), r -> new Thread(r, "asg-notifications"));

    @Inject
    public AutoScalingNotifications(AutoScalingService groups, Ec2Service ec2, SnsService sns,
                                    AutoScalingTopicAccess access, ObjectMapper objectMapper) {
        this.groups = groups;
        this.ec2 = ec2;
        this.sns = sns;
        this.access = access;
        this.objectMapper = objectMapper;
    }

    @PreDestroy
    void stop() {
        sender.shutdownNow();
    }

    /** Replaces the types {@code topicArn} is told of, leaving the group's other topics as they are. */
    void put(String region, String name, String topicArn, List<String> types) {
        String roleArn = groups.requireNamedGroup(region, name).getServiceLinkedRoleArn();
        requireValid(roleArn, topicArn, types);
        AutoScalingGroup group = groups.updateGroup(region, name, stored -> {
            Map<String, List<String>> topics = new LinkedHashMap<>(stored.getNotificationTypesByTopic());
            topics.put(topicArn, distinct(types));
            requireTopicLimit(topics);
            stored.setNotificationTypesByTopic(topics);
        });
        sendTest(group, List.of(topicArn));
    }

    /** Makes the group's topics exactly {@code topics}, as a stack declares them. */
    public void replace(String region, String name, Map<String, List<String>> topics) {
        validate(groups.requireNamedGroup(region, name).getServiceLinkedRoleArn(), topics);
        Map<String, List<String>> wanted = new LinkedHashMap<>();
        topics.forEach((topicArn, types) -> wanted.put(topicArn, distinct(types)));
        Collection<String> changed = new LinkedHashSet<>();
        AutoScalingGroup group = groups.updateGroup(region, name, stored -> {
            wanted.forEach((topicArn, types) -> {
                if (!types.equals(stored.getNotificationTypesByTopic().get(topicArn))) {
                    changed.add(topicArn);
                }
            });
            stored.setNotificationTypesByTopic(wanted);
        });
        sendTest(group, changed);
    }

    /**
     * Refuses {@code topics} as PutNotificationConfiguration would, changing nothing.
     *
     * @param serviceLinkedRoleArn the role the group names, or null for the account's default one
     */
    public void validate(String serviceLinkedRoleArn, Map<String, List<String>> topics) {
        topics.forEach((topicArn, types) -> requireValid(serviceLinkedRoleArn, topicArn, types));
        requireTopicLimit(topics);
    }

    void delete(String region, String name, String topicArn) {
        groups.requireNamedGroup(region, name);
        groups.updateGroup(region, name, stored -> {
            Map<String, List<String>> topics = new LinkedHashMap<>(stored.getNotificationTypesByTopic());
            if (topics.remove(topicArn) == null) {
                throw new AwsException("ValidationError", "Notification Topic '" + topicArn + "' doesn't exist for '"
                        + AwsArnUtils.parse(stored.getAutoScalingGroupArn()).accountId() + "'", 400);
            }
            stored.setNotificationTypesByTopic(topics);
        });
    }

    PaginatedResult<Configuration> describe(String region, List<String> names, Integer maxRecords, String nextToken) {
        List<Configuration> configurations = groups.describeAutoScalingGroups(region, names).stream()
                .distinct()
                .flatMap(group -> group.getNotificationTypesByTopic().entrySet().stream()
                        .flatMap(topic -> topic.getValue().stream().map(type -> new Configuration(
                                group.getAutoScalingGroupName(), topic.getKey(), type))))
                .toList();
        return Pagination.paginate(configurations,
                row -> row.group() + "\n" + row.topicArn() + "\n" + row.type(),
                AutoScalingService.checkMaxRecords(maxRecords), nextToken, "autoscaling-notifications:" + region,
                AutoScalingService::invalidNextToken);
    }

    /** Tells the group's topics how {@code activity} ended, once for each instance, or once when there was none. */
    void send(AutoScalingGroup group, Type type, ScalingActivity activity, List<AsgInstance> instances) {
        List<String> topics = group.getNotificationTypesByTopic().entrySet().stream()
                .filter(topic -> topic.getValue().contains(type.event()))
                .map(Map.Entry::getKey)
                .toList();
        if (topics.isEmpty()) {
            return;
        }
        if (instances.isEmpty()) {
            publish(group, type, topics, activityMessage(group, type, activity));
        }
        for (AsgInstance instance : instances) {
            Map<String, Object> message = activityMessage(group, type, activity);
            message.put("EC2InstanceId", instance.getInstanceId());
            message.put("Details", placement(group, instance));
            publish(group, type, topics, message);
        }
    }

    private static Map<String, Object> activityMessage(AutoScalingGroup group, Type type, ScalingActivity activity) {
        boolean failed = "Failed".equals(activity.getStatusCode());
        String now = TIME.format(Instant.now());
        Map<String, Object> message = header(group, type, activity.getActivityId(), now);
        message.put("ActivityId", activity.getActivityId());
        message.put("Description", activity.getDescription());
        message.put("Cause", activity.getCause());
        message.put("StartTime", TIME.format(activity.getStartTime()));
        message.put("EndTime", now);
        // AWS sends the message of a success before it closes the activity, so it reads as half done.
        message.put("StatusCode", failed ? activity.getStatusCode() : "InProgress");
        message.put("StatusMessage", activity.getStatusMessage() == null ? "" : activity.getStatusMessage());
        message.put("Progress", failed ? 100 : 50);
        boolean launch = type == Type.LAUNCH || type == Type.LAUNCH_ERROR;
        message.put("Origin", launch ? "EC2" : "AutoScalingGroup");
        message.put("Destination", launch ? "AutoScalingGroup" : "EC2");
        return message;
    }

    private Map<String, String> placement(AutoScalingGroup group, AsgInstance instance) {
        Map<String, String> placement = new LinkedHashMap<>();
        ec2.getInstance(group.getRegion(), instance.getInstanceId())
                .map(Instance::getSubnetId)
                .ifPresent(subnet -> placement.put("Subnet ID", subnet));
        if (instance.getAvailabilityZone() != null) {
            placement.put("Availability Zone", instance.getAvailabilityZone());
        }
        return placement;
    }

    private void sendTest(AutoScalingGroup group, Collection<String> topics) {
        publish(group, Type.TEST, topics,
                header(group, Type.TEST, UUID.randomUUID().toString(), TIME.format(Instant.now())));
    }

    private static Map<String, Object> header(AutoScalingGroup group, Type type, String requestId, String time) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("Service", SERVICE);
        message.put("Time", time);
        message.put("RequestId", requestId);
        message.put("Event", type.event());
        message.put("AccountId", AwsArnUtils.parse(group.getAutoScalingGroupArn()).accountId());
        message.put("AutoScalingGroupName", group.getAutoScalingGroupName());
        message.put("AutoScalingGroupARN", group.getAutoScalingGroupArn());
        return message;
    }

    private void publish(AutoScalingGroup group, Type type, Collection<String> topics, Map<String, Object> message) {
        String subject = "Auto Scaling: " + type.subject + " for group \"" + group.getAutoScalingGroupName() + "\"";
        String shortened = subject.length() > MAX_SUBJECT_LENGTH ? subject.substring(0, MAX_SUBJECT_LENGTH) : subject;
        String body = objectMapper.writeValueAsString(message);
        String accountId = AwsArnUtils.parse(group.getAutoScalingGroupArn()).accountId();
        List<String> recipients = List.copyOf(topics);
        try {
            sender.execute(() -> RequestScopes.runAs(accountId, group.getRegion(),
                    () -> recipients.forEach(topicArn -> deliver(group, type, topicArn, shortened, body))));
        } catch (RejectedExecutionException e) {
            // The scaling goes on: too many messages wait already, or Floci is stopping.
            LOG.warnv(e, "Dropped the notification of {0} in group {1}", type.event(),
                    group.getAutoScalingGroupName());
        }
    }

    private void deliver(AutoScalingGroup group, Type type, String topicArn, String subject, String body) {
        try {
            if (!access.mayPublish(group.getServiceLinkedRoleArn(), topicArn)) {
                LOG.warnv("{0} does not let Auto Scaling publish {1} of group {2}", topicArn, type.event(),
                        group.getAutoScalingGroupName());
                return;
            }
            sns.publish(topicArn, null, body, subject, AwsArnUtils.parse(topicArn).region());
        } catch (RuntimeException e) {
            if (e instanceof AwsException refused && "NotFound".equals(refused.getErrorCode())) {
                LOG.warnv("{0}, told of {1} in group {2}, was deleted", topicArn, type.event(),
                        group.getAutoScalingGroupName());
            } else {
                // The group's other topics still get the message.
                LOG.errorv(e, "Could not notify {0} of {1} in group {2}", topicArn, type.event(),
                        group.getAutoScalingGroupName());
            }
        }
    }

    /** A topic Auto Scaling may not publish to is refused as a missing one, so the answer does not tell them apart. */
    private void requireValid(String serviceLinkedRoleArn, String topicArn, List<String> types) {
        if (types.isEmpty()) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notNull("notificationTypes"));
        }
        for (String type : types) {
            if (Arrays.stream(Type.values()).noneMatch(known -> known.event().equals(type))) {
                throw new AwsException("ValidationError", "\"" + type + "\" is not a valid Notification Type.", 400);
            }
        }
        if (!AwsArnUtils.isArnFor(topicArn, "sns")
                || !sns.topicExists(topicArn, AwsArnUtils.parse(topicArn).region())
                || !access.mayPublish(serviceLinkedRoleArn, topicArn)) {
            throw new AwsException("ValidationError", "Invalid TopicARN: " + topicArn, 400);
        }
    }

    private static void requireTopicLimit(Map<String, List<String>> topics) {
        if (topics.size() > MAX_TOPICS) {
            throw new AwsException("LimitExceeded", "An Auto Scaling group can have at most " + MAX_TOPICS
                    + " SNS topics.", 400);
        }
    }

    private static List<String> distinct(List<String> types) {
        return types.stream().distinct().toList();
    }
}
