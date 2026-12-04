package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iot.IotMqttBrokerService.Connectivity;
import io.floci.aws.services.iot.model.IotIndexingConfiguration;
import io.floci.aws.services.iot.model.IotIndexingConfiguration.Field;
import io.floci.aws.services.iot.model.IotIndexingConfiguration.GeoLocation;
import io.floci.aws.services.iot.model.IotIndexingConfiguration.ThingIndexing;
import io.floci.aws.services.iot.model.IotThingGroup;
import io.floci.aws.services.iot.model.Thing;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.services.iot.IotRequestBody.requireObject;
import static io.floci.aws.services.iot.IotRequestBody.serializationError;
import static io.floci.aws.services.iot.IotRequestBody.text;

/**
 * AWS IoT fleet indexing: UpdateIndexingConfiguration, GetIndexingConfiguration, DescribeIndex and
 * a bounded SearchIndex. One configuration per account and region; a region never updated is OFF.
 */
@ApplicationScoped
public class IotFleetIndexingService {

    static final String THINGS_INDEX = "AWS_Things";
    static final String THING_GROUPS_INDEX = "AWS_ThingGroups";
    static final String QUERY_VERSION = "2017-09-30";

    private static final int MAX_QUERY_STRING_LENGTH = 1000;
    private static final Pattern PAGE_TOKEN = Pattern.compile("([0-9a-f-]{36})([0-9a-f-]{36})(.+)", Pattern.DOTALL);

    // Enum value sets in the order AWS prints them in its validation messages.
    private static final List<String> THING_INDEXING_MODES = List.of("REGISTRY_AND_SHADOW", "OFF", "REGISTRY");
    private static final List<String> CONNECTIVITY_MODES = List.of("OFF", "STATUS");
    private static final List<String> DEVICE_DEFENDER_MODES = List.of("VIOLATIONS", "OFF");
    private static final List<String> ON_OFF = List.of("OFF", "ON");
    private static final List<String> FIELD_TYPES = List.of("Boolean", "Number", "String");
    private static final List<String> SOCKET_INFORMATION_APIS = List.of("GET_THING_CONNECTIVITY_DATA");
    private static final List<String> GEO_LOCATION_ORDERS = List.of("LatLon", "LonLat");

    private static final List<Field> REGISTRY_FIELDS = List.of(
            new Field("thingName", "String"),
            new Field("thingId", "String"),
            new Field("registry.version", "Number"),
            new Field("registry.thingTypeName", "String"),
            new Field("registry.thingGroupNames", "String"));
    private static final List<Field> SHADOW_FIELDS = List.of(
            new Field("shadow.version", "Number"),
            new Field("shadow.hasDelta", "Boolean"));
    private static final List<Field> NAMED_SHADOW_FIELDS = List.of(
            new Field("shadow.name.*.hasDelta", "Boolean"),
            new Field("shadow.name.*.version", "Number"));
    private static final List<Field> CONNECTIVITY_FIELDS = List.of(
            new Field("connectivity.connected", "Boolean"),
            new Field("connectivity.timestamp", "Number"),
            new Field("connectivity.disconnectReason", "String"),
            new Field("connectivity.clientId", "String"),
            new Field("connectivity.cleanSession", "Boolean"),
            new Field("connectivity.keepAliveDuration", "Number"),
            new Field("connectivity.sessionExpiry", "Number"),
            new Field("connectivity.version", "Number"));
    private static final List<Field> DEVICE_DEFENDER_FIELDS = List.of(
            new Field("deviceDefender.version", "Number"),
            new Field("deviceDefender.violationCount", "Number"),
            new Field("deviceDefender.*.*.inViolation", "Boolean"),
            new Field("deviceDefender.*.*.lastViolationTime", "Number"),
            new Field("deviceDefender.*.*.metricName", "String"));
    private static final Set<Field> KNOWN_THING_FIELDS = Stream.of(REGISTRY_FIELDS, SHADOW_FIELDS,
                    NAMED_SHADOW_FIELDS, CONNECTIVITY_FIELDS, DEVICE_DEFENDER_FIELDS)
            .flatMap(List::stream)
            .collect(Collectors.toUnmodifiableSet());
    static final List<Field> THING_GROUP_MANAGED_FIELDS = List.of(
            new Field("parentGroupNames", "String"),
            new Field("description", "String"),
            new Field("version", "Number"),
            new Field("thingGroupName", "String"),
            new Field("thingGroupId", "String"));

