package io.floci.aws.core.common;

import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The tagging permission of the service that owns a resource, which the Resource Groups Tagging API's TagResources
 * and UntagResources need on each resource beside their own: "In addition to the tag:TagResources permission required
 * by this operation, you must also have the tagging permission defined by the service that created the resource". Read
 * once from the vendored {@code aws/iam-tagging-api-actions.json}, which {@code tools/aws/regen_iam_tagging_api_actions.py}
 * generates from AWS's Service Reference.
 *
 * <p>A resource is looked up by its ARN's service segment and the resource type of that namespace whose ARN format it
 * fits ({@link IamConditionContextResolver#resourceType}), as its {@code aws:ResourceTag} keys are; a namespace whose
 * tagging actions name no resource type is looked up as its {@code *} type. Each side lists candidates any one of which
 * will do, each an action of the service's own API that tags the resource, and {@code also} the actions it needs on
 * top, every one of them ("to tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging permission"),
 * checked where the candidates are unless the entry's {@code alsoOn} is {@code arn}: on the resource itself, with its
 * own {@code aws:ResourceTag} keys (API Gateway: "To update the tags for a resource, the user must have PATCH
 * permissions for that resource"). The file gives an action a side only where a vendored AWS source says which it is, so
 * it does not know every type's: a write on a resource it gives no action for is checked for its own {@code tag:}
 * permission alone.
 *
 * <p>A missing or malformed resource is a build defect, so loading fails with {@link IllegalStateException} rather
 * than leaving every resource unchecked.
 */
public final class TaggingApiActions {

    static final String RESOURCE_NAME = "aws/iam-tagging-api-actions.json";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ANY_TYPE = "*";
    private static final String REQUEST_TAG_PREFIX = IamGlobalConditionKeys.tagKeyPrefix(ValueSource.REQUEST_TAG);
    /** Each tag's key as the Service Reference lists it, the tag's own key a placeholder. */
    private static final String REQUEST_TAG = REQUEST_TAG_PREFIX + "${TagKey}";
    private static final String TAG_KEYS = IamGlobalConditionKeys.key(ValueSource.REQUEST_TAG_KEYS);
    private static final Pattern ACTION = Pattern.compile("[a-z0-9-]+:[A-Za-z0-9]+");
    private static final String ALSO_ON_ARN = "arn";
    private static final Set<String> ENTRY_KEYS = Set.of("tag", "untag", "requestKeys", "also", "alsoOn", "on",
            "byPath");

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
     * What a write needs on one side of one resource: any one of {@code candidates}, each checked on
     * {@code checkedOn}, and every one of {@code also}, each checked on {@code alsoOn}.
     *
     * @param checkedOn   the resource the candidates are checked on: the ARN itself, {@code *} for a namespace whose
     *                    tagging actions name no resource type, or another resource the service authorizes tagging
     *                    on, API Gateway's {@code /tags/<URL-encoded ARN>}
     * @param alsoOn      the resource {@code also} is checked on: {@code checkedOn}, or the ARN itself where the
     *                    service authorizes the update on the resource (API Gateway's {@code PATCH})
     * @param requestKeys the request-tag keys the Service Reference lists for each action, of
     *                    {@code aws:RequestTag/${TagKey}} and {@code aws:TagKeys}
     */
    public record Needed(Side side, String checkedOn, List<String> candidates, List<String> also, String alsoOn,
                         Map<String, List<String>> requestKeys) {

        /**
         * The condition keys the write gives {@code action}: for a tag, {@code aws:RequestTag/<key>} for each tag and
         * {@code aws:TagKeys} holding their keys; for an untag, {@code aws:TagKeys} holding the keys it removes; each
         * only where the Service Reference lists it for the action or the resource's type. A tag's keys are the ones a
         * request passing those tags carries ({@link TagOnCreate#requestTagContext(Map)}). Nothing else: the tagging
         * API makes nothing, so a key a create has, such as {@code ec2:CreateAction}, is not given.
         */
        public Map<String, List<String>> conditions(String action, Map<String, String> tags, List<String> tagKeys) {
            List<String> listed = requestKeys.getOrDefault(action, List.of());
            Map<String, List<String>> conditions = new LinkedHashMap<>();
            if (side == Side.TAG && tags != null) {
                TagOnCreate.requestTagContext(tags).forEach((key, values) -> {
                    if (listed.contains(key.startsWith(REQUEST_TAG_PREFIX) ? REQUEST_TAG : key)) {
                        conditions.put(key, values);
                    }
                });
            } else if (side == Side.UNTAG && tagKeys != null && listed.contains(TAG_KEYS)) {
                conditions.put(TAG_KEYS, List.copyOf(tagKeys));
            }
            return conditions;
        }
    }

    private TaggingApiActions() {
    }

    /**
     * What a write on {@code side} needs on the resource {@code arn} names; empty where the file gives its type no
     * action for the side, or the ARN fits no type the file reads.
     */
    public static Optional<Needed> needed(String arn, Side side) {
        return Holder.TABLE.needed(arn, side);
    }

    private static final class Holder {
        static final Table TABLE = VendoredResources.read(RESOURCE_NAME, "IAM tagging API action table",
                TaggingApiActions::parse);
    }

    /**
     * One type's entry: each side's candidates, those of each path prefix, what they are checked on, and whether
     * {@code also} is checked on the resource itself ({@code alsoOnArn}) rather than there.
     */
    record Entry(Map<Side, List<String>> sides, Map<Side, List<String>> also, boolean alsoOnArn, String on,
                 Map<String, Map<Side, List<String>>> byPath, Map<String, List<String>> requestKeys) {
    }

    /** The file's entries by namespace and type. */
    record Table(Map<String, Map<String, Entry>> namespaces) {

        Optional<Needed> needed(String arn, Side side) {
            if (arn == null || !AwsArnUtils.isArn(arn)) {
                return Optional.empty();
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            String namespace = parsed.service();
            String type = IamConditionContextResolver.resourceType(namespace, arn);
            Map<String, Entry> types = namespaces.getOrDefault(namespace, Map.of());
            Entry entry = type != null && types.containsKey(type) ? types.get(type) : types.get(ANY_TYPE);
            if (entry == null) {
                return Optional.empty();
            }
            List<String> candidates = entry.sides().getOrDefault(side, List.of());
            String path = parsed.resource();
            for (Map.Entry<String, Map<Side, List<String>>> prefixed : entry.byPath().entrySet()) {
                if (path.startsWith(prefixed.getKey()) && prefixed.getValue().containsKey(side)) {
                    candidates = prefixed.getValue().get(side);
                }
            }
            if (candidates.isEmpty()) {
                return Optional.empty();
            }
            String checked = checkedOn(entry.on(), parsed, arn);
            return Optional.of(new Needed(side, checked, candidates, entry.also().getOrDefault(side, List.of()),
                    entry.alsoOnArn() ? arn : checked, entry.requestKeys()));
        }

        /**
         * The resource a type's actions are checked on: the ARN itself, {@code *}, or an ARN format filled from the
         * ARN's partition, Region and account, and the ARN itself URL-encoded where the format names it
         * {@code UrlEncodedResourceARN}.
         */
        private static String checkedOn(String on, AwsArnUtils.Arn parsed, String arn) {
            if (on == null) {
                return arn;
            }
            if (ANY_TYPE.equals(on)) {
                return ANY_TYPE;
            }
            return on.replace("${Partition}", parsed.partition())
                    .replace("${Region}", parsed.region())
                    .replace("${Account}", parsed.accountId())
                    .replace("${UrlEncodedResourceARN}", SigV4Canonicalization.uriEncode(arn));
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
        Map<Side, List<String>> sides = new LinkedHashMap<>();
        for (Side side : Side.values()) {
            sides.put(side, actions(where + " " + side.key(), node.path(side.key()), true));
        }
        if (sides.values().stream().allMatch(List::isEmpty)) {
            throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " no action on either side");
        }
        Map<Side, List<String>> also = bySide(where + " also", node.path("also"));
        JsonNode alsoOn = node.path("alsoOn");
        if (!alsoOn.isMissingNode() && (!ALSO_ON_ARN.equals(JsonNodes.asText(alsoOn, "")) || also.isEmpty())) {
            throw new IllegalStateException(RESOURCE_NAME + " checks " + where + "'s also on something other than "
                    + ALSO_ON_ARN + ", or gives it no also");
        }
        Map<String, Map<Side, List<String>>> byPath = new LinkedHashMap<>();
        JsonNode paths = node.path("byPath");
        if (!paths.isMissingNode()) {
            if (!paths.isObject()) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " byPath as no map");
            }
            paths.properties().forEach(path -> {
                if (!path.getKey().startsWith("/")) {
                    throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " a path prefix "
                            + path.getKey() + " not starting with /");
                }
                byPath.put(path.getKey(), bySide(where + " " + path.getKey(), path.getValue()));
            });
        }
        JsonNode on = node.path("on");
        String checkedOn = on.isMissingNode() ? null : JsonNodes.asText(on, "");
        if (checkedOn != null && !ANY_TYPE.equals(checkedOn) && !AwsArnUtils.looksLikeArn(checkedOn)) {
            throw new IllegalStateException(RESOURCE_NAME + " checks " + where + " on neither * nor an ARN format");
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
        return new Entry(Map.copyOf(sides), Map.copyOf(also), !alsoOn.isMissingNode(), checkedOn, Map.copyOf(byPath),
                Map.copyOf(requestKeys));
    }

    private static Map<Side, List<String>> bySide(String where, JsonNode node) {
        Map<Side, List<String>> found = new LinkedHashMap<>();
        if (node.isMissingNode()) {
            return found;
        }
        if (!node.isObject()) {
            throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " as no map of sides");
        }
        node.properties().forEach(side -> {
            Side named = Side.of(side.getKey());
            if (named == null) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " the side " + side.getKey()
                        + ", which is neither tag nor untag");
            }
            found.put(named, actions(where + " " + side.getKey(), side.getValue(), false));
        });
        return found;
    }

    private static List<String> actions(String where, JsonNode node, boolean mayBeEmpty) {
        List<String> found = strings(where, node);
        if (found.isEmpty() && !mayBeEmpty) {
            throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " no action");
        }
        for (String action : found) {
            if (!ACTION.matcher(action).matches()) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + where + " " + action
                        + ", which is no action");
            }
        }
        return found;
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
