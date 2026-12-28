package io.floci.aws.services.amplifyuibuilder;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplifyuibuilder.model.UiEntity;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Amplify UI Builder's components, forms and themes and the feature flags of an app's environment, kept per account
 * and Region. Neither the app nor the environment has to exist.
 *
 * <p>The refusals and answers follow what AWS answered in the checks of aws/aws-emulator-evaluation-suite.
 */
@ApplicationScoped
public class AmplifyUiBuilderService implements Resettable, TagHandler {

    static final String SERVICE = "amplifyuibuilder";

    /** The three kinds of entity: the segment of their paths, and their name in the operations and requests. */
    public enum Kind {
        COMPONENT("components", "Component"),
        FORM("forms", "Form"),
        THEME("themes", "Theme");

        private final String segment;
        private final String title;

        Kind(String segment, String title) {
            this.segment = segment;
            this.title = title;
        }

        public static Kind of(String segment) {
            for (Kind kind : values()) {
                if (kind.segment.equals(segment)) {
                    return kind;
                }
            }
            throw new IllegalArgumentException("Unknown kind of entity " + segment);
        }

        String segment() {
            return segment;
        }

        private String member() {
            return title.toLowerCase(Locale.ROOT);
        }
    }

    /**
     * The flags GetMetadata answers. AWS answered {@code autoGenerateForms} and {@code isGraphQLEnabled} as true before
     * any was written; no source says what the other three start as.
     */
    private static final Map<String, String> FEATURES = Map.of("autoGenerateForms", "true",
            "autoGenerateViews", "true", "isRelationshipSupported", "true", "isNonModelSupported", "true",
            "isGraphQLEnabled", "true");
    static final String ITEM_NOT_FOUND = "The item specified was not found";
    private static final int MAX_PER_PAGE = 100;
    private static final Pattern TAGGABLE =
            Pattern.compile("app/([^/]+)/environment/([^/]+)/(components|forms|themes)/([^/]+)");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AccountAwareStorageBackend<UiEntity> entities;
    private final AccountAwareStorageBackend<Map<String, String>> flags;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Object lock = new Object();

    @Inject
    public AmplifyUiBuilderService(StorageFactory storageFactory, RegionResolver regionResolver, Clock clock) {
        this(storageFactory.create(SERVICE, "amplifyuibuilder-entities.json",
                        new TypeReference<Map<String, UiEntity>>() {}),
                storageFactory.create(SERVICE, "amplifyuibuilder-flags.json",
                        new TypeReference<Map<String, Map<String, String>>>() {}),
                regionResolver, clock);
    }