    private final StorageBackend<String, IotIndexingConfiguration> store;
    private final IotService iotService;
    private final IotMqttBrokerService mqttBrokerService;
    /** Guards the read-modify-write of an update that changes only one of the two configurations. */
    private final Object lock = new Object();

    @Inject
    public IotFleetIndexingService(StorageFactory storageFactory, IotService iotService,
                                   IotMqttBrokerService mqttBrokerService) {
        this(storageFactory.create("iot", "iot-indexing-configuration.json",
                new TypeReference<Map<String, IotIndexingConfiguration>>() {}), iotService, mqttBrokerService);
    }

    IotFleetIndexingService(StorageBackend<String, IotIndexingConfiguration> store, IotService iotService,
                            IotMqttBrokerService mqttBrokerService) {
        this.store = store;
        this.iotService = iotService;
        this.mqttBrokerService = mqttBrokerService;
    }

    public void updateIndexingConfiguration(JsonNode request, String region) {
        requireObject(request);
        String groupPrefix = "thingGroupIndexingConfiguration";
        JsonNode thingNode = object(request.path("thingIndexingConfiguration"), "thingIndexingConfiguration");
        JsonNode groupNode = object(request.path(groupPrefix), groupPrefix);
        if (!present(thingNode) && !present(groupNode)) {
            throw invalid("At least one configuration to update "
                    + "(thingIndexingConfiguration / thingGroupIndexingConfiguration) is required");
        }
        List<String> errors = new ArrayList<>();
        ThingIndexing thing = present(thingNode) ? parseThing(thingNode, errors) : null;
        List<Field> managedFields = fields(thingNode.path("managedFields"),
                "thingIndexingConfiguration.managedFields", errors);
        String groupMode = present(groupNode) ? enumValue(groupNode, groupPrefix,
                "thingGroupIndexingMode", ON_OFF, true, errors) : null;
        List<Field> groupManagedFields = fields(groupNode.path("managedFields"), groupPrefix + ".managedFields",
                errors);
        fields(groupNode.path("customFields"), groupPrefix + ".customFields", errors);
        rejectViolations(errors);
        if (thing != null) {
            thing = validateThing(thing, managedFields);
        }
        // Checked in either mode and never stored: AWS derives the group's managed fields from its mode.
        requireKnownManagedFields(groupManagedFields, THING_GROUP_MANAGED_FIELDS, groupPrefix);
        ThingIndexing updatedThing = thing;
        // Held across the dynamic group check and the write, so no group is created in between.
        iotService.withThingGroupWritesHeld(() -> {
            if (updatedThing != null && "OFF".equals(updatedThing.thingIndexingMode())
                    && iotService.hasDynamicThingGroups(region)) {
                throw invalid("Thing indexing cannot be disabled while dynamic thing groups exist");
            }
            synchronized (lock) {
                IotIndexingConfiguration current = getIndexingConfiguration(region);
                store.put(key(region), new IotIndexingConfiguration(
                        updatedThing == null ? current.thing() : updatedThing,
                        groupMode == null ? current.thingGroupIndexingMode() : groupMode));
            }
        });
    }

    /** The stored configuration, or the OFF one AWS reports before the first update. */
    public IotIndexingConfiguration getIndexingConfiguration(String region) {
        return store.get(key(region)).orElse(IotIndexingConfiguration.OFF);
    }

