package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Provisions {@code AWS::SNS::Topic}, {@code AWS::SNS::Subscription} and {@code AWS::SNS::TopicPolicy}. */
@ApplicationScoped
public class SnsCfnProvisioner implements CfnResourceProvisioner {

    private static final String TOPIC = "AWS::SNS::Topic";
    private static final String SUBSCRIPTION = "AWS::SNS::Subscription";
    private static final String TOPIC_POLICY = "AWS::SNS::TopicPolicy";
    private static final int TOPIC_NAME_MAX_LENGTH = 256;
    private static final int DISPLAY_NAME_MAX_LENGTH = 100;
    private static final String FIFO_TOPIC = "FifoTopic";
    private static final String FIFO_SUFFIX = ".fifo";
    private static final String INLINE_SUBSCRIPTION_PREFIX = "__FlociInlineSubscription:";
    private static final String PRIOR_INLINE_ATTR = CfnRollback.SNS_PRIOR_INLINE_SUBSCRIPTIONS_ATTR;

    /** Attributes with the default that a drop, or the rollback of an update that added them, writes. */
    private static final Map<String, String> DELIVERY_DEFAULTS =
            Map.of("SignatureVersion", "1", "TracingConfig", "PassThrough");
    private static final String TOPIC_SNAPSHOT_ATTR = CfnRollback.SNS_ADOPTED_TOPIC_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The tag keys the last deployment wrote: the next update removes the ones its template omits. */
    static final String TAG_KEYS_ATTR = "__FlociSnsTopicTagKeys";
    private static final String TAG_SNAPSHOT = "topicTags";

    /** What an update in place writes, the role first: a missing firehose role is refused before any other write. */
    private static final List<String> SUBSCRIPTION_ATTRIBUTES = List.of("SubscriptionRoleArn", "FilterPolicy",
            "FilterPolicyScope", "RawMessageDelivery", "RedrivePolicy");
    /** What one of them has unset, where that is not the empty value. */
    private static final Map<String, String> SUBSCRIPTION_DEFAULTS =
            Map.of("FilterPolicyScope", "MessageAttributes", "RawMessageDelivery", "false");
    private static final String SUBSCRIPTION_SNAPSHOT_ATTR = CfnRollback.SNS_SUBSCRIPTION_UPDATE_SNAPSHOT_ATTR;

    private final SnsService snsService;

    public SnsCfnProvisioner(SnsService snsService) {
        this.snsService = snsService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TOPIC, SUBSCRIPTION, TOPIC_POLICY);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case TOPIC -> provisionTopic(r, props, ctx);
            case SUBSCRIPTION -> provisionSubscription(r, props, ctx);
            case TOPIC_POLICY -> provisionTopicPolicy(r, props, ctx);
            default -> throw new IllegalStateException(
                    "SnsCfnProvisioner cannot provision " + r.getResourceType());
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(PRIOR_INLINE_ATTR);
        resource.getAttributes().remove(TOPIC_SNAPSHOT_ATTR);
        resource.getAttributes().remove(SUBSCRIPTION_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode subscription = CfnRollback.updateSnapshot(resource, SUBSCRIPTION_SNAPSHOT_ATTR);
        if (subscription != null) {
            subscription.path("attributes").properties().forEach(attribute -> restoreSubscriptionAttribute(
                    CfnRollback.snapshotText(subscription, "subscriptionArn"), attribute.getKey(),
                    JsonNodes.asText(attribute.getValue()), CfnRollback.snapshotText(subscription, "region")));
            resource.getAttributes().remove(SUBSCRIPTION_SNAPSHOT_ATTR);
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, TOPIC_SNAPSHOT_ATTR);
        boolean restored = false;
        if (snapshot != null) {
            Map<String, String> prior = new HashMap<>();
            snapshot.path("attributes").properties().iterator().forEachRemaining(e ->
                    prior.put(e.getKey(), CfnRollback.snapshotText(snapshot.path("attributes"), e.getKey())));
            List<String> added = new ArrayList<>();
            snapshot.path("subscriptions").forEach(arn -> added.add(JsonNodes.asText(arn)));
            restored = restoreTopic(resource, CfnRollback.snapshotText(snapshot, "topicArn"),
                    CfnRollback.snapshotText(snapshot, "region"), prior, added, snapshot.get(TAG_SNAPSHOT));
            if (restored) {
                resubscribe(resource, snapshot);
            }
        }
        boolean revertedReplacement = ReplacementCleanup.rollback(resource, this::delete);
        if (restored || revertedReplacement) {
            resource.getAttributes().remove(TOPIC_SNAPSHOT_ATTR);
        }
        if (!revertedReplacement) {
            // An earlier version recorded that the update removed an inline subscription, but not which one.
            return restored && !snapshot.path("removedSubscription").asBoolean(false);
        }
        String prior = resource.getAttributes().remove(PRIOR_INLINE_ATTR);
        if (prior != null) {
            resource.getAttributes().keySet().removeIf(key -> key.startsWith(INLINE_SUBSCRIPTION_PREFIX));
            for (String arn : prior.split(",")) {
                if (!arn.isEmpty()) {
                    resource.getAttributes().put(INLINE_SUBSCRIPTION_PREFIX + arn, "true");
                }
            }
        }
        return true;
    }

