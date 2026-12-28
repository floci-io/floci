package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.imagebuilder.model.Component;
import io.floci.aws.services.imagebuilder.model.IdempotentRecord;
import io.floci.aws.services.s3.S3Service;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * EC2 Image Builder components, stored per account and Region. A component is a document of build or test steps with a
 * version; each create of a version that is there already adds a build of it. The steps are checked, never run.
 */
@ApplicationScoped
public class ImageBuilderComponentService implements Resettable {

    static final String RESOURCE_PREFIX = "component/";

    private static final String OP_CREATE = "CreateComponent";
    private static final String BUILD_ARN = "componentBuildVersionArn";
    private static final String VERSION_ARN = "componentVersionArn";
    private static final String NAME_PATTERN = "^[-_A-Za-z-0-9][-_A-Za-z0-9 ]{1,126}[-_A-Za-z-0-9]$";
    private static final String BUILD_ARN_PATTERN =
            "^arn:aws(?:-[a-z0-9]+)*:imagebuilder:[a-z0-9-]*[a-z0-9]:" // partition-literal: quoted verbatim in the error
            + "(?:[0-9]{12}|aws(?:-[a-z-]+)?|third-party):component/[a-z0-9-_]+/"
            + "(?:(?:([0-9]+|x)\\.([0-9]+|x)\\.([0-9]+|x))|(?:[0-9]+\\.[0-9]+\\.[0-9]+/[0-9]+))$";
    private static final String VERSION_ARN_PATTERN =
            "^arn:aws(?:-[a-z]+)*:imagebuilder:[a-z]{2,}(?:-[a-z]+)+-[0-9]+:" // partition-literal: quoted verbatim in the error
            + "(?:[0-9]{12}|aws(?:-[a-z-]+)?|third-party):component/[a-z0-9-_]+/"
            + "([0-9]+|x)\\.([0-9]+|x)\\.([0-9]+|x)$";
    /** The parts of a component's ARN: what precedes the version, the version, and the build number if any. */
    private static final Pattern ARN_PARTS = Pattern.compile("(.*:component/[^/]+)/([^/]+)(?:/([0-9]+))?");
    private static final List<String> PLATFORMS = List.of("Windows", "Linux", "macOS");
    private static final List<String> OWNERS = List.of("Self", "Shared", "Amazon", "ThirdParty", "AWSMarketplace");
    private static final List<String> FILTERS = List.of("name", "version", "description", "platform", "type",
            "supportedOsVersion", "productCodes", "status");
    private static final String STATUS = "ACTIVE";
    private static final int MAX_DATA = 16000;
    private static final int MAX_URI_BYTES = 64 * 1024;
    private static final int MAX_TAGS = 50;
    private static final int DEFAULT_MAX_RESULTS = 25;
    private static final int MAX_RESULTS_LIMIT = 100;
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AccountAwareStorageBackend<Component> components;
    private final ClientTokens tokens;
    private final Function<S3Uri, byte[]> objects;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Object lock = new Object();

    @Inject
    public ImageBuilderComponentService(StorageFactory storageFactory, S3Service s3, RegionResolver regionResolver,
                                        Clock clock) {
        this(storageFactory.create(ImageBuilderService.SERVICE, "imagebuilder-components.json",
                        new TypeReference<Map<String, Component>>() { }),
                storageFactory.create(ImageBuilderService.SERVICE, "imagebuilder-component-tokens.json",
                        new TypeReference<Map<String, IdempotentRecord>>() { }),
                uri -> s3.getObject(uri.bucket(), uri.key()).getData(), regionResolver, clock);
    }