    public ObjectNode getThingConnectivityData(String thingName, JsonNode request, String accountId, String region) {
        requireObject(request);
        JsonNode socketInformation = request.path("includeSocketInformation");
        if (present(socketInformation) && !socketInformation.isBoolean()) {
            throw serializationError("includeSocketInformation", JsonNodeType.BOOLEAN);
        }
        if (!"STATUS".equals(getIndexingConfiguration(region).thing().thingConnectivityIndexingMode())) {
            throw invalid("connectivity indexing has not been enabled on AWS_Things index. "
                    + "Please update your indexing configuration and wait for the index to become active.");
        }
        iotService.describeThing(thingName, region);
        ObjectNode response = JsonNodeFactory.instance.objectNode().put("thingName", thingName).put("connected", false);
        mqttBrokerService.connectivity(accountId, region, thingName).ifPresent(state -> {
            response.setAll(connectivity(state, thingName));
            // The REST timestamp is epoch seconds. SearchIndex uses milliseconds.
            response.put("timestamp", state.timestamp() / 1000.0);
            if (state.connected()) {
                response.put("disconnectReason", "NONE");
            }
        });
        return response;
    }

    /** The schema of an enabled index. */
    public String describeIndex(String indexName, String region) {
        String schema = schema(indexName, getIndexingConfiguration(region));
        if (schema == null) {
            throw new AwsException("ResourceNotFoundException", "Index " + indexName + " does not exist", 404);
        }
        return schema;
    }

    /**
     * SearchIndex over the things or the thing groups of the caller's account and region, in name order
     * and under the member AWS names the hits of that index in. A request is checked in the order
     * measured on AWS: the body and member types, member constraints, an empty index name, the query
     * version, an unknown or disabled index, the query, then the page token. The token names the request
     * it continues (its query string, index name and version as sent) and the last item returned, so a
     * page continues after that item whatever was deleted before it. It also carries a checksum, so an
     * edited token is invalid.
     */
    public SearchPage searchIndex(JsonNode request, String accountId, String region) {
        requireObject(request);
        String queryString = text(request.path("queryString"), "queryString");
        JsonNode maxResults = request.path("maxResults");
        if (present(maxResults) && !maxResults.isNumber()) {
            throw serializationError("maxResults", JsonNodeType.NUMBER);
        }
        // AWS truncates maxResults toward zero and saturates it at the int range, as this cast does.
        int pageSize = present(maxResults) ? (int) JsonNodes.asDouble(maxResults, 0.0) : Integer.MAX_VALUE;
        String requestedIndexName = text(request.path("indexName"), "indexName");
        String queryVersion = text(request.path("queryVersion"), "queryVersion");
        String nextToken = text(request.path("nextToken"), "nextToken");
        List<String> errors = new ArrayList<>();
        if (queryString == null) {
            errors.add(SmithyValidationErrors.notNull("queryString"));
        } else if (queryString.isEmpty()) {
            errors.add("Value '' at 'queryString' failed to satisfy constraint: "
                    + "Member must have length greater than or equal to 1");
        } else if (queryString.codePointCount(0, queryString.length()) > MAX_QUERY_STRING_LENGTH) {
            errors.add("Value '" + queryString + "' at 'queryString' failed to satisfy constraint: "
                    + "Member must have length less than or equal to " + MAX_QUERY_STRING_LENGTH);
        }
        if (pageSize < 1) {
            errors.add("Value '" + pageSize + "' at 'maxResults' failed to satisfy constraint: "
                    + "Member must have value greater than or equal to 1");
        }
        rejectViolations(errors);
        String indexName = requestedIndexName == null ? THINGS_INDEX : requestedIndexName;
        if (indexName.isEmpty()) {
            throw invalid("indexName cannot be empty.");
        }
        if (queryVersion != null) {
            requireQueryVersion(queryVersion);
        }
        IotIndexingConfiguration configuration = getIndexingConfiguration(region);
        if (schema(indexName, configuration) == null) {
            throw indexNotEnabled(indexName);
        }
        boolean thingGroups = THING_GROUPS_INDEX.equals(indexName);
        Predicate<JsonNode> query = thingGroups ? IotFleetIndexQuery.parseThingGroups(queryString)
                : IotFleetIndexQuery.parse(queryString, configuration.thing());
        String parameters = pageParameters(requestedIndexName, queryVersion, queryString);
        String after = pageAfter(nextToken, parameters);
        String nameField = thingGroups ? "thingGroupName" : "thingName";
        String member = thingGroups ? "thingGroups" : "things";
        Stream<ObjectNode> documents = thingGroups ? thingGroupDocuments(region, after)
                : thingDocuments(accountId, region, configuration.thing(), after);
        List<ObjectNode> matches = documents.filter(query).limit((long) pageSize + 1).toList();
        if (matches.size() <= pageSize) {
            return new SearchPage(member, matches, null);
        }
        matches = new ArrayList<>(matches);
        matches.removeLast();
        return new SearchPage(member, matches,
                pageToken(parameters, JsonNodes.asText(matches.getLast().path(nameField))));
    }