    @Override
    public String generatedName(String resourceType, JsonNode properties, String generated) {
        return "true".equalsIgnoreCase(JsonNodes.asText(properties.path(FIFO_TOPIC))) ? generated + FIFO_SUFFIX
                : generated;
    }

    private void provisionTopic(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            // Rolling this update back undoes it alone; only ContinueUpdateRollback retries the
            // delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String topicName = ctx.resolveOptional(props, "TopicName");
        String contentBasedDedupFlag = ctx.resolveOptional(props, "ContentBasedDeduplication");
        String throughputScope = ctx.resolveOptional(props, "FifoThroughputScope");
        String maximumMessageSize = ctx.resolveOptional(props, "MaximumMessageSize");
        String displayName = ctx.resolveOptional(props, "DisplayName");
        boolean declaredFifo = "true".equalsIgnoreCase(ctx.resolveOptional(props, FIFO_TOPIC));
        // A topic named .fifo is FIFO whatever the flag says: earlier versions created one without it.
        boolean fifo = declaredFifo || (topicName != null && topicName.endsWith(FIFO_SUFFIX));
        String priorName = r.getAttributes().get("TopicName");
        // The engine's change decides whether the update replaces the topic: TopicName and
        // FifoTopic are create-only in the registry. A topic's mode is carried by its name, so the
        // prior name's .fifo suffix tells the live mode; the engine reads an added FifoTopic as no
        // change and would apply the update in place. A named topic cannot be replaced under the
        // same name.
        boolean replaces = ctx.isUpdate() && priorName != null && !priorName.isBlank()
                && (ctx.changes(TOPIC, props).requiresReplacement() || priorName.endsWith(FIFO_SUFFIX) != fifo);
        if (replaces && topicName != null && topicName.equals(priorName)) {
            throw CfnExceptions.customNamedReplacement(topicName);
        }
        if (topicName == null || topicName.isBlank()) {
            // ctx.stablePhysicalName does not fit here: the physical id is the topic ARN, so the
            // prior name comes from the attribute recorded at create time. Reusing it keeps an
            // unnamed topic (and its subscriptions) across updates instead of orphaning it. A
            // replacing update gets a fresh generated name instead.
            if (priorName != null && !priorName.isBlank() && !replaces) {
                topicName = priorName;
            } else if (fifo) {
                // Like real CloudFormation, a generated FIFO name ends in .fifo.
                topicName = ctx.generatePhysicalName(r.getLogicalId(),
                        TOPIC_NAME_MAX_LENGTH - FIFO_SUFFIX.length(), false) + FIFO_SUFFIX;
            } else {
                topicName = ctx.generatePhysicalName(r.getLogicalId(), TOPIC_NAME_MAX_LENGTH, false);
            }
        }

        Map<String, String> attributes = new HashMap<>();
        // CreateTopic refuses a name that does not match the declared type. An update that keeps its
        // topic keeps the type too, so a stack that names a .fifo topic without the flag still updates.
        boolean keepsTopic = ctx.isUpdate() && topicName.equals(priorName);
        if (keepsTopic ? fifo : declaredFifo) {
            attributes.put(FIFO_TOPIC, "true");
        }
        if (contentBasedDedupFlag != null && !contentBasedDedupFlag.isBlank()) {
            attributes.put("ContentBasedDeduplication", contentBasedDedupFlag);
        }
        if (throughputScope != null && !throughputScope.isBlank()) {
            attributes.put("FifoThroughputScope", throughputScope);
        }
        if (maximumMessageSize != null && !maximumMessageSize.isBlank()) {
            attributes.put("MaximumMessageSize", maximumMessageSize);
        }
        for (String name : DELIVERY_DEFAULTS.keySet()) {
            String value = ctx.resolveOptionalWritten(props, name);
            if (value != null) {
                attributes.put(name, value);
            }
        }
        String kmsMasterKeyId = ctx.resolveOptionalWritten(props, "KmsMasterKeyId");
        if (kmsMasterKeyId != null) {
            attributes.put("KmsMasterKeyId", kmsMasterKeyId);
        }
        if (displayName != null) {
            if (displayName.length() > DISPLAY_NAME_MAX_LENGTH) {
                throw new AwsException("ValidationError",
                        "DisplayName must be at most " + DISPLAY_NAME_MAX_LENGTH + " characters.", 400);
            }
            attributes.put("DisplayName", displayName);
        }

        JsonNode subscriptions = props == null ? null
                : ctx.engine().resolveNodeOmittingNoValue(props.path("Subscription"));
        if (subscriptions != null && !subscriptions.isMissingNode() && !subscriptions.isNull()
                && !subscriptions.isArray()) {
            throw new AwsException("ValidationError", "Subscription must be a list.", 400);
        }
        List<SubscriptionTarget> desiredSubscriptions = new ArrayList<>();
        if (subscriptions != null && subscriptions.isArray()) {
            for (JsonNode subscription : subscriptions) {
                desiredSubscriptions.add(new SubscriptionTarget(ctx.resolveOptional(subscription, "Protocol"),
                        ctx.resolveOptional(subscription, "Endpoint")));
            }
        }

        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        SnsService.TopicCreation creation = snsService.createTopicWithStatus(
                topicName, attributes, tags, ctx.region());
        Topic topic = creation.topic();
        boolean created = creation.created();
        // The recorded keys are those of the topic the update started from, not of one it adopts.
        Set<String> ownedTagKeys = ctx.isUpdate() && topic.getTopicArn().equals(ctx.priorPhysicalId())
                ? Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx) : Set.of();
        boolean changesTags = ctx.isUpdate() && !created
                && Ec2Tags.changesOwned(ownedTagKeys, tags, topic.getTags());
        ObjectNode tagSnapshot = changesTags ? MAPPER.createObjectNode() : null;
        if (changesTags) {
            Ec2Tags.snapshotOwned(tagSnapshot, ownedTagKeys, tags, topic.getTags(),
                    r.getAttributes().get(TAG_KEYS_ATTR));
        }
        // createTopic leaves an existing topic untouched, so an update writes the mutable
        // attributes itself. A property the template dropped is reset, not left standing.
        Map<String, String> desired = new HashMap<>();
        if (ctx.isUpdate()) {
            desired.putAll(attributes);
            desired.remove(FIFO_TOPIC);
            if (fifo) {
                desired.putIfAbsent("ContentBasedDeduplication", "false");
                desired.putIfAbsent("FifoThroughputScope", "Topic");
            }
            // A dropped MaximumMessageSize goes back to the AWS default, but only where one was
            // set: writing the default onto a topic that never carried the attribute would make
            // GetTopicAttributes report something real SNS omits.
            if (!desired.containsKey("MaximumMessageSize")
                    && topic.getAttributes().containsKey("MaximumMessageSize")) {
                desired.put("MaximumMessageSize",
                        String.valueOf(SnsService.DEFAULT_MAX_MESSAGE_SIZE));
            }
            // A DisplayName the template dropped goes back to the empty default GetTopicAttributes
            // reports; one the template never declared may be managed outside the stack.
            Set<String> dropped = ctx.changes(TOPIC, props).dropped();
            if (dropped.contains("KmsMasterKeyId") && !replaces) {
                desired.put("KmsMasterKeyId", null);
            }
            DELIVERY_DEFAULTS.forEach((name, value) -> {
                if (dropped.contains(name) && !replaces) {
                    desired.put(name, value);
                }
            });
            if (dropped.contains("DisplayName")) {
                desired.put("DisplayName", "");
            }
        }
        // Keep the live values, including an absent one, for adoption and for every in-place update: the
        // rollback puts back an attribute, a tag or an inline subscription the update changed.
        boolean snapshotTopic = ctx.isUpdate() && !created;
        Map<String, String> priorAttributes = new HashMap<>();
        if (snapshotTopic) {
            desired.keySet().forEach(name -> {
                String live = topic.getAttributes().get(name);
                priorAttributes.put(name, live == null ? DELIVERY_DEFAULTS.get(name) : live);
            });
        }
        // Ref returns the topic ARN, which is why the physical id is the ARN and not the name.
        r.setPhysicalId(topic.getTopicArn());
        // TopicArn is the attribute aws-sns-topic.json declares read-only. Arn is kept alongside it
        // because templates written against earlier Floci releases already reference it.
        r.getAttributes().put("TopicArn", topic.getTopicArn());
        r.getAttributes().put("Arn", topic.getTopicArn());
        r.getAttributes().put("TopicName", topicName);