    AmplifyUiBuilderService(AccountAwareStorageBackend<UiEntity> entities,
                            AccountAwareStorageBackend<Map<String, String>> flags, RegionResolver regionResolver,
                            Clock clock) {
        this.entities = entities;
        this.flags = flags;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    // -------------------------------------------------------------- entities

    /** The entity as its create answers it, which knows no {@code modifiedAt} yet. */
    public ObjectNode create(Kind kind, String appId, String environment, JsonNode body, String region) {
        checkTagKeys(body.path("tags").propertyNames());
        String member = kind.member() + "ToCreate";
        ObjectNode content = checked("Create" + kind.title, member, scope(appId, environment), body);
        checkName(kind, content);
        Map<String, String> tags = takeTags(content);
        synchronized (lock) {
            List<UiEntity> others = of(kind, appId, environment, region);
            checkNameIsFree(others, content, null);
            long order = others.isEmpty() ? 1 : others.getLast().order() + 1;
            String now = timestamp(clock);
            UiEntity entity = new UiEntity(region, appId, environment, kind.segment, UUID.randomUUID().toString(),
                    order, content, tags, now, now);
            entities.put(key(entity), entity);
            ObjectNode created = describe(entity);
            created.remove("modifiedAt");
            return created;
        }
    }

    public ObjectNode get(Kind kind, String appId, String environment, String id, String region) {
        AmplifyUiBuilderRequestShapes.check("Get" + kind.title, scope(appId, environment).put("id", id));
        return describe(require(kind, appId, environment, id, region, ITEM_NOT_FOUND));
    }

    /** Replaces what the entity holds: a member the update leaves out is gone, as recorded for a form. */
    public ObjectNode update(Kind kind, String appId, String environment, String id, JsonNode body, String region) {
        ObjectNode content = checked("Update" + kind.title, "updated" + kind.title,
                scope(appId, environment).put("id", id), body);
        content.remove("id");
        synchronized (lock) {
            UiEntity current = require(kind, appId, environment, id, region, ITEM_NOT_FOUND);
            if (!content.has("name")) {
                content.set("name", current.content().path("name"));
            }
            checkName(kind, content);
            checkNameIsFree(of(kind, appId, environment, region), content, id);
            UiEntity updated = current.withContent(content, timestamp(clock));
            entities.put(key(updated), updated);
            return describe(updated);
        }
    }

    public ObjectNode delete(Kind kind, String appId, String environment, String id, String region) {
        AmplifyUiBuilderRequestShapes.check("Delete" + kind.title, scope(appId, environment).put("id", id));
        synchronized (lock) {
            entities.delete(key(require(kind, appId, environment, id, region, "Unable to find item to delete")));
        }
        return MAPPER.createObjectNode().put("id", id);
    }

    /** A page of summaries, in the order the entities were created. */
    public ObjectNode list(Kind kind, String appId, String environment, Integer maxResults, String nextToken,
                           String region) {
        ObjectNode request = scope(appId, environment);
        if (maxResults != null) {
            request.put("maxResults", maxResults);
        }
        AmplifyUiBuilderRequestShapes.check("List" + kind.title + "s", request);
        return page(kind, appId, environment, maxResults, nextToken, region, this::summarize);
    }

    /** A page of whole entities. */
    public ObjectNode export(Kind kind, String appId, String environment, String nextToken, String region) {
        AmplifyUiBuilderRequestShapes.check("Export" + kind.title + "s", scope(appId, environment));
        return page(kind, appId, environment, null, nextToken, region, UnaryOperator.identity());
    }

    private ObjectNode page(Kind kind, String appId, String environment, Integer maxResults, String nextToken,
                            String region, UnaryOperator<ObjectNode> view) {
        PaginatedResult<UiEntity> page = paginate(of(kind, appId, environment, region), UiEntity::order, maxResults,
                nextToken, String.join("/", kind.segment, region, appId, environment));
        return answer(page, entity -> view.apply(describe(entity)));
    }

    /** All entities of a kind, whole. */
    ArrayNode all(Kind kind, String appId, String environment, String region) {
        ArrayNode whole = MAPPER.createArrayNode();
        of(kind, appId, environment, region).forEach(entity -> whole.add(describe(entity)));
        return whole;
    }

    static <T> PaginatedResult<T> paginate(List<T> items, ToLongFunction<T> order, Integer maxResults,
                                           String nextToken, String scope) {
        return Pagination.paginate(items, item -> "%019d".formatted(order.applyAsLong(item)),
                maxResults == null ? MAX_PER_PAGE : maxResults,
                nextToken == null || nextToken.isEmpty() ? null : nextToken, scope,
                invalid -> untyped(400, "Invalid nextToken"));
    }

    static <T> ObjectNode answer(PaginatedResult<T> page, Function<T, ObjectNode> view) {
        ObjectNode answer = MAPPER.createObjectNode();
        ArrayNode listed = answer.putArray("entities");
        page.items().forEach(item -> listed.add(view.apply(item)));
        if (page.nextToken() != null) {
            answer.put("nextToken", page.nextToken());
        }
        return answer;
    }

    /** The entity as it is stored, for {@link #restore}. */
    public UiEntity stored(Kind kind, String appId, String environment, String id, String region) {
        return require(kind, appId, environment, id, region, ITEM_NOT_FOUND);
    }

    /** Puts an entity that is still there back to what it was. */
    public void restore(UiEntity prior) {
        synchronized (lock) {
            require(Kind.of(prior.kind()), prior.appId(), prior.environmentName(), prior.id(), prior.region(),
                    ITEM_NOT_FOUND);
            entities.put(key(prior), prior);
        }
    }

    public String arnOf(UiEntity entity) {
        return regionResolver.buildArn(SERVICE, entity.region(), "app/" + entity.appId() + "/environment/"
                + entity.environmentName() + "/" + entity.kind() + "/" + entity.id());
    }

    // -------------------------------------------------------------- metadata

    public ObjectNode metadata(String appId, String environment, String region) {
        AmplifyUiBuilderRequestShapes.check("GetMetadata", scope(appId, environment));
        Map<String, String> features = new TreeMap<>(FEATURES);
        flags.get(flagsKey(region, appId, environment)).ifPresent(features::putAll);
        ObjectNode answer = MAPPER.createObjectNode();
        answer.set("features", MAPPER.valueToTree(features));
        return answer;
    }

    public void putFlag(String appId, String environment, String feature, JsonNode body, String region) {
        ObjectNode sent = checked("PutMetadataFlag", "body", scope(appId, environment).put("featureName", feature),
                body);
        if (!FEATURES.containsKey(feature)) {
            throw untyped(400, "Feature " + feature + " is not valid");
        }
        String key = flagsKey(region, appId, environment);
        synchronized (lock) {
            Map<String, String> changed = new HashMap<>(flags.get(key).orElse(Map.of()));
            changed.put(feature, sent.path("newValue").stringValue());
            flags.put(key, changed);
        }
    }

    // ------------------------------------------------------------------ tags

    @Override
    public String serviceKey() {
        return SERVICE;
    }

    @Override
    public void checkTagRequest(String arn, JsonNode request) {
        checkTagKeys(request.path("tags").propertyNames());
        ObjectNode sent = MAPPER.createObjectNode().put("resourceArn", arn);
        if (request.has("tags")) {
            sent.set("tags", request.path("tags"));
        }
        AmplifyUiBuilderRequestShapes.check("TagResource", sent);
    }

    static void checkTagKeys(Collection<String> keys) {
        for (String key : keys) {
            if (key.toLowerCase(Locale.ROOT).startsWith("aws:")) {
                throw new AwsException(AmplifyUiBuilderRequestShapes.INVALID, "Invalid tag key. Customers cannot set"
                        + " tag keys starting with aws: (case insensitive)", 400);
            }
        }
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return served(region, arn).tags();
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        checkTagKeys(tags.keySet());
        retag(region, arn, current -> {
            current.putAll(tags);
            return current;
        });
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        retag(region, arn, current -> {
            tagKeys.forEach(current::remove);
            return current;
        });
    }

    private void retag(String region, String arn, UnaryOperator<Map<String, String>> change) {
        synchronized (lock) {
            UiEntity entity = served(region, arn);
            entities.put(key(entity), entity.withTags(change.apply(new TreeMap<>(entity.tags()))));
        }
    }

    /** The tags of the entity {@code arn} names, in the account it names, empty when there is none. */
    Map<String, String> storedTags(String arn) {
        return named(AwsArnUtils.parse(arn)).map(UiEntity::tags).orElse(Map.of());
    }

    /** What the ARN of a tag request names, which is of the account, Region and partition the request reaches. */
    private UiEntity served(String region, String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return named(parsed).filter(entity -> entity.region().equals(region)
                        && regionResolver.getAccountId().equals(parsed.accountId()))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Resource was not found", 404));
    }

    private Optional<UiEntity> named(AwsArnUtils.Arn parsed) {
        Matcher resource = TAGGABLE.matcher(parsed.resource());
        if (!resource.matches() || !regionResolver.partitionForRegion(parsed.region()).equals(parsed.partition())) {
            return Optional.empty();
        }
        return entities.getForAccount(parsed.accountId(), key(parsed.region(), resource.group(3), resource.group(4)))
                .filter(entity -> entity.appId().equals(resource.group(1))
                        && entity.environmentName().equals(resource.group(2)));
    }

    // --------------------------------------------------------------- helpers

    @Override
    public void clear() {
        entities.clear();
        flags.clear();
    }

    /** The body of {@code operation}, its member {@code member}, checked and without what the model does not name. */
    static ObjectNode checked(String operation, String member, ObjectNode request, JsonNode body) {
        request.set(member, withoutNulls(body));
        AmplifyUiBuilderRequestShapes.check(operation, request);
        return (ObjectNode) AmplifyUiBuilderRequestShapes.modeled(operation, request).path(member);
    }

    private static JsonNode withoutNulls(JsonNode node) {
        if (node.isObject()) {
            ObjectNode kept = MAPPER.createObjectNode();
            node.properties().forEach(member -> {
                if (!member.getValue().isNull()) {
                    kept.set(member.getKey(), withoutNulls(member.getValue()));
                }
            });
            return kept;
        }
        if (node.isArray()) {
            ArrayNode kept = MAPPER.createArrayNode();
            node.forEach(item -> kept.add(withoutNulls(item)));
            return kept;
        }
        return node;
    }

    static ObjectNode scope(String appId, String environment) {
        return MAPPER.createObjectNode().put("appId", appId).put("environmentName", environment);
    }

    /** AWS refuses a form whose name starts in lower case, and takes such a name for a theme. */
    private static void checkName(Kind kind, ObjectNode content) {
        String name = content.path("name").stringValue("");
        if (kind == Kind.FORM && !name.isEmpty() && Character.isLowerCase(name.charAt(0))) {
            throw untyped(400, "Entity name is not a valid name");
        }
    }

    private static void checkNameIsFree(List<UiEntity> others, ObjectNode content, String ownId) {
        for (UiEntity other : others) {
            if (!other.id().equals(ownId) && other.content().path("name").equals(content.path("name"))) {
                throw untyped(409, "Item name already exists");
            }
        }
    }

    private UiEntity require(Kind kind, String appId, String environment, String id, String region, String missing) {
        UiEntity entity = entities.get(key(region, kind.segment, id)).orElseThrow(() -> untyped(404, missing));
        checkScope(entity.appId(), entity.environmentName(), appId, environment);
        return entity;
    }

    /** Refuses what is of another app or environment than the request names. */
    static void checkScope(String ownAppId, String ownEnvironment, String appId, String environment) {
        if (!ownAppId.equals(appId) || !ownEnvironment.equals(environment)) {
            throw untyped(400, "The item requests does not belong to that app or environment");
        }
    }

    private List<UiEntity> of(Kind kind, String appId, String environment, String region) {
        List<UiEntity> found = new ArrayList<>();
        for (String key : entities.keys()) {
            if (key.startsWith(key(region, kind.segment, ""))) {
                entities.get(key).filter(entity -> entity.appId().equals(appId)
                        && entity.environmentName().equals(environment)).ifPresent(found::add);
            }
        }
        found.sort(Comparator.comparingLong(UiEntity::order));
        return found;
    }

    private static ObjectNode describe(UiEntity entity) {
        ObjectNode node = MAPPER.createObjectNode().put("appId", entity.appId())
                .put("environmentName", entity.environmentName()).put("id", entity.id());
        entity.content().properties().forEach(member -> node.set(member.getKey(), member.getValue().deepCopy()));
        if (Kind.THEME.segment.equals(entity.kind())) {
            fillChildren(node.path("values"));
            fillChildren(node.path("overrides"));
        }
        node.set("tags", MAPPER.valueToTree(entity.tags()));
        return node.put("createdAt", entity.createdAt()).put("modifiedAt", entity.modifiedAt());
    }

    /** AWS answers a theme value that has no children with an empty list of them, at every depth. */
    private static void fillChildren(JsonNode values) {
        for (JsonNode value : values) {
            if (value.path("value") instanceof ObjectNode held) {
                if (!held.has("children")) {
                    held.putArray("children");
                }
                fillChildren(held.path("children"));
            }
        }
    }

    /** The members of {@code entity} the model gives a summary, with the timestamps AWS adds to it. */
    private ObjectNode summarize(ObjectNode entity) {
        return entity.retain("appId", "environmentName", "id", "name", "componentType", "dataType", "formActionType",
                "createdAt", "modifiedAt");
    }

    /** Takes the tags out of a create's {@code content}. */
    static Map<String, String> takeTags(ObjectNode content) {
        Map<String, String> tags = new TreeMap<>();
        JsonNode sent = content.remove("tags");
        if (sent != null) {
            sent.properties().forEach(tag -> tags.put(tag.getKey(), tag.getValue().stringValue()));
        }
        return tags;
    }

    static String timestamp(Clock clock) {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS).toString();
    }

    private static String key(UiEntity entity) {
        return key(entity.region(), entity.kind(), entity.id());
    }

    private static String key(String region, String kind, String id) {
        return region + "/" + kind + "/" + id;
    }

    private static String flagsKey(String region, String appId, String environment) {
        return region + "/" + appId + "/" + environment;
    }

    /** A refusal AWS answers with a status and a message only, so that an SDK names it by the status. */
    static AwsException untyped(int status, String message) {
        return new AwsException(String.valueOf(status), message, status);
    }
}