    /** A SearchIndex page: its items, the member AWS returns them in, and the token for the next page. */
    public record SearchPage(String member, List<ObjectNode> items, String nextToken) {
    }

    /** The AWS_Things of the page cursor onwards, in name order, with connectivity while it is indexed. */
    private Stream<ObjectNode> thingDocuments(String accountId, String region, ThingIndexing indexing, String after) {
        boolean connectivityIndexed = "STATUS".equals(indexing.thingConnectivityIndexingMode());
        Map<String, List<String>> thingGroupNames = thingGroupNames(region);
        return iotService.listThings(region).stream()
                .filter(thing -> afterCursor(thing.getThingName(), after))
                .map(thing -> thingDocument(thing, thingGroupNames, connectivityIndexed, accountId, region));
    }

    private ObjectNode thingDocument(Thing thing, Map<String, List<String>> thingGroupNames,
                                     boolean connectivityIndexed, String accountId, String region) {
        String thingName = thing.getThingName();
        ObjectNode document = document(thing, thingGroupNames.getOrDefault(thingName, List.of()));
        if (connectivityIndexed) {
            document.set("connectivity", mqttBrokerService.connectivity(accountId, region, thingName)
                    .map(state -> connectivity(state, thingName))
                    .orElseGet(() -> JsonNodeFactory.instance.objectNode()
                            .put("clientId", thingName).put("connected", false).put("timestamp", 0)));
        }
        return document;
    }

    /**
     * The AWS_ThingGroups of the page cursor onwards, in name order, static and dynamic. Floci models
     * no group hierarchy, so no document carries {@code parentGroupNames}.
     */
    private Stream<ObjectNode> thingGroupDocuments(String region, String after) {
        return iotService.listThingGroups(region, null, null).items().stream()
                .filter(group -> afterCursor(group.getThingGroupName(), after))
                .map(IotFleetIndexingService::groupDocument);
    }

    /** Whether a name continues the page, so the items a token skips never cost a document. */
    private static boolean afterCursor(String name, String after) {
        return after == null || name.compareTo(after) > 0;
    }

    /** A group's index document; like AWS it leaves out a member the group does not have. */
    private static ObjectNode groupDocument(IotThingGroup group) {
        ObjectNode document = JsonNodeFactory.instance.objectNode()
                .put("thingGroupName", group.getThingGroupName())
                .put("thingGroupId", group.getThingGroupId());
        if (group.getDescription() != null && !group.getDescription().isEmpty()) {
            document.put("thingGroupDescription", group.getDescription());
        }
        if (!group.getAttributes().isEmpty()) {
            ObjectNode attributes = document.putObject("attributes");
            group.getAttributes().forEach(attributes::put);
        }
        return document;
    }

