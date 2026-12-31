package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.ses.model.CloudWatchDestination;
import io.floci.aws.services.ses.model.CloudWatchDimensionConfiguration;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.EventDestination;
import io.floci.aws.services.ses.model.MessageHeader;
import io.floci.aws.services.ses.model.MessageTag;
import io.floci.aws.services.sns.SnsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Publishes SES event-publishing notifications to the event destinations attached
 * to a {@link ConfigurationSet}. {@code SnsDestination},
 * {@code KinesisFirehoseDestination}, {@code EventBridgeDestination}, and
 * {@code CloudWatchDestination} are delivered live; Pinpoint destinations are
 * logged and skipped.
 *
 * <p>SES publishes to an SNS topic as {@code ses.amazonaws.com}, so the topic's policy, and the policy of the
 * key an encrypted topic is under, decide whether it may, through {@link SesServiceAccess}, with the resource
 * whose configuration names the topic as {@code aws:SourceArn}: the configuration set for an event destination,
 * the identity for an identity notification (SES Developer Guide, "Set up an Amazon SNS event destination for
 * event publishing" and "Configuring Amazon SNS notifications for Amazon SES"). It delivers to a Firehose stream
 * through the destination's role, which must trust SES for the configuration set and may put records to the
 * stream.
 */
@ApplicationScoped
public class SesEventPublisher {

    private static final Logger LOG = Logger.getLogger(SesEventPublisher.class);

    private static final String SES_METRIC_NAMESPACE = "AWS/SES";

    private final SnsService snsService;
    private final FirehoseService firehoseService;
    private final EventBridgeService eventBridgeService;
    private final CloudWatchMetricsService cloudWatchMetricsService;
    private final SesServiceAccess serviceAccess;
    private final ObjectMapper objectMapper;

    @Inject
    public SesEventPublisher(SnsService snsService, FirehoseService firehoseService,
                             EventBridgeService eventBridgeService,
                             CloudWatchMetricsService cloudWatchMetricsService,
                             SesServiceAccess serviceAccess, ObjectMapper objectMapper) {
        this.snsService = snsService;
        this.firehoseService = firehoseService;
        this.eventBridgeService = eventBridgeService;
        this.cloudWatchMetricsService = cloudWatchMetricsService;
        this.serviceAccess = serviceAccess;
        this.objectMapper = objectMapper;
    }

    public void publish(ConfigurationSet configurationSet, SesRecipientEvent event, String messageId,
                        String source, String sourceArn, String sendingAccountId,
                        String subject, List<String> toAddresses, List<String> ccAddresses,
                        List<String> bccAddresses, List<String> envelopeDestinations,
                        List<MessageTag> emailTags, List<MessageHeader> additionalHeaders,
                        Instant timestamp, String defaultRegion) {
        if (configurationSet == null || configurationSet.getEventDestinations().isEmpty()) {
            return;
        }
        String eventType = event.eventType();
        ObjectNode payload = SesEventPayload.build(objectMapper, event, messageId, source,
                sourceArn, sendingAccountId, subject,
                toAddresses, ccAddresses, bccAddresses, envelopeDestinations,
                configurationSet.getName(), emailTags, additionalHeaders, timestamp);
        String payloadJson = payload.toString();
        for (EventDestination ed : configurationSet.getEventDestinations()) {
            if (!ed.isEnabled()) {
                continue;
            }
            if (ed.getMatchingEventTypes() == null
                    || !ed.getMatchingEventTypes().contains(eventType)) {
                continue;
            }
            try {
                dispatch(ed, eventType, payloadJson, sourceArn, configurationSet.getName(),
                        sendingAccountId, emailTags, additionalHeaders, defaultRegion);
            } catch (Exception e) {
                LOG.warnf(e, "Failed to publish SES event %s to destination %s",
                        eventType, ed.getName());
            }
        }
    }

    /**
     * Publishes a legacy Amazon SNS feedback notification to a single topic configured for an
     * identity through {@code SetIdentityNotificationTopic}. Unlike {@link #publish}, this path
     * is independent of any {@link ConfigurationSet} event destination: a verified identity with
     * a Bounce/Complaint/Delivery topic receives notifications even when the send carries no
     * configuration set. The payload uses the legacy {@code notificationType} discriminator, omits
     * {@code mail.tags}, and includes the original headers only when {@code includeHeaders} is set
     * (i.e. the identity has headers-in-notifications enabled for the type).
     *
     * @param identityArn the identity the topic is configured on, the sender's own or its domain's,
     *                    which SES names as {@code aws:SourceArn}
     * @return false when SES may not publish to the topic, because it no longer exists or its policy, or
     *         its key's, does not let SES publish for {@code identityArn}, so nothing was sent; true otherwise,
     *         including when the publish itself failed for another reason
     */
    public boolean publishIdentityNotification(String topicArn, String identityArn, boolean includeHeaders,
                        SesRecipientEvent event, String messageId, String source, String sourceArn,
                        String sendingAccountId, String subject, List<String> toAddresses,
                        List<String> ccAddresses, List<String> bccAddresses,
                        List<String> envelopeDestinations, List<MessageHeader> additionalHeaders,
                        Instant timestamp, String defaultRegion) {
        if (topicArn == null || topicArn.isBlank()) {
            return true;
        }
        if (!sesMayPublish(topicArn, identityArn, sendingAccountId)) {
            LOG.warnf("SES %s notification for %s not delivered (topic %s does not allow SES to publish).",
                    event.eventType(), identityArn, topicArn);
            return false;
        }
        // Read in the topic's own account: a topic of another account that Floci cannot deliver to
        // still exists, and only a topic that is gone counts as one SES cannot publish to.
        if (!snsService.topicExists(topicArn, AwsArnUtils.regionOrDefault(topicArn, defaultRegion))) {
            LOG.warnf("SES %s notification for %s not delivered (topic %s does not exist).",
                    event.eventType(), identityArn, topicArn);
            return false;
        }
        ObjectNode payload = SesEventPayload.buildIdentityNotification(objectMapper, event,
                messageId, source, sourceArn, sendingAccountId, subject,
                toAddresses, ccAddresses, bccAddresses, envelopeDestinations,
                additionalHeaders, timestamp, includeHeaders);
        publishSns(topicArn, payload.toString(), defaultRegion);
        return true;
    }

    private void dispatch(EventDestination ed, String eventType, String payloadJson,
                          String sourceArn, String configurationSetName, String sendingAccountId,
                          List<MessageTag> emailTags, List<MessageHeader> additionalHeaders,
                          String defaultRegion) {
        if (ed.getSnsDestination() != null) {
            String topicArn = ed.getSnsDestination().getTopicArn();
            if (topicArn == null || topicArn.isBlank()) {
                LOG.warnf("SES SNS destination %s: event %s not delivered (TopicArn is missing).",
                        ed.getName(), eventType);
                return;
            }
            if (!sesMayPublish(topicArn, configurationSetArn(configurationSetName, sendingAccountId, defaultRegion),
                    sendingAccountId)) {
                LOG.warnf("SES SNS destination %s: event %s not delivered (topic %s does not allow SES to publish).",
                        ed.getName(), eventType, topicArn);
                return;
            }
            publishSns(topicArn, payloadJson, defaultRegion);
            return;
        }
        if (ed.getPinpointDestination() != null) {
            LOG.warnf("SES Pinpoint destination %s: event %s not delivered (Pinpoint service not implemented in Floci).",
                    ed.getName(), eventType);
            return;
        }
        if (ed.getKinesisFirehoseDestination() != null) {
            String streamArn = ed.getKinesisFirehoseDestination().getDeliveryStreamArn();
            if (streamArn == null || streamArn.isBlank()) {
                LOG.warnf("SES Firehose destination %s: event %s not delivered (DeliveryStreamArn is missing).",
                        ed.getName(), eventType);
                return;
            }
            String roleArn = ed.getKinesisFirehoseDestination().getIamRoleArn();
            if (serviceAccess.roleAccess(roleArn, sendingAccountId,
                    configurationSetArn(configurationSetName, sendingAccountId, defaultRegion), streamArn)
                    != SesServiceAccess.DeliveryAccess.USABLE) {
                LOG.warnv("SES Firehose destination {0}: event {1} not delivered (role {2} does not let SES put "
                        + "records to {3}).", ed.getName(), eventType, roleArn, streamArn);
                return;
            }
            publishFirehose(streamArn, payloadJson, ed.getName(), eventType);
            return;
        }
        if (ed.getEventBridgeDestination() != null) {
            String busArn = ed.getEventBridgeDestination().getEventBusArn();
            if (busArn == null || busArn.isBlank()) {
                LOG.warnf("SES EventBridge destination %s: event %s not delivered (EventBusArn is missing).",
                        ed.getName(), eventType);
                return;
            }
            publishEventBridge(busArn, payloadJson, eventType, sourceArn, ed.getName(), defaultRegion);
            return;
        }
        if (ed.getCloudWatchDestination() != null) {
            publishCloudWatch(ed.getCloudWatchDestination(), eventType, configurationSetName,
                    emailTags, additionalHeaders, defaultRegion);
            return;
        }
        LOG.warnf("SES destination %s: event %s not delivered (no destination target configured).",
                ed.getName(), eventType);
    }

    /**
     * Whether an identity may name {@code topicArn} for its notifications: the topic exists in
     * {@code region}, the identity's own, and lets SES publish for {@code identityArn}. Probed:
     * {@code SetIdentityNotificationTopic} refuses a topic of another region and one whose policy
     * denies SES, not only a missing one.
     */
    public boolean mayNotifyIdentityTopic(String topicArn, String identityArn, String identityAccountId,
                                          String region) {
        return snsService.topicExists(topicArn, region) && sesMayPublish(topicArn, identityArn, identityAccountId);
    }

    /**
     * How the topic of an event destination on {@code configurationSetName} answers SES: whether
     * it exists in {@code region}, whether its policy lets SES publish for that configuration
     * set, and whether the key it is encrypted under lets SES use it. Probed: the event destination
     * actions refuse each case when the destination is set.
     */
    public SesServiceAccess.TopicAccess eventDestinationTopicAccess(String topicArn, String configurationSetName,
                                                   String accountId, String region) {
        if (!snsService.topicExists(topicArn, region)) {
            return SesServiceAccess.TopicAccess.NOT_FOUND;
        }
        return serviceAccess.topicAccess(topicArn, configurationSetArn(configurationSetName, accountId, region),
                accountId);
    }

    /**
     * How the role and stream of a Firehose event destination on {@code configurationSetName} answer SES, in the order
     * SES checks them (probed): whether the role trusts SES for that configuration set, whether its policies let it
     * put records to the stream, and whether the stream exists.
     */
    public SesServiceAccess.DeliveryAccess eventDestinationStreamAccess(String roleArn, String streamArn,
                                                                        String configurationSetName,
                                                                        String accountId, String region) {
        SesServiceAccess.DeliveryAccess role = serviceAccess.roleAccess(roleArn, accountId,
                configurationSetArn(configurationSetName, accountId, region), streamArn);
        if (role != SesServiceAccess.DeliveryAccess.USABLE) {
            return role;
        }
        return firehoseService.streamExists(streamArn)
                ? SesServiceAccess.DeliveryAccess.USABLE : SesServiceAccess.DeliveryAccess.NOT_FOUND;
    }

    private static String configurationSetArn(String configurationSetName, String accountId, String region) {
        return AwsArnUtils.Arn.of("ses", region, accountId, "configuration-set/" + configurationSetName).toString();
    }

    /**
     * Whether the topic's policy, and its key's where it is encrypted, let SES publish to it for {@code sourceArn},
     * owned by {@code sourceAccount} ({@link SesServiceAccess#topicAccess}).
     */
    private boolean sesMayPublish(String topicArn, String sourceArn, String sourceAccount) {
        return serviceAccess.topicAccess(topicArn, sourceArn, sourceAccount)
                == SesServiceAccess.TopicAccess.PUBLISHABLE;
    }

    private void publishSns(String topicArn, String payload, String defaultRegion) {
        String region = AwsArnUtils.regionOrDefault(topicArn, defaultRegion);
        try {
            snsService.publish(topicArn, null, payload, null, region);
        } catch (AwsException e) {
            LOG.warnf(e, "SES event publish to SNS topic %s skipped", topicArn);
        }
    }

    private void publishFirehose(String streamArn, String payloadJson,
                                 String destinationName, String eventType) {
        String streamName = extractArnResourceName(streamArn);
        if (streamName == null) {
            LOG.warnf("SES Firehose destination %s: event %s not delivered "
                    + "(DeliveryStreamArn %s is malformed).",
                    destinationName, eventType, streamArn);
            return;
        }
        try {
            Record record = new Record();
            record.setData(payloadJson.getBytes(StandardCharsets.UTF_8));
            AwsArnUtils.Arn parsedArn = AwsArnUtils.parse(streamArn);
            firehoseService.putRecord(parsedArn.accountId(), parsedArn.region(), streamName, record);
        } catch (Exception e) {
            LOG.warnf(e, "SES event publish to Firehose stream %s skipped", streamName);
        }
    }

    private void publishEventBridge(String busArn, String payloadJson, String eventType,
                                    String sourceArn, String destinationName, String defaultRegion) {
        String busName = extractArnResourceName(busArn);
        if (busName == null) {
            LOG.warnf("SES EventBridge destination %s: event %s not delivered "
                    + "(EventBusArn %s is malformed).",
                    destinationName, eventType, busArn);
            return;
        }
        String region = AwsArnUtils.regionOrDefault(busArn, defaultRegion);
        try {
            Map<String, Object> entry = EventBridgeService.serviceEventEntry("aws.ses",
                    SesEventPayload.eventBridgeDetailType(eventType), payloadJson, sourceArn);
            entry.put("EventBusName", busName);
            EventBridgeService.PutEventsResult result =
                    eventBridgeService.putEvents(List.of(entry), region);
            if (result.failedCount() > 0) {
                LOG.warnf("SES event publish to EventBridge bus %s skipped: %s",
                        busName, result.entries());
            }
        } catch (Exception e) {
            LOG.warnf(e, "SES event publish to EventBridge bus %s skipped", busName);
        }
    }

    private void publishCloudWatch(CloudWatchDestination dest, String eventType,
                                   String configurationSetName,
                                   List<MessageTag> emailTags,
                                   List<MessageHeader> additionalHeaders,
                                   String defaultRegion) {
        List<Dimension> dimensions = new ArrayList<>();
        if (dest.getDimensionConfigurations() != null) {
            for (CloudWatchDimensionConfiguration cfg : dest.getDimensionConfigurations()) {
                if (cfg == null || cfg.getDimensionName() == null
                        || cfg.getDimensionName().isBlank()) {
                    continue;
                }
                String value = resolveCloudWatchDimensionValue(cfg, configurationSetName,
                        emailTags, additionalHeaders);
                if (value == null || value.isBlank()) {
                    continue;
                }
                dimensions.add(new Dimension(cfg.getDimensionName(), value));
            }
        }
        // A zero timestamp: CloudWatchMetricsService.putMetricData defaults it to
        // Instant.now().getEpochSecond() (epoch seconds, not milliseconds).
        MetricDatum datum = MetricDatum.of(SesEventPayload.cloudWatchMetricName(eventType), "Count", 1.0,
                dimensions, 0);
        try {
            cloudWatchMetricsService.putMetricData(SES_METRIC_NAMESPACE, List.of(datum),
                    defaultRegion);
        } catch (Exception e) {
            LOG.warnf(e, "SES event publish to CloudWatch (event %s) skipped", eventType);
        }
    }

    /**
     * Resolves the value of a CloudWatch dimension for a given SES event according to
     * {@code DimensionValueSource}. {@code messageTag} consults the user-supplied
     * {@code emailTags} plus the auto-added {@code ses:configuration-set} tag;
     * {@code emailHeader} consults the email's additional headers (case-insensitive
     * lookup per RFC 5322). When the source can't yield a value, falls back to
     * {@code DefaultDimensionValue}. {@code linkTag} and unknown sources are not
     * resolved against any real input here and immediately fall back to the default.
     *
     * <p>The V1 SES API documents these enum values as camelCase
     * ({@code messageTag} / {@code emailHeader} / {@code linkTag}); the V2 SES API
     * documents the same values as SCREAMING_SNAKE
     * ({@code MESSAGE_TAG} / {@code EMAIL_HEADER} / {@code LINK_TAG}) and the AWS SDK
     * for Java v2 marshals exactly those constant names on the wire. Both forms are
     * accepted here so callers on either protocol land on the same resolution path.
     */
    private static String resolveCloudWatchDimensionValue(CloudWatchDimensionConfiguration cfg,
                                                          String configurationSetName,
                                                          List<MessageTag> emailTags,
                                                          List<MessageHeader> additionalHeaders) {
        String source = cfg.getDimensionValueSource();
        String name = cfg.getDimensionName();
        String defaultValue = cfg.getDefaultDimensionValue();
        if (isMessageTagSource(source)) {
            if ("ses:configuration-set".equals(name)) {
                return configurationSetName;
            }
            if (emailTags != null) {
                for (MessageTag t : emailTags) {
                    if (t != null && name.equals(t.name())
                            && t.value() != null && !t.value().isBlank()) {
                        return t.value();
                    }
                }
            }
            return defaultValue;
        }
        if (isEmailHeaderSource(source)) {
            if (additionalHeaders != null) {
                for (MessageHeader h : additionalHeaders) {
                    if (h != null && name.equalsIgnoreCase(h.name())
                            && h.value() != null && !h.value().isBlank()) {
                        return h.value();
                    }
                }
            }
            return defaultValue;
        }
        return defaultValue;
    }

    private static boolean isMessageTagSource(String source) {
        return "messageTag".equalsIgnoreCase(source) || "MESSAGE_TAG".equalsIgnoreCase(source);
    }

    private static boolean isEmailHeaderSource(String source) {
        return "emailHeader".equalsIgnoreCase(source) || "EMAIL_HEADER".equalsIgnoreCase(source);
    }

    /**
     * Extracts the resource name from an AWS ARN's resource segment that follows the
     * {@code <type>/<name>} convention (e.g., {@code deliverystream/my-stream},
     * {@code event-bus/my-bus}). Returns {@code null} for a malformed ARN or a
     * resource segment with no slash or an empty name after the slash.
     */
    private static String extractArnResourceName(String arn) {
        try {
            String resource = AwsArnUtils.parse(arn).resource();
            int slash = resource.indexOf('/');
            if (slash < 0 || slash == resource.length() - 1) {
                return null;
            }
            return resource.substring(slash + 1);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
