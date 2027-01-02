package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamGlobalConditionKeys.EndpointValue;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.services.dynamodb.DynamoDbConditionKeys;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.lambdaweb.LambdaWebService;
import io.floci.aws.services.lambdaweb.model.WebFunctionEndpoint;
import io.floci.aws.services.s3.S3ControlTagConditionKeys;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ObjectKeys;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.core.xml.XmlParser;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.apache.james.mime4j.dom.address.Mailbox;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Builds the IAM request context: the condition keys a policy's Condition block can match,
 * for the request currently being enforced.
 *
 * <p>Two keys are generic across services and populated the same way wherever they apply:
 * <ul>
 *   <li>{@code aws:RequestTag/<key>}, a tag the caller asks to attach, read from the request
 *       before the operation is applied: the tag-on-create table's ({@link TagOnCreate}), which the
 *       filter adds to each context here, S3 Control's generated keys and S3's {@code PutBucketTagging}.</li>
 *   <li>{@code aws:ResourceTag/<key>}, a tag already on the target resource, read from current
 *       state. {@link #resolve} carries the first target's tags and
 *       {@link #resolveRemainingTargets} one context per further target, so the filter can
 *       require the policy to hold for every resource the request names, as AWS does.</li>
 * </ul>
 */
@ApplicationScoped
public class IamConditionContextResolver {

    private static final Logger LOG = Logger.getLogger(IamConditionContextResolver.class);
    /** Reads the JSON document a request member holds as a string (an EventBridge rule's event pattern). */
    private static final ObjectMapper DOCUMENT_MAPPER = JacksonConfig.jsonMapper();
    private static final BiFunction<String, String, JsonNode> JSON_DOCUMENTS = (member, text) -> jsonDocument(text);
    /** A member's place in a format of members the request condition key table gives ({@code {VPC.VPCId}}). */
    private static final Pattern MEMBER_PLACE = Pattern.compile("\\{([^}]+)}");
    /** The variable in a key's name, which each value the table reads for it fills: {@code ${EncryptionContextKey}}. */
    private static final Pattern KEY_VARIABLE = Pattern.compile("\\$\\{[^}]+}");
    /**
     * A step of a member path into the elements of a list whose field holds a path at or under the one given
     * ({@code patchOperations[path=/policy]}).
     */
    private static final Pattern MATCHING_STEP =
            Pattern.compile("([A-Za-z][A-Za-z0-9]*)\\[([A-Za-z][A-Za-z0-9]*)=(/[^]]*)]");
    /** A step of a member of the table whose entry or element fills a key's variable ({@code *()}, {@code *(name)}). */
    static final String FILLING_STEP = "*(";
    /** Reads no key holding a variable: a Query form, an XML body or a URL's parameters carry none. */
    private static final Function<String, Map<String, List<String>>> NOTHING_FILLED = member -> Map.of();
    /**
     * Names no resource a key holding an ARN is the ARN of: the requests read from a Query form or a URL's parameters
     * alone (STS's trust forms, EC2 Instance Connect's tunnels, Session Manager's channels) are of no action the table
     * gives such a resource ({@link RequestConditionKeys#arnResource}).
     */
    private static final Function<RequestResourceMembers.Resource, List<String>> NAMING_NOTHING =
            resource -> List.of();
    /**
     * Gives no ARN for a value naming a resource otherwise, for the same requests as {@link #NAMING_NOTHING}: finds no
     * resource of another service, and keeps an ID as it is.
     */
    private static final ValueArns FINDING_NOTHING = new ValueArns((resource, value) -> Optional.empty(),
            (resource, id) -> null);

    /** Set by {@code ResourceArnBuilder.readJsonBody}, which runs earlier in the same filter pass. */
    static final String BUFFERED_JSON_BODY = "floci.bufferedJsonBody";
    private static final String BUFFERED_FORM_BODY = "floci.bufferedFormBody";
    /** Set on a request that carries none of its operation's members, see {@link #readNoMembers}. */
    private static final String NO_MEMBERS = "floci.noRequestMembers";
    /** Set on a request whose body is no JSON or CBOR document, see {@link #readNoJsonBody}. */
    private static final String NO_JSON_BODY = "floci.noJsonBody";
    /** Prefixes the action whose numbered EC2 targets {@link #heldTargets} looked up for the request. */
    private static final String HELD_TARGETS = "floci.heldTargets.";
    private static final String ENTRY_CONDITIONS = "floci.entryConditions.";
    private static final String INHERITANCE = "floci.inheritance.";
    private static final String ROUTED = "floci.routed.";
    private static final String RESOURCE_TAG_PREFIX = IamGlobalConditionKeys.tagKeyPrefix(ValueSource.RESOURCE_TAG);

    private final Instance<DynamoDbFacade> dynamoDbFacade;
    private final Instance<Ec2Service> ec2Service;
    private final Instance<S3Service> s3Service;
    private final Instance<IamService> iamService;
    private final Instance<LambdaWebService> lambdaWebService;
    private final Instance<RequestConditionSpelling> requestConditionSpellings;
    private final StoredResourceArnsByNamespace arnProviders;
    private final Instance<TaggingStoreTags> taggingStore;
    private final RequestContext requestContext;
    private final RegionResolver regionResolver;
    private final EmulatorConfig config;
    private final CurrentVertxRequest currentVertxRequest;
    private final Clock clock;
    private final ResolvedServiceCatalog serviceCatalog;

    /**
     * The system clock, not the CDI one: Object Lock's remaining retention days has to count from the
     * same now as S3Service, which checks retention against {@code Instant.now()}, and the days without a KMS key's use
     * from the same now as KmsService, which records the use with it.
     */
    @Inject
    public IamConditionContextResolver(Instance<DynamoDbFacade> dynamoDbFacade,
                                       Instance<Ec2Service> ec2Service,
                                       Instance<S3Service> s3Service,
                                       Instance<IamService> iamService,
                                       Instance<LambdaWebService> lambdaWebService,
                                       Instance<RequestConditionSpelling> requestConditionSpellings,
                                       Instance<StoredResourceArns> storedResourceArns,
                                       Instance<TaggingStoreTags> taggingStore,
                                       RequestContext requestContext,
                                       RegionResolver regionResolver,
                                       EmulatorConfig config,
                                       CurrentVertxRequest currentVertxRequest,
                                       ResolvedServiceCatalog serviceCatalog) {
        this(dynamoDbFacade, ec2Service, s3Service, iamService,
                lambdaWebService, requestConditionSpellings, storedResourceArns, taggingStore, requestContext,
                regionResolver, config, currentVertxRequest, serviceCatalog, Clock.systemUTC());
    }

    IamConditionContextResolver(Instance<DynamoDbFacade> dynamoDbFacade,
                                Instance<Ec2Service> ec2Service,
                                Instance<S3Service> s3Service,
                                Instance<IamService> iamService,
                                Instance<LambdaWebService> lambdaWebService,
                                Instance<RequestConditionSpelling> requestConditionSpellings,
                                Instance<StoredResourceArns> storedResourceArns,
                                Instance<TaggingStoreTags> taggingStore,
                                RequestContext requestContext,
                                RegionResolver regionResolver,
                                EmulatorConfig config,
                                CurrentVertxRequest currentVertxRequest,
                                ResolvedServiceCatalog serviceCatalog, Clock clock) {
        this.dynamoDbFacade = dynamoDbFacade;
        this.ec2Service = ec2Service;
        this.s3Service = s3Service;
        this.iamService = iamService;
        this.lambdaWebService = lambdaWebService;
        this.requestConditionSpellings = requestConditionSpellings;
        this.arnProviders = new StoredResourceArnsByNamespace(storedResourceArns);
        this.taggingStore = taggingStore;
        this.requestContext = requestContext;
        this.regionResolver = regionResolver;
        this.config = config;
        this.currentVertxRequest = currentVertxRequest;
        this.clock = clock;
        this.serviceCatalog = serviceCatalog;
    }

    /**
     * The condition keys the tags of the resource {@code resource} names give: each resource-tag key the
     * request-resources table gives the ARN's type ({@code aws:ResourceTag/<key>},
     * {@code secretsmanager:ResourceTag/<key>}) for each tag the service of the ARN's namespace holds on it
     * ({@link StoredResourceArns#storedTags}), whatever the namespace; null when the table gives the type no such keys or
     * the service holds no tags there. Tag keys differing only in case are one condition key, as IAM's keys are,
     * holding every value, so a set operator sees each. Read for each ARN on its own, never borrowed from another
     * target in the same request; {@link #withResourceTags} puts them in that ARN's context. A resource the table
     * gives a tag parent ({@code tagParents}) has its parent's tags too, under its own (an API Gateway method has its
     * REST API's), and a key the table names after a type the resource lies in has that resource's tags
     * ({@link #containerTagKeys}).
     */
    public Map<String, List<String>> resourceTags(String resource) {
        if (!AwsArnUtils.isArn(resource)) {
            return null;
        }
        String namespace = AwsArnUtils.parse(resource).service();
        Map<String, List<String>> types = RequestResourceMembers.table().resourceTagKeys()
                .getOrDefault(namespace, Map.of());
        StoredResourceArns stored = types.isEmpty() ? null : arnProviders.find(namespace);
        if (stored == null) {
            return null;
        }
        return resourceTags(resource, stored::storedTags);
    }

    /**
     * {@link #resourceTags(String)} with the tags {@code tagsOf} gives each resource, for a service deciding its own
     * resource's policy with the tags it holds, as S3 decides an access point's.
     */
    public static Map<String, List<String>> resourceTags(String resource,
                                                         Function<String, Map<String, String>> tagsOf) {
        return resourceTags(resource, tagsOf.apply(resource), tagsOf);
    }

    /** As {@link #resourceTags(String, Function)}, with {@code own} for the tags of the resource itself. */
    private static Map<String, List<String>> resourceTags(String resource, Map<String, String> own,
                                                          Function<String, Map<String, String>> tagsOf) {
        return withResourceTags(resourceTagKeys(resource, withInheritedTags(resource, own, tagsOf)),
                containerTagKeys(resource, tagsOf));
    }

    /**
     * The condition keys each resource-tag key the request-resources table names after another type gives the
     * resource {@code resource} names ({@code containerTagKeys}): the tags {@code tagsOf} gives the resource of that
     * type it lies in, under the key, as an S3 Tables table's {@code s3tables:TableBucketTag/<key>} holds its table
     * bucket's tags while its {@code aws:ResourceTag/<key>} holds its own. Null when there are none.
     */
    public static Map<String, List<String>> containerTagKeys(String resource,
                                                             Function<String, Map<String, String>> tagsOf) {
        Map<String, List<String>> conditions = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        RequestResourceMembers.table().containerTagKeys(resource).forEach((prefix, container) ->
                tagsOf.apply(container).forEach((key, value) ->
                        conditions.computeIfAbsent(prefix + key, ignored -> new ArrayList<>()).add(value)));
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * The tags {@code own} of the resource {@code resource} names, laid over those {@code tagsOf} gives the one the
     * request-resources table gives it as its tag parent ({@code tagParents}), its own taking precedence, as API
     * Gateway's Developer Guide says of a stage's tags and its REST API's; its own alone when it has no parent.
     */
    private static Map<String, String> withInheritedTags(String resource, Map<String, String> own,
                                                         Function<String, Map<String, String>> tagsOf) {
        Optional<String> parent = RequestResourceMembers.table().tagParent(resource);
        if (parent.isEmpty()) {
            return own;
        }
        Map<String, String> tags = new LinkedHashMap<>(tagsOf.apply(parent.get()));
        tags.putAll(own);
        return tags;
    }

    /**
     * The condition keys {@link #resourceTags(String)} gives the resource {@code resource} names, as a request for
     * {@code action} reads them: without the keys the generated IAM condition-key table does not read for the action
     * (it reads no resource tag for {@code iam:PassRole}). Null when none is left. The tags of another service's
     * resource are read under the keys the action's own service gives its type: an instance's under
     * {@code ssm:resourceTag/} for {@code ssm:SendCommand}, under {@code ec2:ResourceTag/} for EC2's own actions.
     */
    public Map<String, List<String>> resourceTags(String action, String resource) {
        return readTags(action, resource, resourceTags(resource));
    }

    /**
     * {@code stored}, the tags of {@code resource}, as a request for {@code action} reads them: under the keys of
     * {@link #underKeysOf}, without those the generated IAM condition-key table does not read for the action.
     */
    private static Map<String, List<String>> readTags(String action, String resource,
                                                      Map<String, List<String>> stored) {
        Map<String, List<String>> tags = underKeysOf(action, resource, stored);
        Set<String> unread = IamConditionKeys.unreadTagPrefixes(action);
        if (tags == null || unread.isEmpty()) {
            return tags;
        }
        Map<String, List<String>> read = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        tags.forEach((key, values) -> {
            if (unread.stream().noneMatch(prefix -> key.regionMatches(true, 0, prefix, 0, prefix.length()))) {
                read.put(key, values);
            }
        });
        return read.isEmpty() ? null : read;
    }

    /**
     * The condition keys {@code tags}, the tags of the resource {@code resource} names, give it: each resource-tag key
     * the request-resources table gives the ARN's type for each tag, as {@link #resourceTags} gives them for the tags a
     * service holds, for a caller that holds the resource itself (the role a trust policy belongs to). Null when the
     * table gives the type no such keys or there are no tags.
     */
    public static Map<String, List<String>> resourceTagKeys(String resource, Map<String, String> tags) {
        if (!AwsArnUtils.isArn(resource) || tags == null || tags.isEmpty()) {
            return null;
        }
        String namespace = AwsArnUtils.parse(resource).service();
        Map<String, List<String>> types = RequestResourceMembers.table().resourceTagKeys()
                .getOrDefault(namespace, Map.of());
        List<String> prefixes = types.isEmpty() ? List.of() : resourceTagPrefixes(namespace, resource, types);
        if (prefixes.isEmpty()) {
            return null;
        }
        Map<String, List<String>> conditions = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        tags.forEach((key, value) -> prefixes.forEach(prefix ->
                conditions.computeIfAbsent(prefix + key, ignored -> new ArrayList<>()).add(value)));
        return conditions;
    }

    /** {@code tags} of a resource of another service, under the keys the table gives its type for the action's. */
    private static Map<String, List<String>> underKeysOf(String action, String resource,
                                                         Map<String, List<String>> tags) {
        int colon = action == null ? -1 : action.indexOf(':');
        if (tags == null || colon < 0) {
            return tags;
        }
        String namespace = action.substring(0, colon);
        List<String> prefixes = namespace.equals(AwsArnUtils.parse(resource).service()) ? List.of()
                : resourceTagPrefixes(namespace, resource, RequestResourceMembers.table().resourceTagKeys()
                        .getOrDefault(namespace, Map.of()));
        if (prefixes.isEmpty()) {
            return tags;
        }
        Map<String, List<String>> read = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        tags.forEach((key, values) -> {
            if (key.startsWith(RESOURCE_TAG_PREFIX)) {
                prefixes.forEach(prefix -> read.put(prefix + key.substring(RESOURCE_TAG_PREFIX.length()), values));
            }
        });
        return read;
    }

    /**
     * The condition keys the tables read from the record of the resource {@code resource} names for
     * {@code action}: what the service holding that resource keeps in the member a table asks for, by key, the IAM
     * condition key table's for the action ({@link StoredResourceArns#recorded}) and the request-resource table's for
     * the resource's type, each value of a list ({@link StoredResourceArns#recordedValues}), and the request condition
     * key table's keys holding the time since a date of the record, of the resource's namespace
     * ({@link ElapsedConditionKeys}), and each key the request-resource table gives the resource's type as the ARN of
     * the resource of another type it lies in, read from its ARN ({@link #containerKeys}: an Elastic Beanstalk
     * environment's {@code elasticbeanstalk:InApplication}). Null when the action takes none, the ARN is of no type a
     * table gives such a key, or the record holds nothing there, which is every resource a request names before the
     * value is set on it. Read for each ARN on its own, as the stored tags are, and {@link #withResourceTags} puts them
     * in that ARN's context.
     */
    public Map<String, List<String>> resourceKeys(String action, String resource) {
        if (!AwsArnUtils.isArn(resource)) {
            return null;
        }
        String namespace = AwsArnUtils.parse(resource).service();
        Map<String, IamConditionKeys.Resource> keys = IamConditionKeys.resources(action);
        Map<String, RequestResourceMembers.ResourceKey> recordKeys = recordKeys(action, namespace, resource);
        List<ElapsedConditionKeys.Elapsed> elapsed = ElapsedConditionKeys.of(action).stream()
                .filter(key -> key.key().startsWith(namespace + ":")).toList();
        Map<String, String> containers = containerKeys(resource);
        StoredResourceArns stored = keys.isEmpty() && recordKeys.isEmpty() && elapsed.isEmpty()
                ? null : arnProviders.find(namespace);
        if (stored == null && containers.isEmpty()) {
            return null;
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        containers.forEach((key, container) -> conditions.put(key, List.of(container)));
        if (stored == null) {
            return conditions;
        }
        keys.forEach((key, held) -> {
            if (held.arn().matcher(resource).matches()) {
                stored.recorded(resource, held.member()).ifPresent(value -> conditions.put(key, List.of(value)));
            }
        });
        if (!recordKeys.isEmpty()) {
            conditions.putAll(heldKeyValues(stored, namespace, resource, recordKeys));
        }
        for (ElapsedConditionKeys.Elapsed key : elapsed) {
            String value = key.value(stored.recordedValues(resource, key.members()), clock.instant());
            if (value != null) {
                conditions.put(key.key(), List.of(value));
            }
        }
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * Whether identity policies alone, not the resource's own policy, read a key, lowercased, of a request on
     * {@code resource}, so that a resource policy is evaluated without it: one the request-resource table reads from
     * the record of a resource of its type for identity policies alone ({@code kms:ResourceAliases}, which the KMS
     * developer guide gives "IAM policies only"), or one of its type's stored tags the table gives identity policies
     * alone (a KMS key's {@code aws:ResourceTag/}, "IAM policy only"). None on a resource of no such type.
     */
    public static Predicate<String> identityPolicyKeys(String resource) {
        if (resource == null || !AwsArnUtils.isArn(resource)) {
            return key -> false;
        }
        String namespace = AwsArnUtils.parse(resource).service();
        Map<String, IdentityPolicyKeys> types = IdentityPolicyKeys.BY_NAMESPACE.get(namespace);
        if (types == null) {
            return key -> false;
        }
        Map<String, RequestResourceMembers.ArnFormat> formats =
                RequestResourceMembers.table().formats().getOrDefault(namespace, Map.of());
        List<IdentityPolicyKeys> fitting = types.entrySet().stream()
                .filter(type -> formats.containsKey(type.getKey())
                        && formats.get(type.getKey()).pattern().matcher(resource).matches())
                .map(Map.Entry::getValue)
                .toList();
        return key -> fitting.stream().anyMatch(keys -> keys.reads(key));
    }

    /**
     * The keys, lowercased, identity policies alone read on a resource of one type: those read from its record, and
     * the prefixes of its stored tags.
     */
    private record IdentityPolicyKeys(Set<String> keys, List<String> prefixes) {
        static final Map<String, Map<String, IdentityPolicyKeys>> BY_NAMESPACE =
                byNamespace(RequestResourceMembers.table());

        boolean reads(String key) {
            return keys.contains(key) || prefixes.stream().anyMatch(key::startsWith);
        }

        private static Map<String, Map<String, IdentityPolicyKeys>> byNamespace(RequestResourceMembers.Table table) {
            Map<String, Map<String, Set<String>>> keys = new LinkedHashMap<>();
            table.resourceKeys().forEach((namespace, types) -> types.forEach((type, typeKeys) ->
                    typeKeys.forEach((key, spec) -> {
                        if (spec.identityPoliciesOnly()) {
                            keys.computeIfAbsent(namespace, ignored -> new LinkedHashMap<>())
                                    .computeIfAbsent(type, ignored -> new LinkedHashSet<>())
                                    .add(key.toLowerCase(Locale.ROOT));
                        }
                    })));
            Map<String, Map<String, List<String>>> prefixes = table.identityPolicyTagKeys();
            Set<String> namespaces = new LinkedHashSet<>(keys.keySet());
            namespaces.addAll(prefixes.keySet());
            Map<String, Map<String, IdentityPolicyKeys>> result = new LinkedHashMap<>();
            for (String namespace : namespaces) {
                Set<String> types = new LinkedHashSet<>(keys.getOrDefault(namespace, Map.of()).keySet());
                types.addAll(prefixes.getOrDefault(namespace, Map.of()).keySet());
                Map<String, IdentityPolicyKeys> byType = new LinkedHashMap<>();
                for (String type : types) {
                    byType.put(type, new IdentityPolicyKeys(
                            Set.copyOf(keys.getOrDefault(namespace, Map.of()).getOrDefault(type, Set.of())),
                            prefixes.getOrDefault(namespace, Map.of()).getOrDefault(type, List.of()).stream()
                                    .map(prefix -> prefix.toLowerCase(Locale.ROOT)).toList()));
                }
                result.put(namespace, Map.copyOf(byType));
            }
            return Map.copyOf(result);
        }
    }

    /**
     * The keys the request-resource table reads from the record of a resource of the namespace's type whose format the
     * ARN {@code resource} fits, in the ARN's partition, that the Service Reference lists among the condition keys of
     * the namespace of {@code action} ({@link RequestResources#listsConditionKey}): each from the member it names (an
     * EKS access entry's {@code eks:username}, its {@code username}; an EC2 subnet's {@code ec2:Vpc}, its
     * {@code VpcId}), as {@link #recordedKeyValues} reads it. Another service's action on the resource reads none its
     * service does not list: {@code ssm:SendCommand} reads no {@code ec2:InstanceType} of the instance it runs on.
     */
    private static Map<String, RequestResourceMembers.ResourceKey> recordKeys(String action, String namespace,
                                                                             String resource) {
        if (action == null || action.indexOf(':') < 0) {
            return Map.of();
        }
        String partition = AwsArnUtils.parse(resource).partition();
        String reading = namespaceOf(action);
        Map<String, RequestResourceMembers.ResourceKey> keys = new LinkedHashMap<>();
        typeKeys(namespace, resource).forEach((key, spec) -> {
            if (spec.readIn(partition) && RequestResources.listsConditionKey(reading, key)) {
                keys.put(key, spec);
            }
        });
        return keys;
    }

    /**
     * The values of {@code keys}, the keys of the resource {@code resource} names, from what {@code stored}, the
     * service holding it, holds ({@link #ownKeyValues}): of the resource itself, and for a key with an {@code of}, of
     * the resource of that type it lies in ({@link #holderArn}: an IAM Identity Center application's
     * {@code sso:PrimaryRegion}, its instance's {@code PrimaryRegion}).
     */
    private Map<String, List<String>> heldKeyValues(StoredResourceArns stored, String namespace, String resource,
                                                    Map<String, RequestResourceMembers.ResourceKey> keys) {
        Map<String, RequestResourceMembers.ResourceKey> own = new LinkedHashMap<>();
        Map<String, Map<String, RequestResourceMembers.ResourceKey>> held = new LinkedHashMap<>();
        keys.forEach((key, spec) -> {
            if (spec.of() == null) {
                own.put(key, spec);
            } else {
                holderArn(namespace, resource, key, spec.of()).ifPresent(holder ->
                        held.computeIfAbsent(holder, ignored -> new LinkedHashMap<>()).put(key, spec));
            }
        });
        Map<String, List<String>> values = new LinkedHashMap<>();
        if (!own.isEmpty()) {
            values.putAll(ownKeyValues(stored, namespace, resource, own));
        }
        held.forEach((holder, holderKeys) -> values.putAll(ownKeyValues(stored, namespace, holder, holderKeys)));
        return values;
    }

    /**
     * The ARN of the resource of {@code of}'s type that {@code resource} lies in, which {@code key} is read from: that
     * type's format filled with the values the ARN gives its variables, read by the format of each type of the
     * namespace the table gives the key through that type and the ARN fits ({@link #settled}). Empty where no one ARN
     * is left, or the ARN leaves a variable open ({@code *}).
     */
    private Optional<String> holderArn(String namespace, String resource, String key,
                                       RequestResourceMembers.TagParent of) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Map<String, RequestResourceMembers.ArnFormat> formats = table.formats().getOrDefault(namespace, Map.of());
        Set<String> wanted = RequestResourceMembers.variableNames(of.arn());
        Set<String> found = new LinkedHashSet<>();
        table.resourceKeys().getOrDefault(namespace, Map.of()).forEach((type, typeKeys) -> {
            RequestResourceMembers.ResourceKey spec = typeKeys.get(key);
            RequestResourceMembers.ArnFormat format = formats.get(type);
            if (spec != null && of.equals(spec.of()) && format != null
                    && format.pattern().matcher(resource).matches()) {
                settled(type, format.format(), resource, wanted, of.type())
                        .filter(values -> !values.containsValue("*"))
                        .ifPresent(values -> found.add(RequestResourceMembers.filled(of.arn(), values)));
            }
        });
        return found.size() == 1 ? Optional.of(found.iterator().next()) : Optional.empty();
    }

    /**
     * The values {@link #recordedKeyValues} gives {@code keys}, the keys of the resource {@code resource} names, from
     * what {@code stored}, the service holding it, holds: its whole record where a key reads a structure
     * ({@link StoredResourceArns#heldRecord}), else each value of each member the keys read
     * ({@link StoredResourceArns#recordedValues}). In the Region and account of the ARN, the request's where it names
     * none (an EC2 image's).
     */
    private Map<String, List<String>> ownKeyValues(StoredResourceArns stored, String namespace, String resource,
                                                   Map<String, RequestResourceMembers.ResourceKey> keys) {
        Set<String> members = readMembers(keys.values());
        Optional<Object> held = keys.values().stream().anyMatch(spec -> !spec.fill().isEmpty())
                ? stored.heldRecord(resource) : Optional.empty();
        Map<String, List<String>> recorded = members.isEmpty() ? Map.of()
                : held.map(record -> RecordMembers.values(record, members))
                        .orElseGet(() -> stored.recordedValues(resource, members));
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String region = arn.region().isEmpty() ? requestRegion() : arn.region();
        String account = arn.accountId().isEmpty() ? requestContext.getAccountId() : arn.accountId();
        return recordedKeyValues(namespace, keys, recorded, held.map(RecordMembers::tree).orElse(null), region,
                account);
    }

    /** The members {@code keys} read their values from, alias members included; none for a structure key. */
    private static Set<String> readMembers(Collection<RequestResourceMembers.ResourceKey> keys) {
        Set<String> members = new LinkedHashSet<>();
        for (RequestResourceMembers.ResourceKey spec : keys) {
            if (spec.fill().isEmpty()) {
                members.add(spec.member());
                if (spec.alias() != null) {
                    members.add(spec.alias());
                }
            }
        }
        return members;
    }

    /**
     * The value of each of {@code keys}, the request-resource table's keys of a resource of the namespace, from
     * {@code recorded}, each value its record holds in each member the keys read ({@link RecordMembers#values}), and
     * {@code held}, the record as a whole, null where no key reads a structure: each value of the key's member, as the
     * ARN of the namespace's type {@code arn} names where the key has one, in {@code region} and {@code account}
     * ({@code ec2:Vpc}, a subnet's {@code VpcId}); the {@code alias} member's values where the record holds some, the
     * member's otherwise ({@code ec2:Owner}); the ARN the structure a key with a {@code fill} names gives
     * ({@link RequestResources#structureArn}: {@code ec2:AccepterVpc}); and the key's {@code unset} value where the
     * record holds none for it but holds something. A key holding nothing is left out.
     */
    private Map<String, List<String>> recordedKeyValues(String namespace,
                                                        Map<String, RequestResourceMembers.ResourceKey> keys,
                                                        Map<String, List<String>> recorded, JsonNode held,
                                                        String region, String account) {
        String partition = regionResolver.partitionForRegion(region);
        Map<String, List<String>> values = new LinkedHashMap<>();
        keys.forEach((key, spec) -> {
            List<String> found;
            if (!spec.fill().isEmpty()) {
                String arn = held == null ? null : RequestResources.structureArn(namespace, spec,
                        RecordMembers.member(held, spec.member()), region, account,
                        regionResolver::partitionForRegion);
                found = arn == null ? List.of() : List.of(arn);
            } else {
                List<String> aliased = spec.alias() == null ? List.of()
                        : recorded.getOrDefault(spec.alias(), List.of());
                found = aliased.isEmpty() ? recorded.getOrDefault(spec.member(), List.of()) : aliased;
                if (spec.arn() != null) {
                    found = found.stream().map(value -> RequestResources.idArn(namespace, spec.arn(), value,
                            partition, region, account)).toList();
                }
            }
            if (!found.isEmpty()) {
                values.put(key, found);
            } else if (spec.unset() != null && !recorded.isEmpty()) {
                values.put(key, List.of(spec.unset()));
            }
        });
        return values;
    }

    /** The keys the request-resource table gives the types whose format the ARN {@code resource} fits. */
    private static Map<String, RequestResourceMembers.ResourceKey> typeKeys(String namespace, String resource) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Map<String, RequestResourceMembers.ArnFormat> formats = table.formats().getOrDefault(namespace, Map.of());
        Map<String, RequestResourceMembers.ResourceKey> keys = new LinkedHashMap<>();
        table.resourceKeys().getOrDefault(namespace, Map.of()).forEach((type, typeKeys) -> {
            RequestResourceMembers.ArnFormat format = formats.get(type);
            if (format != null && format.pattern().matcher(resource).matches()) {
                keys.putAll(typeKeys);
            }
        });
        return keys;
    }

    /**
     * {@code context} without the keys AWS does not offer in the partition of {@code resource}, which a request may
     * give too: a CreateDocument in another partition carries no {@code ssm:DocumentType}.
     */
    private static Map<String, List<String>> withoutKeysOfOtherPartitions(Map<String, List<String>> context,
                                                                          String resource) {
        if (context == null || !AwsArnUtils.isArn(resource)) {
            return context;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        List<String> unread = typeKeys(arn.service(), resource).entrySet().stream()
                .filter(key -> !key.getValue().readIn(arn.partition()))
                .map(Map.Entry::getKey).toList();
        if (unread.isEmpty()) {
            return context;
        }
        Map<String, List<String>> read = new LinkedHashMap<>(context);
        read.keySet().removeIf(key -> unread.stream().anyMatch(key::equalsIgnoreCase));
        return read;
    }

    /**
     * {@code context} with the condition keys the resource {@code resource} names gives a request for
     * {@code action}, as each resource a request names is checked: its stored tags
     * ({@link #resourceTags(String, String)}), then its record ({@link #resourceKeys}), a key the table reads from
     * the request first ({@link RequestResourceMembers.ResourceKey#requestFirst}) keeping the value the request gives,
     * and without the keys AWS does not offer in its partition; a key holding the ARN of a resource the request names
     * by members with one of its variables left open filled from {@code resource}'s ({@link #withVariablesOf}).
     */
    public Map<String, List<String>> withResourceContext(Map<String, List<String>> context, String action,
                                                         String resource) {
        Map<String, List<String>> tagged = withResourceTags(withoutKeysOfOtherPartitions(
                withVariablesOf(context, action, resource), resource), resourceTags(action, resource));
        return withResourceTags(tagged, withoutKeysTheRequestGives(resourceKeys(action, resource), tagged, resource));
    }

    /**
     * The value of each key the request resources table gives the type of the resource {@code resource} names as the
     * ARN of the resource of another type it lies in ({@link RequestResourceMembers.Table#containerKeysOf}), by key:
     * that type's format filled with the values the ARN gives its variables, settled where a variable that may hold a
     * {@code /} lets the ARN give them several ways ({@link #settled}: an Elastic Beanstalk application version's
     * {@code applicationversion/a/b/c} lies in application {@code a} or {@code a/b}, whichever Elastic Beanstalk holds
     * it in or, for one not made yet, holds). None for a key whose values the ARN leaves open ({@code *}) or the
     * service does not settle.
     */
    private Map<String, String> containerKeys(String resource) {
        RequestResourceMembers.Contained contained = RequestResourceMembers.table().containerKeysOf(resource)
                .orElse(null);
        if (contained == null) {
            return Map.of();
        }
        Map<String, String> found = new LinkedHashMap<>();
        contained.keys().forEach((key, container) -> settled(contained.type(), contained.format(), resource,
                RequestResourceMembers.variableNames(container.arn()), container.type())
                .filter(values -> !values.containsValue("*"))
                .ifPresent(values -> found.put(key, RequestResourceMembers.filled(container.arn(), values))));
        return found;
    }

    /**
     * The values {@code arn}, an ARN of {@code type} and its {@code format}, gives the variables {@code wanted}: those
     * every way it fills the format's variables gives alike ({@link RequestResourceMembers#splits}) or, where a
     * variable that may hold a {@code /} lets those ways differ, those of the ways naming a resource the service holds
     * ({@link StoredResourceArns#holds}), else, with {@code outer} given, of the ways whose values of {@code wanted}
     * name a resource of {@code outer} it holds (an application version not made yet, in the application it is made
     * in). Empty where no one set of values remains.
     */
    private Optional<Map<String, String>> settled(String type, String format, String arn, Set<String> wanted,
                                                  String outer) {
        List<Map<String, String>> splits = RequestResourceMembers.splits(format, arn);
        Optional<Map<String, String>> alike = alike(splits, wanted);
        if (alike.isPresent() || splits.size() < 2) {
            return alike;
        }
        StoredResourceArns stored = arnProviders.find(AwsArnUtils.parse(arn).service());
        if (stored == null) {
            return Optional.empty();
        }
        Optional<Map<String, String>> held = alike(splits.stream().filter(split -> stored.holds(type, split))
                .toList(), wanted);
        if (held.isPresent() || outer == null) {
            return held;
        }
        return alike(splits.stream().filter(split -> stored.holds(outer, only(split, wanted))).toList(), wanted);
    }

    /** The values of {@code wanted} every one of {@code splits} gives alike; empty for none, or where they differ. */
    private static Optional<Map<String, String>> alike(List<Map<String, String>> splits, Set<String> wanted) {
        Set<Map<String, String>> given = splits.stream().map(split -> only(split, wanted)).collect(Collectors.toSet());
        return given.size() == 1 ? Optional.of(given.iterator().next()) : Optional.empty();
    }

    private static Map<String, String> only(Map<String, String> split, Set<String> wanted) {
        Map<String, String> kept = new LinkedHashMap<>(split);
        kept.keySet().retainAll(wanted);
        return kept;
    }

    /**
     * {@code context} with each value of a key the request condition key table gives the ARN of a resource the request
     * names by members ({@link RequestConditionKeys#arnResource}) that leaves a variable open ({@code *}, the request
     * leaving its member out) holding there the value the ARN of {@code resource}, the resource checked, gives that
     * variable, where each type of its namespace whose format that ARN fits gives it one value ({@link #settled}):
     * UpdateEnvironment's {@code elasticbeanstalk:FromApplicationVersion} is a version of the application of the
     * environment it updates, which a request naming the environment by its name alone does not name. The context as
     * it is for a key of no such resource or a value leaving no variable open.
     */
    private Map<String, List<String>> withVariablesOf(Map<String, List<String>> context, String action,
                                                      String resource) {
        if (context == null || context.isEmpty() || !AwsArnUtils.isArn(resource)) {
            return context;
        }
        Map<String, RequestResourceMembers.ArnFormat> formats = RequestResourceMembers.table().formats()
                .getOrDefault(AwsArnUtils.parse(resource).service(), Map.of());
        Map<String, List<String>> result = null;
        for (Map.Entry<String, List<String>> key : context.entrySet()) {
            RequestResourceMembers.Resource named = RequestConditionKeys.arnResource(action, key.getKey());
            RequestResourceMembers.ArnFormat format = named == null ? null : formats.get(named.types().getFirst());
            if (format == null) {
                continue;
            }
            List<String> filled = key.getValue().stream()
                    .map(value -> filledFrom(format.format(), value, formats, resource)).toList();
            if (!filled.equals(key.getValue())) {
                if (result == null) {
                    result = new LinkedHashMap<>(context);
                }
                result.put(key.getKey(), filled);
            }
        }
        return result == null ? context : result;
    }

    /**
     * {@code value}, an ARN of {@code format} that fills it one way leaving a variable open, with each variable it
     * leaves open holding the one value the ARN {@code resource} gives a variable of that name in each type of
     * {@code formats} it fits ({@link #settled}); {@code value} as it is where it leaves none open or
     * {@code resource} gives no one such value.
     */
    private String filledFrom(String format, String value, Map<String, RequestResourceMembers.ArnFormat> formats,
                              String resource) {
        List<Map<String, String>> open = RequestResourceMembers.splits(format, value).stream()
                .filter(split -> split.containsValue("*")).toList();
        if (open.size() != 1) {
            return value;
        }
        Map<String, String> filled = new LinkedHashMap<>(open.getFirst());
        open.getFirst().forEach((variable, given) -> {
            if (!"*".equals(given)) {
                return;
            }
            Set<String> held = new HashSet<>();
            formats.forEach((type, other) -> settled(type, other.format(), resource, Set.of(variable), null)
                    .map(values -> values.get(variable)).ifPresent(held::add));
            if (held.size() == 1 && !held.contains("*")) {
                filled.put(variable, held.iterator().next());
            }
        });
        return RequestResourceMembers.filled(format, filled);
    }

    /** A resource record's keys, without those the table reads from the request first that {@code given} holds. */
    private static Map<String, List<String>> withoutKeysTheRequestGives(Map<String, List<String>> recorded,
                                                                        Map<String, List<String>> given,
                                                                        String resource) {
        // A request checked on "*" names no resource, whose record gives no key.
        if (recorded == null || recorded.isEmpty() || given == null) {
            return recorded;
        }
        Map<String, RequestResourceMembers.ResourceKey> specs =
                typeKeys(AwsArnUtils.parse(resource).service(), resource);
        Map<String, List<String>> kept = new LinkedHashMap<>(recorded);
        kept.keySet().removeIf(key -> specs.containsKey(key) && specs.get(key).requestFirst()
                && given.keySet().stream().anyMatch(key::equalsIgnoreCase));
        return kept;
    }

    /**
     * As {@link #withResourceContext}, for a resource a Resource Groups Tagging API write names, whose tags may be in
     * that API's own store ({@link TaggingStoreTags}): each set of condition keys the policies must allow the write
     * with, so that a Deny on a tag refuses it wherever the tag is kept. The first set has the tags the service owning
     * the resource keeps alone, and the next the store's beside them. The store takes the tags of a resource whose
     * service has no part in the tagging API, but its copy may also be left from before the resource was made, so a tag
     * the service does not have can refuse the write and never grants it. A service that keeps its resources' tags in
     * that store, as Glue does, has them, so they are in the first set too and can grant. The service's value of a tag
     * both have is the resource's, as GetResources returns it.
     *
     * <p>A service answers for the caller's own account and Region: for an ARN of another the store's value of a tag
     * counts beside its own, and the tags the store keeps under the ARN's account and Region are read beside those it
     * keeps under {@code accountId} and {@code region}.
     */
    public List<Map<String, List<String>>> withTaggingApiResourceContext(Map<String, List<String>> context,
                                                                         String action, String resource,
                                                                         String region, String accountId) {
        Map<String, List<String>> own = withResourceContext(context, action, resource);
        if (!AwsArnUtils.isArn(resource) || taggingStore == null || !taggingStore.isResolvable()) {
            return List.of(own);
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String arnAccount = arn.accountId().isBlank() ? accountId : arn.accountId();
        String arnRegion = arn.region().isBlank() ? region : arn.region();
        boolean elsewhere = !Objects.equals(arnAccount, accountId) || !Objects.equals(arnRegion, region);
        TaggingStoreTags store = taggingStore.get();
        List<Map<String, String>> copies = new ArrayList<>(List.of(store.storedTags(accountId, region, resource)));
        if (elsewhere) {
            copies.add(store.storedTags(arnAccount, arnRegion, resource));
        }
        copies.removeIf(Map::isEmpty);
        if (copies.isEmpty()) {
            return List.of(own);
        }
        StoredResourceArns owner = arnProviders.find(arn.service());
        // A set, as a service that keeps its own tags in the tagging store gives the same keys twice.
        Set<Map<String, List<String>>> contexts = new LinkedHashSet<>();
        contexts.add(own);
        Function<String, Map<String, String>> tagsOf = owner == null ? ignored -> Map.of() : owner::storedTags;
        Map<String, String> ownTags = tagsOf.apply(resource);
        for (Map<String, String> copy : copies) {
            Map<String, String> tags = new LinkedHashMap<>(ownTags);
            copy.forEach(elsewhere ? tags::put : tags::putIfAbsent);
            contexts.add(withResourceTags(withResourceTags(context,
                    readTags(action, resource, resourceTags(resource, tags, tagsOf))), resourceKeys(action, resource)));
        }
        return List.copyOf(contexts);
    }

    /**
     * {@code context} without each key the request gives that the Service Reference lists for {@code action} on other
     * resource types than {@code resource}'s alone ({@link RequestConditionKeys#keyResourceTypes}), "Pay close
     * attention to whether the key is in the same row as a specific resource type": a check on a security group
     * ModifyInstanceAttribute names holds none of the {@code ec2:Attribute} keys of its instance. A resource of no type
     * of the action's namespace the request resources table knows, of a type the reference gives the action no row for
     * ({@link RequestConditionKeys#actionResourceTypes}: the method a PutMethod puts, under {@code apigateway:PUT}), or
     * {@code *}, keeps every key; {@code context} itself when none goes.
     */
    public static Map<String, List<String>> withoutKeysOfOtherTypes(Map<String, List<String>> context, String action,
                                                                    String resource) {
        int colon = action == null ? -1 : action.indexOf(':');
        Map<String, List<String>> listed = colon < 0 ? Map.of() : RequestConditionKeys.keyResourceTypes(action);
        String type = listed.isEmpty() || context == null ? null : resourceType(action.substring(0, colon), resource);
        if (type == null || !RequestConditionKeys.actionResourceTypes(action).contains(type)) {
            return context;
        }
        Map<String, List<String>> result = new LinkedHashMap<>(context);
        listed.forEach((key, types) -> {
            if (!types.contains(type)) {
                result.keySet().removeIf(key::equalsIgnoreCase);
            }
        });
        return result.size() == context.size() ? context : result;
    }

    /**
     * {@code context} with the condition keys read from a resource itself, its stored tags through
     * {@link #resourceTags} or its record through {@link #resourceKeys}, each in place of
     * any key of the same name, case aside, the context held; {@code context} itself when there are none.
     */
    public static Map<String, List<String>> withResourceTags(Map<String, List<String>> context,
                                                             Map<String, List<String>> resourceTags) {
        if (resourceTags == null || resourceTags.isEmpty()) {
            return context;
        }
        Map<String, List<String>> result = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
        resourceTags.forEach((key, values) -> {
            result.keySet().removeIf(key::equalsIgnoreCase);
            result.put(key, List.copyOf(values));
        });
        return result;
    }

    /**
     * The resource-tag key prefixes {@code types} gives the namespace's type whose ARN format {@code resource} fits,
     * the longest format where several do (a type whose ARN extends another's is its own); none when it fits none.
     */
    private static List<String> resourceTagPrefixes(String namespace, String resource,
                                                    Map<String, List<String>> types) {
        String type = fittedType(namespace, resource, types.keySet());
        return type == null ? List.of() : types.get(type);
    }

    /**
     * The operation of {@code namespace} botocore does not model whose request members the request condition key
     * table reads, as {@code <namespace>:<Operation>}, as its vendored source names it: EC2 Instance Connect's
     * OpenTunnel, the operation the AWS CLI presigns its WebSocket URL for. Empty for a namespace the table gives none.
     */
    public static Optional<String> parameterOperation(String namespace) {
        return Optional.ofNullable(RequestConditionKeys.parameterOperation(namespace));
    }

    /**
     * The one operation of {@code namespace} AWS does not model that its vendored source says is authorized as an
     * action, as {@code <namespace>:<Operation>}: Amazon MWAA's CheckAuthorization, which the MWAA user guide's
     * CloudTrail records show for an authorization check.
     *
     * @throws IllegalStateException where the table gives the namespace no such operation, or several
     */
    public static String authorizedOperation(String namespace) {
        return RequestConditionKeys.authorizedOperation(namespace);
    }

    /**
     * The request member of {@code operation}, one AWS does not model, that holds the IAM Identity Center groups of
     * the user the request is made for, as its vendored source says of the member's key: MWAA's {@code TeamNames}
     * ("The list of IAM Identity Center groups the user belongs to").
     *
     * @throws IllegalStateException where the table gives the operation none
     */
    public static String identityCenterGroupsMember(String operation) {
        return RequestConditionKeys.identityCenterGroups(operation);
    }

    /**
     * The resource type of {@code namespace} whose ARN format {@code resource} fits, the longest format where several
     * do (a type whose ARN extends another's is its own); null when it fits none.
     */
    public static String resourceType(String namespace, String resource) {
        return namespace == null || resource == null ? null : fittedType(namespace, resource,
                RequestResourceMembers.table().formats().getOrDefault(namespace, Map.of()).keySet());
    }

    /** The type among {@code types} of {@code namespace} whose ARN format {@code resource} fits, the longest. */
    private static String fittedType(String namespace, String resource, Collection<String> types) {
        Map<String, RequestResourceMembers.ArnFormat> formats = RequestResourceMembers.table().formats()
                .getOrDefault(namespace, Map.of());
        RequestResourceMembers.ArnFormat fitted = null;
        String fittedType = null;
        for (String type : types) {
            RequestResourceMembers.ArnFormat format = formats.get(type);
            if (format != null && format.pattern().matcher(resource).matches()
                    && (fitted == null || format.format().length() > fitted.format().length())) {
                fitted = format;
                fittedType = type;
            }
        }
        return fittedType;
    }

    /**
     * The condition keys a request for {@code action} carries: those its namespace's own reader gives, where it has
     * one, and each other key the request condition key table reads from its members, for the operation
     * {@code IamEnforcementFilter} resolved the request to.
     */
    public Map<String, List<String>> resolve(String credentialScope, String action,
                                             ContainerRequestContext ctx) {
        return resolve(credentialScope, action, IamEnforcementFilter.resolvedOperation(ctx), ctx);
    }

    /**
     * {@link #resolve(String, String, ContainerRequestContext)} for a request calling {@code operation}, as
     * {@code <namespace>:<Operation>}, which picks the table's entry for an operation AWS authorizes under another
     * action's name; null reads the action's own.
     */
    public Map<String, List<String>> resolve(String credentialScope, String action, String operation,
                                             ContainerRequestContext ctx) {
        // A namespace's own reader reads the keys of the action a request is checked as, which hold what the table
        // reads them as for that action's request: a part S3 checks as s3:PutObject carries its upload's KMS key.
        Map<String, List<String>> own = withFoundResourceArns(action, switch (credentialScope) {
            case "s3" -> s3ConditionContext(action, operation, ctx);
            case "ec2" -> ec2ConditionContext(action, ctx);
            case "dynamodb" -> dynamoDbConditionContext(action, ctx);
            case "iam" -> iamConditionContext(action, ctx);
            case "lambda" -> lambdaConditionContext(action, ctx);
            default -> null;
        });
        Map<String, List<String>> members = withApiConditions(
                requestMemberConditions(credentialScope, action, operation, ctx), action, operation, ctx);
        JsonNode rules = RequestResources.conditionValues(action);
        if (!rules.isMissingNode()) {
            Map<String, List<String>> documented = ConditionValueReaders.values(rules, PassedRoles.jsonBody(ctx));
            if (!documented.isEmpty()) {
                Map<String, List<String>> conditions = new LinkedHashMap<>(members == null ? Map.of() : members);
                conditions.putAll(documented);
                members = conditions;
            }
        }
        if (own == null || members == null) {
            return own == null ? members : own;
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>(own);
        members.forEach(conditions::putIfAbsent);
        return conditions;
    }

    /**
     * {@code members} with each key the request holds by the API it reached the service by
     * ({@link RequestConditionKeys#apiValues}), where its members give that key none: a request of SES's API v2 holds
     * {@code ses:ApiVersion} {@code 2}, and one of its API v1 {@code 1}. The API is the one its route or its Query form
     * names ({@link RequestResources#requestApi}), never a member a caller adds, read as its members are read
     * ({@link #apiReads}): a v1 request declaring v2's API version in its form, or none, is run by v1's handler and
     * holds {@code 1}. {@code members} as they are where the request's API is not known or the table gives none.
     */
    private static Map<String, List<String>> withApiConditions(Map<String, List<String>> members, String action,
                                                               String operation, ContainerRequestContext ctx) {
        Map<String, Map<String, String>> values = RequestConditionKeys.apiValues(
                RequestConditionKeys.entry(action, operation));
        if (values.isEmpty() || operation == null) {
            return members;
        }
        Set<String> apis = new LinkedHashSet<>();
        values.values().forEach(byApi -> apis.addAll(byApi.keySet()));
        Predicate<String> reads = apiReads(apis, RequestResources.requestApi(operation, ctx), ctx);
        if (reads == null) {
            return members;
        }
        Map<String, List<String>> conditions = members == null ? new LinkedHashMap<>() : new LinkedHashMap<>(members);
        values.forEach((key, byApi) -> byApi.forEach((named, value) -> {
            if (reads.test(named)) {
                conditions.putIfAbsent(key, List.of(value));
            }
        }));
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * The condition keys of the request a service makes to IAM to create {@code created}, a service-linked role an
     * operation has it create as the caller: those its members carry as IAM reads them from a request it receives
     * ({@link #iamRequestConditions}, {@code iam:AWSServiceName}), the ones every call a service makes for its
     * caller holds ({@link #putForwardedCallValues}), and the service creating the role, which the request is called
     * via ({@link #putForwardingService}). The filter deciding the role for the signer of a request and a service
     * deciding it for a role it acts as both read them here.
     */
    public Map<String, List<String>> createdRoleConditions(IamAuthorizedActions.CreatedRole created) {
        Map<String, List<String>> conditions = new HashMap<>(iamRequestConditions(created.action(),
                created.request()));
        putForwardedCallValues(conditions);
        putForwardingService(conditions, created.endpoint());
        return conditions;
    }

    /**
     * The condition keys an IAM request for {@code action} carries in its members, each read from the member of
     * {@code request} holding it, as from the form of a request IAM receives: {@code iam:AWSServiceName} from the
     * {@code AWSServiceName} of a request a service makes to create its service-linked role.
     */
    public Map<String, List<String>> iamRequestConditions(String action, Map<String, String> request) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        IamConditionKeys.members(action).forEach((key, member) -> {
            String value = request.get(member);
            if (value != null) {
                conditions.put(key, List.of(value));
            }
        });
        return conditions;
    }

    private Map<String, List<String>> iamConditionContext(String action, ContainerRequestContext ctx) {
        Map<String, String> members = IamConditionKeys.members(action);
        Map<String, String> targets = IamConditionKeys.targets(action);
        Map<String, IamConditionKeys.MapKeyPart> mapKeyParts = IamConditionKeys.mapKeyParts(action);
        if (members.isEmpty() && targets.isEmpty() && mapKeyParts.isEmpty()) {
            return null;
        }
        Map<String, String> form = formParameters(ctx);
        Map<String, List<String>> conditions = iamRequestConditions(action, form);
        targets.forEach((key, target) -> {
            if (key.contains("${TagKey}")) {
                Map<String, String> tags = storedTargetValue(target, form.get(target), IamRole::getTags, IamUser::getTags);
                if (tags != null) {
                    tags.forEach((tag, value) -> conditions.put(key.replace("${TagKey}", tag), List.of(value)));
                }
            } else {
                String value = storedTargetValue(target, form.get(target),
                        IamRole::getPermissionsBoundaryArn, IamUser::getPermissionsBoundaryArn);
                if (value != null) {
                    conditions.put(key, List.of(value));
                }
            }
        });
        if (!mapKeyParts.isEmpty()) {
            addIamMapKeyParts(conditions, form, mapKeyParts);
        }
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * The keys a request takes from a part of each key of a map it carries, as the table gives them from the format the
     * API reference gives the map's keys: {@code iam:AccountPropertyNamespaces} is the {@code Namespace} of each
     * {@code PutAccountProperties} {@code Properties} key, "each key uses the format Namespace/PropertyName". A key not
     * in the format names nothing, and a part two keys share is named once.
     */
    private static void addIamMapKeyParts(Map<String, List<String>> conditions, Map<String, String> form,
                                          Map<String, IamConditionKeys.MapKeyPart> mapKeyParts) {
        MultivaluedMap<String, String> parameters = queryParameters(form);
        mapKeyParts.forEach((key, part) -> {
            List<String> values = new ArrayList<>();
            for (AwsQueryLists.IndexedMember entry : AwsQueryLists.members(parameters, part.member(), "entry")) {
                String mapKey = form.get(entry.prefix() + "." + part.keyMember());
                String value = mapKey == null ? null : part.of(mapKey);
                if (value != null && !values.contains(value)) {
                    values.add(value);
                }
            }
            if (!values.isEmpty()) {
                conditions.put(key, values);
            }
        });
    }

    /** A Query request's flat form as the parameters the Query list readers take. */
    private static MultivaluedMap<String, String> queryParameters(Map<String, String> form) {
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        form.forEach(parameters::putSingle);
        return parameters;
    }

    private <T> T storedTargetValue(String target, String name,
                                    Function<IamRole, T> roleValue, Function<IamUser, T> userValue) {
        if (name == null || !iamService.isResolvable()) {
            return null;
        }
        String account = requestContext.getAccountId();
        return switch (target) {
            case "RoleName" -> iamService.get().findRole(account, name).map(roleValue).orElse(null);
            case "UserName" -> iamService.get().findUser(account, name).map(userValue).orElse(null);
            default -> throw new IllegalStateException("Unknown IAM condition key target: " + target);
        };
    }

    /**
     * The contexts a Query request for {@code action} is checked in by a policy the operation evaluates itself, as STS
     * does the trust policy of the role an AssumeRole names: {@code context} with each key the request condition key
     * table reads from the request's members ({@code sts:RoleSessionName}, {@code sts:ExternalId}), once for each set
     * of tags the tag-on-create table reads from it, with that set's tags as {@code aws:RequestTag/<key>} and
     * {@code aws:TagKeys}, as the enforcement filter checks the caller's own policies; once with the member keys alone
     * when it carries none. A repeated parameter keeps its first value, as a Query handler reads it, and a list gives
     * each of its members ({@link #formValues}), as {@code sts:TransitiveTagKeys} does.
     */
    public static List<Map<String, List<String>>> requestContextsOfForm(String action,
                                                                        MultivaluedMap<String, String> params,
                                                                        Map<String, List<String>> context) {
        Map<String, String> form = firstValues(params);
        Map<String, List<String>> withMembers = new HashMap<>(context);
        Map<String, List<String>> members = requestConditions(action,
                member -> formValues(form, member.startsWith("?") ? member.substring(1) : member),
                NOTHING_FILLED, NAMING_NOTHING, FINDING_NOTHING, null);
        if (members != null) {
            withMembers.putAll(members);
        }
        return withRequestTags(withMembers, TagOnCreate.ofForm(action, form).filter(TagOnCreate.Tagging::requestTags)
                .map(TagOnCreate::requestTagContexts).orElse(List.of()));
    }

    /**
     * {@code contexts}, those of the part of an operation checked as {@code action}, each with every key the request
     * condition key table gives the part whether the operation's parts are checked on the same resource, from the
     * resources each of {@code parts} is checked on: {@code kms:ReEncryptOnSameKey}, {@code true} where a ReEncrypt's
     * destination key is the key its ciphertext was encrypted under. As they are where the part takes no such key, or
     * where the operation has fewer than two parts or one is checked on no one resource it names.
     */
    public static List<Map<String, List<String>>> withSameResourceKeys(List<Map<String, List<String>>> contexts,
                                                                       String action, List<List<String>> parts) {
        List<String> keys = RequestConditionKeys.sameResourceKeys(action);
        if (keys.isEmpty() || parts.size() < 2) {
            return contexts;
        }
        Set<String> resources = new LinkedHashSet<>();
        for (List<String> part : parts) {
            if (part.size() != 1 || "*".equals(part.getFirst())) {
                return contexts;
            }
            resources.add(part.getFirst());
        }
        List<String> same = List.of(String.valueOf(resources.size() == 1));
        List<Map<String, List<String>>> found = new ArrayList<>();
        for (Map<String, List<String>> context : contexts) {
            Map<String, List<String>> with = context == null ? new HashMap<>() : new HashMap<>(context);
            keys.forEach(key -> with.put(key, same));
            found.add(with);
        }
        return found;
    }

    /**
     * The tags a request passes as the keys it carries them as, {@code aws:RequestTag/<key>} and {@code aws:TagKeys},
     * written as the caller's own policies read a tagged create's: for a trust policy an operation reads itself with
     * tags that arrive outside the request's members, an assertion's or a token's. Empty for no tags.
     */
    public static Map<String, List<String>> requestTagKeys(Map<String, String> tags) {
        return tags == null || tags.isEmpty() ? Map.of() : TagOnCreate.requestTagContext(tags);
    }

    /**
     * The keys of the tags a request removes as the key it carries them as, {@code aws:TagKeys}, as
     * {@link #requestTagKeys} writes the keys of those it passes. Empty for no keys.
     */
    public static Map<String, List<String>> removedTagKeys(Collection<String> keys) {
        return keys == null || keys.isEmpty() ? Map.of() : TagOnCreate.removedTagContext(keys);
    }

    /**
     * The tagging actions the generated tag-on-create table gives {@code operation} for the tags its request passes,
     * every one of which it needs ({@code sts:TagSession} for an AssumeRole), or none for an operation it gives none.
     */
    public static List<String> taggingActions(String operation) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        return entry == null ? List.of() : entry.tagging();
    }

    /**
     * A top-level list of tags a request passes, named as the model names it, with the fields naming each tag's key and
     * its value: AssumeRole's {@code Tags}, each a {@code Key} and a {@code Value}.
     */
    public record TagFields(String list, String key, String value) {
    }

    /**
     * The top-level lists of tags the generated tag-on-create table gives {@code operation}'s request, each with the
     * fields naming a tag's key and its value; none for an operation it gives none, or whose tags are passed otherwise.
     */
    public static List<TagFields> tagFields(String operation) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        return entry == null ? List.of() : entry.members().stream()
                .filter(member -> member.modelSteps().size() == 1
                        && member.modelSteps().getFirst().into() == PassedRoleMembers.Into.LIST
                        && member.key() != null && member.value() != null)
                .map(member -> new TagFields(member.modelSteps().getFirst().name(), member.key(), member.value()))
                .toList();
    }

    /**
     * Whether the request names {@code member}: a Query form's parameter, or a JSON body's top-level member.
     */
    static boolean namesMember(ContainerRequestContext ctx, String member) {
        if (formParameters(ctx).containsKey(member)) {
            return true;
        }
        JsonNode body = PassedRoles.jsonBody(ctx);
        return body != null && body.has(member);
    }

    /**
     * The values the request gives the member at {@code member}, spelled as the request condition key table spells it:
     * {@code ?name} a query parameter, {@code ^Name} a header, {@code /label} the label of the route the request
     * matches, and a bare name a Query form's parameter or a JSON body's member. A query parameter or a header gives
     * the one value a handler binding it reads, the first of a repeated parameter, and none when it is blank, as a
     * handler takes a blank one for none (CodeArtifact's {@code duration}). Empty when the request names none.
     */
    public static List<String> requestValues(String credentialScope, String member, ContainerRequestContext ctx) {
        String name = member.startsWith("?") || member.startsWith("^") || member.startsWith("/")
                ? member.substring(1) : member;
        if (member.startsWith("?")) {
            return bound(ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters().getFirst(name));
        }
        if (member.startsWith("^")) {
            return bound(RequestResources.headerValue(ctx, name));
        }
        if (member.startsWith("/")) {
            return Optional.ofNullable(IamActionRegistry.pathLabels(credentialScope, ctx).get(name)).map(List::of)
                    .orElse(List.of());
        }
        String form = formParameters(ctx).get(name);
        if (form != null) {
            return List.of(form);
        }
        return bodyValues(name, PassedRoles.jsonBody(ctx));
    }

    /**
     * The values a JSON request {@code body} gives the member at {@code member}, a path into it, for a request that is
     * not an HTTP request of its own. A query parameter, a header or a label of a URI, as {@link #requestValues}
     * spells one, is no member of a body, so it gives none.
     */
    public static List<String> bodyValues(String member, JsonNode body) {
        return body == null ? List.of() : memberValues(body, member, false, JSON_DOCUMENTS);
    }

    /** The value a handler binding a parameter reads: none for one absent or blank. */
    private static List<String> bound(String value) {
        return value == null || value.isBlank() ? List.of() : List.of(value);
    }

    /**
     * {@code context} with each key the request condition key table reads for {@code action} from {@code member}
     * taking {@code value} where the context has none of its own, for a value the request does not name but its caller
     * carries: a chained AssumeRole's source identity, for which "both the aws:SourceIdentity and sts:SourceIdentity
     * keys are present in the request context".
     */
    public static Map<String, List<String>> withCarriedMember(Map<String, List<String>> context, String action,
                                                              String member, String value) {
        Map<String, List<String>> carried = context == null ? new HashMap<>() : new HashMap<>(context);
        for (String key : RequestConditionKeys.requestKeys(action)) {
            if (RequestConditionKeys.members(action, key).contains(member)) {
                // A key the table maps the member's value for takes the mapped value, as it does from a request.
                Map<String, String> taken = RequestConditionKeys.memberValues(action, key);
                String held = taken.isEmpty() ? value : taken.get(value);
                if (held != null) {
                    carried.putIfAbsent(key, List.of(held));
                }
            }
        }
        return carried;
    }

    /**
     * {@code context} with each key the request condition key table reads for {@code action}, or for an operation it
     * gives apart as {@code <namespace>:<Operation>}, from the query parameter {@code parameter}, taking {@code value}
     * ({@link #withCarriedMember}), for a request a service makes itself, which no HTTP request carries:
     * {@code s3:versionid} of an {@code s3:GetObjectVersion} naming a {@code versionId}, {@code s3:prefix} of a
     * ListObjectsV2 naming a {@code prefix}.
     */
    public static Map<String, List<String>> withQueryParameter(Map<String, List<String>> context, String action,
                                                               String parameter, String value) {
        return withCarriedMember(context, action, "?" + parameter, value);
    }

    /**
     * The value {@code context} holds for a key the request condition key table reads for {@code action} from the
     * query parameter {@code parameter}, as {@link #withQueryParameter} puts it; null for none.
     */
    public static String queryParameterValue(Map<String, List<String>> context, String action, String parameter) {
        for (String key : RequestConditionKeys.requestKeys(action)) {
            if (RequestConditionKeys.members(action, key).contains("?" + parameter)) {
                List<String> values = conditionValues(context, key);
                if (!values.isEmpty()) {
                    return values.getFirst();
                }
            }
        }
        return null;
    }

    /**
     * The keys the request condition key table reads for {@code entry}, an action or an operation it gives apart as
     * {@code <namespace>:<Operation>} ({@link RequestConditionKeys#entry}), from the headers of its request (its
     * {@code ^<header>} members), each header's value read through {@code header}, null or blank for one not sent;
     * empty when none is. {@code foundOnly} keeps those alone whose value names a resource the table finds by it
     * ({@link RequestConditionKeys#foundResource}): the KMS key an S3 object creation names, which S3 finds in the
     * bucket's Region rather than the request's. For a caller holding the values of the headers wherever they came
     * from: a browser POST's form fields, which the S3 POST Object page says are the headers of the operation its
     * fields are ({@link IamAuthorizedActions#postObjectFields}), and the encryption an upload recorded when it was
     * created.
     */
    public static Map<String, List<String>> headerConditions(String entry, boolean foundOnly,
                                                             Function<String, String> header) {
        Map<String, List<String>> conditions = new HashMap<>();
        for (String key : RequestConditionKeys.requestKeys(entry)) {
            if (foundOnly && RequestConditionKeys.foundResource(entry, key) == null) {
                continue;
            }
            for (String member : RequestConditionKeys.members(entry, key)) {
                String value = member.startsWith("^") ? header.apply(member.substring(1)) : null;
                if (value != null && !value.isBlank()) {
                    conditions = withCarriedMember(conditions, entry, member, value);
                }
            }
        }
        if (foundOnly) {
            // A member another key reads too gives that key its value as well; it is the request's reading's to give.
            conditions.keySet().removeIf(key -> RequestConditionKeys.foundResource(entry, key) == null);
        }
        return conditions;
    }

    /**
     * The context once for each set of tags the request carries, with that set's keys where the context has
     * none of its own, so each resource's tags are checked apart; the context alone when it carries none.
     */
    static List<Map<String, List<String>>> withRequestTags(Map<String, List<String>> context,
                                                           List<Map<String, List<String>>> requestTags) {
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        if (requestTags.isEmpty()) {
            contexts.add(context);
        }
        for (Map<String, List<String>> tags : requestTags) {
            Map<String, List<String>> withTags = context == null ? new HashMap<>() : new HashMap<>(context);
            tags.forEach(withTags::putIfAbsent);
            contexts.add(withTags);
        }
        return contexts;
    }

    /**
     * The keys a request for {@code action} carries in its own members, such as an OpenTunnel remotePort, read
     * through {@code parameter} from the table in {@code request-condition-keys.json}; null when it carries none. The
     * table names a member of the query string by {@code ?} and the parameter's name, which is what {@code parameter}
     * is given.
     */
    static Map<String, List<String>> requestConditions(String action, Function<String, String> parameter) {
        return requestConditions(action, member -> {
            String value = parameter.apply(member.startsWith("?") ? member.substring(1) : member);
            return value == null ? List.of() : List.of(value);
        }, NOTHING_FILLED, NAMING_NOTHING, FINDING_NOTHING, null);
    }

    /**
     * As {@link #requestConditions(String, Function)}, for a request already read into its members, each with its
     * values, which are spelled as the key's documentation does ({@link RequestConditionKeys#supportedValue}).
     */
    static Map<String, List<String>> requestConditions(String action, Map<String, List<String>> members) {
        Map<String, List<String>> carried = requestConditions(action,
                member -> members.getOrDefault(member.startsWith("?") ? member.substring(1) : member, List.of()),
                NOTHING_FILLED, NAMING_NOTHING, FINDING_NOTHING, null);
        Map<String, List<String>> conditions = new HashMap<>();
        if (carried != null) {
            carried.forEach((key, values) -> conditions.put(key, values.stream()
                    .map(value -> RequestConditionKeys.supportedValue(key, value)).toList()));
        }
        return conditions;
    }

    /**
     * The keys a request for {@code action} carries in its own members, such as a Redshift DbUser, the record names
     * of a Route 53 change batch or an EKS cluster's endpoint access, read as its namespace's protocol carries them
     * (a Query form, an XML, JSON or CBOR body), from the table in {@code request-condition-keys.json}; null when it
     * carries none, or is sent in a protocol no reader here reads yet. A namespace botocore models in
     * smithy-rpc-v2-cbor can take awsJson and Query beside it, as CloudWatch does, so its request is read in the one
     * it arrives in. A member left out, or given a JSON null, names nothing, so an update takes no value from what the
     * resource already has. A member of the query string ({@code ?name}) is read from it in any protocol, one of
     * the URI's path ({@code /label}, EKS's DisassociateAccessPolicy {@code policyArn}) from the label of the route
     * the request matches ({@link IamActionRegistry#pathLabels}), decoded, and one in a header ({@code ^Name},
     * SageMaker Runtime's {@code X-Amzn-SageMaker-Target-Model}) from that header, in any protocol. A key holding a
     * variable is read from a JSON or CBOR body alone, under the name each entry or element its member steps through
     * fills it with ({@link #filledValues}). An operation AWS authorizes under another action's name is read from the
     * members the table gives it apart, where it does ({@link RequestConditionKeys#entry}): Converse's guardrail, in
     * its body. A request a documented route takes ({@link #readNoMembers}) gives a member only where
     * its route locates it, so S3 Tables' Iceberg routes give {@code s3tables:namespace} the path's
     * {@code {namespace}}, never a query parameter the caller adds. A key holding an ARN whose member names its
     * resource by a name or an id ({@link RequestConditionKeys#arnResource}) holds the ARN the request names that
     * resource by, as {@link RequestResources} reads it: {@code ecs:cluster} the ARN of the cluster an ECS request
     * names, {@code secretsmanager:SecretId} that of the secret Secrets Manager holds under the name given.
     */
    private Map<String, List<String>> requestMemberConditions(String credentialScope, String action,
                                                              String operation, ContainerRequestContext ctx) {
        String entry = RequestConditionKeys.entry(action, operation);
        List<String> keys = RequestConditionKeys.requestKeys(entry);
        if (keys.isEmpty()) {
            // A key can hold one value on an operation whose request carries none of its keys: rds:Vpc, on a delete.
            Map<String, List<String>> fixed = new HashMap<>();
            RequestConditionKeys.defaults(entry).forEach((key, value) -> fixed.put(key, List.of(value)));
            return fixed.isEmpty() ? null : fixed;
        }
        String namespace = action.substring(0, action.indexOf(':'));
        RequestConditionSpelling spelling = requestConditionSpelling(namespace);
        // An action whose members the table reads for some APIs alone is read in the protocol of the API the request
        // reached the service by: SES's SendEmail in v1's Query form or in v2's JSON body.
        Predicate<String> reads = operation == null ? null
                : apiReads(RequestConditionKeys.entryApis(entry), RequestResources.requestApi(operation, ctx), ctx);
        String protocol = reads == null ? RequestConditionKeys.protocol(entry)
                : RequestConditionKeys.protocol(entry, reads);
        List<String> bodyMembers = Stream.concat(keys.stream()
                        .flatMap(key -> RequestConditionKeys.members(entry, key).stream()),
                        RequestConditionKeys.headerMembers(entry).stream())
                .flatMap(member -> placedMembers(member).stream())
                .filter(member -> !member.startsWith("?") && !member.startsWith("/") && !member.startsWith("^"))
                .toList();
        Function<String, List<String>> body;
        // What the body holds at a member as it stands, a value its service refuses included (`carried`).
        Function<String, List<String>> raw;
        Function<String, Map<String, List<String>>> filled = NOTHING_FILLED;
        JsonNode jsonBody = null;
        boolean cbor = "smithy-rpc-v2-cbor".equals(protocol);
        if ("query".equals(protocol) || "ec2".equals(protocol) || (cbor && IamActionRegistry.isQueryRequest(ctx))) {
            Map<String, String> form = formParameters(ctx);
            body = member -> formValues(form, member);
            raw = body;
        } else if ("rest-xml".equals(protocol)) {
            // A request sending no body sets none of its body's members and still sets its headers and query
            // string: a CreateBucket in us-east-1 sends no CreateBucketConfiguration, and its x-amz-acl is its
            // s3:x-amz-acl all the same.
            String text = bodyMembers.isEmpty() ? null : bodyText(ctx);
            Map<String, List<String>> read = text == null || text.isEmpty() ? Map.of()
                    : XmlParser.valuesAt(text, bodyMembers);
            if (read == null) {
                // The handler refuses a body it cannot read the same elements from, so nothing is checked on it.
                return null;
            }
            body = member -> read.getOrDefault(member, List.of());
            raw = body;
        } else if ("json".equals(protocol) || "rest-json".equals(protocol) || cbor) {
            JsonNode json = bodyMembers.isEmpty() ? null : PassedRoles.jsonBody(ctx);
            if (json == null && !bodyMembers.isEmpty()) {
                return null;
            }
            jsonBody = json;
            BiFunction<String, String, JsonNode> documents = documents(entry, spelling);
            body = member -> json == null ? List.of()
                    : memberValues(json, member, "boolean".equals(RequestConditionKeys.type(entry, member)),
                            documents);
            raw = member -> json == null ? List.of() : memberValues(json, member, false, documents);
            filled = member -> json == null ? Map.of()
                    : filledValues(json, member, "boolean".equals(RequestConditionKeys.type(entry, member)));
        } else {
            return null;
        }
        MultivaluedMap<String, String> query = ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters();
        Map<String, String> routed = carriesNoMembers(ctx) ? RequestResources.routeLocatedValues(action, ctx,
                IamActionRegistry.pathLabels(credentialScope, ctx)) : null;
        Map<String, String> labels = routed == null && keys.stream()
                .flatMap(key -> RequestConditionKeys.members(entry, key).stream())
                .anyMatch(member -> member.startsWith("/")) ? IamActionRegistry.pathLabels(credentialScope, ctx)
                : Map.of();
        // A member naming none of the resources the request is checked on gives no key a value (a GetTable's name
        // beside the tableArn it is checked on).
        Set<String> unselected = RequestResources.unselected(action, ctx,
                () -> IamActionRegistry.pathLabels(credentialScope, ctx));
        Set<String> otherApis = otherApiMembers(entry, keys, reads);
        Function<String, List<String>> values = member -> {
            String name = member.startsWith("?") || member.startsWith("/") || member.startsWith("^")
                    ? member.substring(1) : member;
            if (unselected.contains(name) || otherApis.contains(member)) {
                return List.of();
            }
            if (routed != null) {
                String value = routed.get(name);
                return value == null ? List.of() : List.of(value);
            }
            return member.startsWith("?") ? queryValues(query == null ? List.of() : query.getOrDefault(name, List.of()),
                    RequestConditionKeys.type(entry, member))
                    : member.startsWith("/") ? Optional.ofNullable(labels.get(name)).map(List::of).orElse(List.of())
                    : member.startsWith("^") ? Optional.ofNullable(RequestResources.headerValue(ctx, name))
                            .map(List::of).orElse(List.of())
                    : body.apply(member);
        };
        // A member is carried where the request holds a value of it, one its service refuses as no boolean included, so
        // a key's default is not taken in its place ("if parameter is not present").
        Predicate<String> carried = member -> !formattedValues(entry, member, values).isEmpty()
                || routed == null && !unselected.contains(member) && !otherApis.contains(member)
                && !raw.apply(member).isEmpty();
        String region = requestRegion();
        Function<RequestResourceMembers.Resource, List<String>> named = resource -> RequestResources.resourceArns(
                entry, resource, ctx, regionResolver.partitionForRegion(region), region, requestContext.getAccountId(),
                arnProviders.find(namespace), IamActionRegistry.pathLabels(credentialScope, ctx));
        // Another service's resource is found by that service in the request's account, as the request names it, and
        // the action's resource named by its ID is the one of that ID in the request's account.
        ValueArns found = new ValueArns((resource, value) -> foundArn(resource, value, region),
                idArns(region, requestContext.getAccountId()));
        String list = RequestConditionKeys.entryList(entry);
        JsonNode entries = list == null || jsonBody == null ? null : jsonBody.path(list);
        if (entries == null || !entries.isArray() || entries.size() < 2) {
            // A member holding blank values alone gives a key taking its source's value none, as a handler reading a
            // blank as absent takes the source's (a CreateDBInstanceReadReplica with a blank DBInstanceClass).
            Predicate<String> given = member -> {
                List<String> held = formattedValues(entry, member, values);
                return carried.test(member) && (held.isEmpty() || held.stream().anyMatch(value -> !value.isBlank()));
            };
            return withSourceValues(entry, requestConditions(entry, member -> formattedValues(entry, member, values),
                    filled, named, found, spelling, carried), given, member -> formattedValues(entry, member, values),
                    named, region, () -> arnProviders.find(namespace));
        }
        // Each entry is authorized on its own, so each is read alone: the first's keys are the request's, the others'
        // are kept for entryContexts.
        String field = list + ".*.";
        Set<String> entryKeys = Set.copyOf(keys.stream().filter(key -> RequestConditionKeys.members(entry, key)
                .stream().anyMatch(member -> member.startsWith(field))).toList());
        List<Map<String, List<String>>> each = new ArrayList<>();
        for (JsonNode element : entries) {
            Function<String, List<String>> own = member -> !member.startsWith(field) ? values.apply(member)
                    : unselected.contains(member) ? List.of()
                    : memberValues(element, member.substring(field.length()),
                            "boolean".equals(RequestConditionKeys.type(entry, member)), JSON_DOCUMENTS);
            Predicate<String> ownCarried = member -> !member.startsWith(field) ? carried.test(member)
                    : !formattedValues(entry, member, own).isEmpty() || !unselected.contains(member)
                    && !memberValues(element, member.substring(field.length()), false, JSON_DOCUMENTS).isEmpty();
            // An entry giving none of the keys (no Source and no DetailType) is read as giving none of them.
            each.add(Objects.requireNonNullElse(requestConditions(entry, member -> formattedValues(entry, member, own),
                    filled, named, found, spelling, ownCarried), Map.of()));
        }
        ctx.setProperty(ENTRY_CONDITIONS + action, new EntryConditions(entryKeys, List.copyOf(each)));
        return each.getFirst().isEmpty() ? null : each.getFirst();
    }

    /**
     * Which of {@code apis}, those the table reads some of an entry's members for alone
     * ({@link RequestConditionKeys#memberApis}) or gives a key a value on ({@link RequestConditionKeys#apiValues}), a
     * request of {@code api} is read as: its own, where it is one of them; else, for a request in Query's wire
     * protocol, which names its API by a {@code Version} the caller writes, the one Query API among them, as the
     * handler serving that API runs the request whatever Version it declares, or none (an SES SendEmail declaring
     * 2011-01-01 is sent as v1's). Null where the request's API is not known.
     */
    private static Predicate<String> apiReads(Set<String> apis, RequestResources.Api api, ContainerRequestContext ctx) {
        if (api != null && apis.stream().anyMatch(api::reads) || !RequestResources.queryWire(ctx)) {
            return api == null ? null : api::reads;
        }
        List<String> query = apis.stream().filter(one -> one.indexOf('/') > 0
                && "query".equals(RequestResources.Api.family(one.substring(0, one.indexOf('/'))))).toList();
        return query.size() == 1 ? query.getFirst()::equals : api == null ? null : api::reads;
    }

    /**
     * The members of {@code entry}'s keys the table gives for some of the APIs serving the operation alone
     * ({@link RequestConditionKeys#memberApis}) that the request, of another API or of none its wire protocol tells,
     * does not carry: v2's {@code authorizerType} in a CreateAuthorizer of v1, whose route is v1's. The API is the one
     * the request reached the service by ({@link #apiReads}), never a member a caller could add.
     */
    private static Set<String> otherApiMembers(String entry, List<String> keys, Predicate<String> reads) {
        List<String> limited = Stream.concat(keys.stream()
                        .flatMap(key -> RequestConditionKeys.members(entry, key).stream()),
                        RequestConditionKeys.headerMembers(entry).stream())
                .filter(member -> !RequestConditionKeys.memberApis(entry, member).isEmpty()).toList();
        if (limited.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(limited.stream().filter(member -> reads == null
                || RequestConditionKeys.memberApis(entry, member).stream().noneMatch(reads)).toList());
    }

    /**
     * One condition context for each entry after the first of a request whose entries AWS authorizes one by one
     * ({@link RequestConditionKeys#entryList}: PutEvents' {@code Entries}, each refused on its own as
     * {@code NotAuthorizedForSourceException}): {@code context}, the request's, with the keys read from each entry's
     * fields ({@code events:source}, {@code events:detail-type}) holding that entry's values alone, as the first's do
     * in {@code context}. Empty for a request of one entry, or an action of no such list.
     */
    public List<Map<String, List<String>>> entryContexts(String action, ContainerRequestContext ctx,
                                                         Map<String, List<String>> context) {
        if (!(ctx.getProperty(ENTRY_CONDITIONS + action) instanceof EntryConditions entries)) {
            return List.of();
        }
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        for (Map<String, List<String>> own : entries.each().subList(1, entries.each().size())) {
            Map<String, List<String>> entryContext = context == null ? new LinkedHashMap<>()
                    : new LinkedHashMap<>(context);
            entries.keys().forEach(entryContext::remove);
            own.forEach((key, value) -> {
                if (entries.keys().contains(key)) {
                    entryContext.put(key, value);
                }
            });
            contexts.add(entryContext);
        }
        return contexts;
    }

    /**
     * The ARN a request's value names a resource by, for a key holding one, where the value is no ARN: the resource of
     * another service that service finds by it ({@link RequestConditionKeys#foundResource}), empty for none, and the
     * action's resource whose ARN ends in the ID it is ({@link RequestConditionKeys#placedResource}), null to keep the
     * ID as it is; each in the account and Region the request's own resources are.
     */
    private record ValueArns(BiFunction<RequestConditionKeys.FoundResource, String, Optional<String>> found,
                             BiFunction<RequestConditionKeys.PlacedResource, String, String> placed) {}

    /**
     * The ARN of the resource of the ID a key's format's place gives, in {@code accountId} and {@code region}
     * ({@link ValueArns#placed}).
     */
    private BiFunction<RequestConditionKeys.PlacedResource, String, String> idArns(String region, String accountId) {
        String partition = regionResolver.partitionForRegion(region);
        return (resource, id) -> RequestResources.idArn(resource.namespace(), resource.type(), id, partition, region,
                accountId);
    }

    /**
     * Whether {@code value} is the ARN of a resource of the type {@code resource} gives, of its service, which the key
     * holds as it is, rather than what that service finds by it.
     */
    private static boolean isArnOf(RequestConditionKeys.FoundResource resource, String value) {
        return AwsArnUtils.isArn(value) && resource.type().equals(resourceType(resource.namespace(), value));
    }

    /**
     * What a key the request condition key table gives as the ARN of {@code resource}'s type holds of {@code values}:
     * an ARN of that type as it is ({@link #isArnOf}), any other value the ARN of the resource {@code found} gives by
     * it, the one its service finds, and none where it gives none.
     */
    private static List<String> foundResourceArns(RequestConditionKeys.FoundResource resource, List<String> values,
                                                  BiFunction<RequestConditionKeys.FoundResource, String,
                                                          Optional<String>> found) {
        return values.stream()
                .map(value -> isArnOf(resource, value) ? Optional.of(value) : found.apply(resource, value))
                .flatMap(Optional::stream).toList();
    }

    /**
     * The values of a key's format's place naming its resource by its ID, each the ARN {@code arnOf} gives that ID,
     * where it gives one; a value meant as an ARN, even a malformed one, which the service refuses rather than reading
     * as an ID, or blank, is kept as it is.
     */
    private static List<String> placedValues(List<String> values, Function<String, String> arnOf) {
        return values.stream().map(value -> value.isBlank() || AwsArnUtils.looksLikeArn(value) ? value
                : Objects.requireNonNullElse(arnOf.apply(value), value)).toList();
    }

    /**
     * The ARNs of the resource {@code key} holds for {@code operation} ({@link RequestConditionKeys#placedResource}),
     * read from {@code values} as the key reads them; empty where the request names none.
     */
    static List<String> placedResourceArns(String operation, String key, Function<String, List<String>> values,
                                           String partition, String region, String accountId) {
        RequestConditionKeys.PlacedResource placed = RequestConditionKeys.placedResource(operation, key);
        if (placed == null) {
            return List.of();
        }
        return placedValues(values.apply(placed.place()), id -> RequestResources.idArn(placed.namespace(),
                placed.type(), id, partition, region, accountId)).stream()
                .filter(value -> !value.isBlank()).distinct().toList();
    }

    /** The keys read from each entry's fields and every entry's own reading, as a request's are kept on it. */
    private record EntryConditions(Set<String> keys, List<Map<String, List<String>>> each) {
    }

    /**
     * The values a flat form gives a member of the table: its parameter's, or, for a list, which the table spells with
     * {@code *} for the number of each of its values ({@code TransitiveTagKeys.member.*}), the value of each of its
     * members as a Query handler reads the list ({@link AwsQueryLists}), in order: under the generic
     * {@code member}, the name the table gives, or a bare number. A path through a list of structures
     * ({@code Destinations.member.*.Destination.ToAddresses.member.*}) is read in each of its members, in order.
     */
    static List<String> formValues(Map<String, String> form, String member) {
        int nested = member.indexOf(".*.");
        if (nested >= 0) {
            // A list of structures: each of its members in order, read for the rest of the path under the prefix its
            // fields arrive under (Destinations.member.1.Destination.ToAddresses.member.*).
            String numbered = member.substring(0, nested);
            int dot = numbered.lastIndexOf('.');
            String list = dot < 0 ? numbered : numbered.substring(0, dot);
            String name = dot < 0 || "member".equals(numbered.substring(dot + 1)) ? null : numbered.substring(dot + 1);
            String rest = member.substring(nested + ".*.".length());
            List<String> values = new ArrayList<>();
            for (AwsQueryLists.IndexedMember each : AwsQueryLists.members(form.keySet(), list, name)) {
                values.addAll(formValues(form, each.prefix() + "." + rest));
            }
            return values;
        }
        if (!member.endsWith(".*")) {
            String value = form.get(member);
            return value == null ? List.of() : List.of(value);
        }
        String numbered = member.substring(0, member.length() - ".*".length());
        int dot = numbered.lastIndexOf('.');
        String list = dot < 0 ? numbered : numbered.substring(0, dot);
        String name = dot < 0 || "member".equals(numbered.substring(dot + 1)) ? null : numbered.substring(dot + 1);
        Pattern keys = AwsQueryLists.memberKeys(list, name);
        return form.keySet().stream()
                .filter(key -> keys.matcher(key).matches())
                .sorted(Comparator.comparingInt(AwsQueryLists::memberIndex))
                .map(form::get)
                .toList();
    }

    /**
     * The members a member of the table names: itself, or, for a format of members (Route 53's
     * {@code VPCId={VPC.VPCId},VPCRegion={VPC.VPCRegion}}), each member in braces in it.
     */
    private static List<String> placedMembers(String member) {
        if (member.indexOf('{') < 0) {
            return List.of(member);
        }
        List<String> placed = new ArrayList<>();
        Matcher place = MEMBER_PLACE.matcher(member);
        while (place.find()) {
            placed.add(place.group(1));
        }
        return placed;
    }

    /**
     * The values of a member of the table as {@code values} reads each member: its own, or, for a format of members,
     * the format with each member's place holding its value, when each holds one; none when one holds none or several.
     * A place holding a value the table leaves out for it ({@link RequestConditionKeys#omitted}) is left out with the
     * text before it: a guardrail's ARN alone for its {@code DRAFT} version, its ARN, {@code :} and the version for a
     * numeric one.
     */
    private static List<String> formattedValues(String entry, String member,
                                                Function<String, List<String>> values) {
        if (member.indexOf('{') < 0) {
            return values.apply(member);
        }
        StringBuilder formatted = new StringBuilder();
        Matcher place = MEMBER_PLACE.matcher(member);
        int after = 0;
        while (place.find()) {
            List<String> value = values.apply(place.group(1));
            if (value.size() != 1) {
                return List.of();
            }
            if (!RequestConditionKeys.omitted(entry, place.group(1)).contains(value.getFirst())) {
                formatted.append(member, after, place.start()).append(value.getFirst());
            }
            after = place.end();
        }
        formatted.append(member, after, member.length());
        return List.of(formatted.toString());
    }

    /**
     * The scalar values of the member at {@code member} in a JSON body, a path as the table writes it: the values at
     * the path ({@link #jsonValues}), or, for a string member holding a JSON document, the path after {@code #} read
     * in each document it holds (an EventBridge rule's {@code EventPattern#source.*}, the literal strings of its
     * {@code source}), as {@code documents} reads the document of the member it is given. A document it cannot read,
     * which the handler refuses, names nothing. A {@code bool} member
     * is read as AWS's JSON deserializers read one ({@link JsonBooleanCoercion#deserialized}): a string {@code yes}
     * is {@code true}, and a number, which they refuse before the request is authorized, names nothing.
     */
    private static List<String> memberValues(JsonNode body, String member, boolean bool,
                                             BiFunction<String, String, JsonNode> documents) {
        int document = member.indexOf('#');
        if (document < 0) {
            return jsonValues(body, member.split("\\."), 0, new ArrayList<>(), bool);
        }
        List<String> found = new ArrayList<>();
        for (String text : jsonValues(body, member.substring(0, document).split("\\."), 0, new ArrayList<>(),
                false)) {
            jsonValues(documents.apply(member, text), member.substring(document + 1).split("\\."), 0, found, bool);
        }
        return found;
    }

    /** The JSON document {@code text} is; null for one that is not JSON, which the handler refuses. */
    private static JsonNode jsonDocument(String text) {
        try {
            return DOCUMENT_MAPPER.readTree(text);
        } catch (JacksonException ignored) {
            return null;
        }
    }

    /**
     * Reads the document a member of a request for {@code entry} holds, by the member and its text: as {@code spelling}
     * reads one of the member's shape, or else as JSON. Each document is read once, whichever of its fields the
     * request's keys are read from: KMS verifies the signature of an attestation document, which 59 keys are read from.
     */
    private static BiFunction<String, String, JsonNode> documents(String entry, RequestConditionSpelling spelling) {
        if (spelling == null) {
            return JSON_DOCUMENTS;
        }
        Map<List<String>, Optional<JsonNode>> read = new HashMap<>();
        return (member, text) -> {
            String shape = RequestConditionKeys.shape(entry, member);
            return read.computeIfAbsent(Arrays.asList(shape, text), document -> spelling.document(shape, text)
                    .or(() -> Optional.ofNullable(jsonDocument(text)))).orElse(null);
        };
    }

    /**
     * The scalar values at {@code path} in a JSON body, a member path as the table writes it, {@code *} stepping into
     * every element of a list or map, or every member of a structure; a JSON null, a structure or a list where the
     * path ends names nothing. A value
     * read as a {@code bool} is {@code true} or {@code false}, as {@link JsonBooleanCoercion#deserialized} reads it,
     * and one it refuses names nothing. A step {@code name[field=/path]} steps into each element of the list
     * {@code name} whose {@code field} holds that path or one under it, as API Gateway's API reference has a patch
     * operation name what it changes ("the path for this property is /name", "the path for the child/name property
     * will be /name/child~1name"): {@code patchOperations[path=/policy].op}.
     */
    private static List<String> jsonValues(JsonNode node, String[] path, int step, List<String> found, boolean bool) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return found;
        }
        Matcher matching = step < path.length ? MATCHING_STEP.matcher(path[step]) : null;
        if (matching != null && matching.matches()) {
            JsonNode list = node.get(matching.group(1));
            String under = matching.group(3);
            if (list != null && list.isArray()) {
                for (JsonNode element : list) {
                    String held = JsonNodes.asText(element.path(matching.group(2)), null);
                    if (held != null && (held.equals(under) || held.startsWith(under + "/"))) {
                        jsonValues(element, path, step + 1, found, bool);
                    }
                }
            }
            return found;
        }
        if (step == path.length) {
            Boolean deserialized = bool ? JsonBooleanCoercion.deserialized(node) : null;
            if (node.isValueNode() && (!bool || deserialized != null)) {
                found.add(bool ? deserialized.toString() : JsonNodes.asText(node));
            }
            return found;
        }
        if ("*".equals(path[step])) {
            node.forEach(element -> jsonValues(element, path, step + 1, found, bool));
            return found;
        }
        return jsonValues(node.get(path[step]), path, step + 1, found, bool);
    }

    /**
     * Every value {@code values} reads for each member the table names for each key {@code action} takes, spelled by
     * {@code spelling} as the namespace's service spells the member's shape; null when there are none. A key holding a
     * variable takes the values {@code filled} reads for its member under the name each fills its variable with
     * ({@code kms:EncryptionContext:AppName} for an encryption context pair {@code AppName}), a blank one included: the
     * pair is in the request, and its service acts on it as given; a blank name fills no key's variable, and a name
     * holding no value gives no value. A key holding no variable read from such a member takes every name itself,
     * blank or holding no value alike, as the request's service keeps every one: {@code kms:EncryptionContextKeys}, the
     * key of each encryption context pair; or, where the table names the members it takes the names of
     * ({@link RequestConditionKeys#memberNames}), only those the request has, a JSON null being none, as KMS reads a
     * null constraint ({@code kms:GrantConstraintType}). A key holding a name ({@link RequestConditionKeys#namePrefix})
     * takes each value that is such a name, or an ARN of the key's own service whose resource is one, as the name
     * ({@code kms:RequestAlias}). A key holding a qualifier ({@link RequestConditionKeys#qualifiedType}) takes what
     * each ARN its members name adds past its type's own, and the name a member writes as it is
     * ({@code states:StateMachineQualifier}, a state machine's version number or alias name). A key the table gives a
     * value for each of some values of its member
     * ({@link RequestConditionKeys#memberValues}) takes that value for each, and nothing for another
     * ({@code kms:MultiRegionKeyType}, {@code PRIMARY} on a CreateKey whose MultiRegion is true). A key the request
     * carries none of the members of holds the value the table gives it there ({@link RequestConditionKeys#defaults}),
     * a member being carried where {@code values} reads a value of it.
     */
    private static Map<String, List<String>> requestConditions(String action, Function<String, List<String>> values,
                                                               Function<String, Map<String, List<String>>> filled,
                                                               Function<RequestResourceMembers.Resource,
                                                                       List<String>> resourceArns,
                                                               ValueArns valueArns,
                                                               RequestConditionSpelling spelling) {
        return requestConditions(action, values, filled, resourceArns, valueArns, spelling,
                member -> !values.apply(member).isEmpty());
    }

    /**
     * As {@link #requestConditions(String, Function, Function, Function, ValueArns, RequestConditionSpelling)}, a
     * member being carried where {@code carried} says the request holds a value of it, one its service refuses
     * included: the Service Authorization Reference gives {@code memorydb:TLSEnabled} true "if parameter is not
     * present", so a CreateCluster whose {@code TLSEnabled} is a number, which MemoryDB refuses, holds none.
     */
    private static Map<String, List<String>> requestConditions(String action, Function<String, List<String>> values,
                                                               Function<String, Map<String, List<String>>> filled,
                                                               Function<RequestResourceMembers.Resource,
                                                                       List<String>> resourceArns,
                                                               ValueArns valueArns,
                                                               RequestConditionSpelling spelling,
                                                               Predicate<String> carried) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        for (String key : RequestConditionKeys.requestKeys(action)) {
            // A key holding an ARN takes no name a member also accepts (ECS's cluster) as it is: AWS gives it the ARN.
            boolean arns = RequestConditionKeys.takesArns(key);
            for (String member : RequestConditionKeys.members(action, key)) {
                String shape = RequestConditionKeys.shape(action, member);
                String property = RequestConditionKeys.propertyName(action, key, member);
                if (property != null) {
                    // The key holds the name of the property the request sets, not its value: ec2:Attribute on a
                    // ModifyVpcAttribute setting EnableDnsSupport.Value is EnableDnsSupport.
                    if (carried.test(member)) {
                        addConditions(conditions, key, List.of(property), false, null, null, false);
                    }
                    continue;
                }
                if (!member.contains(FILLING_STEP)) {
                    Map<String, String> taken = RequestConditionKeys.memberValues(action, key);
                    if (!taken.isEmpty()) {
                        // The value the table gives is the key's own, not the member's, so no spelling of its shape.
                        addConditions(conditions, key, values.apply(member).stream().map(taken::get)
                                .filter(Objects::nonNull).toList(), arns, null, null, false);
                        continue;
                    }
                    String prefix = RequestConditionKeys.namePrefix(key);
                    // A format's place naming the resource by its ID holds the ARN of the resource of that ID: a
                    // guardrail Bedrock's request names by its ID, ahead of its version.
                    RequestConditionKeys.PlacedResource placed = RequestConditionKeys.placedResource(action, key);
                    List<String> read = placed == null ? values.apply(member)
                            : formattedValues(action, member, place -> !place.equals(placed.place())
                                    ? values.apply(place)
                                    : placedValues(values.apply(place), id -> valueArns.placed().apply(placed, id)));
                    // A member giving the ARN of what the key holds the name of gives the key that name, and a value
                    // that is no such ARN nothing: the partner event source an EventBridge event source forwards.
                    String type = RequestConditionKeys.arnName(action, key, member);
                    List<String> given = addressed(key, type == null ? read : read.stream().flatMap(value ->
                            RequestResourceMembers.arnName(action.substring(0, action.indexOf(':')), type, value)
                                    .stream()).toList());
                    // A member naming another service's resource gives the key the ARN that service finds it by,
                    // unless it gives an ARN of that resource's type: the Cloud Map namespace an ECS Service Connect
                    // configuration names by its name, the KMS key an S3 write names by its ID, an alias or the
                    // alias's ARN. A name starting with arn: that is no whole ARN, or the ARN of another type, is
                    // looked up as the service looks it up: ECS's CreateService joins the namespace of that name.
                    RequestConditionKeys.FoundResource other = RequestConditionKeys.foundResource(action, key);
                    String qualified = RequestConditionKeys.qualifiedType(key);
                    if (other != null) {
                        addConditions(conditions, key, foundResourceArns(other, given, valueArns.found()), true, null,
                                null, false);
                    } else if (qualified != null) {
                        List<String> held = RequestConditionKeys.qualifierNames(action, key).contains(member) ? given
                                : qualifiers(given, key.substring(0, key.indexOf(':')), qualified);
                        addConditions(conditions, key, held, false, null, null, false);
                    } else {
                        addConditions(conditions, key, prefix == null ? given
                                : prefixedNames(given, prefix, key.substring(0, key.indexOf(':'))), arns,
                                shape, spelling, false);
                    }
                    // A member naming the resource by a name or an id gives the key that resource's ARN, the one the
                    // request is checked on: ECS's cluster of that name, the secret Secrets Manager finds by it.
                    RequestResourceMembers.Resource resource = RequestConditionKeys.arnResource(action, key);
                    if (resource != null && given.stream().anyMatch(value -> !AwsArnUtils.isArn(value))) {
                        addConditions(conditions, key, resourceArns.apply(resource), true, null, null, false);
                    }
                    continue;
                }
                Map<String, List<String>> pairs = filled.apply(member);
                if (!KEY_VARIABLE.matcher(key).find()) {
                    Set<String> named = RequestConditionKeys.memberNames(key);
                    List<String> names = new ArrayList<>(pairs.keySet());
                    if (!named.isEmpty()) {
                        names.retainAll(named);
                        names.removeIf(name -> pairs.get(name) == null);
                    }
                    // A key the table gives a value for a name takes that value where the request has the member of
                    // that name, and nothing for another: Payment Cryptography's ExportDukptInitialKey, true where an
                    // export carries the ExportDukptInitialKey of its ExportAttributes.
                    Map<String, String> taken = RequestConditionKeys.memberValues(action, key);
                    addConditions(conditions, key, taken.isEmpty() ? names
                            : names.stream().map(taken::get).filter(Objects::nonNull).toList(), arns, null, null, true);
                    continue;
                }
                pairs.forEach((variable, found) -> {
                    if (!variable.isBlank() && found != null) {
                        addConditions(conditions,
                                KEY_VARIABLE.matcher(key).replaceFirst(Matcher.quoteReplacement(variable)), found,
                                arns, shape, spelling, true);
                    }
                });
            }
            // A key a raw message's header lines carry where none of its members is in the request: a SendRawEmail
            // naming no Source is sent from its message's From, and one naming no Destinations to its To, Cc and Bcc.
            if (headersStandIn(action, key, values)) {
                RequestConditionKeys.MemberHeaders headers = RequestConditionKeys.memberHeaders(action, key);
                addConditions(conditions, key, headerValues(key, values.apply(headers.in()), headers), arns, null,
                        null, false);
            }
        }
        RequestConditionKeys.defaults(action).forEach((key, value) -> {
            if (!conditions.containsKey(key) && RequestConditionKeys.members(action, key).stream().noneMatch(carried)) {
                conditions.put(key, List.of(value));
            }
        });
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * {@code conditions} with each key the request for {@code entry} takes from a resource it names where it carries
     * none of the key's members ({@link RequestConditionKeys#sources}): what the records of the resources the request
     * names of them ({@code named}, in {@code region}) hold in the member the table gives, as their service keeps them
     * ({@link StoredResourceArns#recordedValues}, of the service {@code provider} gives, asked for only then; for one
     * it finds by the members the request gives, {@link StoredResourceArns#foundRecordedValues}), or the
     * key's unset value where those records hold no value of that member. A CreateDBInstanceReadReplica naming
     * no DBInstanceClass holds the class of the instance its SourceDBInstanceIdentifier names as
     * {@code rds:DatabaseClass}. {@code conditions} as they are where the table gives the request none, and a key stays
     * absent where no resource it names is held. {@code values} gives what the request holds in a member.
     */
    private static Map<String, List<String>> withSourceValues(String entry, Map<String, List<String>> conditions,
                                                              Predicate<String> carried,
                                                              Function<String, List<String>> values,
                                                              Function<RequestResourceMembers.Resource,
                                                                      List<String>> named, String region,
                                                              Supplier<StoredResourceArns> provider) {
        Map<String, RequestConditionKeys.Source> sources = RequestConditionKeys.sources(entry);
        StoredResourceArns stored = sources.isEmpty() ? null : provider.get();
        if (stored == null) {
            return conditions;
        }
        Set<String> members = sources.values().stream().map(RequestConditionKeys.Source::member)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Map<List<String>, Map<String, List<String>>> records = new HashMap<>();
        // A resource its service finds by the members the request gives is the one it found, whose record its ARN may
        // not name alone (StoredResourceArns#foundRecordedValues).
        BiFunction<RequestResourceMembers.Resource, String, Map<String, List<String>>> record = (resource, arn) -> {
            List<String> paths = resource.find().stream().map(RequestResourceMembers.Member::path).toList();
            List<String> names = paths.stream().map(values).filter(held -> held.size() == 1).map(List::getFirst)
                    .toList();
            if (paths.isEmpty() || names.size() != paths.size()) {
                return records.computeIfAbsent(List.of(arn), held -> stored.recordedValues(arn, members));
            }
            List<String> key = Stream.concat(Stream.of(arn, resource.types().getFirst()), names.stream()).toList();
            return records.computeIfAbsent(key, held -> stored.foundRecordedValues(arn, resource.types().getFirst(),
                    paths, names, region, members));
        };
        Map<String, Boolean> heldArns = new HashMap<>();
        Predicate<String> held = arn -> heldArns.computeIfAbsent(arn, stored::held);
        Map<String, List<String>> result = conditions == null ? new LinkedHashMap<>() : new LinkedHashMap<>(conditions);
        sources.forEach((key, source) -> {
            if (!result.containsKey(key) && RequestConditionKeys.members(entry, key).stream().noneMatch(carried)) {
                List<String> value = sourceValue(source, values, named, record, held);
                if (!value.isEmpty()) {
                    result.put(key, value);
                }
            }
        });
        return result.isEmpty() ? null : result;
    }

    /**
     * What the records of the resources of {@code source} the request names hold in the source's member, or its unset
     * value where those records hold no value of it, a resource whose record holds none of the members asked for
     * being held where its service says so ({@link StoredResourceArns#held}); nothing where no resource it names is
     * held. A resource the request names by its whole ARN, as {@code given} reads its members, is the one at that ARN,
     * which its handler reads ("If the source DB instance is in a different Amazon Web Services Region from the read
     * replica, specify a valid DB instance ARN"), and none of those authorization checks beside it in the request's
     * account or Region.
     */
    private static List<String> sourceValue(RequestConditionKeys.Source source, Function<String, List<String>> given,
                                            Function<RequestResourceMembers.Resource, List<String>> named,
                                            BiFunction<RequestResourceMembers.Resource, String,
                                                    Map<String, List<String>>> record, Predicate<String> held) {
        Set<String> values = new LinkedHashSet<>();
        boolean leftOut = false;
        for (RequestResourceMembers.Resource resource : source.resources()) {
            List<String> arns = named.apply(resource);
            List<String> asGiven = Stream.concat(Stream.ofNullable(resource.arn()), resource.fill().values().stream())
                    .flatMap(member -> given.apply(member.path()).stream()).filter(arns::contains).distinct().toList();
            for (String arn : asGiven.isEmpty() ? arns : asGiven) {
                Map<String, List<String>> recorded = record.apply(resource, arn);
                List<String> holding = recorded.getOrDefault(source.member(), List.of());
                values.addAll(holding);
                leftOut |= holding.isEmpty() && (!recorded.isEmpty() || held.test(arn));
            }
        }
        if (values.isEmpty() && leftOut && source.unset() != null) {
            return List.of(source.unset());
        }
        return List.copyOf(values);
    }

    /**
     * The qualifier each of {@code values} gives a resource of {@code type} ({@link RequestResources#qualifier}): the
     * version number or alias name a state machine's ARN ends in; nothing for an unqualified ARN.
     */
    private static List<String> qualifiers(List<String> values, String namespace, String type) {
        return values.stream().map(value -> RequestResources.qualifier(namespace, type, value))
                .filter(Objects::nonNull).toList();
    }

    /**
     * Each of {@code values} that is a name starting with {@code prefix}, or an ARN of {@code service} whose resource
     * is one, as the name: {@code alias/finance-key} for {@code alias/finance-key} and for
     * {@code arn:aws:kms:us-west-2:111122223333:alias/finance-key}, nothing for a key ID, a key ARN or another
     * service's ARN.
     */
    private static List<String> prefixedNames(List<String> values, String prefix, String service) {
        List<String> names = new ArrayList<>();
        for (String value : values) {
            if (value.startsWith(prefix)) {
                names.add(value);
                continue;
            }
            AwsArnUtils.resourceIfArnFor(value, service).filter(resource -> resource.startsWith(prefix))
                    .ifPresent(names::add);
        }
        return names;
    }

    /**
     * {@code values} as {@code key} holds them where the table reads it as an address
     * ({@link RequestConditionKeys#addressForm}): each value's bare address, or the display name in front of it, none
     * for a value that has none; else {@code values} as they are.
     */
    private static List<String> addressed(String key, List<String> values) {
        String form = RequestConditionKeys.addressForm(key);
        if (form == null) {
            return values;
        }
        return values.stream().map(value -> switch (form) {
            case "addrSpec" -> MimeMessages.addrSpec(value);
            case "displayName" -> MimeMessages.displayName(value);
            default -> throw new IllegalStateException("No reading of an address as " + form);
        }).filter(Objects::nonNull).toList();
    }

    /**
     * Whether the header lines of a raw message stand in for {@code key}'s members in a request whose members give
     * {@code values}: the table reads the key from such lines, and the request gives none of its members, or only blank
     * values, which name no address (a SendRawEmail with a blank Source is sent from its message's From).
     */
    private static boolean headersStandIn(String action, String key, Function<String, List<String>> values) {
        return RequestConditionKeys.memberHeaders(action, key) != null && RequestConditionKeys.members(action, key)
                .stream().allMatch(member -> values.apply(member).stream().allMatch(String::isBlank));
    }

    /**
     * The values {@code key} takes from the header lines {@code headers} names in the raw message {@code raw}, the one
     * value of the member carrying it: each line is an address list, read as the send reads it
     * ({@link MimeMessages#mailboxes}), the first mailbox of the first instance of the first line the message has,
     * the mailbox it is sent from, or every mailbox every instance of each lists; the key holds each one's address,
     * or its display name where the table reads it so ({@link RequestConditionKeys#addressForm}). None for no
     * message, or one whose header cannot be read.
     */
    private static List<String> headerValues(String key, List<String> raw,
                                             RequestConditionKeys.MemberHeaders headers) {
        if (raw.size() != 1) {
            return List.of();
        }
        List<Mailbox> mailboxes = headers.every() ? MimeMessages.everyMailbox(raw.getFirst(), headers.names())
                : MimeMessages.firstHeaders(raw.getFirst(), headers.names()).stream().limit(1)
                        .flatMap(line -> MimeMessages.mailboxes(line).stream().limit(1)).toList();
        boolean names = "displayName".equals(RequestConditionKeys.addressForm(key));
        return mailboxes.stream()
                .map(mailbox -> names ? mailbox.getName() : mailbox.getAddress())
                .filter(Objects::nonNull).toList();
    }

    private static void addConditions(Map<String, List<String>> conditions, String key, List<String> values,
                                      boolean arns, String shape, RequestConditionSpelling spelling, boolean blanks) {
        for (String value : values) {
            if (value != null && (blanks || !value.isBlank()) && (!arns || AwsArnUtils.isArn(value))) {
                conditions.computeIfAbsent(key, ignored -> new ArrayList<>())
                        .add(spelling == null ? value : spelling.spell(shape, value));
            }
        }
    }

    /**
     * The scalar values at a member of the table that fills a key's variable, by the name each fills it with: its step
     * {@code *()} steps into each entry of a map, whose key fills it (KMS's {@code EncryptionContext.*()}), and
     * {@code *(name)} into each element of a list, whose member {@code name} fills it (CodeBuild's
     * {@code secondarySources.*(sourceIdentifier).location}); an element whose member holds no value or a JSON null
     * fills nothing. Every name is kept, a blank one and one holding no value included, the latter with no values, and
     * an entry that is a JSON null with null in place of its values, as the request's service keeps the entry
     * ({@link #requestConditions} decides what each key takes of them). A later
     * element of a name replaces an earlier one, as a map built from the list holds it: CodeBuild's build runs with the
     * last of its environment variables of a name. The steps around it are read as {@link #jsonValues} reads them.
     */
    private static Map<String, List<String>> filledValues(JsonNode body, String member, boolean bool) {
        Map<String, List<String>> found = new LinkedHashMap<>();
        filledValues(body, member.split("\\."), 0, found, bool);
        return found;
    }

    private static void filledValues(JsonNode node, String[] path, int step, Map<String, List<String>> found,
                                     boolean bool) {
        if (node == null || node.isNull() || node.isMissingNode() || step == path.length) {
            return;
        }
        if ("*".equals(path[step])) {
            node.forEach(element -> filledValues(element, path, step + 1, found, bool));
            return;
        }
        if (!path[step].startsWith(FILLING_STEP)) {
            filledValues(node.get(path[step]), path, step + 1, found, bool);
            return;
        }
        String named = path[step].substring(FILLING_STEP.length(), path[step].length() - 1);
        if (named.isEmpty()) {
            node.properties().forEach(entry -> fill(found, entry.getKey(), entry.getValue(), path, step, bool));
        } else if (node.isArray()) {
            node.forEach(element -> {
                JsonNode variable = element.get(named);
                if (variable != null && variable.isValueNode() && !variable.isNull()) {
                    fill(found, JsonNodes.asText(variable), element, path, step, bool);
                }
            });
        }
    }

    private static void fill(Map<String, List<String>> found, String variable, JsonNode node, String[] path,
                             int step, boolean bool) {
        found.remove(variable);
        found.put(variable, node.isNull() ? null : jsonValues(node, path, step + 1, new ArrayList<>(), bool));
    }

    /**
     * The keys a request for {@code action} carries in its JSON {@code body}, read from the table in
     * {@code request-condition-keys.json} as {@link #requestMemberConditions} reads a JSON request's body: a request
     * a service sends another as the caller, such as the {@code kms:GenerateDataKey} S3 sends KMS with the encryption
     * context it writes, carries {@code kms:EncryptionContext:aws:s3:arn} so. A key holding an ARN whose member names
     * its resource by a name holds the ARN of the resource of that name in {@code region} of {@code accountId}, the
     * caller's account, whose resources a name names whatever account the request is made on, looked up there alone.
     * Null when it carries none.
     */
    public Map<String, List<String>> jsonRequestConditions(String action, JsonNode body, String region,
                                                           String accountId) {
        return requestConditions(action, SentRequest.json(body), region, accountId);
    }

    /**
     * As {@link #jsonRequestConditions}, for a JSON request or a Query request's form ({@link SentRequest}), read from
     * the form as the filter reads a direct Query request's ({@link #formValues}): an SNS Subscribe sent as a form
     * carries its {@code Protocol} as {@code sns:Protocol}.
     */
    public Map<String, List<String>> requestConditions(String action, SentRequest request, String region,
                                                       String accountId) {
        String namespace = action.substring(0, action.indexOf(':'));
        return sentConditions(action, request,
                resource -> RequestResources.resourceArns(action, resource, request,
                        regionResolver.partitionForRegion(region), region, accountId, arnProviders.find(namespace)),
                new ValueArns((resource, value) -> Optional.ofNullable(arnProviders.find(resource.namespace()))
                        .flatMap(stored -> stored.findNamedByOtherServiceInAccount(resource.type(), value, accountId,
                                region)),
                        idArns(region, accountId)),
                requestConditionSpelling(namespace));
    }

    /**
     * The values {@code key} takes in a request for {@code action} carrying {@code request}, read as
     * {@link #requestConditions(String, SentRequest, String, String)} reads them with no resource looked up, as its
     * members give them, unspelled. The request resources table names a resource by the value of a key holding no ARN
     * so ({@link RequestResourceMembers.KeyResource}): SES's v1 sends, and its v2 SendEmail, are checked on the identity
     * of their {@code ses:FromAddress}.
     */
    static List<String> keyValues(String action, String key, SentRequest request) {
        Map<String, List<String>> conditions = sentConditions(action, request, resource -> List.of(),
                new ValueArns((resource, value) -> Optional.empty(), (resource, id) -> null), null);
        return conditions == null ? List.of() : conditions.getOrDefault(key, List.of());
    }

    /**
     * Whether {@code request} gives {@code key} from the header lines of its raw message, as
     * {@link #requestConditions(String, SentRequest, String, String)} reads it ({@link #headersStandIn}).
     */
    static boolean readsFromHeaders(String action, String key, SentRequest request) {
        return headersStandIn(action, key, sentValues(action, request, null));
    }

    /**
     * The keys a request for {@code action} carries in {@code request}, as
     * {@link #requestConditions(String, SentRequest, String, String)} reads them, each resource a member names giving
     * {@code resourceArns} and each value naming one {@code valueArns}.
     */
    private static Map<String, List<String>> sentConditions(String action, SentRequest request,
                                                            Function<RequestResourceMembers.Resource,
                                                                    List<String>> resourceArns,
                                                            ValueArns valueArns, RequestConditionSpelling spelling) {
        JsonNode body = request.body();
        boolean form = !request.form().isEmpty();
        // A Query request fills no key from a map's entries, as the filter reads one.
        Function<String, Map<String, List<String>>> filled = form ? NOTHING_FILLED
                : member -> filledValues(body, member, "boolean".equals(RequestConditionKeys.type(action, member)));
        return requestConditions(action, sentValues(action, request, spelling), filled, resourceArns, valueArns,
                spelling);
    }

    /** The values each member of a request for {@code action} carrying {@code request} gives, formatted. */
    private static Function<String, List<String>> sentValues(String action, SentRequest request,
                                                             RequestConditionSpelling spelling) {
        JsonNode body = request.body();
        boolean form = !request.form().isEmpty();
        BiFunction<String, String, JsonNode> documents = documents(action, spelling);
        Function<String, List<String>> values = form ? named -> formValues(request.form(), named)
                : named -> memberValues(body, named, "boolean".equals(RequestConditionKeys.type(action, named)),
                        documents);
        // A member the table reads for some APIs alone is read in a request of their protocols alone, a form for
        // Query's and a JSON body for the others': a v2 SendEmail's JSON body gives no ses:FromAddress from a Source
        // member v1's form has.
        Predicate<String> carried = member -> {
            List<String> apis = RequestConditionKeys.memberApis(action, member);
            return apis.isEmpty() || apis.stream().anyMatch(api -> RequestResources.Api.sends(api, form));
        };
        return member -> carried.test(member) ? formattedValues(action, member, values) : List.of();
    }

    /**
     * The action an event a rule or subscriber forwards to a bus of {@code namespace} is checked as, as the request
     * condition key table gives it ({@link RequestConditionKeys#forwardedAction}): for one {@code serviceEvent}, an AWS
     * service or partner event no subscriber transformed, and for any other.
     *
     * @throws IllegalStateException where the table gives the namespace none, as no forwarded event is checked then
     */
    public static String forwardedEventAction(String namespace, boolean serviceEvent) {
        String action = RequestConditionKeys.forwardedAction(namespace, serviceEvent);
        if (action == null) {
            throw new IllegalStateException("The request condition key table gives no action a forwarded event of "
                    + namespace + " is checked as");
        }
        return action;
    }

    /**
     * Whether a request for {@code action} a rule or subscriber sends to a bus delivers a forwarded event, one the
     * request condition key table gives keys of its own ({@link RequestConditionKeys#forwarded}): the EventBridge user
     * guide's page on custom event bus actions says "A forwarded event is one that a rule or subscriber delivers to the
     * bus, under a role that you supplied", and gives PutEvents and PutRawEvents the keys of one.
     */
    public static boolean forwardsEvent(String action) {
        return !RequestConditionKeys.forwarded(action).isEmpty();
    }

    /**
     * Whether {@code subscriber}, a subscriber of a bus of {@code namespace} as its request gives it, transforms the
     * events it forwards, so that none is checked as a service event, as the request condition key table gives it
     * ({@link RequestConditionKeys#forwardedTransformed}).
     *
     * @throws IllegalStateException where the table gives the namespace no member that transforms an event
     */
    public static boolean forwardedEventTransformed(String namespace, JsonNode subscriber) {
        Boolean transformed = RequestConditionKeys.forwardedTransformed(namespace, subscriber);
        if (transformed == null) {
            throw new IllegalStateException("The request condition key table gives no member of a subscriber of "
                    + namespace + " that transforms the events it forwards");
        }
        return transformed;
    }

    /**
     * The keys a check of {@code action} takes for an event a rule or subscriber forwards to a bus, beyond those the
     * event's form for {@code action} carries: those the request condition key table gives a forwarded event
     * ({@link RequestConditionKeys#forwarded}), each its own value, or the values another of the event's
     * {@code forms}, by action, carries for a key, read as {@link #requestConditions(String, SentRequest, String,
     * String)} reads it in {@code region} of {@code accountId}. A key whose form is not given, or carries none, is left
     * out, as the EventBridge user guide leaves {@code events:SystemMetadata/AwsSource} out for an event with no
     * source.
     */
    public Map<String, List<String>> forwardedEventConditions(String action, Map<String, SentRequest> forms,
                                                              String region, String accountId) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        RequestConditionKeys.forwarded(action).forEach((key, given) -> {
            if (given.value() != null) {
                conditions.put(key, List.of(given.value()));
                return;
            }
            SentRequest form = forms.get(given.action());
            Map<String, List<String>> carried = form == null ? null
                    : requestConditions(given.action(), form, region, accountId);
            if (carried != null && carried.containsKey(given.key())) {
                conditions.put(key, carried.get(given.key()));
            }
        });
        return conditions;
    }

    /**
     * {@code conditions}, the keys a request for {@code operation}, as {@code <namespace>:<Operation>}, carries as its
     * service reads them itself, each the request condition key table gives that operation's request as the ARN of
     * another service's resource ({@link RequestConditionKeys#foundResource}) holding what the table reads it as: a
     * value that is an ARN of that resource's type as it is, any other the ARN that service finds by it in the
     * request's Region and account, and none where it finds none. S3 reads
     * {@code s3:x-amz-server-side-encryption-aws-kms-key-id} itself, from a write's header naming a KMS key by its ID,
     * an alias or an ARN, and from what an upload recorded. {@code conditions} as they are, null included, where the
     * table gives none of their keys so.
     */
    public Map<String, List<String>> withFoundResourceArns(String operation, Map<String, List<String>> conditions) {
        return withFoundResourceArns(operation, conditions, null, null);
    }

    /**
     * {@link #withFoundResourceArns(String, Map)}, what the service finds looked up where it reads it: in
     * {@code accountId}, the caller's where null, and {@code region}, the request's where null. S3 reads the KMS key
     * a write names in its bucket's Region, and the one a part or a completion carries, which its upload named, in
     * the account of the upload's initiator, whoever sends the part.
     */
    public Map<String, List<String>> withFoundResourceArns(String operation, Map<String, List<String>> conditions,
                                                           String accountId, String region) {
        if (conditions == null || conditions.keySet().stream()
                .noneMatch(key -> RequestConditionKeys.foundResource(operation, key) != null)) {
            return conditions;
        }
        String where = region == null ? requestRegion() : region;
        BiFunction<RequestConditionKeys.FoundResource, String, Optional<String>> found = accountId == null
                ? (resource, value) -> foundArn(resource, value, where)
                : (resource, value) -> Optional.ofNullable(arnProviders.find(resource.namespace())).flatMap(stored ->
                        stored.findNamedByOtherServiceInAccount(resource.type(), value, accountId, where));
        Map<String, List<String>> held = new LinkedHashMap<>();
        conditions.forEach((key, values) -> {
            RequestConditionKeys.FoundResource other = RequestConditionKeys.foundResource(operation, key);
            List<String> kept = other == null ? values
                    : foundResourceArns(other, values, found).stream().distinct().toList();
            if (other == null || !kept.isEmpty()) {
                held.put(key, kept);
            }
        });
        return held;
    }

    /** The ARN of the caller's resource of the type {@code resource} gives, its service finding it by {@code value}. */
    private Optional<String> foundArn(RequestConditionKeys.FoundResource resource, String value, String region) {
        return Optional.ofNullable(arnProviders.find(resource.namespace()))
                .flatMap(stored -> stored.findNamedByOtherService(resource.type(), value, region));
    }

    /** The registered spelling of the namespace's request members; null when there is none. */
    private RequestConditionSpelling requestConditionSpelling(String namespace) {
        if (requestConditionSpellings == null || requestConditionSpellings.isUnsatisfied()) {
            return null;
        }
        for (RequestConditionSpelling spelling : requestConditionSpellings) {
            if (spelling.namespace().equals(namespace)) {
                return spelling;
            }
        }
        return null;
    }

    public static Map<String, List<String>> withGlobalContext(Map<String, List<String>> serviceContext,
                                                        String resourceArn, String region,
                                                        String accountId, String resourceOwnerAccountId) {
        return withGlobalContext(serviceContext, resourceArn, region, accountId, resourceOwnerAccountId, null);
    }

    public static Map<String, List<String>> withGlobalContext(Map<String, List<String>> serviceContext,
                                                        String resourceArn, String region,
                                                        String accountId, String resourceOwnerAccountId, String action) {
        Map<String, List<String>> conditions = serviceContext == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(serviceContext);
        putResourceAccount(conditions, resourceArn, resourceOwnerAccountId, action);
        putIfPresent(conditions, ValueSource.PRINCIPAL_ACCOUNT, accountId);
        if (action != null) {
            for (String key : RequestConditionKeys.callerAccountKeys(action)) {
                putIfPresent(conditions, key, accountId);
            }
        }
        putRegionCalled(conditions, region);
        putDirectCallValues(conditions);
        // Enforcement evaluates signed IAM credentials, not direct AWS service principals.
        IamGlobalConditionKeys.put(conditions, ValueSource.SERVICE_PRINCIPAL, List.of("false"));
        putRequestTime(conditions);
        if (action != null) {
            putEquatedGlobalKeys(conditions, action);
        }
        return conditions;
    }

    /**
     * Adds the value of each global key {@code conditions} hold under each key {@code action} takes that a service's
     * guide equates with it ({@link RequestConditionKeys#equatedKeys}), in place of any the context holds: "All Amazon
     * EC2 actions support the aws:RequestedRegion and ec2:Region condition keys". None for a global key the context
     * holds no value of.
     */
    private static void putEquatedGlobalKeys(Map<String, List<String>> conditions, String action) {
        RequestConditionKeys.equatedKeys(action).forEach((key, equals) -> conditions.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(equals) && entry.getValue() != null)
                .findFirst()
                .map(Map.Entry::getValue)
                .ifPresent(value -> conditions.put(key, List.copyOf(value))));
    }

    /**
     * The global keys of an AssumeRoleWithSAML or an AssumeRoleWithWebIdentity, which no AWS credentials sign: those
     * {@link #withGlobalContext} gives a request, without the ones that describe its signer. The IAM user guide has
     * {@code aws:PrincipalIsAWSService} "present in the request context for all signed API requests that use AWS
     * credentials" alone, and does not say which account {@code aws:PrincipalAccount} names for an identity an
     * assertion or a token authenticates, so that key is left out too.
     */
    public static Map<String, List<String>> federatedRequestContext(String resourceArn, String region,
                                                                    String resourceOwnerAccountId, String action) {
        Map<String, List<String>> conditions = withGlobalContext(null, resourceArn, region, null,
                resourceOwnerAccountId, action);
        IamGlobalConditionKeys.keys(ValueSource.SERVICE_PRINCIPAL).forEach(conditions::remove);
        return conditions;
    }

    /**
     * Adds the keys an anonymous request carries, with the values the IAM user guide gives one
     * ({@link IamGlobalConditionKeys#anonymousValues}).
     */
    public static void putAnonymousPrincipalKeys(Map<String, List<String>> conditions) {
        IamGlobalConditionKeys.anonymousValues().forEach((key, value) -> conditions.put(key, List.of(value)));
    }

    /**
     * Adds the keys the connection a request arrived on gives it: the address it was made from under each key the IAM
     * user guide says takes the requester's IP address ({@link IamGlobalConditionKeys#requesterAddressKeys}), whether
     * it was sent over TLS under each it says takes that ({@link IamGlobalConditionKeys#sentOverTlsKeys}), and each key
     * the caller provides in an HTTP header it sent ({@link RequestConnection#headerKeys}). On a call an AWS service
     * makes with forward access sessions, a context holding the values the guide gives such a call
     * ({@link IamGlobalConditionKeys#forwardedCallValues}), a key the guide says such a call has redacted is left out
     * ({@link IamGlobalConditionKeys#redactedOnServiceCalls}), and so is one the forward access sessions page says what
     * such a call carries of the initial request under ({@link IamGlobalConditionKeys#forwardedCallConnections}): the
     * initial request's value of each it carries is put by what makes the call ({@link #forwardedConnectionKeys}), as
     * this connection's is not. Nothing is added for a null {@code connection}, a check
     * made off a request or a request Floci makes for a service. A value the context already holds is kept.
     */
    public static void putConnectionKeys(Map<String, List<String>> conditions, RequestConnection connection) {
        putConnectionKeys(conditions, connection, null);
    }

    /**
     * As above, for a request for {@code action}. Made through a VPC endpoint ({@link RequestConnection#endpoint}), a
     * key the guide says such a request does not carry is left out
     * ({@link IamGlobalConditionKeys#notCarriedThroughEndpoint}), and each it says only such a request carries, for the
     * action ({@link IamGlobalConditionKeys#carriedThroughEndpoint}), takes what the endpoint gives it
     * ({@link IamGlobalConditionKeys#endpointKeys}), none when the endpoint gives nothing. Each S3 key the action takes
     * that holds a property of how the request was signed or sent takes the one the connection gives it
     * ({@link #putSigningKeys}).
     */
    public static void putConnectionKeys(Map<String, List<String>> conditions, RequestConnection connection,
                                         String action) {
        if (connection == null) {
            return;
        }
        boolean viaService = isForwardedCall(conditions);
        RequestEndpoint endpoint = connection.endpoint();
        IamGlobalConditionKeys.requesterAddressKeys().stream()
                .filter(key -> endpoint == null || !IamGlobalConditionKeys.notCarriedThroughEndpoint(key))
                .forEach(key -> putConnectionKey(conditions, key, connection.sourceIp(), viaService));
        IamGlobalConditionKeys.sentOverTlsKeys().forEach(key ->
                putConnectionKey(conditions, key, Boolean.toString(connection.secure()), viaService));
        connection.headerKeys().forEach((key, value) -> putConnectionKey(conditions, key, value, viaService));
        putSigningKeys(conditions, connection.signing(), connection.tlsVersion(), action, viaService);
        if (endpoint == null) {
            return;
        }
        for (EndpointValue value : EndpointValue.values()) {
            IamGlobalConditionKeys.endpointKeys(value).stream()
                    .filter(key -> IamGlobalConditionKeys.carriedThroughEndpoint(key, action))
                    .forEach(key -> putConnectionKey(conditions, key, endpoint.value(value), viaService));
        }
    }

    /**
     * Each S3 key {@code action} takes that AWS's pages say holds a property of how the request was signed or sent
     * ({@link S3ControlTagConditionKeys#signingKeys}), with the value {@code signing} or {@code tlsVersion} gives
     * it: the value the way of signing gives, the algorithm signed with where it is a signature version's value, the
     * age of the signature in the unit the pages give, the value of the header the key holds, or the TLS version, for
     * a key given for the way and version of the signing. A key a call a service makes for its caller has redacted is
     * left out of one, and a value the context already holds is kept.
     */
    public static void putSigningKeys(Map<String, List<String>> conditions, RequestSigning signing, String tlsVersion,
                                      String action, boolean viaService) {
        if (action == null) {
            return;
        }
        S3ControlTagConditionKeys.signingKeys().forEach((key, facts) -> {
            if (!S3ControlTagConditionKeys.takes(action, key) || viaService && facts.redactedOnServiceCalls()) {
                return;
            }
            String value = switch (facts.valueFrom()) {
                case S3ControlTagConditionKeys.AUTHENTICATION_METHOD ->
                        facts.givenFor(signing) ? facts.values().get(signing.method()) : null;
                case S3ControlTagConditionKeys.SIGNATURE_VERSION ->
                        facts.givenFor(signing) && facts.values().containsValue(signing.algorithm())
                                ? signing.algorithm() : null;
                case S3ControlTagConditionKeys.SIGNATURE_AGE ->
                        facts.givenFor(signing) && signing.signatureAge() != null && facts.unit() != null
                                ? Long.toString(facts.unit().convert(signing.signatureAge())) : null;
                case S3ControlTagConditionKeys.HEADER ->
                        facts.givenFor(signing) ? signing.headers().get(facts.header()) : null;
                case S3ControlTagConditionKeys.TLS_VERSION -> tlsVersion;
                default -> null;
            };
            if (value != null && !value.isBlank()) {
                conditions.putIfAbsent(key, List.of(value));
            }
        });
    }

    /**
     * {@code conditions} with the S3 keys {@code signing} gives each of {@code actions} ({@link #putSigningKeys}), for
     * a request whose signing no connection shows: a browser POST, signed in its form.
     */
    public static Map<String, List<String>> withSigningKeys(Map<String, List<String>> conditions,
                                                            RequestSigning signing, Collection<String> actions) {
        Map<String, List<String>> context = conditions == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(conditions);
        actions.forEach(action -> putSigningKeys(context, signing, null, action, false));
        return context.isEmpty() ? conditions : context;
    }

    /**
     * The keys of {@code initial}, the context of the request a call a service makes with forward access sessions
     * follows, that the forward access sessions page says such a call carries the same value of
     * ({@link IamGlobalConditionKeys.ForwardedConnection#SAME}): aws:SourceIp, "A FAS request can occur after an
     * initial request reaches a public AWS service endpoint. In this case, subsequent FAS requests use the same
     * aws:SourceIP condition key value", none where the initial request carried none, one made through a VPC endpoint.
     */
    public static Map<String, List<String>> forwardedConnectionKeys(Map<String, List<String>> initial) {
        Map<String, List<String>> kept = new HashMap<>();
        IamGlobalConditionKeys.forwardedCallConnections().forEach((key, carried) -> {
            if (carried == IamGlobalConditionKeys.ForwardedConnection.SAME && initial.get(key) != null) {
                kept.put(key, initial.get(key));
            }
        });
        return Map.copyOf(kept);
    }

    /** Whether {@code conditions} holds the values the guide gives a call made with forward access sessions. */
    static boolean isForwardedCall(Map<String, List<String>> conditions) {
        Map<String, String> forwarded = IamGlobalConditionKeys.forwardedCallValues();
        return !forwarded.isEmpty() && forwarded.entrySet().stream()
                .allMatch(value -> List.of(value.getValue()).equals(conditions.get(value.getKey())));
    }

    /**
     * The condition keys of the request {@code use} gives, which a service makes on {@code target} for its caller:
     * those its body carries, the ones every such call holds ({@link #putForwardedCall}), those its action holds on
     * such a call alone ({@link RequestConditionKeys#forwardedValues}), and those the resource gives it
     * ({@link #withResourceContext}).
     *
     * @param partition     the partition of the caller, whose service endpoint the request comes through
     * @param callerAccount the caller's account, whose resources the request names by name
     * @param request       the JSON body of the forwarded request, or null for one whose body no condition key reads
     */
    public Map<String, List<String>> forwardedConditions(IamAuthorizedActions.Forwarded use, String target,
                                                         String region, String partition, String callerAccount,
                                                         JsonNode request) {
        Map<String, List<String>> context = new HashMap<>();
        Map<String, List<String>> carried = request == null ? null
                : jsonRequestConditions(use.action(), request, region, callerAccount);
        if (carried != null) {
            context.putAll(carried);
        }
        putForwardedCall(context, use.viaService(), use.endpoint(), region, partition);
        RequestConditionKeys.forwardedValues(use.action()).forEach((key, value) -> context.put(key, List.of(value)));
        return withResourceContext(context, use.action(), target);
    }

    /**
     * Adds the keys every call a service makes for its caller holds, in place of any the context holds: the values the
     * IAM user guide gives such a call ({@link #putForwardedCallValues}), the principal of the service making it, whose
     * endpoint {@code endpoint} names ({@link #putForwardingService}), and, under {@code viaService} where the action
     * takes one, that endpoint in {@code region} of {@code partition}, the request's, which a custom Region of a China
     * or GovCloud deployment keeps.
     */
    public static void putForwardedCall(Map<String, List<String>> conditions, String viaService, String endpoint,
                                        String region, String partition) {
        putForwardedCallValues(conditions);
        putForwardingService(conditions, endpoint);
        if (viaService != null) {
            AwsPartition endpoints = AwsPartitions.find(partition)
                    .orElseGet(() -> AwsPartitions.forRegionOrCommercial(region));
            conditions.put(viaService, List.of(endpoints.regionalHostname(endpoint, region)));
        }
    }

    /**
     * Adds the value the IAM user guide gives each key on a call a service makes with forward access sessions
     * ({@link IamGlobalConditionKeys#forwardedCallValues}), in place of any the context holds.
     */
    public static void putForwardedCallValues(Map<String, List<String>> conditions) {
        IamGlobalConditionKeys.forwardedCallValues().forEach((key, value) -> conditions.put(key, List.of(value)));
    }

    /**
     * Adds the principal of the service whose endpoint {@code endpoint} names, which makes a call with forward access
     * sessions, under each key the IAM user guide says such a call holds it in
     * ({@link IamGlobalConditionKeys#forwardedCallServiceKeys}), in place of any the context holds: the
     * {@code kms:GenerateDataKey} S3 asks for a PutObject under a customer managed key holds {@code aws:CalledVia}
     * {@code s3.amazonaws.com}. One service makes the call, so each key holds that one principal. Nothing is added for
     * a null {@code endpoint}.
     */
    public static void putForwardingService(Map<String, List<String>> conditions, String endpoint) {
        if (endpoint != null) {
            putForwardingServices(conditions, List.of(endpoint));
        }
    }

    /**
     * Adds the principals of the services whose endpoints {@code endpoints} name, in the order they made their calls
     * for the principal, the last making this one, under each key the IAM user guide says such a call holds them in,
     * as its entry says it holds them ({@link IamGlobalConditionKeys#forwardedCallServices}), in place of any the
     * context holds: "The aws:CalledVia key contains an ordered list of each service in the chain that made requests
     * on the principal's behalf", aws:CalledViaFirst the first and aws:CalledViaLast the last. The
     * {@code kms:Decrypt} S3 asks for the object a DynamoDB import reads holds {@code aws:CalledVia}
     * {@code dynamodb.amazonaws.com} and {@code s3.amazonaws.com}, in that order. Nothing is added for no endpoint.
     */
    public static void putForwardingServices(Map<String, List<String>> conditions, List<String> endpoints) {
        if (endpoints.isEmpty()) {
            return;
        }
        List<String> principals = endpoints.stream().map(ServicePrincipals::of).toList();
        IamGlobalConditionKeys.forwardedCallServices().forEach((key, position) -> conditions.put(key,
                switch (position) {
                    case CHAIN -> principals;
                    case FIRST -> List.of(principals.getFirst());
                    case LAST -> List.of(principals.getLast());
                }));
    }

    /**
     * Whether {@code conditions} are those of a call an AWS service makes for the principal: they hold every value
     * {@link #putForwardedCallValues} puts, read by key whatever its case, as a condition key is.
     */
    public static boolean forwardedCall(Map<String, List<String>> conditions) {
        return conditions != null && IamGlobalConditionKeys.forwardedCallValues().entrySet().stream()
                .allMatch(value -> conditionValues(conditions, value.getKey()).contains(value.getValue()));
    }

    /** The values {@code conditions} hold under {@code key}, read whatever its case, as a condition key is. */
    public static List<String> conditionValues(Map<String, List<String>> conditions, String key) {
        if (conditions == null) {
            return List.of();
        }
        List<String> exact = conditions.get(key);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, List<String>> entry : conditions.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key) && entry.getValue() != null) {
                return entry.getValue();
            }
        }
        return List.of();
    }

    /**
     * The pairs a request for {@code action} gives the member its condition keys hold the pairs of
     * ({@link RequestConditionKeys#pairKeys}: an Encrypt's encryption context), as {@code context} holds them. A pair
     * the keys give no value for, as they give none for a blank name, is kept with a null one: it is still in the
     * request. Null when a request for the action carries no such member.
     */
    public static Map<String, String> requestPairs(String action, Map<String, List<String>> context) {
        RequestConditionKeys.PairKeys keys = RequestConditionKeys.pairKeys(action);
        if (keys == null) {
            return null;
        }
        Map<String, String> pairs = new LinkedHashMap<>();
        for (String name : conditionValues(context, keys.names())) {
            if (name == null) {
                continue;
            }
            List<String> values = name.isEmpty() ? List.of() : conditionValues(context, keys.prefix() + name);
            pairs.put(name, values.isEmpty() ? null : values.getFirst());
        }
        return pairs;
    }

    /**
     * Adds the value the IAM user guide gives each key on a call the principal makes directly
     * ({@link IamGlobalConditionKeys#directCallValues}). A value the context already holds is kept, so a call a
     * service forwards keeps its own.
     */
    public static void putDirectCallValues(Map<String, List<String>> conditions) {
        IamGlobalConditionKeys.directCallValues().forEach((key, value) -> conditions.putIfAbsent(key, List.of(value)));
    }

    /**
     * Adds {@code region}, the Region the request was called in, under each key the IAM user guide says takes it
     * ({@link IamGlobalConditionKeys#regionCalledKeys}), in place of any the context holds. Nothing is added for a null
     * or blank {@code region}.
     */
    public static void putRegionCalled(Map<String, List<String>> conditions, String region) {
        IamGlobalConditionKeys.regionCalledKeys().forEach(key -> putIfPresent(conditions, key, region));
    }

    /** A context holding only {@code region} as the Region the request was called in ({@link #putRegionCalled}). */
    public static Map<String, List<String>> regionCalledContext(String region) {
        Map<String, List<String>> conditions = new HashMap<>();
        putRegionCalled(conditions, region);
        return conditions;
    }

    /**
     * The Region {@code conditions} say the request was called in, under the first key the IAM user guide says takes
     * it ({@link IamGlobalConditionKeys#regionCalledKeys}) that holds a value; null when none does.
     */
    public static String regionCalled(Map<String, List<String>> conditions) {
        for (String key : IamGlobalConditionKeys.regionCalledKeys()) {
            List<String> values = conditionValues(conditions, key);
            if (!values.isEmpty()) {
                return values.getFirst();
            }
        }
        return null;
    }

    /** The account of the caller {@code conditions} were gathered for, its {@code aws:PrincipalAccount}, or null. */
    public static String principalAccount(Map<String, List<String>> conditions) {
        for (String key : IamGlobalConditionKeys.keys(ValueSource.PRINCIPAL_ACCOUNT)) {
            List<String> values = conditionValues(conditions, key);
            if (!values.isEmpty()) {
                return values.getFirst();
            }
        }
        return null;
    }

    /**
     * The keys {@code connection} gives a request ({@link #putConnectionKeys}) and the time of the request
     * ({@link #putRequestTime}), for a policy a service evaluates on its own against the request, such as the one a
     * Lambda authorizer returns.
     */
    public static Map<String, List<String>> connectionContext(RequestConnection connection) {
        Map<String, List<String>> conditions = new HashMap<>();
        putConnectionKeys(conditions, connection);
        putRequestTime(conditions);
        return conditions;
    }

    private static void putConnectionKey(Map<String, List<String>> conditions, String key, String value,
                                         boolean viaService) {
        if (value != null && !value.isBlank() && !(viaService && (IamGlobalConditionKeys.redactedOnServiceCalls(key)
                || IamGlobalConditionKeys.forwardedCallConnections().containsKey(key)))) {
            conditions.putIfAbsent(key, List.of(value));
        }
    }

    /**
     * The time of the request, which the IAM User Guide says "is always included in the request
     * context" under two keys: {@code aws:CurrentTime}, a Date, and {@code aws:EpochTime}, "the
     * date and time of the request in epoch or Unix time", a Date and a Numeric, so whole seconds.
     * Every context a request is evaluated against carries them, including those built outside
     * {@link #withGlobalContext}, such as S3's own bucket-policy check.
     */
    public static void putRequestTime(Map<String, List<String>> conditions) {
        Instant now = Instant.now();
        IamGlobalConditionKeys.put(conditions, ValueSource.REQUEST_TIME, List.of(now.toString()));
        IamGlobalConditionKeys.put(conditions, ValueSource.REQUEST_EPOCH_TIME,
                List.of(Long.toString(now.getEpochSecond())));
    }

    private static void putResourceAccount(Map<String, List<String>> conditions, String resourceArn,
                                           String resourceOwnerAccountId, String action) {
        // S3 ARNs omit the owner account. Both condition keys must use the stored bucket owner,
        // never the caller; leave them absent when neither the ARN nor service state knows it.
        String account = AwsArnUtils.accountOrDefault(resourceArn, null);
        if (account == null || account.isBlank()) {
            account = resourceOwnerAccountId;
        }
        putResourceAccountKeys(conditions, account, action);
    }

    /**
     * {@code aws:ResourceAccount}, the account owning the resource, and its value under each S3 key the S3 user guide
     * equates with it, for an action the Service Reference gives that key ({@link #putEquatedKeys}). All are left out
     * when the account is unknown.
     */
    public static void putResourceAccountKeys(Map<String, List<String>> conditions, String account, String action) {
        putIfPresent(conditions, ValueSource.RESOURCE_ACCOUNT, account);
        putEquatedKeys(conditions, IamGlobalConditionKeys.keys(ValueSource.RESOURCE_ACCOUNT), account, action);
    }

    /**
     * {@code value}, the value of {@code globalKeys}, under each S3 key the S3 user guide equates with one of them, for
     * an action the Service Reference gives that key ({@link S3ControlTagConditionKeys#equatedKeys}): "You can use
     * either the aws:ResourceAccount or s3:ResourceAccount condition key". None when the value is unknown.
     */
    private static void putEquatedKeys(Map<String, List<String>> conditions, Set<String> globalKeys, String value,
                                       String action) {
        S3ControlTagConditionKeys.equatedKeys().forEach((key, equals) -> {
            if (globalKeys.stream().anyMatch(equals::equalsIgnoreCase)
                    && S3ControlTagConditionKeys.takes(action, key)) {
                putIfPresent(conditions, key, value);
            }
        });
    }

    /**
     * The request context of a call an AWS service makes on its own behalf, such as SES publishing to
     * a topic, from the IAM User Guide's global condition keys: {@code aws:PrincipalIsAWSService} is
     * {@code true}; {@code aws:PrincipalServiceName} and {@code aws:PrincipalServiceNamesList} name the
     * service; {@code aws:SourceArn} and {@code aws:SourceAccount} name the resource whose
     * configuration triggered the call, when it has them; and {@code aws:ResourceAccount} and
     * {@code aws:RequestedRegion} describe the target; {@code aws:CurrentTime} and
     * {@code aws:EpochTime} carry the time of the request, as on every request. The keys that describe an IAM principal,
     * {@code aws:PrincipalArn} and {@code aws:PrincipalAccount} among them, are left out: no IAM
     * principal makes the call. A call to an SNS topic also carries each key the Amazon SNS developer guide
     * grants the service under, from {@link SnsPublisherKeys}: {@code aws:SourceOwner}, the source account, for
     * SES.
     */
    public static Map<String, List<String>> serviceCallContext(String servicePrincipal, String resourceArn,
                                                               String resourceOwnerAccountId,
                                                               String sourceArn, String sourceAccount) {
        return serviceCallContext(servicePrincipal, resourceArn, resourceOwnerAccountId, sourceArn, sourceAccount, null);
    }

    public static Map<String, List<String>> serviceCallContext(String servicePrincipal, String resourceArn,
                                                               String resourceOwnerAccountId,
                                                               String sourceArn, String sourceAccount, String action) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        IamGlobalConditionKeys.put(conditions, ValueSource.SERVICE_PRINCIPAL, List.of("true"));
        putDirectCallValues(conditions);
        IamGlobalConditionKeys.put(conditions, ValueSource.SERVICE_PRINCIPAL_NAME, List.of(servicePrincipal));
        IamGlobalConditionKeys.put(conditions, ValueSource.SERVICE_PRINCIPAL_NAMES, List.of(servicePrincipal));
        putIfPresent(conditions, ValueSource.SOURCE_ARN, sourceArn);
        putIfPresent(conditions, ValueSource.SOURCE_ACCOUNT, sourceAccount);
        SnsPublisherKeys.put(conditions, servicePrincipal, resourceArn);
        putResourceAccount(conditions, resourceArn, resourceOwnerAccountId, action);
        putRegionCalled(conditions, AwsArnUtils.regionOrDefault(resourceArn, null));
        putRequestTime(conditions);
        return conditions;
    }

    /**
     * The request context of a call an AWS service makes as an account of its own, such as Elastic Load Balancing
     * writing access logs as its Region's ELB account where a bucket policy grants that account rather than the
     * service. The keys are those of {@link #serviceCallContext}, with the account in place of the service:
     * {@code aws:PrincipalArn} and {@code aws:PrincipalAccount} name it, and {@code aws:PrincipalIsAWSService} is
     * {@code false}, since no service principal makes the call.
     */
    public static Map<String, List<String>> accountCallContext(String principalArn, String resourceArn,
                                                               String resourceOwnerAccountId, String sourceArn,
                                                               String sourceAccount, String action) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        IamGlobalConditionKeys.put(conditions, ValueSource.SERVICE_PRINCIPAL, List.of("false"));
        putDirectCallValues(conditions);
        IamGlobalConditionKeys.put(conditions, ValueSource.PRINCIPAL_ARN, List.of(principalArn));
        putIfPresent(conditions, ValueSource.PRINCIPAL_ACCOUNT, AwsArnUtils.parse(principalArn).accountId());
        putIfPresent(conditions, ValueSource.SOURCE_ARN, sourceArn);
        putIfPresent(conditions, ValueSource.SOURCE_ACCOUNT, sourceAccount);
        putResourceAccount(conditions, resourceArn, resourceOwnerAccountId, action);
        putRegionCalled(conditions, AwsArnUtils.regionOrDefault(resourceArn, null));
        putRequestTime(conditions);
        return conditions;
    }

    private static void putIfPresent(Map<String, List<String>> conditions, String key, String value) {
        if (value != null && !value.isBlank()) {
            conditions.put(key, List.of(value));
        }
    }

    private static void putIfPresent(Map<String, List<String>> conditions, ValueSource source, String value) {
        IamGlobalConditionKeys.keys(source).forEach(key -> putIfPresent(conditions, key, value));
    }

    // ── Lambda ──────────────────────────────────────────────────────────────────

    /**
     * What a web function endpoint is configured with before the request; what the request names is read from its
     * members, as every key the request condition key table reads.
     */
    private Map<String, List<String>> lambdaConditionContext(String action, ContainerRequestContext ctx) {
        if (RequestConditionKeys.storedMembers(action).isEmpty()) {
            return null;
        }
        Map<String, List<String>> conditions = storedContext(action, storedEndpoint(action, ctx));
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * The keys {@code action} takes that hold what the {@code resource} it acts on is configured with, each with the
     * value of the member the table names for it. Empty when the action takes none, or the resource is null.
     */
    public static Map<String, List<String>> storedContext(String action, Object resource) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        Map<String, String> members = RequestConditionKeys.storedMembers(action);
        if (resource != null && !members.isEmpty()) {
            JsonNode stored = JacksonConfig.jsonMapper().valueToTree(resource);
            members.forEach((key, member) ->
                    putIfPresent(conditions, key, stored.path(member).asString(null)));
        }
        return conditions;
    }

    /** The web function endpoint the request names, as the request resources read it. */
    private WebFunctionEndpoint storedEndpoint(String action, ContainerRequestContext ctx) {
        if (!lambdaWebService.isResolvable()) {
            return null;
        }
        String region = RegionResolver.regionOrDefault(requestContext.getRegion(), config.defaultRegion());
        String endpointArn = RequestResources.of(action, ctx, regionResolver.partitionForRegion(region), region,
                        requestContext.getAccountId(), null, IamActionRegistry.pathLabels("lambda", ctx)).stream()
                .filter(arn -> arn.contains("/endpoint/")).findFirst().orElse("");
        int child = endpointArn.lastIndexOf("/endpoint/");
        if (child < 0) {
            return null;
        }
        try {
            return lambdaWebService.get().getEndpoint(region, endpointArn.substring(0, child),
                    endpointArn.substring(child + "/endpoint/".length()));
        } catch (AwsException expected) {
            // The handler refuses the same names, so the key is only left out, as for a missing endpoint on AWS.
            return null;
        }
    }

    /**
     * The values of a query parameter a request sent, as its handler reads them: all of them for a member botocore
     * models as a list, and the first for one it models as a single value (a {@code string}, an {@code integer}, a
     * {@code boolean}), which is the one a handler reading the parameter acts on when it is repeated. A member botocore
     * gives no type keeps every value it was sent.
     */
    private static List<String> queryValues(List<String> sent, String type) {
        return sent.size() < 2 || type == null || "list".equals(type) ? sent : List.of(sent.getFirst());
    }

    // ── S3 ──────────────────────────────────────────────────────────────────────

    private Map<String, List<String>> s3ConditionContext(String action, String operation,
                                                         ContainerRequestContext ctx) {
        // S3 Control's request tag keys are read as every service's are, by the tag-on-create table (TagOnCreate),
        // and so are S3's; S3's own below are the Object Lock keys, a part's recorded encryption and an object's tags.
        if (IamActionRegistry.isS3ControlRequest("s3", ctx)) {
            return null;
        }
        // A version action's s3:versionid is the request's own versionId, which the request condition key table
        // reads.
        return s3ActionConditionContext(action, operation, ctx);
    }

    private Map<String, List<String>> s3ActionConditionContext(String action, String operation,
                                                               ContainerRequestContext ctx) {
        // A bucket's own tags, for every bucket action, are its stored tags once ABAC is enabled on it, which
        // resourceTags reads. A PutBucketTagging's body offers no keys: the Service Reference gives s3:PutBucketTagging
        // neither aws:RequestTag nor aws:TagKeys, and the S3 user guide names TagResource and CreateBucket as the
        // operations whose tags aws:RequestTag restricts, as the tag-on-create table reads them.
        // An operation the table gives keys its upload recorded, for the action checked (RequestConditionKeys
        // .uploadKeys: a part's and a completion's encryption, for s3:PutObject), takes those, read as the request of
        // the operation that created the upload is.
        List<String> uploaded = RequestConditionKeys.uploadKeys(operation, action);
        if (!uploaded.isEmpty()) {
            return s3UploadConditionContext(operation, uploaded, ctx, uploadKeysReading(operation));
        }
        // The KMS key an object creation's encryption names comes from the header the request condition key table
        // reads it from for the request's entry, whatever action the request is checked as, found in the bucket's
        // Region; a request whose entry reads no such header offers none. The Object Lock keys are not read: no AWS
        // source says which header or body member of a request each holds. The tags a creation or a PutObjectTagging
        // sets are the tag-on-create table's (TagOnCreate), which the filter adds.
        Map<String, List<String>> created = s3CreationConditionContext(action, operation, ctx);
        // Object tags: an action the Service Reference gives s3:ExistingObjectTag/<key>
        // (S3ControlTagConditionKeys) carries the tags of the version the request targets, the
        // versionId picking it. That is what real AWS was measured to do as well: s3:DeleteObject
        // is given neither key, and s3:PutObject the tags of the REQUEST only, never those of an
        // object it is about to overwrite. See S3ObjectTagConditionEnforcementIntegrationTest.
        Map<String, List<String>> existing = S3ControlTagConditionKeys.takes(action,
                S3ControlTagConditionKeys.EXISTING_OBJECT_TAG) ? s3ExistingObjectTagConditionContext(ctx) : null;
        if (created == null || existing == null) {
            return created == null ? existing : created;
        }
        Map<String, List<String>> both = new LinkedHashMap<>(existing);
        both.putAll(created);
        return both;
    }

    /**
     * The keys an object's creation names a resource by in its headers ({@link S3ObjectActions#objectCreationConditions}),
     * the KMS key its encryption names, found in its bucket's Region, where S3 reads it, as the table's entry for the
     * request finds it. A request whose entry reads no such header offers none: an UploadPartCopy, checked as
     * {@code s3:PutObject}, sends no encryption header, and applies none to the part it copies. The keys of its other
     * headers are the table's reading of the request ({@link #requestMemberConditions}).
     */
    private Map<String, List<String>> s3CreationConditionContext(String action, String operation,
                                                                 ContainerRequestContext ctx) {
        String entry = RequestConditionKeys.entry(action, operation);
        Map<String, List<String>> conditions = S3ObjectActions.objectCreationConditions(entry, ctx::getHeaderString);
        if (conditions == null) {
            return null;
        }
        String bucket = s3BucketName(ctx.getUriInfo().getPath());
        String region = bucket == null || !s3Service.isResolvable() ? null
                : s3Service.get().findBucketRegion(bucket).orElse(null);
        return withFoundResourceArns(entry, conditions, null, region);
    }

    /**
     * The {@code keys} a request takes from what its upload recorded when it was created
     * ({@link RequestConditionKeys#uploadKeys}: a part's and a completion's encryption keys, as measured on AWS, since
     * neither sends the headers), as {@code reading} reads them where S3 reads the upload's KMS key, in the account of
     * its initiator and its bucket's Region. An upload not held offers none, and so does a request naming no upload,
     * which has no record to read and which its handler runs as no part or completion.
     */
    private Map<String, List<String>> s3UploadConditionContext(String operation, List<String> keys,
                                                               ContainerRequestContext ctx,
                                                               S3Service.KmsKeyConditionsReading reading) {
        String uploadId = namedUploadId(ctx);
        if (!s3Service.isResolvable() || uploadId == null) {
            return null;
        }
        String bucket = s3BucketName(ctx.getUriInfo().getPath());
        try {
            return s3Service.get().uploadConditions(operation, keys, bucket, s3RequestObjectKey(ctx, bucket), uploadId,
                    reading);
        } catch (AwsException expected) {
            // The handler answers an upload not held as NoSuchUpload; here it offers no keys.
            return null;
        }
    }

    /**
     * The keys of what an upload recorded that S3's own check of a request for {@code operation}, as
     * {@code <namespace>:<Operation>}, checked as {@code action}, reads ({@link RequestConditionKeys#uploadKeys});
     * empty for an operation or an action reading none.
     */
    public static List<String> uploadKeys(String operation, String action) {
        return RequestConditionKeys.uploadKeys(operation, action);
    }

    /**
     * The operation entry, as {@code <namespace>:<Operation>}, that created the upload whose recorded keys a request
     * for {@code operation} takes ({@link RequestConditionKeys#upload}): {@code s3:CreateMultipartUpload} for a part
     * and a completion. Null for an operation taking none.
     */
    public static String uploadEntry(String operation) {
        return RequestConditionKeys.upload(operation);
    }

    /**
     * How the keys a request for {@code operation} takes from what its upload recorded are read: as the request of the
     * operation that created the upload reads them ({@link RequestConditionKeys#upload},
     * {@code s3:CreateMultipartUpload} for a part), in {@code account} and {@code region}, where S3 reads the upload's
     * KMS key
     * ({@link #withFoundResourceArns(String, Map, String, String)}).
     */
    public S3Service.KmsKeyConditionsReading uploadKeysReading(String operation) {
        String upload = RequestConditionKeys.upload(operation);
        return (conditions, account, region) -> upload == null ? conditions
                : withFoundResourceArns(upload, conditions, account, region);
    }

    /**
     * The error AWS answers a request for {@code operation} naming an upload it does not hold before any policy
     * ({@link RequestConditionKeys#uploadNotHeld}); null where none was measured.
     */
    public static String uploadNotHeld(String operation) {
        return RequestConditionKeys.uploadNotHeld(operation);
    }

    /**
     * Whether the request names an upload S3 does not hold, for an operation AWS answers so before any policy reads
     * the upload's keys ({@link RequestConditionKeys#uploadNotHeld}: a part, as measured). There is no upload to judge
     * it by, so its handler answers it.
     */
    boolean namesUploadNotHeld(ContainerRequestContext ctx) {
        String operation = ctx.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY) instanceof String routed
                ? routed : null;
        return RequestConditionKeys.uploadNotHeld(operation) != null && s3Service.isResolvable()
                && namedUploadId(ctx) != null
                && s3UploadConditionContext(operation, List.of(), ctx, (conditions, account, region) -> conditions)
                == null;
    }

    /** The upload an S3 request names in its {@code uploadId} query parameter, as its handler reads it, or null. */
    private static String namedUploadId(ContainerRequestContext ctx) {
        return ctx.getUriInfo().getQueryParameters().getFirst("uploadId");
    }

    /** The request's body as UTF-8 text, buffered once and restored for its handler; null when it has none. */
    static String bodyText(ContainerRequestContext ctx) {
        byte[] body = bufferEntity(ctx);
        return body == null ? null : new String(body, StandardCharsets.UTF_8);
    }

    /**
     * Whether an S3 delete or retention change that sends {@code x-amz-bypass-governance-retention}
     * overrides governance-mode retention, which is when AWS requires {@code s3:BypassGovernanceRetention}
     * for it: a delete that removes a version under a governance lock, or a retention change that
     * shortens or removes one (see {@link S3Service#deleteOverridesGovernanceRetention} and
     * {@link S3Service#retentionChangeOverridesGovernance}). A retention date that does not parse
     * overrides nothing, since the change is refused as malformed.
     */
    boolean s3OverridesGovernanceRetention(ContainerRequestContext ctx) {
        if (ctx.getUriInfo() == null || !s3Service.isResolvable()) {
            return false;
        }
        String bucket = s3BucketName(ctx.getUriInfo().getPath());
        String key = s3RequestObjectKey(ctx, bucket);
        if (key == null) {
            return false;
        }
        String versionId = ctx.getUriInfo().getQueryParameters().getFirst("versionId");
        // A retention change is a PUT of the object's retention, which may shorten or remove it; any other request
        // sending the header deletes the version.
        if (!"PUT".equalsIgnoreCase(ctx.getMethod())) {
            return s3Service.get().deleteOverridesGovernanceRetention(bucket, key, versionId);
        }
        String date = XmlParser.extractFirst(bodyText(ctx), "RetainUntilDate", null);
        Instant retainUntil;
        try {
            retainUntil = date == null ? null : Instant.parse(date);
        } catch (DateTimeParseException e) {
            LOG.debugv("Retention date {0} does not parse, so the change overrides no lock", date);
            return false;
        }
        return s3Service.get().retentionChangeOverridesGovernance(bucket, key, versionId, retainUntil);
    }

    /**
     * {@code s3:ExistingObjectTag/<key>} from the tags of the version this request targets. An
     * object that does not exist, or has no tags, offers no keys, so a {@code StringEquals} on one
     * does not match and an allow conditioned on it does not apply.
     *
     * <p>The {@code versionId} query parameter decides which version is read. Falling back to the
     * current version would authorize a read of an older version against tags it does not carry,
     * which lets a request through that the policy refuses.
     */
    private Map<String, List<String>> s3ExistingObjectTagConditionContext(ContainerRequestContext ctx) {
        if (ctx.getUriInfo() == null || !s3Service.isResolvable()) {
            return null;
        }
        String bucket = s3BucketName(ctx.getUriInfo().getPath());
        String key = s3RequestObjectKey(ctx, bucket);
        if (key == null) {
            return null;
        }
        return s3ExistingObjectTags(bucket, key, ctx.getUriInfo().getQueryParameters().getFirst("versionId"));
    }

    /**
     * {@code s3:ExistingObjectTag/<key>} for {@code action} on the S3 object {@code resource} names, the tags of its
     * current version, where the action takes the key ({@link S3ControlTagConditionKeys}); null otherwise. A read
     * another service makes with a caller's credential, such as CloudFront's of an origin object with the signature a
     * viewer sent, is checked with them as the object's own request is.
     */
    public Map<String, List<String>> existingObjectTags(String action, String resource) {
        return existingObjectTags(action, resource, null);
    }

    /**
     * {@link #existingObjectTags(String, String)} of the version {@code versionId} names, the current one where it is
     * null: a copy reading a version of its source is checked with that version's tags.
     */
    public Map<String, List<String>> existingObjectTags(String action, String resource, String versionId) {
        if (!S3ControlTagConditionKeys.takes(action, S3ControlTagConditionKeys.EXISTING_OBJECT_TAG)
                || !AwsArnUtils.isArnFor(resource, "s3") || !s3Service.isResolvable()) {
            return null;
        }
        String key = S3ResourceArns.keyOf(resource);
        return key == null ? null : s3ExistingObjectTags(S3ResourceArns.bucketOf(resource), key, versionId);
    }

    /**
     * The keys a read of the object version {@code versionId} names carries beside the request it is made for, a
     * copy's source: the version's tags ({@link #existingObjectTags(String, String, String)}), and for a version
     * action the version itself, as the request condition key table reads it from the parameter naming the version
     * ({@link S3ObjectActions#versionConditions}).
     */
    public Map<String, List<String>> objectVersionConditions(String action, String resource, String versionId) {
        Map<String, List<String>> tags = existingObjectTags(action, resource, versionId);
        Map<String, List<String>> version = S3ObjectActions.versionConditions(action, versionId);
        if (version.isEmpty()) {
            return tags;
        }
        Map<String, List<String>> conditions = tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
        conditions.putAll(version);
        return conditions;
    }

    private Map<String, List<String>> s3ExistingObjectTags(String bucket, String key, String versionId) {
        Map<String, String> tags;
        try {
            tags = s3Service.get().getObjectTagging(bucket, key, versionId);
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not read object tags for the IAM condition context: {0}/{1} version {2}",
                    bucket, key, versionId);
            return null;
        }
        return objectTagConditions(tags);
    }

    /**
     * {@code s3:ExistingObjectTag/<key>} for {@code action} on an object version already read whose tags are
     * {@code tags}, where the action takes the key ({@link S3ControlTagConditionKeys}); null otherwise or for none. A
     * service reading an object for itself checks the tags of the version it opened, as
     * {@link #existingObjectTags(String, String)} checks the current one's.
     */
    public static Map<String, List<String>> existingObjectTags(String action, Map<String, String> tags) {
        return S3ControlTagConditionKeys.takes(action, S3ControlTagConditionKeys.EXISTING_OBJECT_TAG)
                ? objectTagConditions(tags) : null;
    }

    private static Map<String, List<String>> objectTagConditions(Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            return null;
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        tags.forEach((k, v) -> conditions.put(S3ControlTagConditionKeys.EXISTING_OBJECT_TAG_PREFIX + k, List.of(v)));
        return conditions;
    }

    /**
     * The object key an S3 request names, null for a bucket-level request. It is read from the path
     * as it arrived, as {@code S3Controller} reads it, since the normalized path drops a key's
     * leading slash and so names another object. Without a current Vert.x request, as in a unit
     * test, the request URI's raw path stands in for it.
     */
    private String s3RequestObjectKey(ContainerRequestContext ctx, String bucket) {
        if (bucket == null) {
            return null;
        }
        URI requestUri = ctx.getUriInfo().getRequestUri();
        RoutingContext current = currentVertxRequest == null ? null : currentVertxRequest.getCurrent();
        String sentPath = current != null && current.request() != null ? current.request().path()
                : requestUri == null ? null : requestUri.getRawPath();
        return S3ObjectKeys.objectKey(sentPath, requestUri == null ? null : requestUri.getPath(),
                ctx.getUriInfo().getPath(), bucket);
    }

    /** Path-style bucket, the same reading {@code ResourceArnBuilder} applies to S3 paths. */
    private static String s3BucketName(String path) {
        String stripped = path.startsWith("/") ? path.substring(1) : path;
        if (stripped.isEmpty()) {
            return null;
        }
        int slash = stripped.indexOf('/');
        return slash < 0 ? stripped : stripped.substring(0, slash);
    }

    // ── EC2 ─────────────────────────────────────────────────────────────────────

    private Map<String, List<String>> ec2ConditionContext(String action, ContainerRequestContext ctx) {
        RequestResourceMembers.Targets targets = RequestResourceMembers.table().targets().get(action);
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        Map<String, String> form = formParameters(ctx);
        if (targets != null) {
            String namespace = namespaceOf(action);
            addResourceTags(conditions, namespace, form.get(targets.query() + ".1"), targets);
            addResourceKeys(conditions, namespace, form.get(targets.query() + ".1"), targets,
                    heldTargets(action, ctx, form, targets));
        }
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * One condition context per target after the first, for the EC2 actions that accept several
     * resource ids in one request. An untagged target yields an empty context rather than none,
     * so a policy scoped through {@code aws:ResourceTag} fails to match it. Requests naming a
     * single target get an empty list.
     */
    public List<Map<String, List<String>>> resolveRemainingTargets(String credentialScope, String action,
                                                                   ContainerRequestContext ctx) {
        if (!"ec2".equals(credentialScope)) {
            return List.of();
        }
        RequestResourceMembers.Targets generatedTargets = RequestResourceMembers.table().targets().get(action);
        if (generatedTargets == null) {
            return List.of();
        }
        String idParameter = generatedTargets.query() + ".";
        Map<String, String> form = formParameters(ctx);
        List<Map<String, List<String>>> targets = new ArrayList<>();
        if (!form.containsKey(idParameter + 1)) {
            // The handlers read numbered members from 1 up to the first gap, and so does this.
            return targets;
        }
        Map<String, Object> held = heldTargets(action, ctx, form, generatedTargets);
        for (int i = 2; form.containsKey(idParameter + i); i++) {
            Map<String, List<String>> conditions = new LinkedHashMap<>();
            addResourceTags(conditions, namespaceOf(action), form.get(idParameter + i), generatedTargets);
            addResourceKeys(conditions, namespaceOf(action), form.get(idParameter + i), generatedTargets, held);
            targets.add(conditions);
        }
        return targets;
    }

    /**
     * What EC2 holds under each numbered target of an {@code action} request whose type has generated resource keys,
     * keyed by id. The targets are looked up together, once per request and action, so the first target's context
     * and the remaining targets' contexts share a single pass over EC2's stores however many the request names.
     */
    private Map<String, Object> heldTargets(String action, ContainerRequestContext ctx, Map<String, String> form,
                                            RequestResourceMembers.Targets targets) {
        String property = HELD_TARGETS + action;
        if (ctx.getProperty(property) instanceof HeldTargets cached) {
            return cached.byId();
        }
        Map<String, Object> held = new LinkedHashMap<>();
        if (ec2Service.isResolvable()) {
            Map<String, Set<String>> idsByType = new LinkedHashMap<>();
            for (int i = 1; form.containsKey(targets.query() + "." + i); i++) {
                String id = form.get(targets.query() + "." + i);
                String type = targetType(id, targets);
                if (type != null && !resourceKeysOf(namespaceOf(action), type).isEmpty()) {
                    idsByType.computeIfAbsent(type, ignored -> new LinkedHashSet<>()).add(id);
                }
            }
            idsByType.forEach((type, ids) -> held.putAll(ec2Service.get().heldResources(requestRegion(), type, ids)));
        }
        ctx.setProperty(property, new HeldTargets(held));
        return held;
    }

    /**
     * {@code context} with the keys a request using a thing whose parameters it takes gives the resource
     * {@code resource} names ({@link RequestResources#inheritedKeys}): a launch's {@code ec2:LaunchTemplate} and
     * {@code ec2:IsLaunchTemplateResource}. The context as it is for an operation taking no thing's parameters, or a
     * request naming none. What the request takes is read once, for its first resource.
     */
    public Map<String, List<String>> withInheritedKeys(String operation, String resource, ContainerRequestContext ctx,
                                                       String region, String accountId,
                                                       Map<String, List<String>> context) {
        if (!RequestResources.takesParameters(operation)) {
            return context;
        }
        String property = INHERITANCE + operation;
        Inherited inherited;
        if (ctx.getProperty(property) instanceof Inherited cached) {
            inherited = cached;
        } else {
            inherited = new Inherited(RequestResources.inheritance(operation, ctx,
                    regionResolver.partitionForRegion(region), region, accountId,
                    arnProviders.find(operation.substring(0, operation.indexOf(':')))).orElse(null));
            ctx.setProperty(property, inherited);
        }
        Map<String, List<String>> keys = inherited.inheritance() == null ? Map.of()
                : RequestResources.inheritedKeys(operation, resource, inherited.inheritance());
        if (keys.isEmpty()) {
            return context;
        }
        Map<String, List<String>> result = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
        result.putAll(keys);
        return result;
    }

    /** What a request takes from the thing whose parameters it takes, null for none, kept on it once read. */
    private record Inherited(RequestResources.Inheritance inheritance) {
    }

    /**
     * Puts in {@code context}, the one the check of {@code resource} is evaluated with, the keys that check carries
     * when the request reaches the resource through a thing it names ({@link RequestResources#routed}: a foundation
     * model of a Region an inference profile routes to, with {@code bedrock:InferenceProfileArn} and that Region), in
     * place of any it holds: called after {@link #withGlobalContext}, whose Region it may replace. The resources are
     * read once for a request, and kept on it.
     */
    public void putRoutedKeys(String operation, String resource, ContainerRequestContext ctx, String region,
                              String accountId, Map<String, List<String>> context) {
        if (!RequestResources.routes(operation)) {
            return;
        }
        String property = ROUTED + operation;
        Routed routed;
        if (ctx.getProperty(property) instanceof Routed cached) {
            routed = cached;
        } else {
            String namespace = operation.substring(0, operation.indexOf(':'));
            Map<String, Map<String, List<String>>> keys = new LinkedHashMap<>();
            RequestResources.routed(operation, ctx, regionResolver.partitionForRegion(region), region, accountId,
                            arnProviders.find(namespace), IamActionRegistry.pathLabels(namespace, ctx))
                    .forEach(reached -> keys.put(reached.resource(), reached.keys()));
            routed = new Routed(Map.copyOf(keys));
            ctx.setProperty(property, routed);
        }
        context.putAll(routed.keys().getOrDefault(resource, Map.of()));
    }

    /** The keys of each resource a request reaches through a thing it names, kept on it once read. */
    private record Routed(Map<String, Map<String, List<String>>> keys) {
    }

    /**
     * Puts in {@code context} the condition keys of the access point a request of {@code operation} is checked with on
     * {@code resource} ({@link AccessPointRequests#keys}), each in place of any key of the same name, case aside: of
     * the access point the request was made through, where its operation is one a request may make through one
     * ({@link RequestContext#getS3AccessPointArn}), so every resource it is checked on, the bucket underneath
     * included, holds them; else of the access point {@code resource} names
     * ({@link AccessPointRequests#accessPointOf}).
     * The access point's record is what its namespace's stored resources give, and a member an operation making it
     * specifies is read from the request's body.
     */
    public void putAccessPointKeys(String operation, String resource, ContainerRequestContext ctx,
                                   Map<String, List<String>> context) {
        String routed = requestContext == null ? null : requestContext.getS3AccessPointArn();
        String accessPoint = routed != null && AccessPointRequests.servedThrough(operation) ? routed
                : AccessPointRequests.accessPointOf(resource);
        if (accessPoint == null) {
            return;
        }
        StoredResourceArns stored = arnProviders.find(AwsArnUtils.parse(accessPoint).service());
        Map<String, List<String>> keys = AccessPointRequests.keys(operation, accessPoint,
                (arn, members) -> stored == null ? Map.of() : stored.recordedValues(arn, members),
                member -> specifies(ctx, member));
        keys.forEach((key, values) -> {
            context.keySet().removeIf(key::equalsIgnoreCase);
            context.put(key, values);
        });
    }

    /**
     * Whether the request's body specifies {@code member}: a field of its JSON body, or an element of its XML one;
     * false for a check made off a request.
     */
    private static boolean specifies(ContainerRequestContext ctx, String member) {
        if (ctx == null) {
            return false;
        }
        JsonNode json = PassedRoles.jsonBody(ctx);
        if (json != null && json.isObject()) {
            return json.has(member);
        }
        String body = bodyText(ctx);
        // An element is read whole, so a structure such as CreateAccessPoint's VpcConfiguration counts, as a leaf does.
        return body != null && XmlParser.extractElementTree(body, member) != null;
    }

    /** The resources {@link #heldTargets} found for a request, kept on it under the action they were read for. */
    private record HeldTargets(Map<String, Object> byId) {
    }

    /**
     * {@code context} with the structure keys a create's request gives the resource of its type it makes, where
     * {@code resource} is the caller's ARN of that type with its id open ({@code vpc-peering-connection/*}), in the
     * namespace of {@code action}, and the request-resources table gives the action such keys for the type
     * ({@link #withMadeResourceKeys(Map, String, Map, Map, String, String)}), read from the request's {@code form}.
     * The keys of a resource the ARN names by its id are its record's, read as every resource's are
     * ({@link #resourceKeys}). {@code context} as it is for a target of the action, or another ARN.
     */
    public Map<String, List<String>> withMadeResourceKeys(String action, String resource, String region,
                                                          String accountId, Map<String, String> form,
                                                          Map<String, List<String>> context) {
        if (RequestResources.isTarget(action, resource) || !AwsArnUtils.isArn(resource)) {
            return context;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String resourceRegion = arn.region().isEmpty() ? region : arn.region();
        String resourceAccount = arn.accountId().isEmpty() ? accountId : arn.accountId();
        if (!arn.service().equals(namespaceOf(action)) || !"*".equals(arn.resourceAfterType())
                || !region.equals(resourceRegion) || !accountId.equals(resourceAccount)) {
            return context;
        }
        Map<String, RequestResourceMembers.MadeResourceKey> made = madeResourceKeys(action, arn.resourceType());
        return made.isEmpty() ? context
                : withMadeResourceKeys(context, arn.service(), made, form, region, accountId);
    }

    /**
     * {@code contexts}, each once for every resource of its type the request makes that the caller's ARN
     * {@code resource} with its id open ({@code volume/*}) stands for, as the handler of the action's namespace's
     * service says the request makes them ({@link StoredResourceArns#planned}), of a type the request-resources table
     * gives the action as one it makes or uses ({@link RequestResources#madeRecords}), with the generated resource
     * keys that resource will hold in
     * place of the context's own ({@link #putResourceKeys}): a launch's root and data volumes, each with its own
     * {@code ec2:Encrypted}, and the interface it makes, with its subnet. Two resources holding the same keys give one
     * context. {@code contexts} as they are where the request makes none of the type.
     */
    public List<Map<String, List<String>>> withMadeResources(String action, String resource, String region,
                                                             String accountId, Map<String, String> form,
                                                             List<Map<String, List<String>>> contexts) {
        StoredResourceArns stored = arnProviders.find(namespaceOf(action));
        return withMade(action, resource, region, accountId, type -> stored == null
                || !RequestResources.makesOrUses(action, type) ? List.of()
                : RequestResources.madeRecords(action, type, RequestResources.planned(stored, action, form, region)),
                contexts);
    }

    /**
     * As {@link #withMadeResources(String, String, String, String, Map, List)}, the resources of each type the
     * request makes being those {@code made} gives for the type: a fleet's launch's, checked as the action it is
     * checked as ({@link RequestResources.Launch#made}).
     */
    public List<Map<String, List<String>>> withMade(String action, String resource, String region, String accountId,
                                                    Function<String, List<Object>> made,
                                                    List<Map<String, List<String>>> contexts) {
        if (RequestResources.isTarget(action, resource) || !AwsArnUtils.isArn(resource)) {
            return contexts;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String namespace = arn.service();
        String type = arn.resourceType();
        if (!namespace.equals(namespaceOf(action)) || type.isEmpty() || !"*".equals(arn.resourceAfterType())
                || !region.equals(arn.region()) || !accountId.equals(arn.accountId())) {
            return contexts;
        }
        Map<String, RequestResourceMembers.ResourceKey> keys = resourceKeysOf(namespace, type);
        List<Object> ofType = keys.isEmpty() ? List.of() : made.apply(type);
        if (ofType.isEmpty()) {
            return contexts;
        }
        Set<Map<String, List<String>>> result = new LinkedHashSet<>();
        for (Map<String, List<String>> context : contexts) {
            for (Object each : ofType) {
                Map<String, List<String>> held = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
                held.keySet().removeAll(keys.keySet());
                putResourceKeys(held, namespace, region, type, each);
                result.add(held);
            }
        }
        return List.copyOf(result);
    }

    /**
     * The structure keys a create's request gives the resource of its type it makes ({@code made}): each the ARN of
     * its type, every variable filled by the Query parameter the table gives it, a Region or account the request
     * leaves out being the request's own, in that Region's partition ({@code CreateVpcPeeringConnection}'s
     * {@code ec2:AccepterVpc}, a VPC of the request's Region and the caller's account without {@code PeerRegion} and
     * {@code PeerOwnerId}, as botocore documents their defaults). A resource the namespace's service holds under the
     * ARN's id is in the account holding it, whatever account the request claims, as its handler records it
     * ({@link StoredResourceArns#heldAccount}). A key whose ARN's own variable the request leaves out stays absent.
     */
    private Map<String, List<String>> withMadeResourceKeys(Map<String, List<String>> context, String namespace,
                                                           Map<String, RequestResourceMembers.MadeResourceKey> made,
                                                           Map<String, String> form, String region, String accountId) {
        Map<String, List<String>> result = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
        result.keySet().removeAll(made.keySet());
        StoredResourceArns stored = arnProviders.find(namespace);
        made.forEach((key, spec) -> {
            Map<String, String> filling = new HashMap<>();
            spec.query().forEach((variable, parameter) -> {
                String value = form.get(parameter);
                if (value != null && !value.isBlank()) {
                    filling.put(variable, value);
                }
            });
            Set<String> variables = resourceKeysOf(namespace, spec.type()).get(key).fill().keySet();
            ownId(variables, filling).flatMap(id -> stored == null ? Optional.empty()
                            : stored.heldAccount(spec.arn(), id, filling.getOrDefault("Region", region)))
                    .ifPresent(holder -> filling.put("Account", holder));
            String arn = RequestResources.filledArn(namespace, spec.arn(), variables, filling, region, accountId,
                    regionResolver::partitionForRegion);
            if (arn != null) {
                result.put(key, List.of(arn));
            }
        });
        return result;
    }

    /** The id an ARN of {@code variables} names its resource by: its one variable past the Region and account. */
    private static Optional<String> ownId(Set<String> variables, Map<String, String> filling) {
        List<String> own = variables.stream()
                .filter(variable -> !"Region".equals(variable) && !"Account".equals(variable)).toList();
        return own.size() == 1 ? Optional.ofNullable(filling.get(own.getFirst())) : Optional.empty();
    }

    /** The structure keys the request-resources table gives a create's resource of {@code type} it makes. */
    private static Map<String, RequestResourceMembers.MadeResourceKey> madeResourceKeys(String action, String type) {
        Map<String, RequestResourceMembers.MadeResourceKey> keys = new LinkedHashMap<>();
        RequestResourceMembers.table().madeResourceKeys().getOrDefault(action, Map.of()).forEach((key, spec) -> {
            if (spec.type().equals(type)) {
                keys.put(key, spec);
            }
        });
        return keys;
    }

    private void addResourceTags(Map<String, List<String>> conditions, String namespace, String resourceId,
                                 RequestResourceMembers.Targets targets) {
        if (resourceId == null || resourceId.isBlank() || !ec2Service.isResolvable()) {
            return;
        }
        String type = targetType(resourceId, targets);
        List<String> prefixes = type == null ? List.of(RESOURCE_TAG_PREFIX)
                : RequestResourceMembers.table().resourceTagKeys().getOrDefault(namespace, Map.of())
                .getOrDefault(type, List.of());
        putStoredTags(conditions, requestRegion(), resourceId, prefixes);
    }

    /**
     * The generated resource keys of the namespace's type whose id prefix {@code resourceId} carries, from what
     * {@code held} says EC2 holds under it (see {@link #putResourceKeys}).
     */
    private void addResourceKeys(Map<String, List<String>> conditions, String namespace, String resourceId,
                                 RequestResourceMembers.Targets targets, Map<String, Object> held) {
        String type = targetType(resourceId, targets);
        if (type != null) {
            putResourceKeys(conditions, namespace, requestRegion(), type, held.get(resourceId));
        }
    }

    /** The generated EC2 resource type whose id prefix {@code resourceId} carries, or null when none does. */
    private static String targetType(String resourceId, RequestResourceMembers.Targets targets) {
        if (resourceId == null || resourceId.isBlank()) {
            return null;
        }
        for (Map.Entry<String, String> type : targets.prefixes().entrySet()) {
            if (resourceId.startsWith(type.getValue())) {
                return type.getKey();
            }
        }
        return null;
    }

    /**
     * {@code contexts} without the keys an {@code action} read through its targets gives each of them
     * ({@link #addResourceTags}, {@link #addResourceKeys}): the tags under each prefix the table gives a type its
     * targets are read as, or under {@code aws:ResourceTag/} for an id of none, and that type's generated resource
     * keys. A resource the action acts on that is none of its targets, the flow log {@code CreateFlowLogs} makes for
     * what it names, holds none of theirs. Contexts the same once without them give one.
     */
    public static List<Map<String, List<String>>> withoutTargetKeys(String action,
                                                                    List<Map<String, List<String>>> contexts) {
        RequestResourceMembers.Targets targets = RequestResourceMembers.table().targets().get(action);
        if (targets == null) {
            return contexts;
        }
        String namespace = namespaceOf(action);
        Set<String> prefixes = new LinkedHashSet<>(List.of(RESOURCE_TAG_PREFIX));
        Set<String> keys = new LinkedHashSet<>();
        for (String type : targets.prefixes().keySet()) {
            prefixes.addAll(RequestResourceMembers.table().resourceTagKeys().getOrDefault(namespace, Map.of())
                    .getOrDefault(type, List.of()));
            keys.addAll(resourceKeysOf(namespace, type).keySet());
        }
        Set<Map<String, List<String>>> result = new LinkedHashSet<>();
        for (Map<String, List<String>> context : contexts) {
            Map<String, List<String>> held = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
            held.keySet().removeIf(key -> keys.contains(key) || prefixes.stream().anyMatch(key::startsWith));
            result.add(held);
        }
        return List.copyOf(result);
    }

    /** The condition keys the request-resources table reads from a member of the namespace's resource {@code type}. */
    private static Map<String, RequestResourceMembers.ResourceKey> resourceKeysOf(String namespace, String type) {
        return RequestResourceMembers.table().resourceKeys().getOrDefault(namespace, Map.of())
                .getOrDefault(type, Map.of());
    }

    /** The namespace of {@code action}, as {@code <namespace>:<Action>} names it. */
    private static String namespaceOf(String action) {
        return action.substring(0, action.indexOf(':'));
    }

    private String requestRegion() {
        return RegionResolver.regionOrDefault(requestContext.getRegion(), config.defaultRegion());
    }

    /**
     * Each condition key the request-resources table gives the namespace's resource {@code type}, valued from
     * {@code held}, the record its service holds, or will hold once made, in the caller's account
     * ({@link #recordedKeyValues}); a key of the resource of another type it lies in ({@code of}) is not in that
     * record. No resource held leaves every key absent.
     */
    private void putResourceKeys(Map<String, List<String>> conditions, String namespace, String region, String type,
                                 Object held) {
        Map<String, RequestResourceMembers.ResourceKey> keys = new LinkedHashMap<>(resourceKeysOf(namespace, type));
        keys.values().removeIf(spec -> spec.of() != null);
        if (keys.isEmpty() || held == null) {
            return;
        }
        conditions.putAll(recordedKeyValues(namespace, keys, RecordMembers.values(held, readMembers(keys.values())),
                RecordMembers.tree(held), region, requestContext.getAccountId()));
    }

    private void putStoredTags(Map<String, List<String>> conditions, String region, String resourceId,
                               List<String> prefixes) {
        for (Tag tag : ec2Service.get().resourceTags(region, resourceId)) {
            for (String prefix : prefixes) {
                conditions.put(prefix + tag.getKey(), List.of(tag.getValue() == null ? "" : tag.getValue()));
            }
        }
    }

    // ── Request body access ─────────────────────────────────────────────────────

    /**
     * Has every reader of the request's members read none from it: its JSON body reads as one naming nothing, and its
     * form, its raw body and a Query request's parameters as absent. A request a route AWS documents outside botocore
     * takes is another API's, so a member its body gives was added by the caller, naming a resource or giving a
     * condition key a value its handler never acts on.
     */
    static void readNoMembers(ContainerRequestContext ctx) {
        ctx.setProperty(NO_MEMBERS, Boolean.TRUE);
        ctx.setProperty(BUFFERED_JSON_BODY, JsonNodeFactory.instance.objectNode());
    }

    /**
     * Has the readers of a JSON or CBOR body read none from the request, leaving its body unread: one of a service
     * Floci serves over REST-XML alone, whose body is XML or an object's payload (an S3 upload, which S3 streams to
     * storage), never a document they parse, so it is not buffered whole to find none.
     */
    static void readNoJsonBody(ContainerRequestContext ctx) {
        ctx.setProperty(NO_JSON_BODY, Boolean.TRUE);
    }

    /** Whether the request's body is no JSON or CBOR document to read ({@link #readNoJsonBody}). */
    public static boolean sendsNoJsonBody(ContainerRequestContext ctx) {
        return Boolean.TRUE.equals(ctx.getProperty(NO_JSON_BODY));
    }

    private static boolean carriesNoMembers(ContainerRequestContext ctx) {
        return Boolean.TRUE.equals(ctx.getProperty(NO_MEMBERS));
    }

    /**
     * The decoded form parameters of a Query-protocol request, one the Query controller dispatches
     * ({@link IamActionRegistry#isQueryRequest}), buffered once per request and restored for the
     * controller that reads the form next; none for any other request. A repeated key keeps its first
     * value, which is the value the Query handlers read through {@code getFirst}, so the
     * resource this context describes is the resource the handler acts on.
     */
    @SuppressWarnings("unchecked")
    static Map<String, String> formParameters(ContainerRequestContext ctx) {
        if (carriesNoMembers(ctx)) {
            return Map.of();
        }
        if ("GET".equalsIgnoreCase(ctx.getMethod()) && IamActionRegistry.isQueryRequest(ctx)) {
            return firstValues(ctx.getUriInfo().getQueryParameters());
        }
        // Only a request the Query controller dispatches carries its members as a form. Another protocol's handler
        // reads its own body (S3's XML, a REST service's JSON) whatever Content-Type it is sent with, so a form type on
        // it names no members here.
        if (!IamActionRegistry.isQueryRequest(ctx)) {
            return Map.of();
        }
        Object cached = ctx.getProperty(BUFFERED_FORM_BODY);
        if (cached instanceof Map<?, ?> map) {
            return (Map<String, String>) map;
        }
        byte[] body = bufferEntity(ctx);
        if (body == null || body.length == 0) {
            return Map.of();
        }
        Map<String, String> parameters = firstValues(QueryForm.parameters(body, ctx));
        ctx.setProperty(BUFFERED_FORM_BODY, parameters);
        return parameters;
    }

    /** Each parameter with its first value, the one a Query handler reads through {@code getFirst}. */
    private static Map<String, String> firstValues(MultivaluedMap<String, String> params) {
        Map<String, String> parameters = new LinkedHashMap<>();
        params.forEach((key, values) -> {
            if (values != null && !values.isEmpty()) {
                parameters.put(key, values.getFirst());
            }
        });
        return parameters;
    }

    /**
     * Reads the entity fully and puts an equivalent stream back for downstream readers; none for a request that
     * carries no members, whose entity is left to its handler.
     */
    static byte[] bufferEntity(ContainerRequestContext ctx) {
        return carriesNoMembers(ctx) ? null : sentEntity(ctx);
    }

    /**
     * Reads the entity fully and puts an equivalent stream back for downstream readers, whatever the request's members
     * are read as: a route a page documents may locate a member at a position of its body ({@code body.<path>}).
     */
    static byte[] sentEntity(ContainerRequestContext ctx) {
        InputStream in = ctx.getEntityStream();
        if (in == null) {
            return null;
        }
        byte[] body;
        try {
            body = in.readAllBytes();
        } catch (IOException e) {
            LOG.debugv(e, "Failed to buffer the request body for the IAM condition context");
            ctx.setEntityStream(new ByteArrayInputStream(new byte[0]));
            return null;
        }
        ctx.setEntityStream(new ByteArrayInputStream(body));
        return body;
    }

    // ── DynamoDB ────────────────────────────────────────────────────────────────

    /**
     * Populates {@code dynamodb:LeadingKeys}, {@code dynamodb:Attributes} and
     * {@code dynamodb:Select} and single-item write {@code dynamodb:ReturnValues} from the buffered request body.
     *
     * <p>A key that cannot be resolved (unknown table, a Key that omits the partition
     * attribute, an unparseable KeyConditionExpression) is omitted rather than guessed.
     * A {@code ForAllValues} condition matches an absent key; policies must pair it with
     * {@code Null:false} to require a resolved key.
     */
    Map<String, List<String>> dynamoDbConditionContext(String action, ContainerRequestContext ctx) {
        JsonNode body = bufferedJsonBody(ctx);
        if (body == null || !body.isObject()) {
            return null;
        }
        if (isDynamoDbBatch(action)) {
            return dynamoDbBatchConditionContext(action, ctx, null);
        }
        TableDefinition table = describeTargetTable(DynamoDbConditionKeys.requestTable(action, body));
        Map<String, List<String>> conditions = dynamoDbKeys(action, body, table, ctx).conditionKeys();
        return conditions.isEmpty() ? null : new LinkedHashMap<>(conditions);
    }

    /**
     * The condition keys of one check of an operation whose request's parts each take an action (see
     * {@link RequestResources#targets}): those {@link #resolve} gives the request for {@code action} when the check
     * is of the request itself ({@code part} null), and otherwise those of the part, a DynamoDB transaction's item or
     * a batch's or transaction's PartiQL statement ({@link DynamoDbConditionKeys#partConditionKeys}). Null when it
     * gives none.
     */
    public Map<String, List<String>> resolvePart(String credentialScope, String action, String operation,
                                                 ContainerRequestContext ctx, JsonNode part, String region) {
        if (part == null || !"dynamodb".equals(credentialScope) || operation == null) {
            return resolve(credentialScope, action, ctx);
        }
        String enclosing = operation.substring(operation.indexOf(':') + 1);
        return DynamoDbConditionKeys.partConditionKeys(action, enclosing, part, bufferedJsonBody(ctx),
                this::describeTargetTable, region);
    }

    /**
     * The condition keys of {@code part}, a part of {@code request}, a JSON request for {@code operation}, that AWS
     * authorizes as {@code action} ({@link RequestChecks.Check#part}), as {@link #resolvePart} gives the same part of
     * a direct request: a DynamoDB transaction item's or PartiQL statement's, its table found in {@code region} of
     * {@code accountId}, the caller's. Null for a part of another namespace's request, which no reader here reads keys
     * of.
     */
    public Map<String, List<String>> jsonPartConditions(String action, String operation, JsonNode part,
                                                        JsonNode request, String region, String accountId) {
        if (part == null || !operation.startsWith("dynamodb:")) {
            return null;
        }
        String enclosing = operation.substring(operation.indexOf(':') + 1);
        return DynamoDbConditionKeys.partConditionKeys(action, enclosing, part, request,
                name -> describeTable(name, region, accountId), region);
    }

    /** Request-wide context for callers that do not yet have a resolved resource. */
    Map<String, List<String>> dynamoDbBatchConditionContext(String action, ContainerRequestContext ctx,
                                                            String resourceArn) {
        List<Map<String, List<String>>> entries = dynamoDbBatchConditionContexts(action, ctx, resourceArn);
        if (entries == null) {
            return null;
        }
        Map<String, List<String>> combined = new LinkedHashMap<>();
        for (Map<String, List<String>> entry : entries) {
            entry.forEach((key, values) -> combined.computeIfAbsent(key, ignored -> new ArrayList<>()).addAll(values));
        }
        return combined;
    }

    /** Each table reference retains its own scalar selection, even when name and ARN resolve alike. */
    List<Map<String, List<String>>> dynamoDbBatchConditionContexts(String action, ContainerRequestContext ctx,
                                                                  String resourceArn) {
        if (!isDynamoDbBatch(action)) {
            return null;
        }
        return batchEntryContexts(action, bufferedJsonBody(ctx), resourceArn,
                (entry, reference) -> dynamoDbKeys(action, entry, describeTargetTable(reference), ctx));
    }

    /**
     * The keys of each entry of a DynamoDB batch {@code body} for {@code action} for the table {@code resourceArn}
     * names, or of every entry where it is null, as {@code keys} reads an entry's request for the table reference it
     * is under.
     */
    private static List<Map<String, List<String>>> batchEntryContexts(String action, JsonNode body, String resourceArn,
            BiFunction<JsonNode, String, DynamoDbConditionKeys.Result> keys) {
        JsonNode items = DynamoDbConditionKeys.batchTables(action, body);
        if (items == null) {
            return List.of(Map.of());
        }
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        // Only the tables the checked resource names are copied out, each as a shallow copy of the batch.
        items.properties().forEach(entry -> {
            String reference = entry.getKey().trim();
            if (resourceArn != null && !matchesTableResource(reference, resourceArn)) {
                return;
            }
            contexts.add(new LinkedHashMap<>(keys.apply(
                    DynamoDbConditionKeys.batchTableRequest(action, body, entry.getKey()), reference)
                    .conditionKeys()));
        });
        return contexts.isEmpty() ? List.of(Map.of()) : contexts;
    }

    /**
     * The sets of condition keys a request for {@code action}, a JSON request or a Query request's form, gives its
     * check of {@code resource}, read as the filter reads the same request made directly ({@link #resolve},
     * {@link #resolveRemainingTargets}): the keys the request condition key table reads
     * ({@link #requestConditions(String, SentRequest, String, String)}), such as {@code sns:Protocol}, and DynamoDB's
     * own, which a table's partition key decides ({@code dynamodb:LeadingKeys}), with {@code dynamodb:Attributes},
     * {@code dynamodb:Select} and those the generated table reads from one member of the request, such as
     * {@code dynamodb:ReturnValues}, and a batch's those of its entries for the table {@code resource} names, each
     * sharing the batch's other members. The table is found in {@code region} of
     * {@code accountId}, the caller's. A request whose entries AWS authorizes one by one gives a set for each entry
     * ({@link #entryConditions}). One empty set when the request gives none.
     */
    public List<Map<String, List<String>>> requestContexts(String action, SentRequest request, String resource,
                                                           String region, String accountId) {
        List<Map<String, List<String>>> carried = entryConditions(action, request, region, accountId);
        JsonNode body = request.body();
        List<Map<String, List<String>>> own = List.of(Map.of());
        if (action.startsWith("dynamodb:") && body != null && body.isObject()) {
            own = isDynamoDbBatch(action)
                    ? batchEntryContexts(action, body, AwsArnUtils.isArn(resource) ? resource : null,
                            (entry, reference) -> DynamoDbConditionKeys.extract(action, entry,
                                    describeTable(reference, region, accountId)))
                    : List.of(DynamoDbConditionKeys.extract(action, body,
                            describeTable(DynamoDbConditionKeys.requestTable(action, body), region, accountId))
                            .conditionKeys());
        }
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        for (Map<String, List<String>> keys : own) {
            for (Map<String, List<String>> members : carried) {
                Map<String, List<String>> context = new LinkedHashMap<>(keys);
                members.forEach(context::putIfAbsent);
                contexts.add(context);
            }
        }
        return contexts;
    }

    /**
     * The keys a request for {@code action} carries ({@link #requestConditions(String, SentRequest, String, String)}):
     * for a JSON request of several entries AWS authorizes one by one ({@link RequestConditionKeys#entryList}:
     * PutEvents' {@code Entries}), one set for each entry, the keys read from its fields holding its values alone, as
     * {@link #entryContexts} gives the same request made directly; for any other, one set, empty where it carries none.
     */
    private List<Map<String, List<String>>> entryConditions(String action, SentRequest request, String region,
                                                            String accountId) {
        List<ObjectNode> entries = RequestConditionKeys.entryRequests(action, request::body);
        if (entries == null || entries.size() < 2) {
            return List.of(Objects.requireNonNullElse(requestConditions(action, request, region, accountId),
                    Map.of()));
        }
        // Each entry is the request with that entry alone in its list, read as a request of one entry is.
        List<Map<String, List<String>>> each = new ArrayList<>();
        for (ObjectNode alone : entries) {
            each.add(Objects.requireNonNullElse(jsonRequestConditions(action, alone, region, accountId), Map.of()));
        }
        return each;
    }

    /** Whether a DynamoDB request names its tables by its entries' keys, each entry a table's request. */
    private static boolean isDynamoDbBatch(String action) {
        return RequestResources.namedByMapKeys(action);
    }

    private static boolean matchesTableResource(String reference, String resourceArn) {
        if (AwsArnUtils.isArn(reference)) {
            return reference.equals(resourceArn);
        }
        return AwsArnUtils.parse(resourceArn).resource().equals("table/" + reference);
    }

    private JsonNode bufferedJsonBody(ContainerRequestContext ctx) {
        Object cached = ctx.getProperty(BUFFERED_JSON_BODY);
        return cached instanceof JsonNode node ? node : null;
    }

    private static boolean isLegacyDynamoDbMediaType(ContainerRequestContext ctx) {
        MediaType mediaType = ResteasyRequests.mediaType(ctx);
        return mediaType != null && mediaType.isCompatible(MediaType.valueOf("application/x-amz-json-1.0"));
    }

    private DynamoDbConditionKeys.Result dynamoDbKeys(
            String action, JsonNode body, TableDefinition table, ContainerRequestContext ctx) {
        String target = ctx.getHeaderString("X-Amz-Target");
        boolean legacy = action != null && action.startsWith("dynamodb:")
                && serviceCatalog.matchTarget(target)
                    .filter(ServiceCatalog.TargetMatch::jsonOnly)
                    .filter(match -> "dynamodb".equals(match.descriptor().externalKey()))
                    .filter(match -> match.action().equals(action.substring("dynamodb:".length())))
                    .isPresent()
                && isLegacyDynamoDbMediaType(ctx);
        return legacy ? DynamoDbConditionKeys.legacy() : DynamoDbConditionKeys.extract(action, body, table);
    }

    /**
     * Looks up the table whose key schema names the partition key. Resolved lazily through
     * Instance so core.common keeps no hard dependency on the DynamoDB facade, and via
     * {@code findTable} rather than {@code describeTable} so the O(items) item-count refresh
     * never runs on the enforcement hot path.
     */
    private TableDefinition describeTargetTable(String tableName) {
        return describeTable(tableName, RegionResolver.regionOrDefault(requestContext.getRegion(), config.defaultRegion()));
    }

    /** The table of {@code tableName} in {@code region} of the request's account; null for none. */
    private TableDefinition describeTable(String tableName, String region) {
        if (tableName == null || !dynamoDbFacade.isResolvable()) {
            return null;
        }
        DynamoDbFacade dynamoDb = dynamoDbFacade.get();
        return dynamoDb.tables().findTable(dynamoDb.scope(region), tableName).orElse(null);
    }

    /**
     * The table of {@code tableName} in {@code region} of {@code accountId}, which a request sent on a caller's behalf
     * names, whatever account the thread runs as; null for none.
     */
    private TableDefinition describeTable(String tableName, String region, String accountId) {
        if (tableName == null || !dynamoDbFacade.isResolvable()) {
            return null;
        }
        return dynamoDbFacade.get().tables().findTable(new Scope(accountId, region), tableName).orElse(null);
    }
}