        List<Subscription> existing = snsService.listSubscriptionsByTopic(topic.getTopicArn(), ctx.region());
        Set<String> added = new HashSet<>();
        CfnRollback.guarded(r, ctx, created,
                () -> snsService.deleteTopic(topic.getTopicArn(), ctx.region()),
                () -> {
                    if (snapshotTopic) {
                        restoreTopic(r, topic.getTopicArn(), ctx.region(), priorAttributes, added, tagSnapshot);
                    } else {
                        added.forEach(arn -> snsService.unsubscribe(arn, ctx.region()));
                    }
                },
                () -> {
                    applyTopicAttributes(topic.getTopicArn(), ctx.region(), desired);
                    if (changesTags) {
                        reconcileTags(topic.getTopicArn(), ctx.region(), ownedTagKeys, tags);
                    }
                    reconcileInlineSubscriptions(r, topic.getTopicArn(), ctx.region(),
                            desiredSubscriptions, existing, added);
                });
        // A create that found the topic already there leaves its tags as they are, so it owns none.
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, created || ctx.isUpdate() ? tags : Map.of());
        boolean replaced = ctx.isUpdate() && !ctx.priorPhysicalId().equals(r.getPhysicalId());
        if (replaced) {
            r.getAttributes().put(PRIOR_INLINE_ATTR, attributesBefore.keySet().stream()
                    .filter(key -> key.startsWith(INLINE_SUBSCRIPTION_PREFIX))
                    .map(key -> key.substring(INLINE_SUBSCRIPTION_PREFIX.length()))
                    .collect(Collectors.joining(",")));
        } else {
            r.getAttributes().remove(PRIOR_INLINE_ATTR);
        }
        if (snapshotTopic) {
            ObjectNode snapshot = MAPPER.createObjectNode();
            if (!replaced) {
                ArrayNode removed = snapshot.putArray("removedSubscriptions");
                for (Subscription sub : existing) {
                    String mark = INLINE_SUBSCRIPTION_PREFIX + sub.getSubscriptionArn();
                    if (attributesBefore.containsKey(mark) && !r.getAttributes().containsKey(mark)) {
                        removed.addObject().put("protocol", sub.getProtocol()).put("endpoint", sub.getEndpoint());
                    }
                }
            }
            snapshot.put("topicArn", topic.getTopicArn());
            snapshot.put("region", ctx.region());
            ObjectNode attrs = snapshot.putObject("attributes");
            priorAttributes.forEach((name, value) -> {
                if (value == null) {
                    attrs.putNull(name);
                } else {
                    attrs.put(name, value);
                }
            });
            added.forEach(arn -> snapshot.withArray("subscriptions").add(arn));
            if (changesTags) {
                snapshot.set(TAG_SNAPSHOT, tagSnapshot);
            }
            r.getAttributes().put(TOPIC_SNAPSHOT_ATTR, snapshot.toString());
        } else {
            r.getAttributes().remove(TOPIC_SNAPSHOT_ATTR);
        }
        // A topic the update only adopted, because its name already existed, is not deleted by a rollback.
        ReplacementCleanup.record(r, ctx, attributesBefore, replaced, created);
    }

    private boolean restoreTopic(StackResource resource, String topicArn, String region,
                                 Map<String, String> prior, Collection<String> addedSubscriptions,
                                 JsonNode tagSnapshot) {
        for (String arn : addedSubscriptions) {
            CfnDeletes.safeDelete("subscription", arn, () -> snsService.unsubscribe(arn, region), "NotFound");
            resource.getAttributes().remove(INLINE_SUBSCRIPTION_PREFIX + arn);
        }
        if (!snsService.topicExists(topicArn, region)) {
            return false;
        }
        applyTopicAttributes(topicArn, region, prior);
        if (tagSnapshot != null) {
            reconcileTags(topicArn, region, Ec2Tags.touchedKeys(tagSnapshot), CfnRollback.snapshotTags(tagSnapshot));
            Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, tagSnapshot);
        }
        return true;
    }

    /** Subscribes the endpoints of the inline subscriptions the update removed again, each under a new ARN. */
    private void restoreSubscriptionAttribute(String subscriptionArn, String name, String value, String region) {
        if ("FilterPolicy".equals(name)) {
            snsService.restoreSubscriptionFilterPolicy(subscriptionArn, value, region);
        } else {
            snsService.setSubscriptionAttribute(subscriptionArn, name, value, region);
        }
    }

    private void resubscribe(StackResource resource, JsonNode snapshot) {
        for (JsonNode removed : snapshot.path("removedSubscriptions")) {
            SnsService.SubscriptionCreation creation = snsService.subscribeWithStatus(
                    CfnRollback.snapshotText(snapshot, "topicArn"), CfnRollback.snapshotText(removed, "protocol"),
                    CfnRollback.snapshotText(removed, "endpoint"), CfnRollback.snapshotText(snapshot, "region"),
                    Map.of());
            if (creation.created()) {
                resource.getAttributes().put(
                        INLINE_SUBSCRIPTION_PREFIX + creation.subscription().getSubscriptionArn(), "true");
            }
        }
    }

    private void reconcileTags(String topicArn, String region, Collection<String> managedKeys,
                               Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired,
                dropped -> snsService.untagResource(topicArn, dropped, region),
                tags -> snsService.tagResource(topicArn, tags, region));
    }

    private void applyTopicAttributes(String topicArn, String region, Map<String, String> attributes) {
        attributes.forEach((name, value) -> {
            if (value == null) {
                snsService.removeTopicAttribute(topicArn, name, region);
            } else {
                snsService.setTopicAttributes(topicArn, name, value, region);
            }
        });
    }

    private void reconcileInlineSubscriptions(StackResource r, String topicArn, String region,
                                              List<SubscriptionTarget> desired, List<Subscription> existing,
                                              Set<String> added) {
        for (SubscriptionTarget target : desired) {
            SnsService.SubscriptionCreation creation = snsService.subscribeWithStatus(
                    topicArn, target.protocol(), target.endpoint(), region, Map.of());
            Subscription sub = creation.subscription();
            if (creation.created()) {
                added.add(sub.getSubscriptionArn());
                r.getAttributes().put(INLINE_SUBSCRIPTION_PREFIX + sub.getSubscriptionArn(), "true");
            }
        }
        for (Subscription sub : existing) {
            String key = INLINE_SUBSCRIPTION_PREFIX + sub.getSubscriptionArn();
            if (r.getAttributes().containsKey(key)
                    && desired.stream().noneMatch(target -> target.matches(sub))) {
                snsService.unsubscribe(sub.getSubscriptionArn(), region);
                r.getAttributes().remove(key);
            }
        }
        r.getAttributes().keySet().removeIf(key -> key.startsWith(INLINE_SUBSCRIPTION_PREFIX)
                && existing.stream().noneMatch(sub -> key.equals(INLINE_SUBSCRIPTION_PREFIX
                + sub.getSubscriptionArn())) && !added.contains(key.substring(INLINE_SUBSCRIPTION_PREFIX.length())));
    }

    private record SubscriptionTarget(String protocol, String endpoint) {
        private boolean matches(Subscription subscription) {
            return Objects.equals(protocol, subscription.getProtocol())
                    && Objects.equals(endpoint, subscription.getEndpoint());
        }
    }

    private void provisionSubscription(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String topicArn = ctx.engine().resolve(props.path("TopicArn"));
        String protocol = ctx.engine().resolve(props.path("Protocol"));
        String endpoint = ctx.engine().resolve(props.path("Endpoint"));

        Map<String, String> attributes = new HashMap<>();
        // FilterPolicy and RedrivePolicy are JSON documents, so they go through
        // resolveJsonAttribute, which serializes the resolved node once. Passing them through the
        // scalar resolve() instead would hand SNS a re-encoded string and break filtering.
        if (props.has("FilterPolicy") && !props.path("FilterPolicy").isNull()) {
            attributes.put("FilterPolicy", ctx.engine().resolveJsonAttribute(props.path("FilterPolicy")));
        }
        if (props.has("FilterPolicyScope")) {
            attributes.put("FilterPolicyScope", ctx.engine().resolve(props.path("FilterPolicyScope")));
        }
        if (props.has("RawMessageDelivery")) {
            attributes.put("RawMessageDelivery", ctx.engine().resolve(props.path("RawMessageDelivery")));
        }
        if (props.hasNonNull("SubscriptionRoleArn")) {
            attributes.put("SubscriptionRoleArn", ctx.engine().resolve(props.path("SubscriptionRoleArn")));
        }
        if (props.has("RedrivePolicy") && !props.path("RedrivePolicy").isNull()) {
            attributes.put("RedrivePolicy", ctx.engine().resolveJsonAttribute(props.path("RedrivePolicy")));
        }

        String subscriptionArn;
        // TopicArn, Protocol and Endpoint are create-only in the registry, so the engine's change decides
        // whether this update replaces the subscription; the displaced one is removed once it commits.
        boolean inPlace = ctx.isUpdate() && !ctx.changes(SUBSCRIPTION, props).requiresReplacement();
        boolean created = true;
        if (inPlace) {
            subscriptionArn = ctx.priorPhysicalId();
            // A subscription removed outside the stack is not updated or adopted: NotFound before any write.
            Map<String, String> live = new HashMap<>(
                    snsService.getSubscriptionAttributes(subscriptionArn, ctx.region()));
            // That call leaves out a scope stored without a filter policy, so the stored attributes go over it.
            snsService.listSubscriptionsByTopic(topicArn, ctx.region()).stream()
                    .filter(stored -> subscriptionArn.equals(stored.getSubscriptionArn()))
                    .forEach(stored -> live.putAll(stored.getAttributes()));
            Map<String, String> prior = new LinkedHashMap<>();
            CfnRollback.guarded(r, ctx, false, () -> { },
                    () -> prior.forEach((name, value) ->
                            restoreSubscriptionAttribute(subscriptionArn, name, value, ctx.region())),
                    () -> {
                        for (String name : SUBSCRIPTION_ATTRIBUTES) {
                            if (attributes.containsKey(name) || ctx.previouslyDeclared(name)) {
                                String unset = SUBSCRIPTION_DEFAULTS.getOrDefault(name, "");
                                snsService.setSubscriptionAttribute(subscriptionArn, name,
                                        attributes.getOrDefault(name, unset), ctx.region());
                                prior.put(name, Objects.requireNonNullElse(live.get(name), unset));
                            }
                        }
                    });
            ObjectNode snapshot = MAPPER.createObjectNode();
            snapshot.put("subscriptionArn", subscriptionArn);
            snapshot.put("region", ctx.region());
            ObjectNode attrs = snapshot.putObject("attributes");
            prior.forEach(attrs::put);
            r.getAttributes().put(SUBSCRIPTION_SNAPSHOT_ATTR, snapshot.toString());
        } else {
            SnsService.SubscriptionCreation creation =
                    snsService.subscribeWithStatus(topicArn, protocol, endpoint, ctx.region(), attributes);
            subscriptionArn = creation.subscription().getSubscriptionArn();
            created = creation.created();
            r.getAttributes().remove(SUBSCRIPTION_SNAPSHOT_ATTR);
        }
        r.setPhysicalId(subscriptionArn);
        r.getAttributes().put("Arn", subscriptionArn);
        // A subscription the update only adopted, because another one already had these values, is not
        // deleted by a rollback.
        ReplacementCleanup.record(r, ctx, attributesBefore, ctx.isUpdate() && !inPlace, created);
    }

    /**
     * A topic policy is not an entity of its own. It writes the Policy attribute of every topic the
     * template lists, so re-applying on UpdateStack is what an update means, and the physical id
     * only has to stay put across updates, as with {@code AWS::SQS::QueuePolicy}. {@code Ref} and
     * {@code Fn::GetAtt Id} both return that id.
     */
    private void provisionTopicPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        List<String> topics = ctx.resolveStringList(props, "Topics");
        if (topics.isEmpty()) {
            throw new AwsException("ValidationError",
                    "AWS::SNS::TopicPolicy requires at least one topic ARN in Topics.", 400);
        }
        if (props == null || !props.hasNonNull("PolicyDocument")) {
            throw new AwsException("ValidationError", "AWS::SNS::TopicPolicy requires a PolicyDocument.", 400);
        }
        // The document is JSON with intrinsics inside (topic ARNs in Resource, typically), so it
        // goes through resolveJsonAttribute like FilterPolicy above rather than the scalar resolve.
        String policy = ctx.engine().resolveJsonAttribute(props.path("PolicyDocument"));
        for (String topicArn : topics) {
            snsService.setTopicAttributes(topicArn, "Policy", policy, ctx.region());
        }
        String id = ctx.isUpdate()
                ? ctx.priorPhysicalId()
                : "topic-policy-" + UUID.randomUUID().toString().substring(0, 8);
        r.setPhysicalId(id);
        r.getAttributes().put("Id", id);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case TOPIC -> CfnDeletes.safeDelete("topic", physicalId,
                    () -> snsService.deleteTopic(physicalId, region), "NotFound");
            case SUBSCRIPTION -> CfnDeletes.safeDelete("subscription", physicalId,
                    () -> snsService.unsubscribe(physicalId, region), "NotFound");
            // No entity to remove; the topics keep the last policy written.
            case TOPIC_POLICY -> { }
            default -> throw new IllegalStateException(
                    "SnsCfnProvisioner cannot delete " + resourceType);
        }
    }
}
