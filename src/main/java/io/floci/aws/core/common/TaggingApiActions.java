package io.floci.aws.core.common;

import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The permissions of the service that owns a resource, which the Resource Groups Tagging API's TagResources and
 * UntagResources need on each resource beside their own: "In addition to the tag:TagResources permission required
 * by this operation, you must also have the tagging permission defined by the service that created the resource". Read
 * once from the vendored {@code aws/iam-tagging-api-actions.json}, which
 * {@code tools/aws/regen_iam_tagging_api_actions.py} generates from AWS's Service Reference.
 *
 * <p>A resource is looked up by its ARN's service segment and the resource type of that namespace whose ARN format it
 * fits ({@link IamConditionContextResolver#resourceType}), as its {@code aws:ResourceTag} keys are. Its entry gives
 * each side the actions a write needs, every one checked on the resource itself: the action of the service's own API
 * that tags or untags it, and any other a tagging API page says the type also needs ({@code s3:GetBucketTagging} to
 * tag a bucket). The file gives an action a side only where the tagging API's own pages do, so it does not know every
 * type's: a write on a side of a resource it gives no action for is checked for its own {@code tag:} permission alone.
 *
 * <p>A missing or malformed resource is a build defect, so loading fails with {@link IllegalStateException} rather
 * than leaving every resource unchecked.
 */
public final class TaggingApiActions {

    static final String RESOURCE_NAME = "aws/iam-tagging-api-actions.json";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REQUEST_TAG_PREFIX = IamGlobalConditionKeys.tagKeyPrefix(ValueSource.REQUEST_TAG);
    /** Each tag's key as the Service Reference lists it, the tag's own key a placeholder. */
    private static final String REQUEST_TAG = REQUEST_TAG_PREFIX + "${TagKey}";
    private static final String TAG_KEYS = IamGlobalConditionKeys.key(ValueSource.REQUEST_TAG_KEYS);
    private static final Pattern ACTION = Pattern.compile("[a-z0-9-]+:[A-Za-z0-9]+");
    private static final Set<String> ENTRY_KEYS = Set.of("tag", "untag", "requestKeys");

    /** The side of a resource's tagging a write needs: adding tags, or removing them. */
    public enum Side {
        TAG("tag"), UNTAG("untag");

        private final String key;

        Side(String key) {
            this.key = key;
        }

        /** The side the file names {@code key}: {@code tag} or {@code untag}; null for any other. */
        public static Side of(String key) {
            for (Side side : values()) {
                if (side.key.equals(key)) {
                    return side;
                }
            }
            return null;
        }

        public String key() {
            return key;
        }
    }

    /**
     * One action a write needs on one side of one resource: {@code action} on the resource itself.
     *
     * @param requestKeys the request-tag keys the Service Reference lists for the action, of
     *                    {@code aws:RequestTag/${TagKey}} and {@code aws:TagKeys}
     */
    public record Needed(Side side, String action, List<String> requestKeys) {

        /**
         * The condition keys the write gives the action: for a tag, {@code aws:RequestTag/<key>} for each tag and
         * {@code aws:TagKeys} holding their keys; for an untag, {@code aws:TagKeys} holding the keys it removes; each
         * only where the Service Reference lists it for the action or the resource's type. A tag's keys are the ones a
         * request passing those tags carries ({@link TagOnCreate#requestTagContext(Map)}). Nothing else: the tagging
         * API makes nothing, so a key a create has, such as {@code ec2:CreateAction}, is not given.
         */
        public Map<String, List<String>> conditions(Map<String, String> tags, List<String> tagKeys) {
            Map<String, List<String>> conditions = new LinkedHashMap<>();
            if (side == Side.TAG && tags != null) {
                TagOnCreate.requestTagContext(tags).forEach((key, values) -> {
                    if (requestKeys.contains(key.startsWith(REQUEST_TAG_PREFIX) ? REQUEST_TAG : key)) {
                        conditions.put(key, values);
                    }
                });
            } else if (side == Side.UNTAG && tagKeys != null && requestKeys.contains(TAG_KEYS)) {
                conditions.put(TAG_KEYS, List.copyOf(tagKeys));
            }
            return conditions;
        }
    }

    private TaggingApiActions() {
    }

    /**
     * What a write on {@code side} needs on the resource {@code arn} names, every action of it; empty where the file
     * gives its type no action for the side, or the ARN fits no type the file reads.
     */
    public static List<Needed> needed(String arn, Side side) {
        return Holder.TABLE.needed(arn, side);
    }

    private static final class Holder {
        static final Table TABLE = VendoredResources.read(RESOURCE_NAME, "IAM tagging API action table",
                TaggingApiActions::parse);
    }

    /** One type's entry: the actions of each side it has any for, and the request-tag keys of each action. */
    record Entry(Map<Side, List<String>> actions, Map<String, List<String>> requestKeys) {
    }

    /** The file's entries by namespace and type. */
    record Table(Map<String, Map<String, Entry>> namespaces) {

        List<Needed> needed(String arn, Side side) {
            if (arn == null || !AwsArnUtils.isArn(arn)) {
                return List.of();
            }
            String namespace = AwsArnUtils.parse(arn).service();
            String type = IamConditionContextResolver.resourceType(namespace, arn);
            Entry entry = type == null ? null : namespaces.getOrDefault(namespace, Map.of()).get(type);
            return entry == null ? List.of() : entry.actions().getOrDefault(side, List.of()).stream()
                    .map(action -> new Needed(side, action, entry.requestKeys().getOrDefault(action, List.of())))
                    .toList();
        }
    }

    static Table parse(InputStream in) throws IOException {
        JsonNode document = MAPPER.readTree(in);
        JsonNode namespaces = document.path("namespaces");
        if (!namespaces.isObject() || namespaces.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " carries no namespaces");
        }
        Map<String, Map<String, Entry>> entries = new LinkedHashMap<>();
        namespaces.properties().forEach(namespace -> {
            if (!namespace.getValue().isObject() || namespace.getValue().isEmpty()) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + namespace.getKey() + " no types");
            }
            Map<String, Entry> types = new LinkedHashMap<>();
            namespace.getValue().properties().forEach(type ->
                    types.put(type.getKey(), entry(namespace.getKey() + " " + type.getKey(), type.getValue())));
            entries.put(namespace.getKey(), Map.copyOf(types));
        });
        return new Table(Map.copyOf(entries));
    }

    private static Entry entry(String where, JsonNode node) {
        if (!node.isObject()) {
            throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " as something other than an entry");
        }
        node.properties().forEach(field -> {
            if (!ENTRY_KEYS.contains(field.getKey())) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " an unknown member "
                        + field.getKey());
            }
        });
        Map<Side, List<String>> actions = new LinkedHashMap<>();
        for (Side side : Side.values()) {
            JsonNode needed = node.path(side.key());
            if (needed.isMissingNode()) {
                continue;
            }
            List<String> listed = strings(where + " " + side.key(), needed);
            if (listed.isEmpty() || !listed.stream().allMatch(action -> ACTION.matcher(action).matches())) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " " + side.key() + " " + needed
                        + ", which is no list of actions");
            }
            actions.put(side, listed);
        }
        if (actions.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " no action on either side");
        }
        Map<String, List<String>> requestKeys = new LinkedHashMap<>();
        JsonNode keys = node.path("requestKeys");
        if (!keys.isMissingNode()) {
            if (!keys.isObject()) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " requestKeys as no map");
            }
            keys.properties().forEach(action -> {
                List<String> listed = strings(where + " requestKeys " + action.getKey(), action.getValue());
                if (!listed.stream().allMatch(key -> REQUEST_TAG.equals(key) || TAG_KEYS.equals(key))) {
                    throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " request keys other than "
                            + REQUEST_TAG + " and " + TAG_KEYS);
                }
                requestKeys.put(action.getKey(), listed);
            });
        }
        return new Entry(Map.copyOf(actions), Map.copyOf(requestKeys));
    }

    private static List<String> strings(String where, JsonNode node) {
        if (!node.isArray()) {
            throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " as no list");
        }
        List<String> found = new ArrayList<>();
        for (JsonNode each : node) {
            if (!each.isString()) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " a member that is no string");
            }
            found.add(each.asString());
        }
        return List.copyOf(found);
    }
}