    /** Refuses a dynamic thing group query that cannot be evaluated under the current indexing configuration. */
    void validateGroupQuery(String queryString, String indexName, String queryVersion, String region) {
        if (queryString == null || queryString.isEmpty()
                || queryString.codePointCount(0, queryString.length()) > MAX_QUERY_STRING_LENGTH) {
            throw invalid("queryString must be 1 to " + MAX_QUERY_STRING_LENGTH + " characters");
        }
        if (!THINGS_INDEX.equals(indexName)) {
            throw invalid("A dynamic thing group can only query the " + THINGS_INDEX + " index");
        }
        requireQueryVersion(queryVersion);
        IotIndexingConfiguration configuration = getIndexingConfiguration(region);
        if (schema(indexName, configuration) == null) {
            throw indexNotEnabled(indexName);
        }
        IotFleetIndexQuery.parse(queryString, configuration.thing());
    }

    /**
     * The names of the things a dynamic thing group query matches. Their {@code thingGroupNames} are
     * the static groups only. A query the indexing configuration no longer supports matches nothing.
     */
    Set<String> thingsMatching(String queryString, String accountId, String region) {
        ThingIndexing indexing = getIndexingConfiguration(region).thing();
        return currentQuery(queryString, indexing)
                .map(query -> thingDocuments(accountId, region, indexing, null)
                        .filter(query)
                        .map(document -> JsonNodes.asText(document.path("thingName")))
                        .collect(Collectors.toCollection(TreeSet::new)))
                .orElseGet(TreeSet::new);
    }

    /** The dynamic groups among {@code groups} whose query matches the thing, whose document is built once. */
    List<IotThingGroup> groupsMatching(Thing thing, List<IotThingGroup> groups, String accountId, String region) {
        ThingIndexing indexing = getIndexingConfiguration(region).thing();
        ObjectNode document = thingDocument(thing, thingGroupNames(region),
                "STATUS".equals(indexing.thingConnectivityIndexingMode()), accountId, region);
        return groups.stream()
                .filter(group -> currentQuery(group.getQueryString(), indexing)
                        .filter(query -> query.test(document))
                        .isPresent())
                .toList();
    }

    /** A saved dynamic group query, empty when the indexing configuration no longer supports it. */
    private static Optional<Predicate<JsonNode>> currentQuery(String queryString, ThingIndexing indexing) {
        if (thingsSchema(indexing) == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(IotFleetIndexQuery.parse(queryString, indexing));
        } catch (AwsException expected) {
            // The query was valid when the group was saved: indexing it needs has since been turned off.
            return Optional.empty();
        }
    }

    private static void requireQueryVersion(String queryVersion) {
        if (!QUERY_VERSION.equals(queryVersion)) {
            throw invalid("Invalid queryVersion. Expected one of: [" + QUERY_VERSION + "]");
        }
    }

    private static AwsException indexNotEnabled(String indexName) {
        return new AwsException("ResourceNotFoundException", "Index " + indexName
                + " does not exist. Please enable index by calling UpdateIndexingConfiguration", 404);
    }