    /** @param objects reads an S3 object, throwing an {@link AwsException} when it cannot */
    ImageBuilderComponentService(AccountAwareStorageBackend<Component> components,
                                 AccountAwareStorageBackend<IdempotentRecord> tokens,
                                 Function<S3Uri, byte[]> objects, RegionResolver regionResolver, Clock clock) {
        this.components = components;
        this.tokens = new ClientTokens(tokens);
        this.objects = objects;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    public ObjectNode createComponent(JsonNode request, String region) {
        for (String field : List.of("name", "semanticVersion", "platform", "clientToken")) {
            if (isAbsent(request, field)) {
                throw ImageBuilderErrors.missing(field);
            }
        }
        String name = text(request, "name", Integer.MAX_VALUE);
        if (!name.matches(NAME_PATTERN)) {
            throw ImageBuilderErrors.invalid("name", "name must match pattern " + NAME_PATTERN);
        }
        String token = text(request, "clientToken", 64);
        ComponentVersion version = ComponentVersion.semantic(string(request, "semanticVersion"));
        String platform = oneOf(request, "platform", PLATFORMS);
        String description = text(request, "description", 1024);
        String changeDescription = text(request, "changeDescription", 1024);
        String kmsKeyId = text(request, "kmsKeyId", 1024);
        List<String> osVersions = osVersions(request, platform);
        Map<String, String> tags = tags(request);
        boolean dryRun = bool(request, "dryRun");
        String data = document(request);
        ComponentDocument document = ComponentDocument.parse(data, platform);
        if (dryRun) {
            throw ImageBuilderErrors.dryRun();
        }

        String nameArn = regionResolver.buildArn(ImageBuilderService.SERVICE, region,
                RESOURCE_PREFIX + name.toLowerCase(Locale.ROOT).replace(' ', '-').replace('_', '-'));
        synchronized (lock) {
            Optional<String> made = tokens.replay(region, OP_CREATE, token, request,
                    arn -> components.get(arn).isPresent());
            if (made.isPresent()) {
                return created(token, made.get());
            }
            Component latest = builds(region).stream()
                    .filter(build -> nameArn.equals(build.nameArn()) && version.sameNumbers(build.version()))
                    .max(Comparator.comparingInt(Build::number))
                    .map(Build::component).orElse(null);
            int number = latest == null ? 1 : Build.of(latest).number() + 1;
            Component component = new Component(nameArn + "/" + version.text() + "/" + number, name, version.text(),
                    description, changeDescription, document.type(), platform, osVersions, document.parameters(),
                    regionResolver.getAccountId(), data, kmsKeyId, TIMESTAMP.format(Instant.now(clock)), tags, region);
            if (latest != null && sameContent(latest, component)) {
                throw ImageBuilderErrors.alreadyExists("Component", latest.arn());
            }
            components.put(component.arn(), component);
            tokens.record(region, OP_CREATE, token, request, component.arn());
            return created(token, component.arn());
        }
    }

    public ObjectNode getComponent(String arn, String region) {
        checkArn(arn, BUILD_ARN, BUILD_ARN_PATTERN);
        Component component = find(arn, region).orElseThrow(() -> ImageBuilderErrors.notFound("Component", arn));
        ObjectNode response = response();
        ObjectNode node = response.putObject("component");
        node.put("arn", component.arn());
        node.put("name", component.name());
        node.put("version", component.version());
        put(node, "description", component.description());
        put(node, "changeDescription", component.changeDescription());
        node.put("type", component.type());
        node.put("platform", component.platform());
        put(node, "supportedOsVersions", component.supportedOsVersions());
        node.putObject("state").put("status", STATUS);
        if (component.parameters() != null && !component.parameters().isEmpty()) {
            put(node, "parameters", component.parameters());
        }
        node.put("owner", component.owner());
        node.put("data", component.data());
        put(node, "kmsKeyId", component.kmsKeyId());
        node.put("encrypted", true);
        node.put("dateCreated", component.dateCreated());
        put(node, "tags", component.tags());
        node.put("billable", false);
        response.set("latestVersionReferences", latestVersionReferences(component.arn()));
        return response;
    }

    public ObjectNode deleteComponent(String arn, String region) {
        checkArn(arn, BUILD_ARN, BUILD_ARN_PATTERN);
        if (!isBuildArn(arn)) {
            throw ImageBuilderErrors.invalid(BUILD_ARN,
                    "The supplied Arn is not a valid Image Builder Component Build Version Arn.");
        }
        synchronized (lock) {
            if (find(arn, region).isEmpty()) {
                throw ImageBuilderErrors.notFound("Component", arn);
            }
            components.delete(arn);
        }
        return response().put(BUILD_ARN, arn);
    }

    /** One entry for each version, read from its latest build, or with {@code byName} one for each name. */
    public ObjectNode listComponents(JsonNode request, String region) {
        int limit = maxResults(request);
        boolean byName = bool(request, "byName");
        String owner = isAbsent(request, "owner") ? "Self" : oneOf(request, "owner", OWNERS);
        Map<String, List<String>> filters = filters(request);
        if (byName && filters.containsKey("version")) {
            throw ImageBuilderErrors.invalidCombination("'filters'",
                    "You cannot list Components byName and filter by version in the same request.");
        }
        Map<String, Build> latest = new LinkedHashMap<>();
        if ("Self".equals(owner)) {
            for (Build build : builds(region)) {
                latest.merge(build.versionArn(), build, (one, other) -> one.number() > other.number() ? one : other);
            }
        }
        List<Build> listed = new ArrayList<>(latest.values().stream()
                .filter(build -> matches(build.component(), filters)).toList());
        if (byName) {
            Map<String, Build> named = new LinkedHashMap<>();
            listed.forEach(build -> named.merge(build.nameArn(), build, (one, other) ->
                    one.component().dateCreated().compareTo(other.component().dateCreated()) >= 0 ? one : other));
            listed = new ArrayList<>(named.values());
        }
        Function<Build, String> cursor = build -> build.component().type() + "|"
                + (byName ? build.nameArn() : build.versionArn());
        listed.sort(Comparator.comparing(cursor));

        PaginatedResult<Build> page = page(listed, cursor, limit, request, "components");
        ObjectNode response = response();
        ArrayNode entries = response.putArray("componentVersionList");
        for (Build build : page.items()) {
            Component component = build.component();
            ObjectNode entry = entries.addObject();
            entry.put("arn", byName ? build.nameArn() + "/x.x.x" : build.versionArn());
            entry.put("name", component.name());
            if (!byName) {
                entry.put("version", component.version());
            }
            put(entry, "description", component.description());
            entry.put("platform", component.platform());
            put(entry, "supportedOsVersions", component.supportedOsVersions());
            entry.put("type", component.type());
            entry.put("owner", component.owner());
            entry.put("dateCreated", component.dateCreated());
            entry.put("status", STATUS);
            entry.put("billable", false);
        }
        put(response, "nextToken", page.nextToken());
        return response;
    }

    /** The builds of a version, the latest first, or every build when no version is given. */
    public ObjectNode listComponentBuildVersions(JsonNode request, String region) {
        int limit = maxResults(request);
        String arn = isAbsent(request, VERSION_ARN) ? null : string(request, VERSION_ARN);
        List<Build> listed = new ArrayList<>(builds(region));
        if (arn != null) {
            checkArn(arn, VERSION_ARN, VERSION_ARN_PATTERN);
            Matcher parts = parts(arn);
            ComponentVersion version = ComponentVersion.inArn(parts.group(2), VERSION_ARN);
            listed.removeIf(build -> !parts.group(1).equals(build.nameArn()) || !version.names(build.version()));
        }
        listed.sort(Comparator.comparing(Build::newestFirst));

        PaginatedResult<Build> page = page(listed, Build::newestFirst, limit, request, "component-builds");
        ObjectNode response = response();
        ArrayNode entries = response.putArray("componentSummaryList");
        for (Build build : page.items()) {
            Component component = build.component();
            ObjectNode entry = entries.addObject();
            entry.put("arn", component.arn());
            entry.put("name", component.name());
            entry.put("version", component.version());
            entry.put("platform", component.platform());
            put(entry, "supportedOsVersions", component.supportedOsVersions());
            entry.putObject("state").put("status", STATUS);
            entry.put("type", component.type());
            entry.put("owner", component.owner());
            put(entry, "description", component.description());
            put(entry, "changeDescription", component.changeDescription());
            entry.put("dateCreated", component.dateCreated());
            put(entry, "tags", component.tags());
            entry.put("billable", false);
        }
        put(response, "nextToken", page.nextToken());
        return response;
    }

    static boolean isComponentArn(String arn) {
        return AwsArnUtils.resourceIfArnFor(arn, ImageBuilderService.SERVICE)
                .filter(resource -> resource.startsWith(RESOURCE_PREFIX)).isPresent();
    }

    Map<String, String> listTags(String region, String arn) {
        return new TreeMap<>(tagged(region, arn).tags());
    }

    void tagResource(String region, String arn, Map<String, String> added) {
        synchronized (lock) {
            Component component = tagged(region, arn);
            Map<String, String> tags = new TreeMap<>(component.tags());
            tags.putAll(checkedTags(added));
            components.put(arn, component.withTags(checkedCount(tags)));
        }
    }

    void untagResource(String region, String arn, List<String> keys) {
        synchronized (lock) {
            Component component = tagged(region, arn);
            Map<String, String> tags = new TreeMap<>(component.tags());
            keys.forEach(tags::remove);
            components.put(arn, component.withTags(tags));
        }
    }

    /** The tags of a stored build, for IAM conditions; empty when there is no such build. */
    Map<String, String> storedTags(String arn) {
        return components.get(arn).map(Component::tags).orElse(Map.of());
    }

    @Override
    public void clear() {
        synchronized (lock) {
            components.clear();
            tokens.clear();
        }
    }

    private Component tagged(String region, String arn) {
        if (!isBuildArn(arn)) {
            throw new AwsException("BadRequestException", "Invalid input resource arn", 400);
        }
        return find(arn, region)
                .orElseThrow(() -> new AwsException("NotFoundException", "Resource was not found", 404));
    }

    /** The build {@code arn} names, or for an ARN with no build number the latest build of the latest version. */
    private Optional<Component> find(String arn, String region) {
        if (isBuildArn(arn)) {
            return components.get(arn).filter(component -> region.equals(component.region()));
        }
        Matcher parts = parts(arn);
        ComponentVersion version = ComponentVersion.inArn(parts.group(2), BUILD_ARN);
        return builds(region).stream()
                .filter(build -> parts.group(1).equals(build.nameArn()) && version.names(build.version()))
                .min(Comparator.comparing(Build::newestFirst))
                .map(Build::component);
    }

    private List<Build> builds(String region) {
        return components.scan(key -> true).stream()
                .filter(component -> region.equals(component.region()))
                .map(Build::of).toList();
    }

    /** Whether a create repeats the latest build. Tags are not compared, and neither is the KMS key. */
    private static boolean sameContent(Component latest, Component created) {
        return latest.name().equals(created.name())
                && latest.version().equals(created.version())
                && latest.platform().equals(created.platform())
                && latest.data().equals(created.data())
                && Objects.equals(latest.description(), created.description())
                && Objects.equals(latest.changeDescription(), created.changeDescription())
                && Objects.equals(latest.supportedOsVersions(), created.supportedOsVersions());
    }

    private String document(JsonNode request) {
        boolean hasData = !isAbsent(request, "data");
        boolean hasUri = !isAbsent(request, "uri");
        if (hasData && hasUri) {
            throw ImageBuilderErrors.invalidCombination("'data' and 'uri'",
                    "You must specify either data or a uri.");
        }
        if (hasData) {
            return text(request, "data", MAX_DATA);
        }
        if (!hasUri) {
            throw new AwsException("MissingParametersException", "Required parameters are missing from the request: "
                    + "'data' or 'uri'. Verify that you have entered all of the required parameters in your request "
                    + "and try again.", 400);
        }
        S3Uri uri;
        try {
            uri = S3Uri.parse(string(request, "uri"));
        } catch (IllegalArgumentException e) {
            throw ImageBuilderErrors.invalid("uri", "Invalid S3 URI.");
        }
        if (uri.key().isEmpty()) {
            throw ImageBuilderErrors.invalid("uri", "Invalid S3 URI.");
        }
        byte[] content;
        try {
            content = objects.apply(uri);
        } catch (AwsException e) {
            throw ImageBuilderErrors.invalid("uri", "Not Found");
        }
        if (content.length > MAX_URI_BYTES) {
            throw ImageBuilderErrors.invalid("uri", "The document must be at most " + MAX_URI_BYTES + " bytes.");
        }
        return new String(content, StandardCharsets.UTF_8);
    }

    private static List<String> osVersions(JsonNode request, String platform) {
        if (isAbsent(request, "supportedOsVersions")) {
            return null;
        }
        List<String> versions = strings(request.get("supportedOsVersions"), "supportedOsVersions");
        if (versions.isEmpty()) {
            throw ImageBuilderErrors.invalid("supportedOsVersions",
                    "supportedOsVersions must contain at least 1 items");
        }
        if (versions.size() > 25) {
            throw ImageBuilderErrors.invalid("supportedOsVersions",
                    "supportedOsVersions must contain not more than 25 items");
        }
        if ("macOS".equals(platform) && !versions.stream().allMatch(version -> version.startsWith("macOS"))) {
            // The unbalanced quote is the service's own.
            throw ImageBuilderErrors.invalidCombination("''platform' and 'supportedOsVersions'",
                    "Supported OS versions for macOS components must start with \"macOS\"");
        }
        return versions;
    }

    private static Map<String, String> tags(JsonNode request) {
        Map<String, String> tags = new TreeMap<>();
        if (isAbsent(request, "tags")) {
            return tags;
        }
        JsonNode node = request.get("tags");
        if (!node.isObject()) {
            throw ImageBuilderErrors.invalid("tags", "tags must be an object");
        }
        if (node.isEmpty()) {
            throw ImageBuilderErrors.invalid("tags", "tags must contain at least 1 properties");
        }
        node.properties().forEach(tag -> {
            if (!tag.getValue().isString()) {
                throw ImageBuilderErrors.invalid("tags", "each value in tags must be a string");
            }
            tags.put(tag.getKey(), tag.getValue().stringValue());
        });
        return checkedCount(checkedTags(tags));
    }

    private static Map<String, String> checkedTags(Map<String, String> tags) {
        if (tags.keySet().stream().anyMatch(key -> key.toLowerCase(Locale.ROOT).startsWith("aws:"))) {
            throw new AwsException("BadRequestException",
                    "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)", 400);
        }
        return tags;
    }

    private static Map<String, String> checkedCount(Map<String, String> tags) {
        if (tags.size() > MAX_TAGS) {
            throw new AwsException("BadRequestException",
                    "The resultant tag set must not have more than " + MAX_TAGS + " user tags.", 400);
        }
        return tags;
    }

    private static Map<String, List<String>> filters(JsonNode request) {
        Map<String, List<String>> filters = new LinkedHashMap<>();
        if (isAbsent(request, "filters")) {
            return filters;
        }
        JsonNode list = request.get("filters");
        if (!list.isArray()) {
            throw ImageBuilderErrors.invalid("filters", "filters must be an array");
        }
        for (int i = 0; i < list.size(); i++) {
            JsonNode filter = list.get(i);
            String name = isAbsent(filter, "name") ? null : string(filter, "name");
            if (!FILTERS.contains(name)) {
                throw ImageBuilderErrors.invalid("filters",
                        "Allowed filters for ListComponents are: " + String.join(", ", FILTERS) + ".");
            }
            String member = "filters[" + i + "].values";
            List<String> values = isAbsent(filter, "values") ? List.of() : strings(filter.get("values"), member);
            if (values.isEmpty()) {
                throw ImageBuilderErrors.invalid(member, "values must contain at least 1 items");
            }
            for (int j = 0; j < values.size(); j++) {
                checkWildcards(name, values.get(j), member + "[" + j + "]");
            }
            filters.put(name, values);
        }
        return filters;
    }

    private static void checkWildcards(String filter, String value, String member) {
        if ("version".equals(filter) && value.contains("*")) {
            throw ImageBuilderErrors.invalid(member, "Wildcards are not supported in the 'version' filter.");
        }
        boolean leading = value.startsWith("*") && value.length() > 1;
        String inner = leading ? value.substring(1) : value;
        inner = inner.endsWith("*") ? inner.substring(0, inner.length() - 1) : inner;
        if (Set.of("name", "description").contains(filter)
                && (inner.contains("*") || leading && !value.endsWith("*"))) {
            throw ImageBuilderErrors.invalid(member,
                    "Unsupported wildcard form. Use 'value*' for prefix or '*value*' for substring matching.");
        }
    }

    private static boolean matches(Component component, Map<String, List<String>> filters) {
        return filters.entrySet().stream().allMatch(filter -> filter.getValue().stream().anyMatch(value ->
                switch (filter.getKey()) {
                    case "name" -> matchesText(component.name(), value);
                    case "description" -> component.description() != null
                            && matchesText(component.description(), value);
                    case "version" -> value.equals(component.version());
                    case "platform" -> value.equals(component.platform());
                    case "type" -> value.equals(component.type());
                    case "status" -> value.equals(STATUS);
                    case "supportedOsVersion" -> component.supportedOsVersions() != null
                            && component.supportedOsVersions().contains(value);
                    default -> false;
                }));
    }

    private static boolean matchesText(String text, String value) {
        if (!value.endsWith("*")) {
            return text.equals(value);
        }
        String prefix = value.substring(0, value.length() - 1);
        return prefix.startsWith("*") ? text.contains(prefix.substring(1)) : text.startsWith(prefix);
    }

    private static PaginatedResult<Build> page(List<Build> listed, Function<Build, String> cursor, int limit,
                                               JsonNode request, String namespace) {
        String token = isAbsent(request, "nextToken") ? null : string(request, "nextToken");
        return Pagination.paginate(listed, cursor, limit, token, namespace,
                given -> ImageBuilderErrors.invalid("nextToken",
                        "The provided token does not meet the required format."),
                Comparator.naturalOrder());
    }

    private static int maxResults(JsonNode request) {
        if (isAbsent(request, "maxResults")) {
            return DEFAULT_MAX_RESULTS;
        }
        JsonNode value = request.get("maxResults");
        if (!value.isInt()) {
            throw ImageBuilderErrors.invalid("maxResults", "maxResults must be an integer");
        }
        if (value.intValue() < 1) {
            throw ImageBuilderErrors.invalid("maxResults", "maxResults must be bigger than or equal to 1");
        }
        if (value.intValue() > MAX_RESULTS_LIMIT) {
            throw ImageBuilderErrors.invalid("maxResults",
                    "maxResults must be smaller than or equal to " + MAX_RESULTS_LIMIT);
        }
        return value.intValue();
    }

    private static void checkArn(String arn, String parameter, String pattern) {
        if (arn == null) {
            throw ImageBuilderErrors.missing(parameter);
        }
        if (!arn.matches(pattern)) {
            throw ImageBuilderErrors.invalid(parameter, parameter + " must match pattern " + pattern);
        }
    }

    private static Matcher parts(String arn) {
        Matcher parts = ARN_PARTS.matcher(arn);
        if (!parts.matches()) {
            throw new IllegalArgumentException("Not a component ARN: " + arn);
        }
        return parts;
    }

    private static boolean isBuildArn(String arn) {
        Matcher parts = ARN_PARTS.matcher(arn);
        return parts.matches() && parts.group(3) != null;
    }

    private static ObjectNode created(String token, String arn) {
        ObjectNode response = response().put("clientToken", token).put(BUILD_ARN, arn);
        response.set("latestVersionReferences", latestVersionReferences(arn));
        return response;
    }

    private static ObjectNode latestVersionReferences(String arn) {
        Matcher parts = parts(arn);
        String[] nodes = parts.group(2).split("\\.");
        String name = parts.group(1) + "/";
        return MAPPER.createObjectNode()
                .put("latestVersionArn", name + "x.x.x")
                .put("latestMajorVersionArn", name + nodes[0] + ".x.x")
                .put("latestMinorVersionArn", name + nodes[0] + "." + nodes[1] + ".x")
                .put("latestPatchVersionArn", name + parts.group(2));
    }

    private static ObjectNode response() {
        return MAPPER.createObjectNode().put("requestId", UUID.randomUUID().toString());
    }

    private static void put(ObjectNode node, String field, Object value) {
        if (value != null) {
            node.set(field, MAPPER.valueToTree(value));
        }
    }

    private static boolean isAbsent(JsonNode node, String field) {
        return !node.hasNonNull(field);
    }

    private static String string(JsonNode node, String field) {
        if (!node.get(field).isString()) {
            throw ImageBuilderErrors.invalid(field, field + " must be a string");
        }
        return node.get(field).stringValue();
    }

    /** An optional string of 1 to {@code max} characters, or null. */
    private static String text(JsonNode request, String field, int max) {
        if (isAbsent(request, field)) {
            return null;
        }
        String value = string(request, field);
        if (value.isEmpty() && max != Integer.MAX_VALUE) {
            throw ImageBuilderErrors.invalid(field, field + " must be longer than or equal to 1 characters");
        }
        if (value.length() > max) {
            throw ImageBuilderErrors.invalid(field, field + " must be shorter than or equal to " + max + " characters");
        }
        return value;
    }

    private static String oneOf(JsonNode request, String field, List<String> values) {
        String value = string(request, field);
        if (!values.contains(value)) {
            throw ImageBuilderErrors.invalid(field, field + " must be one of ['" + String.join("', '", values) + "']");
        }
        return value;
    }

    private static boolean bool(JsonNode request, String field) {
        if (isAbsent(request, field)) {
            return false;
        }
        if (!request.get(field).isBoolean()) {
            throw ImageBuilderErrors.invalid(field, field + " must be a boolean");
        }
        return request.get(field).booleanValue();
    }

    private static List<String> strings(JsonNode node, String member) {
        List<String> values = new ArrayList<>();
        boolean valid = node.isArray();
        for (JsonNode value : node) {
            valid &= value.isString();
            values.add(value.isString() ? value.stringValue() : "");
        }
        if (!valid) {
            throw ImageBuilderErrors.invalid(member, member + " must be an array of strings");
        }
        return values;
    }

    /** A stored component with the parts of its ARN. */
    private record Build(Component component, String nameArn, ComponentVersion version, int number) {

        static Build of(Component component) {
            Matcher parts = parts(component.arn());
            return new Build(component, parts.group(1), ComponentVersion.semantic(parts.group(2)),
                    Integer.parseInt(parts.group(3)));
        }

        String versionArn() {
            return nameArn + "/" + version.text();
        }

        /** Sorts by name, and within a name from the latest version and build to the first. */
        String newestFirst() {
            return "%s|%010d|%010d|%010d|%010d".formatted(nameArn, Integer.MAX_VALUE - version.major(),
                    Integer.MAX_VALUE - version.minor(), Integer.MAX_VALUE - version.patch(),
                    Integer.MAX_VALUE - number);
        }
    }
}