    /**
     * A digest of the members a page token is bound to, each as sent: AWS treats an omitted index
     * name or version as different from its explicit default.
     */
    private static String pageParameters(String indexName, String queryVersion, String queryString) {
        // The index name and version were validated against closed sets, so only the query can hold a newline.
        return UUID.nameUUIDFromBytes((indexName + "\n" + queryVersion + "\n" + queryString)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** The name a page token continues after, null for the first page. */
    private static String pageAfter(String nextToken, String parameters) {
        if (nextToken == null) {
            return null;
        }
        Matcher token;
        try {
            token = PAGE_TOKEN.matcher(Base64Url.decode(nextToken));
        } catch (IllegalArgumentException e) {
            throw invalid("Invalid nextToken");
        }
        if (!token.matches() || !token.group(2).equals(pageCheck(token.group(1), token.group(3)))) {
            throw invalid("Invalid nextToken");
        }
        if (!token.group(1).equals(parameters)) {
            throw invalid("nextToken was from a request with different parameters");
        }
        return token.group(3);
    }

    private static String pageToken(String parameters, String cursor) {
        return Base64Url.encode(parameters + pageCheck(parameters, cursor) + cursor);
    }

    /** A checksum of a token's parameters and cursor, so an edited or truncated token is invalid, as on AWS. */
    private static String pageCheck(String parameters, String cursor) {
        return UUID.nameUUIDFromBytes((parameters + cursor).getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** The static thing groups each thing of the region is a direct member of, in group name order. */
    private Map<String, List<String>> thingGroupNames(String region) {
        Map<String, List<String>> groups = new HashMap<>();
        List<IotThingGroup> staticGroups = iotService.listThingGroups(region, null, null).items().stream()
                .filter(group -> !group.dynamic())
                .toList();
        for (IotThingGroup group : staticGroups) {
            for (String thingName : iotService.listThingsInThingGroup(group.getThingGroupName(), region)) {
                groups.computeIfAbsent(thingName, ignored -> new ArrayList<>()).add(group.getThingGroupName());
            }
        }
        return groups;
    }

    /** A thing's index document; like AWS it leaves out a member the thing does not have. */
    private static ObjectNode document(Thing thing, List<String> thingGroupNames) {
        ObjectNode document = JsonNodeFactory.instance.objectNode();
        document.put("thingName", thing.getThingName());
        document.put("thingId", thing.getThingId());
        if (thing.getThingTypeName() != null) {
            document.put("thingTypeName", thing.getThingTypeName());
        }
        if (!thingGroupNames.isEmpty()) {
            thingGroupNames.forEach(document.putArray("thingGroupNames")::add);
        }
        if (thing.getAttributes() != null && !thing.getAttributes().isEmpty()) {
            ObjectNode attributes = document.putObject("attributes");
            thing.getAttributes().forEach(attributes::put);
        }
        return document;
    }

    private static ObjectNode connectivity(Connectivity state, String clientId) {
        ObjectNode connectivity = JsonNodeFactory.instance.objectNode()
                .put("connected", state.connected())
                .put("timestamp", state.timestamp());
        if (state.disconnectReason() != null) {
            connectivity.put("disconnectReason", state.disconnectReason());
        }
        return connectivity.put("keepAliveDuration", state.keepAliveDuration())
                .put("cleanSession", state.cleanSession())
                .put("clientId", clientId);
    }

    /** The schema of the named index, null while it is disabled. */
    private static String schema(String indexName, IotIndexingConfiguration configuration) {
        return switch (indexName) {
            case THINGS_INDEX -> thingsSchema(configuration.thing());
            case THING_GROUPS_INDEX -> "OFF".equals(configuration.thingGroupIndexingMode()) ? null : "REGISTRY";
            default -> throw invalid("Unrecognized indexName " + indexName);
        };
    }

    /** The managed fields AWS derives from the thing indexing modes; none while indexing is OFF. */
    public static List<Field> thingManagedFields(ThingIndexing thing) {
        if ("OFF".equals(thing.thingIndexingMode())) {
            return List.of();
        }
        List<Field> fields = new ArrayList<>(REGISTRY_FIELDS);
        if ("REGISTRY_AND_SHADOW".equals(thing.thingIndexingMode())) {
            fields.addAll(SHADOW_FIELDS);
        }
        if ("ON".equals(thing.namedShadowIndexingMode())) {
            fields.addAll(NAMED_SHADOW_FIELDS);
        }
        if ("STATUS".equals(thing.thingConnectivityIndexingMode())) {
            fields.addAll(CONNECTIVITY_FIELDS);
        }
        if ("VIOLATIONS".equals(thing.deviceDefenderIndexingMode())) {
            fields.addAll(DEVICE_DEFENDER_FIELDS);
        }
        return fields;
    }

    private static String thingsSchema(ThingIndexing thing) {
        if ("OFF".equals(thing.thingIndexingMode())) {
            return null;
        }
        if ("VIOLATIONS".equals(thing.deviceDefenderIndexingMode()) || "ON".equals(thing.namedShadowIndexingMode())) {
            return "MULTI_INDEXING_MODE";
        }
        return "STATUS".equals(thing.thingConnectivityIndexingMode())
                ? thing.thingIndexingMode() + "_AND_CONNECTIVITY_STATUS"
                : thing.thingIndexingMode();
    }

    private static ThingIndexing parseThing(JsonNode node, List<String> errors) {
        String prefix = "thingIndexingConfiguration";
        String mode = enumValue(node, prefix, "thingIndexingMode", THING_INDEXING_MODES, true, errors);
        String connectivity = enumValue(node, prefix, "thingConnectivityIndexingMode", CONNECTIVITY_MODES, false, errors);
        String deviceDefender = enumValue(node, prefix, "deviceDefenderIndexingMode", DEVICE_DEFENDER_MODES, false, errors);
        String namedShadow = enumValue(node, prefix, "namedShadowIndexingMode", ON_OFF, false, errors);
        List<Field> customFields = fields(node.path("customFields"), prefix + ".customFields", errors);
        JsonNode filter = object(node.path("filter"), prefix + ".filter");
        JsonNode connectivityFilter = object(filter.path("connectivity"), prefix + ".filter.connectivity");
        List<String> socketInformation = texts(connectivityFilter.path("includeSocketInformation"),
                prefix + ".filter.connectivity.includeSocketInformation");
        // AWS checks this list as a whole and prints the whole list as the offending value.
        if (!SOCKET_INFORMATION_APIS.containsAll(socketInformation)) {
            errors.add("Value '" + socketInformation + "' at '" + prefix
                    + ".filter.connectivity.includeSocketInformation' failed to satisfy constraint: "
                    + "Member must satisfy constraint: [Member must satisfy enum value set: "
                    + SOCKET_INFORMATION_APIS + "]");
        }
        List<GeoLocation> geoLocations = new ArrayList<>();
        String geoLocationsPath = prefix + ".filter.geoLocations";
        for (JsonNode location : list(filter.path("geoLocations"), geoLocationsPath, JsonNodeType.OBJECT)) {
            String member = geoLocationsPath + "." + (geoLocations.size() + 1) + ".member";
            String name = text(location.path("name"), member + ".name");
            String order = text(location.path("order"), member + ".order");
            if (order != null && !GEO_LOCATION_ORDERS.contains(order)) {
                errors.add(enumError(order, member + ".order", GEO_LOCATION_ORDERS));
            }
            geoLocations.add(new GeoLocation(name, order == null ? "LatLon" : order));
        }
        return new ThingIndexing(mode, connectivity, deviceDefender, namedShadow,
                texts(filter.path("namedShadowNames"), prefix + ".filter.namedShadowNames"),
                geoLocations, socketInformation, customFields);
    }

    private static ThingIndexing validateThing(ThingIndexing thing, List<Field> managedFields) {
        if ("OFF".equals(thing.thingIndexingMode())) {
            requireOff(thing.thingConnectivityIndexingMode(), "ThingConnectivityIndexingMode");
            requireOff(thing.namedShadowIndexingMode(), "NamedShadowIndexingMode");
            requireOff(thing.deviceDefenderIndexingMode(), "DeviceDefenderIndexingMode");
        }
        if ("ON".equals(thing.namedShadowIndexingMode()) && thing.namedShadowNames().isEmpty()) {
            throw invalid("NamedShadowNames Filter must not be empty for enabling NamedShadowIndexingMode");
        }
        for (Field field : thing.customFields()) {
            if (field.name() == null) {
                // AWS's message verbatim, the missing space included.
                throw invalid("Custom field name cannot be nullFieldName: null, FieldType: " + field.type());
            }
            if (field.type() == null) {
                throw invalid("Invalid field type: null. Expecting one of [String, Number, Boolean, Geopoint]");
            }
            if (KNOWN_THING_FIELDS.stream().anyMatch(known -> known.name().equals(field.name()))) {
                throw invalid("Defined field is a reserved field for MULTI_INDEXING_MODE. Field: " + field.name());
            }
        }
        requireKnownManagedFields(managedFields, KNOWN_THING_FIELDS, "thingIndexingConfiguration");
        // AWS keeps nothing of a thing configuration that turns indexing OFF.
        return "OFF".equals(thing.thingIndexingMode()) ? ThingIndexing.OFF : thing;
    }

    private static void requireKnownManagedFields(List<Field> fields, Collection<Field> known, String prefix) {
        List<Field> unknown = fields.stream().filter(field -> !known.contains(field)).toList();
        if (!unknown.isEmpty()) {
            throw invalid("Only managed fields with expected types are allowed in " + prefix
                    + ".managedFields. Invalid field(s): " + unknown.stream()
                    .map(field -> "name:" + field.name() + ", type:" + field.type())
                    .collect(Collectors.joining(", ", "[", "]")));
        }
    }

    private static void requireOff(String mode, String member) {
        if (!"OFF".equals(mode)) {
            throw invalid("ThingIndexingMode must be turned ON for enabling " + member);
        }
    }

    private static List<Field> fields(JsonNode node, String path, List<String> errors) {
        List<Field> fields = new ArrayList<>();
        for (JsonNode field : list(node, path, JsonNodeType.OBJECT)) {
            String member = path + "." + (fields.size() + 1) + ".member";
            String name = text(field.path("name"), member + ".name");
            String type = text(field.path("type"), member + ".type");
            if (type != null && !FIELD_TYPES.contains(type)) {
                errors.add(enumError(type, member + ".type", FIELD_TYPES));
            }
            fields.add(new Field(name, type));
        }
        return fields;
    }

    /** A mode, OFF when an optional one is absent; a violation is collected rather than thrown. */
    private static String enumValue(JsonNode node, String prefix, String member, List<String> allowed,
                                    boolean required, List<String> errors) {
        String value = text(node.path(member), prefix + "." + member);
        if (value == null) {
            if (required) {
                errors.add(SmithyValidationErrors.notNull(prefix + "." + member));
            }
            return "OFF";
        }
        if (!allowed.contains(value)) {
            errors.add(enumError(value, prefix + "." + member, allowed));
        }
        return value;
    }

    private static void rejectViolations(List<String> errors) {
        if (!errors.isEmpty()) {
            throw invalid(SmithyValidationErrors.message(errors));
        }
    }

    private static String enumError(String value, String path, List<String> allowed) {
        return "Value '" + value + "' at '" + path
                + "' failed to satisfy constraint: Member must satisfy enum value set: " + allowed;
    }

    /** An object member, read as missing when it is absent or null. */
    private static JsonNode object(JsonNode node, String path) {
        if (!present(node)) {
            return MissingNode.getInstance();
        }
        if (!node.isObject()) {
            throw serializationError(path, JsonNodeType.OBJECT);
        }
        return node;
    }

    /** The elements of a list member, none when it is absent or null; every element must be of the given type. */
    private static List<JsonNode> list(JsonNode node, String path, JsonNodeType elementType) {
        if (!present(node)) {
            return List.of();
        }
        if (!node.isArray()) {
            throw serializationError(path, JsonNodeType.ARRAY);
        }
        List<JsonNode> elements = new ArrayList<>();
        for (JsonNode element : node) {
            if (element.getNodeType() != elementType) {
                throw serializationError(path + "." + (elements.size() + 1), elementType);
            }
            elements.add(element);
        }
        return elements;
    }

    private static List<String> texts(JsonNode node, String path) {
        List<String> values = new ArrayList<>();
        for (JsonNode value : list(node, path, JsonNodeType.STRING)) {
            values.add(JsonNodes.asText(value));
        }
        return values;
    }

    private static boolean present(JsonNode node) {
        return !node.isMissingNode() && !node.isNull();
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidRequestException", message, 400);
    }

    private static String key(String region) {
        return "indexing:" + region;
    }
}
