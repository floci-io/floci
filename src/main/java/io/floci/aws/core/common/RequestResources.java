package io.floci.aws.core.common;

import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.services.iam.IamActionRegistry;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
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
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The resources a request names, as ARNs, for the namespaces {@link RequestResourceMembers} reads: those whose
 * ARNs {@code ResourceArnBuilder} does not build itself, which are otherwise checked on {@code *}, so a grant
 * scoped to a resource is refused and a deny scoped to one never applies.
 *
 * <p>A request names a resource by a member holding its ARN, which counts when it matches the ARN format of a
 * resource type the action acts on, or by members filling the variables of a type's format, the others open as
 * {@code *} (a resource a request creates has the id its service mints). A type whose service follows the name a
 * request gives with an id it mints ({@code connection/<name>/<id>}) is the resource its service stores under that
 * name, or else has that id open, and so is a type whose ARN is all an id its service mints, which a request names
 * by members its ARN does not hold (a scalable target, {@code scalable-target/<id>}, by its service namespace,
 * resource id and scalable dimension), under those members' values. An ARN with a qualifier its service drops
 * to check it is checked without one (a state machine's version or alias, on the state machine). An ARN naming
 * another account or Region than the request's is checked as given and as each resource of that name a handler may
 * act on instead, in the ARN's account or the caller's and in the ARN's Region or the request's, and the request is
 * refused if any is denied, as handlers mix them (ECR's tag handlers keep the ARN's account in the request's
 * Region); one of a resource AWS owns, whose account is {@code aws}, is checked in that account alone, and so is one
 * its service says it acts on in the account the ARN names (an OAM sink a link is made to). A request leaving out a
 * member naming a resource its service then uses one of its own for is checked on the one the service finds
 * (Resource Explorer's default view).
 */
public final class RequestResources {

    /**
     * The namespaces whose Query handler reads every list it serves through {@link AwsQueryLists}, past a gap, where
     * another's loops from 1 to the first number it is not given: CloudWatchMetricsQueryHandler's, and those of both
     * Elastic Load Balancing APIs, ElbClassicQueryHandler and ElbV2QueryHandler.
     */
    private static final Set<String> READ_PAST_A_GAP = Set.of("cloudwatch:", "elasticloadbalancing:");

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(\\w+)}");
    /** The variables an ARN format takes from where the resource is, not from what the request names. */
    private static final Set<String> PLACED = Set.of("Partition", "Region", "Account");
    private static final Pattern ACCOUNT_ID = Pattern.compile("\\d{12}");
    private static final Pattern REGION_NAME = Pattern.compile("[a-z0-9-]+");
    /** The values of a boolean member, which a handler reads letter case aside ({@code Boolean.parseBoolean}). */
    private static final Set<String> FLAG_VALUES = Set.of("true", "false");
    /** A catalog ID: the account it may lead with, then a colon and the path of nested catalogs after it. */
    private static final Pattern CATALOG_ACCOUNT = Pattern.compile("(\\d{12})(?::(.*))?", Pattern.DOTALL);
    /** An ARN without its leading {@code arn:<partition>:<service>:}, its Region optional: {@code 123456789012:function:f}. */
    private static final Pattern PARTIAL_ARN = Pattern.compile("(?:([a-z]{2}(?:-[a-z0-9]+)+-\\d+):)?(\\d{12}):(.+)");
    private static final String WITHOUT_LEADING_SLASH = "WithoutLeadingSlash";
    /** A variable whose value the format holds URL-encoded: API Gateway's {@code /tags/${UrlEncodedResourceARN}}. */
    private static final String URL_ENCODED = "UrlEncoded";
    /** The prefix of a variable whose value its service writes into its ARNs encoded ({@link StoredResourceArns#encoded}). */
    private static final String ENCODED = "Encoded";

    /** Values for a type's variables, and the ARN whose account and Region the resource they name is in, if any. */
    private record Filling(Map<String, String> variables, AwsArnUtils.Arn from) {

        Filling with(String variable, String value, AwsArnUtils.Arn arn) {
            Map<String, String> more = new HashMap<>(variables);
            more.put(variable, value);
            return new Filling(more, from == null ? arn : from);
        }
    }

    private RequestResources() {
    }

    /**
     * Whether the generated table owns this operation. An operation naming what it acts on in a body the reader does
     * not read ({@code unread}: S3's DeleteObjects, its keys in an XML body) is not read, as checked on the rest of its
     * request it would be checked on none of what it names.
     */
    public static boolean reads(String operation) {
        return readable(RequestResourceMembers.table(), operation);
    }

    /**
     * Whether the table checks the operation as actions its request's parts each take ({@link #targets}) instead of
     * its own action.
     */
    public static boolean checkedByParts(String operation) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        return readable(table, operation) && table.checkedAs().containsKey(operation);
    }

    /**
     * The actions an operation checked by parts is checked as on the same resources as {@code action}, the one it is
     * checked as otherwise, that one first: what a request naming none of what any of its actions is checked on is
     * checked as on {@code *}, as an operation checked as its own action alone is. Secrets Manager's
     * ValidateResourcePolicy needs secretsmanager:PutResourcePolicy where it needs its own action, as its required
     * permissions say, so on {@code *} too where it names no secret. {@code action} alone for an operation the table
     * does not check by parts, or does not check as {@code action} on anything.
     */
    public static List<String> checkedWith(String operation, String action) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Map<String, List<RequestResourceMembers.Resource>> actions = !readable(table, operation) ? null
                : table.checkedAs().get(operation);
        List<RequestResourceMembers.Resource> own = actions == null ? null : actions.get(action);
        if (own == null || own.isEmpty()) {
            return List.of(action);
        }
        List<String> found = new ArrayList<>(List.of(action));
        actions.forEach((other, resources) -> {
            if (!other.equals(action) && resources.equals(own)) {
                found.add(other);
            }
        });
        return List.copyOf(found);
    }

    /**
     * The EC2 Query wire name the generated table gives a top-level member of an EC2 operation's request, from botocore:
     * {@code LaunchTemplateConfigs} for CreateFleet's {@code LaunchTemplateConfigs}, {@code LaunchTemplateConfig} for
     * ModifyFleet's. A handler reading the member under it reads what the authorization reads; empty where the table
     * reads nothing of the member.
     */
    public static Optional<String> ec2WireName(String operation, String member) {
        Map<RequestResourceMembers.Member, String> members =
                RequestResourceMembers.table().ec2Query().getOrDefault(operation, Map.of());
        return members.entrySet().stream()
                .filter(entry -> entry.getKey().name().equals(member))
                .map(entry -> entry.getValue().split("\\.", 2)[0])
                .findFirst();
    }

    /** Whether {@code table} reads the operation's requests: it has an entry for it, and not an unread one. */
    static boolean readable(RequestResourceMembers.Table table, String operation) {
        return operation != null && table.operations().containsKey(operation) && !table.unread().contains(operation);
    }

    /** Whether the table reads this namespace whole, every operation's resources from its request as modeled. */
    public static boolean readsNamespace(String namespace) {
        return namespace != null && RequestResourceMembers.table().namespaces().contains(namespace);
    }

    /**
     * Whether {@code arn} is one an ARN format of the Service Reference describes
     * ({@code arn:${Partition}:firehose:${Region}:${Account}:deliverystream/${DeliveryStreamName}}), its partition one
     * nonempty field, its Region and account each one field, and every other variable a nonempty value.
     */
    public static boolean describes(String format, String arn) {
        return arn != null && RequestResourceMembers.pattern(format).matcher(arn).matches();
    }

    /**
     * Whether {@code arn} is the ARN of a resource {@code arnFormats}, ARN formats of {@code namespace}, are of: one of
     * them describes it, and no format the table gives as lying within that one ({@code narrowerFormats}) does. S3's
     * bucket format describes the ARN of an object, which is the object's.
     */
    public static boolean describesOwn(String namespace, Collection<String> arnFormats, String arn) {
        if (arnFormats.stream().noneMatch(format -> describes(format, arn))) {
            return false;
        }
        Map<String, RequestResourceMembers.ArnFormat> formats = RequestResourceMembers.table().formats()
                .getOrDefault(namespace, Map.of());
        List<String> types = formats.entrySet().stream()
                .filter(type -> arnFormats.contains(type.getValue().format())).map(Map.Entry::getKey).toList();
        return !narrowerFormat(arn, types, formats);
    }

    /**
     * The ARN formats AWS publishes for the resource types an operation acts on, as
     * {@code <namespace>:<Operation>}, with the variables the published formats carry
     * ({@code arn:${Partition}:ssm:${Region}:${Account}:parameter/${FullName}}), each once and in the order the
     * table lists the types: empty for an operation the table does not read, and for one AWS publishes no resource
     * type for. A type the table reads without a format of its own is left out, there being no format to name.
     *
     * <p>The name is read whatever case it is written in, an action naming an operation being case-insensitive
     * where a dispatched request names its own operation exactly, which is what {@link #reads} answers for.
     */
    public static List<String> arnFormatsOf(String operation) {
        String named = operationNamed(operation);
        if (named == null) {
            return List.of();
        }
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Map<String, RequestResourceMembers.ArnFormat> formats = formats(table, named);
        List<String> published = new ArrayList<>();
        for (String type : table.types().getOrDefault(named, List.of())) {
            RequestResourceMembers.ArnFormat format = formats.get(type);
            if (format != null && !published.contains(format.format())) {
                published.add(format.format());
            }
        }
        return List.copyOf(published);
    }

    /** The table's own spelling of an operation named in any case, or null for one it does not read. */
    private static String operationNamed(String operation) {
        if (operation == null) {
            return null;
        }
        if (reads(operation)) {
            return operation;
        }
        return OperationNames.INDEX.get(operation.toLowerCase(Locale.ROOT));
    }

    /** Every operation the table reads, under its own name lowercased, built once on first use. */
    private static final class OperationNames {

        private static final Map<String, String> INDEX = index();

        private static Map<String, String> index() {
            Map<String, String> index = new HashMap<>();
            for (String operation : RequestResourceMembers.table().operations().keySet()) {
                index.putIfAbsent(operation.toLowerCase(Locale.ROOT), operation);
            }
            return Map.copyOf(index);
        }

        private OperationNames() {
        }
    }

    /**
     * The ARNs of the resources a request names, in the request's partition, Region and account: empty when the
     * table does not read the operation or its request names none, so it is checked on {@code *}. The operation,
     * as {@code <namespace>:<Operation>}, is the one the request is dispatched as, never read from the request
     * again, whose {@code X-Amz-Target} or {@code Action} may name another.
     */
    public static List<String> of(String operation, ContainerRequestContext ctx, String partition, String region,
                                  String accountId) {
        return of(operation, ctx, partition, region, accountId, null);
    }

    /**
     * As {@link #of(String, ContainerRequestContext, String, String, String)}, a resource of a type whose service
     * mints an id after its name, or as all of its ARN, being the one {@code stored} finds for the caller under the
     * name or the members the request gives, or else its ARN with that id open, as it is with no {@code stored}; and
     * those a request names through another of its service's own, the ones {@code stored} gives, or none.
     */
    public static List<String> of(String operation, ContainerRequestContext ctx, String partition, String region,
                                  String accountId, StoredResourceArns stored) {
        return of(operation, ctx, partition, region, accountId, stored, Map.of());
    }

    /**
     * As {@link #of(String, ContainerRequestContext, String, String, String, StoredResourceArns)}, a member the table
     * locates in a REST request's path read from {@code labels}, the value the request's path gives each label of the
     * route it was routed by, and one it locates in its query from the request's query parameters.
     */
    public static List<String> of(String operation, ContainerRequestContext ctx, String partition, String region,
                                  String accountId, StoredResourceArns stored, Map<String, String> labels) {
        return of(operation, ctx, () -> PassedRoles.jsonBody(ctx), partition, region, accountId, stored, labels);
    }

    /**
     * Each entry of a request whose entries AWS authorizes one by one ({@link RequestConditionKeys#entryList}:
     * PutEvents' {@code Entries}) as a request of its own ({@link RequestConditionKeys#entryRequests}), whose resources
     * ({@link #of(String, ContainerRequestContext, JsonNode, String, String, String, StoredResourceArns, Map)}) are the
     * ones that entry is checked on. Null for an action of no such list, and for a request whose body gives no list of
     * entries.
     */
    public static List<ObjectNode> entryRequests(String operation, String action, ContainerRequestContext ctx) {
        return RequestConditionKeys.entryRequests(RequestConditionKeys.entry(action, operation),
                () -> PassedRoles.jsonBody(ctx));
    }

    /**
     * As {@link #of(String, ContainerRequestContext, String, String, String, StoredResourceArns, Map)}, the request's
     * JSON body being {@code sentBody}.
     */
    public static List<String> of(String operation, ContainerRequestContext ctx, JsonNode sentBody, String partition,
                                  String region, String accountId, StoredResourceArns stored,
                                  Map<String, String> labels) {
        return of(operation, ctx, () -> sentBody, partition, region, accountId, stored, labels);
    }

    /** The resources of the request, whose JSON body {@code sentBody} reads only where it sends no form. */
    private static List<String> of(String operation, ContainerRequestContext ctx, Supplier<JsonNode> sentBody,
                                   String partition, String region, String accountId, StoredResourceArns stored,
                                   Map<String, String> labels) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        RequestResourceMembers.Targets targets = operation == null ? null : table.targets().get(operation);
        if (targets == null) {
            return rows(table, operation, ctx, sentBody, partition, region, accountId, stored, labels);
        }
        // An operation read through its targets acts on each of them, then on what its own rows give (what it makes).
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        return withRows(targetArns(targets, formats(table, operation), form,
                form.isEmpty() ? sentBody.get() : null, partition, region, accountId),
                rows(table, operation, ctx, sentBody, partition, region, accountId, stored, labels));
    }

    /** The targets of an operation read through them, followed by the resources its own rows give. */
    private static List<String> withRows(List<String> targets, List<String> rows) {
        if (rows.isEmpty()) {
            return targets;
        }
        List<String> all = new ArrayList<>(targets);
        all.addAll(rows);
        return List.copyOf(all);
    }

    /** The resources the operation's rows of the table give, as {@link #of} reads them. */
    private static List<String> rows(RequestResourceMembers.Table table, String operation, ContainerRequestContext ctx,
                                     Supplier<JsonNode> sentBody, String partition, String region,
                                     String accountId, StoredResourceArns stored, Map<String, String> labels) {
        // An operation the table does not read, an unread one among them, names nothing from it.
        List<RequestResourceMembers.Resource> resources = !readable(table, operation) ? null
                : served(operation, table.operations().get(operation), ctx);
        if (resources == null) {
            return List.of();
        }
        Map<String, String> sent = IamConditionContextResolver.formParameters(ctx);
        JsonNode body = sent.isEmpty() ? located(table, operation, sentBody.get(), ctx, labels) : null;
        Map<String, String> form = queryForm(table, operation, sent, ctx, labels);
        if (resources.isEmpty()) {
            return List.of();
        }
        List<String> named = withKeyed(named(operation, resources, formats(table, operation), form, body, partition,
                region, accountId, stored, signer(resources, ctx, stored)), keyed(table, operation,
                apiReads(table, operation, requestApi(operation, ctx)), form, body, new SentRequest(body, sent),
                partition, region, accountId, stored));
        Set<String> taken = inheritance(table, operation, resources, sent, form, body, partition, region, accountId,
                stored).map(Inheritance::taken).orElse(Set.of());
        List<String> used = used(operation, resources, formats(table, operation), sent, form, body, partition, region,
                accountId, stored);
        List<Routed> routed = routed(table, operation, resources, form, body, region, stored);
        if (taken.isEmpty() && used.isEmpty() && routed.isEmpty()) {
            return named;
        }
        Set<String> all = new LinkedHashSet<>(named);
        all.addAll(taken);
        all.addAll(used);
        routed.stream().filter(reached -> reached.action() == null).forEach(reached -> all.add(reached.resource()));
        return List.copyOf(all);
    }

    /**
     * A resource a request is checked on through a thing it names (the table's {@code routes}: a foundation model an
     * inference profile routes to), with the keys its check carries: each key of the route valued at the thing's ARN,
     * and the route's Region key at the resource's Region, or at the value the route gives for a resource of none.
     * One the route checks as an action of its own names it in {@code action} and is no resource of the operation's
     * own check ({@link #of}): the account's default project a request naming some models' profiles also needs
     * {@code bedrock:InvokeModel} on; null for the others.
     */
    public record Routed(String resource, Map<String, List<String>> keys, String action) {
    }

    /**
     * As {@link #of(String, ContainerRequestContext, String, String, String, StoredResourceArns, Map)} reads the
     * request, the resources it is checked on through the things it names that the table routes from, each with the
     * keys its check carries; none for an operation the table routes nothing of, or without {@code stored}.
     */
    public static List<Routed> routed(String operation, ContainerRequestContext ctx, String partition, String region,
                                      String accountId, StoredResourceArns stored, Map<String, String> labels) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        if (operation == null || !table.routes().containsKey(operation) || !readable(table, operation)) {
            return List.of();
        }
        List<RequestResourceMembers.Resource> resources = served(operation, table.operations().get(operation), ctx);
        if (resources == null || resources.isEmpty()) {
            return List.of();
        }
        Map<String, String> sent = IamConditionContextResolver.formParameters(ctx);
        JsonNode body = sent.isEmpty() ? located(table, operation, PassedRoles.jsonBody(ctx), ctx, labels) : null;
        return routed(table, operation, resources, queryForm(table, operation, sent, ctx, labels), body, region,
                stored);
    }

    /**
     * The resources each route of the operation reaches from each thing of the type it routes from that the request
     * names in the member the routes name ({@link #through}): those the thing's record lists in the route's member, as
     * {@code stored} gives them, or those its ARN fills; each of the route's type, checked once, with the keys of the
     * first route reaching it. A thing of another Region than the request's reaches nothing: a route starts in the
     * Region the request is made in, and the service resolves what a request names there alone.
     */
    private static List<Routed> routed(RequestResourceMembers.Table table, String operation,
                                       List<RequestResourceMembers.Resource> resources, Map<String, String> form,
                                       JsonNode body, String region, StoredResourceArns stored) {
        RequestResourceMembers.Routes routes = table.routes().get(operation);
        if (routes == null || stored == null) {
            return List.of();
        }
        Map<String, RequestResourceMembers.ArnFormat> formats = formats(table, operation);
        Set<String> things = new LinkedHashSet<>();
        for (RequestResourceMembers.Resource resource : resources) {
            if (resource.through() != null && resource.through().path().equals(routes.through())) {
                through(things, resource, formats, form, body, region, stored);
            }
        }
        Map<String, Routed> found = new LinkedHashMap<>();
        for (String thing : things) {
            routes.types().forEach((type, fromType) -> {
                if (!formats.get(type).pattern().matcher(thing).matches()
                        || !AwsArnUtils.parse(thing).region().equals(region)) {
                    return;
                }
                for (RequestResourceMembers.Route route : fromType) {
                    List<String> reached = route.listed() == null ? route.filledFrom(thing)
                            : stored.recordedValues(thing, List.of(route.listed()))
                                    .getOrDefault(route.listed(), List.of());
                    reached.stream()
                            .filter(arn -> formats.get(route.type()).pattern().matcher(arn).matches())
                            .forEach(arn -> found.putIfAbsent(arn,
                                    new Routed(arn, routedKeys(route, thing, arn), route.action())));
                }
            });
        }
        return List.copyOf(found.values());
    }

    /** The keys the check of {@code arn}, reached from {@code thing} by {@code route}, carries. */
    private static Map<String, List<String>> routedKeys(RequestResourceMembers.Route route, String thing, String arn) {
        Map<String, List<String>> keys = new LinkedHashMap<>();
        route.keys().forEach(key -> keys.put(key, List.of(thing)));
        String reachedRegion = AwsArnUtils.parse(arn).region();
        if (route.regionKey() != null && !reachedRegion.isEmpty()) {
            keys.put(route.regionKey(), List.of(reachedRegion));
        } else if (route.regionKey() != null && route.regionless() != null) {
            keys.put(route.regionKey(), List.of(route.regionless()));
        }
        return Map.copyOf(keys);
    }

    /**
     * The ARNs of the resources of each type the table reads as its service uses it ({@code used}) that the service
     * gives for the request, whose own parameters are {@code sent}, as it applies it (the security group a launch
     * naming none gets, the network interface and volume it makes), each in its type's ARN format from the table: the
     * format's one variable beside the partition, Region and account holds the id the service gives, and is open for
     * a resource the operation makes, as is each variable of a format naming more than one.
     */
    private static List<String> used(String operation, List<RequestResourceMembers.Resource> resources,
                                     Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> sent,
                                     Map<String, String> form, JsonNode body, String partition, String region,
                                     String accountId, StoredResourceArns stored) {
        if (stored == null || resources.stream().noneMatch(RequestResourceMembers.Resource::used)) {
            return List.of();
        }
        PlannedResources.Plan plan = planned(stored, operation, sent, region);
        String namespace = namespaceOf(operation);
        return used(resources, formats, form, body, partition, region, accountId,
                type -> usedOf(namespace, type, madeRecords(operation, type, plan), plan.used()));
    }

    /**
     * Whether {@code action} is the one call AWS's emulator says a Cloud Control create handler makes, which makes the
     * resource its request names ({@code createCalls}): {@code s3:CreateBucket}, for a bucket.
     */
    public static boolean createCall(String action) {
        return action != null && RequestResourceMembers.table().createCalls().contains(action);
    }

    /**
     * What the handler of {@code stored}'s service says a request of the operation whose own parameters are
     * {@code request} makes and uses ({@link StoredResourceArns#planned}), for an operation whose request botocore
     * gives a {@code DryRun} ({@code dryRuns}), which the handler serves storing nothing; nothing for any other
     * operation, whose request it would serve whole.
     */
    public static PlannedResources.Plan planned(StoredResourceArns stored, String operation,
                                                Map<String, String> request, String region) {
        return stored == null || operation == null
                || !RequestResourceMembers.table().dryRuns().contains(operation) ? PlannedResources.Plan.NONE
                : stored.planned(operation, request, region);
    }

    /**
     * The accounts of the resources a JSON request body names that the table reads in the account their ARN names
     * ({@code inItsAccount}), the caller's for one the request names by name: the accounts the operation acts in, a
     * resource policy granting another account the operation on its resource. A resource named through a member is the
     * one {@code stored} resolves it to, and one of a part of a request checked by its parts (a transaction's items) is
     * read as {@link #targetsOfBody} reads it. Empty for an operation reading none so.
     */
    public static Set<String> inItsAccounts(String operation, JsonNode body, String partition, String region,
                                            String accountId, StoredResourceArns stored) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        List<RequestResourceMembers.Resource> resources = !readable(table, operation) ? null
                : table.operations().get(operation);
        if (resources == null || body == null) {
            return Set.of();
        }
        List<RequestResourceMembers.Resource> inItsAccount = resources.stream()
                .filter(RequestResourceMembers.Resource::inItsAccount).toList();
        Map<String, List<RequestResourceMembers.Resource>> parts = new LinkedHashMap<>();
        table.checkedAs().getOrDefault(operation, Map.of()).forEach((action, checked) -> {
            List<RequestResourceMembers.Resource> kept = checked.stream()
                    .filter(RequestResourceMembers.Resource::inItsAccount).toList();
            if (!kept.isEmpty()) {
                parts.put(action, kept);
            }
        });
        if (inItsAccount.isEmpty() && parts.isEmpty()) {
            return Set.of();
        }
        Map<String, RequestResourceMembers.ArnFormat> formats = formats(table, operation);
        List<String> arns = new ArrayList<>(inItsAccount.isEmpty() ? List.of() : named(operation, inItsAccount,
                formats, Map.of(), body, partition, region, accountId, stored));
        targets(operation, parts, formats, Map.of(), body, partition, region, accountId, stored)
                .forEach(target -> arns.addAll(target.resources()));
        Set<String> accounts = new LinkedHashSet<>();
        for (String arn : arns) {
            accounts.add(AwsArnUtils.isArn(arn) ? AwsArnUtils.parse(arn).accountId() : accountId);
        }
        return Set.copyOf(accounts);
    }

    /**
     * The one account other than the caller's that {@link #inItsAccounts} gives a request: the account the operation
     * acts in, the service's documentation saying a resource policy grants another account the operation on its resource
     * named by ARN. Null where the request names the caller's alone, those of two accounts, or an account that is none.
     * {@code stored} resolves a resource named through a member, a stream through its {@code ShardIterator}.
     */
    public static String otherAccountActedIn(RegionResolver regionResolver, String operation, JsonNode body,
                                             String region, StoredResourceArns stored) {
        String caller = regionResolver.getAccountId();
        Set<String> accounts = inItsAccounts(operation, body, regionResolver.partitionForRegion(region), region, caller,
                stored);
        if (accounts.size() != 1) {
            return null;
        }
        String account = accounts.iterator().next();
        return account.equals(caller) || !AccountResolver.isAccountId(account) ? null : account;
    }

    /**
     * Of what {@code plan} says a request of the operation makes ({@link StoredResourceArns#planned}), the records of
     * the operation's namespace's {@code type} its own check reads, each as the service will hold it: every one where
     * the table says the operation makes the type ({@code made}); where it only uses it ({@code used}), every one, or,
     * for an operation whose launches the table checks as another action ({@code inheritedAs}), whose checks read the
     * rest, those the request's own parameters define (the volumes a fleet's overrides define). None for a type the
     * operation neither makes nor uses. A record is of the type whose botocore shape its class is named as
     * ({@code recordShapes}).
     */
    public static List<Object> madeRecords(String operation, String type, PlannedResources.Plan plan) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        List<RequestResourceMembers.Resource> rows = table.operations().getOrDefault(operation, List.of());
        boolean makes = rows.stream().anyMatch(row -> row.made() && row.types().contains(type));
        boolean uses = rows.stream().anyMatch(row -> row.used() && row.types().contains(type));
        if (!makes && !uses) {
            return List.of();
        }
        boolean defined = !makes && table.inheritedAs().containsKey(operation);
        String namespace = namespaceOf(operation);
        return plan.made().stream().filter(made -> (!defined || made.defined())
                && isRecordOf(namespace, type, made.record())).map(PlannedResources.Made::record).toList();
    }

    /**
     * The resources of the namespace's {@code type} a request uses beside those it names: one it makes, as
     * {@link Used#MADE}, where it makes any ({@code made}), and each of {@code used}, the records it holds that its
     * handler says the request uses, of the type, by the id its record holds ({@code recordShapes}).
     */
    private static List<Used> usedOf(String namespace, String type, List<Object> made, List<Object> used) {
        List<Used> found = new ArrayList<>();
        if (!made.isEmpty()) {
            found.add(Used.MADE);
        }
        used.stream().filter(record -> isRecordOf(namespace, type, record))
                .map(record -> recordId(namespace, type, record)).flatMap(Optional::stream).distinct()
                .map(Used::new).forEach(found::add);
        return found;
    }

    /** Whether {@code record} is one of the namespace's {@code type}: its class named as the type's botocore shape. */
    private static boolean isRecordOf(String namespace, String type, Object record) {
        RequestResourceMembers.RecordShape shape = RequestResourceMembers.table().recordShapes()
                .getOrDefault(namespace, Map.of()).get(type);
        return shape != null && record != null && shape.shape().equals(record.getClass().getSimpleName());
    }

    /** The id {@code record} of the namespace's {@code type} holds, in the member the table gives the type. */
    private static Optional<String> recordId(String namespace, String type, Object record) {
        RequestResourceMembers.RecordShape shape = RequestResourceMembers.table().recordShapes()
                .getOrDefault(namespace, Map.of()).get(type);
        return shape == null ? Optional.empty() : RecordMembers.values(record, List.of(shape.id()))
                .getOrDefault(shape.id(), List.of()).stream().filter(id -> !id.isEmpty()).findFirst();
    }

    /** The namespace of {@code operation}, the part of it before its colon. */
    private static String namespaceOf(String operation) {
        return operation.substring(0, operation.indexOf(':'));
    }

    /** A resource a request uses: the id its type's ARN format names it by, null for one the request makes. */
    private record Used(String id) {

        /** A resource the request makes, which has no id until it is made. */
        private static final Used MADE = new Used(null);
    }

    /**
     * As {@link #used(String, List, Map, Map, Map, JsonNode, String, String, String, StoredResourceArns)} renders
     * them, the ARNs of the resources of each type its rows read as used that {@code uses} gives for the type.
     */
    private static List<String> used(List<RequestResourceMembers.Resource> resources,
                                     Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form,
                                     JsonNode body, String partition, String region, String accountId,
                                     Function<String, List<Used>> uses) {
        Set<String> used = new LinkedHashSet<>();
        for (RequestResourceMembers.Resource resource : resources) {
            RequestResourceMembers.ArnFormat format = formats.get(resource.types().getFirst());
            if (!resource.used() || format == null || !applies(resource, form, body, formats)) {
                continue;
            }
            Set<String> variables = new LinkedHashSet<>();
            Matcher variable = VARIABLE.matcher(format.format());
            while (variable.find()) {
                variables.add(variable.group(1));
            }
            variables.removeAll(Set.of("Partition", "Region", "Account"));
            for (Used each : uses.apply(resource.types().getFirst())) {
                Map<String, String> filling = each.id() == null || variables.size() != 1 ? Map.of()
                        : Map.of(variables.iterator().next(), each.id());
                used.add(render(format.format(), filling, partition, region, accountId));
            }
        }
        return List.copyOf(used);
    }

    /**
     * What a request taking the parameters of a thing it names reads from that thing (the table's {@code inherits}:
     * RunInstances' {@code LaunchTemplate}): the thing's ARN as the request names it, null where no resource reads it;
     * the resources the request names itself, the thing and those it makes aside; and those it takes from the thing,
     * read from the parameters {@code stored} gives for the thing where the request gives none of its own (a launch
     * template's subnet, for a launch naming no network interface).
     */
    public record Inheritance(String thing, Set<String> given, Set<String> taken) {
    }

    /**
     * Whether a request of the operation may take the parameters of a thing it names (the table's {@code inherits}).
     */
    public static boolean takesParameters(String operation) {
        return operation != null && RequestResourceMembers.table().inherits().containsKey(operation);
    }

    /**
     * Whether a request of the operation may be checked on resources it reaches through a thing it names (the table's
     * {@code routes}: Converse's inference profile, routing to foundation models).
     */
    public static boolean routes(String operation) {
        return operation != null && RequestResourceMembers.table().routes().containsKey(operation);
    }

    /**
     * As {@link #of(String, ContainerRequestContext, String, String, String, StoredResourceArns)} reads the request,
     * what it reads from the thing whose parameters it takes; empty for an operation taking none's, or a request
     * naming no such thing.
     */
    public static Optional<Inheritance> inheritance(String operation, ContainerRequestContext ctx, String partition,
                                                    String region, String accountId, StoredResourceArns stored) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        if (operation == null || !table.inherits().containsKey(operation) || !readable(table, operation)) {
            return Optional.empty();
        }
        List<RequestResourceMembers.Resource> resources = served(operation, table.operations().get(operation), ctx);
        if (resources == null || resources.isEmpty()) {
            return Optional.empty();
        }
        Map<String, String> sent = IamConditionContextResolver.formParameters(ctx);
        JsonNode body = sent.isEmpty() ? located(table, operation, PassedRoles.jsonBody(ctx), ctx, Map.of()) : null;
        return inheritance(table, operation, resources, sent, queryForm(table, operation, sent, ctx, Map.of()), body,
                partition, region, accountId, stored);
    }

    private static Optional<Inheritance> inheritance(RequestResourceMembers.Table table, String operation,
                                                     List<RequestResourceMembers.Resource> resources,
                                                     Map<String, String> sent, Map<String, String> form,
                                                     JsonNode body, String partition, String region, String accountId,
                                                     StoredResourceArns stored) {
        RequestResourceMembers.Inherits inherits = operation == null ? null : table.inherits().get(operation);
        if (inherits == null || stored == null) {
            return Optional.empty();
        }
        Map<String, String> names = new HashMap<>();
        for (RequestResourceMembers.Member name : inherits.names()) {
            List<String> given = values(form, body, name);
            if (!given.isEmpty() && !given.getFirst().isBlank()) {
                names.put(name.field() == null ? name.name() : name.field().name(), given.getFirst());
            }
        }
        if (names.isEmpty()) {
            return Optional.empty();
        }
        Map<String, RequestResourceMembers.ArnFormat> formats = formats(table, operation);
        List<RequestResourceMembers.Resource> things = resources.stream()
                .filter(resource -> resource.types().equals(List.of(inherits.type()))).toList();
        String thing = named(operation, things, formats, form, body, partition, region, accountId, stored).stream()
                .findFirst().orElse(null);
        Set<String> given = new LinkedHashSet<>(named(operation, resources.stream()
                .filter(resource -> !resource.made() && !things.contains(resource)).toList(), formats, form, body,
                partition, region, accountId, stored));
        List<RequestResourceMembers.Resource> inheritable = resources.stream()
                .filter(resource -> inheritable(resource, inherits)).toList();
        Set<String> taken = new LinkedHashSet<>();
        if (!inheritable.isEmpty()) {
            stored.parameters(inherits.type(), names, sent, region).ifPresent(parameters -> taken.addAll(
                    taken(operation, inheritable, formats, parameters, partition, region, accountId, stored)));
        }
        return Optional.of(new Inheritance(thing, Set.copyOf(given), Set.copyOf(taken)));
    }

    /**
     * The ARNs of the resources {@code inheritable}, the resources of the operation a thing whose parameters its
     * request takes may give it, read from {@code parameters}, what the request takes from the thing, as
     * {@link StoredResourceArns#parameters} gives them.
     */
    private static List<String> taken(String operation, List<RequestResourceMembers.Resource> inheritable,
                                      Map<String, RequestResourceMembers.ArnFormat> formats, JsonNode parameters,
                                      String partition, String region, String accountId, StoredResourceArns stored) {
        Set<String> read = new HashSet<>();
        inheritable.forEach(resource -> {
            resource.fill().values().forEach(member -> addNames(read, member));
            if (resource.arn() != null) {
                addNames(read, resource.arn());
            }
        });
        return named(operation, inheritable, formats, Map.of(), namedAs(parameters, read), partition, region,
                accountId, stored);
    }

    /**
     * A launch a request makes from a thing it names, whose resources the table checks as another action
     * ({@code inheritedAs}): that action, and what the launch reads from the thing as a request of that action naming
     * it would: the thing's ARN, no resource of its own, and those it takes from the thing; the ARNs of the resources
     * it uses beside those, of each type of that action's rows read as used the table's entry gives ({@code used}: the
     * network interface a fleet's launch makes, the {@code default} security group it takes, the volumes its image and
     * its template give it); and the resources of each type it makes, as the service will hold them, by type
     * ({@link PlannedResources.Launch#made}).
     */
    public record Launch(String action, Inheritance inheritance, List<String> used, Map<String, List<Object>> made) {
    }

    /**
     * The launches a request of the operation makes from things it names whose resources the table checks as another
     * action ({@code inheritedAs}: CreateFleet's, the resources each config's launch template gives it, as
     * {@code ec2:RunInstances}), as {@code stored} gives them ({@link StoredResourceArns#planned}), each read through
     * that action's own resources as its request naming the thing reads them: the thing's ARN from the members naming
     * it, and the resources the thing gives from what the launch takes from it; and through that action's rows read as
     * used of the types the table's entry gives ({@code uses}), the resources the launch uses beside them, as
     * {@code stored} gives them for the launch. Empty for every other operation, and without {@code stored}.
     */
    public static List<Launch> launches(String operation, ContainerRequestContext ctx, String partition, String region,
                                        String accountId, StoredResourceArns stored) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        RequestResourceMembers.InheritedAs as = operation == null ? null : table.inheritedAs().get(operation);
        if (as == null || stored == null || !readable(table, operation)) {
            return List.of();
        }
        RequestResourceMembers.Inherits inherits = table.inherits().get(as.action());
        List<RequestResourceMembers.Resource> resources = served(as.action(), table.operations().get(as.action()),
                ctx);
        if (resources == null) {
            return List.of();
        }
        Map<String, RequestResourceMembers.ArnFormat> formats = formats(table, as.action());
        List<RequestResourceMembers.Resource> things = resources.stream()
                .filter(resource -> resource.types().equals(List.of(inherits.type()))).toList();
        List<RequestResourceMembers.Resource> inheritable = resources.stream()
                .filter(resource -> inheritable(resource, inherits)).toList();
        List<RequestResourceMembers.Resource> uses = resources.stream()
                .filter(resource -> resource.used() && as.uses().contains(resource.types().getFirst())).toList();
        String namespace = namespaceOf(as.action());
        List<Launch> launches = new ArrayList<>();
        for (PlannedResources.Launch launch : planned(stored, operation,
                IamConditionContextResolver.formParameters(ctx), region).launches()) {
            String thing = named(as.action(), things, formats, Map.of(), naming(inherits, launch.thing()), partition,
                    region, accountId, stored).stream().findFirst().orElse(null);
            Set<String> taken = new LinkedHashSet<>(taken(as.action(), inheritable, formats, launch.parameters(),
                    partition, region, accountId, stored));
            // What the request's own parameters define is the request's, checked as its own action: the launch's
            // check reads the rest.
            Map<String, List<Object>> made = new LinkedHashMap<>();
            for (String type : as.uses()) {
                List<Object> records = launch.made().stream().filter(each -> !each.defined()
                        && isRecordOf(namespace, type, each.record())).map(PlannedResources.Made::record).toList();
                if (!records.isEmpty()) {
                    made.put(type, records);
                }
            }
            List<String> used = used(uses, formats, Map.of(), naming(inherits, launch.thing()), partition, region,
                    accountId, type -> usedOf(namespace, type, made.getOrDefault(type, List.of()), launch.used()));
            launches.add(new Launch(as.action(), new Inheritance(thing, Set.of(), Collections.unmodifiableSet(taken)),
                    used, Map.copyOf(made)));
        }
        return List.copyOf(launches);
    }

    /**
     * A request body naming a thing by the members {@code inherits} names it by, each given the value {@code thing}
     * holds in the member of its own name ({@link RecordMembers#scalar}: {@code LaunchTemplate.LaunchTemplateId} from
     * {@code LaunchTemplateId}).
     */
    private static JsonNode naming(RequestResourceMembers.Inherits inherits, JsonNode thing) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        for (RequestResourceMembers.Member name : inherits.names()) {
            String value = RecordMembers.scalar(thing, name.field() == null ? name.name() : name.field().name());
            if (value == null) {
                continue;
            }
            if (name.field() == null) {
                body.put(name.name(), value);
            } else {
                ObjectNode under = body.get(name.name()) instanceof ObjectNode existing ? existing
                        : body.putObject(name.name());
                under.put(name.field().name(), value);
            }
        }
        return body;
    }

    /**
     * The keys a request using a thing whose parameters it takes ({@code inheritance}) gives {@code resource}, by the
     * table's {@code inheritedKeys} for each type of the operation's namespace whose format the ARN fits: the thing's
     * ARN, where the request names it so, and whether the resource is not one the request names itself, being the
     * thing, one the thing gives or one the request makes ("whether users are able to override resources that are
     * specified in the launch template"). None for a resource of a type given no such key.
     */
    public static Map<String, List<String>> inheritedKeys(String operation, String resource, Inheritance inheritance) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        RequestResourceMembers.Inherits inherits = operation == null ? null : table.inherits().get(operation);
        if (inherits == null) {
            return Map.of();
        }
        Set<String> types = new HashSet<>();
        formats(table, operation).forEach((type, format) -> {
            if (format.pattern().matcher(resource).matches()) {
                types.add(type);
            }
        });
        Map<String, List<String>> keys = new LinkedHashMap<>();
        inherits.keys().forEach((key, spec) -> {
            if (spec.types().stream().noneMatch(types::contains)) {
                return;
            }
            if (!spec.arn()) {
                keys.put(key, List.of(String.valueOf(!inheritance.given().contains(resource))));
            } else if (inheritance.thing() != null) {
                keys.put(key, List.of(inheritance.thing()));
            }
        });
        return keys;
    }

    /**
     * Whether a thing whose parameters the request takes may give the resource: one filled from members, or read as an
     * ARN from one, each under a top-level member named as one of the thing's parameters. Which of them the request
     * takes beside its own is the service's to answer ({@link StoredResourceArns#parameters}), as its handler applies
     * the thing's: a value a request gives blank, or a list it numbers from past 1, is not its own to EC2's.
     */
    private static boolean inheritable(RequestResourceMembers.Resource resource,
                                       RequestResourceMembers.Inherits inherits) {
        if (resource.made() || resource.fill().isEmpty() && resource.arn() == null || resource.through() != null
                || !resource.find().isEmpty() || resource.byDefault() || resource.used() || resource.statement() != null
                || resource.path() != null || resource.signer() || resource.types().equals(List.of(inherits.type()))) {
            return false;
        }
        List<RequestResourceMembers.Member> members = new ArrayList<>(resource.fill().values());
        if (resource.arn() != null) {
            members.add(resource.arn());
        }
        return members.stream().allMatch(member -> inherits.members().contains(member.name()));
    }

    private static void addNames(Set<String> names, RequestResourceMembers.Member member) {
        for (RequestResourceMembers.Member step = member; step != null; step = step.field()) {
            names.add(step.name());
        }
    }

    /**
     * {@code node} with each field named, letter case aside, as one of {@code names} named as that one, at any depth:
     * a service's record ({@code imageId}) read by the names botocore gives its members ({@code ImageId}).
     */
    private static JsonNode namedAs(JsonNode node, Set<String> names) {
        if (node.isArray()) {
            ArrayNode copy = JsonNodeFactory.instance.arrayNode();
            node.forEach(element -> copy.add(namedAs(element, names)));
            return copy;
        }
        if (!node.isObject()) {
            return node;
        }
        ObjectNode copy = JsonNodeFactory.instance.objectNode();
        node.properties().forEach(field -> copy.set(names.stream().filter(name -> name.equalsIgnoreCase(field.getKey()))
                .findFirst().orElse(field.getKey()), namedAs(field.getValue(), names)));
        return copy;
    }

    /**
     * The ARNs of {@code resource}, a resource of {@code operation}'s namespace as the table spells one, that the
     * request names, read as {@link #of(String, ContainerRequestContext, String, String, String, StoredResourceArns,
     * Map)} reads the resources it is checked on: a name {@code stored} finds the resource of is that resource's ARN,
     * a secret's with the characters Secrets Manager adds to its name.
     */
    static List<String> resourceArns(String operation, RequestResourceMembers.Resource resource,
                                     ContainerRequestContext ctx, String partition, String region, String accountId,
                                     StoredResourceArns stored, Map<String, String> labels) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Map<String, String> sent = IamConditionContextResolver.formParameters(ctx);
        JsonNode body = sent.isEmpty() ? located(table, operation, PassedRoles.jsonBody(ctx), ctx, labels) : null;
        return named(operation, List.of(resource), formats(table, operation),
                queryForm(table, operation, sent, ctx, labels), body, partition, region, accountId, stored);
    }

    /**
     * As {@link #resourceArns(String, RequestResourceMembers.Resource, ContainerRequestContext, String, String, String,
     * StoredResourceArns, Map)}, for a request whose JSON body or Query form is all it gives, made in {@code accountId}
     * by a service for its caller or by a role, with no request of that account's being served: a name is looked up in
     * that account alone ({@link #inAccount}).
     */
    static List<String> resourceArns(String operation, RequestResourceMembers.Resource resource, SentRequest request,
                                     String partition, String region, String accountId, StoredResourceArns stored) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        return named(operation, List.of(resource), formats(table, operation),
                readForm(table, operation, request.form()), request.body(), partition, region, accountId,
                stored == null ? null : inAccount(stored, accountId));
    }

    /**
     * {@code stored} as it finds a resource {@code account} holds, whichever account the request being served is in:
     * a name through {@link StoredResourceArns#findInAccount}, and nothing it would find in the served request's
     * account instead (a default, an ARN it resolves as that account's), which is not where the name is.
     */
    private static StoredResourceArns inAccount(StoredResourceArns stored, String account) {
        return new StoredResourceArns() {
            @Override
            public String namespace() {
                return stored.namespace();
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return stored.findInAccount(type, names, account, region);
            }

            @Override
            public String encoded(String variable, String value) {
                return stored.encoded(variable, value);
            }

            @Override
            public boolean reachedInItsAccount(String arn, String accountId) {
                return stored.reachedInItsAccount(arn, accountId);
            }
        };
    }

    /**
     * The members the operation's request gives that name none of the resources it is checked on: those a resource is
     * found by ({@code find}) when its {@code when} or {@code unless} rules that resource out for this request, and no
     * resource read for it is found by, as a GetTable giving a {@code tableArn} is checked on that table whatever
     * {@code namespace} and {@code name} it gives too. A value read from one of them is of nothing the request acts on.
     * The request is read as {@link #of} reads it, a member located in a route's path from {@code labels}.
     */
    public static Set<String> unselected(String operation, ContainerRequestContext ctx,
                                         Supplier<Map<String, String>> labels) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        List<RequestResourceMembers.Resource> resources = !readable(table, operation) ? null
                : served(operation, table.operations().get(operation), ctx);
        if (resources == null || resources.stream().noneMatch(resource -> !resource.find().isEmpty()
                && !(resource.when().isEmpty() && resource.unless().isEmpty()))) {
            return Set.of();
        }
        Map<String, String> sent = IamConditionContextResolver.formParameters(ctx);
        Map<String, String> routed = labels.get();
        JsonNode body = sent.isEmpty() ? located(table, operation, PassedRoles.jsonBody(ctx), ctx, routed) : null;
        Map<String, String> form = queryForm(table, operation, sent, ctx, routed);
        Map<String, RequestResourceMembers.ArnFormat> formats = formats(table, operation);
        Set<String> unselected = new HashSet<>();
        Set<String> selected = new HashSet<>();
        for (RequestResourceMembers.Resource resource : resources) {
            resource.find().forEach(member -> (applies(resource, form, body, formats) ? selected : unselected)
                    .add(member.path()));
        }
        unselected.removeAll(selected);
        return Set.copyOf(unselected);
    }

    /**
     * The ARN of the user whose access key signs the request, as {@code stored} gives it, where a resource is that user
     * ({@code signer}); null otherwise, and for a key of no user. The key is the one the request's
     * {@code Authorization} header gives, or its query's credential where the header gives none, as the enforcement
     * filter reads it.
     */
    private static String signer(List<RequestResourceMembers.Resource> resources, ContainerRequestContext ctx,
                                 StoredResourceArns stored) {
        if (stored == null || resources.stream().noneMatch(RequestResourceMembers.Resource::signer)) {
            return null;
        }
        String authorization = ctx.getHeaderString("Authorization");
        if (authorization == null || authorization.isBlank()) {
            authorization = IamEnforcementFilter.requestAuthorization(null,
                    ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters());
        }
        return SigV4CredentialScope.accessKeyId(authorization).flatMap(stored::signedBy).orElse(null);
    }

    /**
     * One check of an operation AWS authorizes by actions its request's parts each take: {@code action} on
     * {@code resources}, which {@code element} names, the part of the request they come from (a transaction's item, a
     * batch's statement), or null for the request itself.
     */
    public record Target(String action, List<String> resources, JsonNode element) {
    }

    /**
     * The checks an operation AWS authorizes by actions its request's parts each take is checked as instead of its
     * own action, as the table's {@code checkedAs} gives them, read as {@link #of} reads the rest: KMS's ReEncrypt,
     * {@code kms:ReEncryptFrom} on its source key and {@code kms:ReEncryptTo} on its destination key; each of a
     * DynamoDB transaction's items, as the action of its kind on its table, and each PartiQL statement, as the action
     * of its verb on what it names. A resource read from each element of a list is checked apart for each element, with
     * that element. An action the table gives no resource of is checked on {@code *}, and one whose resources the
     * request names none of is not checked. Empty for every other operation, which is checked as its own action on
     * what {@link #of} gives, and for one whose request names nothing of any of its actions.
     */
    public static List<Target> targets(String operation, ContainerRequestContext ctx, String partition, String region,
                                       String accountId, StoredResourceArns stored, Map<String, String> labels) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Map<String, List<RequestResourceMembers.Resource>> actions = !readable(table, operation) ? null
                : table.checkedAs().get(operation);
        if (actions == null) {
            return List.of();
        }
        Map<String, String> sent = IamConditionContextResolver.formParameters(ctx);
        JsonNode body = sent.isEmpty() ? located(table, operation, PassedRoles.jsonBody(ctx), ctx, labels) : null;
        Map<String, String> form = queryForm(table, operation, sent, ctx, labels);
        Map<String, List<RequestResourceMembers.Resource>> served = new LinkedHashMap<>();
        actions.forEach((action, resources) -> served.put(action, served(operation, resources, ctx)));
        return targets(operation, served, formats(table, operation), form, body, partition, region, accountId, stored);
    }

    /**
     * The checks a JSON request body is made of, as {@link #targets} reads the same request, for a call that is not an
     * HTTP request of its own, as a state machine's task to its integrated service.
     */
    public static List<Target> targetsOfBody(String operation, JsonNode body, String partition, String region,
                                             String accountId, StoredResourceArns stored) {
        return targetsOf(operation, SentRequest.json(body), partition, region, accountId, stored);
    }

    /**
     * As {@link #targetsOfBody}, for a JSON request or a Query request's form ({@link SentRequest}), the form read as
     * {@link #targets} reads the same request's.
     */
    public static List<Target> targetsOf(String operation, SentRequest request, String partition, String region,
                                         String accountId, StoredResourceArns stored) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Map<String, List<RequestResourceMembers.Resource>> actions = !readable(table, operation) ? null
                : table.checkedAs().get(operation);
        return actions == null ? List.of()
                : targets(operation, actions, formats(table, operation), readForm(table, operation, request.form()),
                        request.body(), partition, region, accountId, stored);
    }

    private static List<Target> targets(String operation, Map<String, List<RequestResourceMembers.Resource>> actions,
                                        Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form,
                                        JsonNode body, String partition, String region, String accountId,
                                        StoredResourceArns stored) {
        List<Target> found = new ArrayList<>();
        actions.forEach((action, resources) -> {
            if (resources.isEmpty()) {
                found.add(new Target(action, List.of("*"), null));
                return;
            }
            for (RequestResourceMembers.Resource resource : resources) {
                RequestResourceMembers.Member each = eachElementRead(resource);
                if (each == null || body == null || !body.path(each.name()).isArray()) {
                    List<String> arns = named(operation, List.of(resource), formats, form, body, partition, region,
                            accountId, stored);
                    if (!arns.isEmpty()) {
                        found.add(new Target(action, arns, null));
                    }
                    continue;
                }
                for (JsonNode element : body.path(each.name())) {
                    // The request with this element alone in its list, sharing the body's other members: nothing is
                    // copied but the body's top level.
                    ObjectNode alone = JsonNodeFactory.instance.objectNode();
                    alone.setAll((ObjectNode) body);
                    alone.putArray(each.name()).add(element);
                    List<String> arns = named(operation, List.of(resource), formats, form, alone, partition, region,
                            accountId, stored);
                    if (!arns.isEmpty()) {
                        found.add(new Target(action, arns, partOf(element, each.field())));
                    }
                }
            }
        });
        return List.copyOf(found);
    }

    /**
     * The list a resource is read from a field of each element of, its statement's or its one variable's member;
     * null for any other.
     */
    private static RequestResourceMembers.Member eachElementRead(RequestResourceMembers.Resource resource) {
        RequestResourceMembers.Member member = resource.statement() != null ? resource.statement()
                : resource.fill().size() == 1 ? resource.fill().values().iterator().next() : null;
        return member != null && member.list() && member.field() != null ? member : null;
    }

    /** The structure of an element a field path ends in: {@code Put} of {@code Put.TableName}, the element itself. */
    private static JsonNode partOf(JsonNode element, RequestResourceMembers.Member field) {
        JsonNode part = element;
        for (RequestResourceMembers.Member step = field; step.field() != null; step = step.field()) {
            part = part.path(step.name());
        }
        return part;
    }

    /**
     * The ARNs of the resources a JSON request body names, for a call that is not an HTTP request of its own, as a
     * state machine's task to its integrated service: as {@link #of} reads the same request, whatever endpoint it
     * would have reached.
     */
    public static List<String> ofBody(String operation, JsonNode body, String partition, String region,
                                      String accountId, StoredResourceArns stored) {
        return ofRequest(operation, SentRequest.json(body), partition, region, accountId, stored);
    }

    /**
     * As {@link #ofBody}, for a JSON request or a Query request's form ({@link SentRequest}), the form read as
     * {@link #of} reads the same request's: an API Gateway integration's call to SNS names its topic in
     * {@code TopicArn}. A request that names its endpoint is read as one sent there.
     */
    public static List<String> ofRequest(String operation, SentRequest request, String partition, String region,
                                         String accountId, StoredResourceArns stored) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Map<String, String> form = readForm(table, operation, request.form());
        RequestResourceMembers.Targets targets = operation == null ? null : table.targets().get(operation);
        List<RequestResourceMembers.Resource> resources = !readable(table, operation) ? null
                : servedBy(request.endpoint(), routedAt(table.operations().get(operation), null));
        List<String> rows = resources == null || resources.isEmpty() ? List.of()
                : withKeyed(named(operation, resources, formats(table, operation), form, request.body(), partition,
                        region, accountId, stored), keyed(table, operation,
                        api -> Api.sends(api, !request.form().isEmpty()), form, request.body(), request, partition,
                        region, accountId, stored));
        return targets == null ? rows : withRows(
                targetArns(targets, formats(table, operation), form, request.body(), partition, region, accountId),
                rows);
    }

    /** An action a request selects to filter a response by, with the condition keys evaluated against each item. */
    public record ResponseAction(String action, List<String> keys) {
    }

    /** By the value the request gives, the actions that may filter this operation's response. */
    public static Map<String, ResponseAction> responseActions(String operation) {
        return RequestResourceMembers.table().responseActions().getOrDefault(operation, Map.of());
    }

    static JsonNode conditionValues(String action) {
        return RequestResourceMembers.table().conditionValues().path(action);
    }

    static JsonNode conditionValueGroup(String namespace, String group) {
        return RequestResourceMembers.table().conditionValueGroups().path(namespace).path(group);
    }

    /**
     * A request an operation's service makes to another service as the caller, which the caller needs permission for
     * too: {@code action} on {@code resource}, sent from {@code endpoint}, the operation's endpoint prefix, which the
     * condition key {@code viaService} names where the action takes one (null otherwise). Not {@code held} when the
     * action's service holds no resource of that name (a deleted key), {@code resource} then being the value the
     * record holds: that service refuses the request, so the operation fails.
     */
    public record Forwarded(String action, String resource, String viaService, String endpoint, boolean held) {
    }

    /**
     * The requests the operation's service makes to another as the caller (the table's {@code forwarded}), for the
     * resources the request is checked on: for each of {@code resources} of the type whose record holds what the
     * action acts on, the resource that record's member names, as the action's service finds it in the account and
     * Region of the ARN, the caller's ({@code find}) or another's ({@code findInAccount}), or the value itself, not
     * held, when it finds none or one it does not act on for such a request ({@link StoredResourceArns#usable}: a
     * disabled key). None for a resource whose service records nothing there (a snapshot under AWS's own
     * key records no key of the account's). An AWS managed key is decided as any other, by its key policy, which lets
     * the principals of its account use it through its service. {@code held} is the operation's service, and
     * {@code services} gives the action's.
     */
    public static List<Forwarded> forwarded(String operation, List<String> resources, String accountId,
                                            StoredResourceArns held, Function<String, StoredResourceArns> services) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        List<RequestResourceMembers.Forwarded> uses = operation == null ? List.of()
                : table.forwarded().getOrDefault(operation, List.of());
        if (uses.isEmpty() || held == null) {
            return List.of();
        }
        Map<String, RequestResourceMembers.ArnFormat> formats = formats(table, operation);
        List<Forwarded> found = new ArrayList<>();
        for (RequestResourceMembers.Forwarded use : uses) {
            StoredResourceArns service = services.apply(use.action().substring(0, use.action().indexOf(':')));
            RequestResourceMembers.ArnFormat of = formats.get(use.of());
            if (service == null || of == null) {
                continue;
            }
            for (String resource : resources) {
                if (!of.pattern().matcher(resource).matches()) {
                    continue;
                }
                AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
                Optional<String> named = held.recorded(resource, use.member());
                if (named.isEmpty()) {
                    continue;
                }
                Optional<String> target = arn.accountId().equals(accountId)
                        ? service.find(use.type(), List.of(named.get()), arn.region())
                        : service.findInAccount(use.type(), List.of(named.get()), arn.accountId(), arn.region());
                if (target.isEmpty() || !service.usable(target.get())) {
                    found.add(new Forwarded(use.action(), named.get(), use.viaService(), use.endpoint(), false));
                } else {
                    found.add(new Forwarded(use.action(), target.get(), use.viaService(), use.endpoint(), true));
                }
            }
        }
        return List.copyOf(found);
    }

    /** A request a statement's run makes to another service as the caller: {@code action} on {@code resource}. */
    public record StatementRequest(String action, String resource) {
    }

    /**
     * The operation of {@code namespace} whose request carries the statements the table's {@code statements} give
     * requests of, as the table keys them: athena:StartQueryExecution, the one request of Athena botocore documents a
     * member of as "The SQL query statements to be executed."
     *
     * @throws IllegalStateException where the table keys no operation of the namespace, or several
     */
    public static String statementOperation(String namespace) {
        List<String> found = RequestResourceMembers.table().statements().keySet().stream()
                .filter(operation -> operation.startsWith(namespace + ":")).sorted().toList();
        if (found.size() != 1) {
            throw new IllegalStateException("The generated request-resources table gives statements of " + found
                    + " of " + namespace + ", not of one operation");
        }
        return found.getFirst();
    }

    /**
     * The requests the operation's service makes to another service as the caller to run {@code statement}, as the
     * table's {@code statements} give them, from the page of AWS's documentation vendored for them: each action on
     * each of its resources, in the request's partition, Region and account, a variable taking what {@code names}
     * gives the word the table fills it with ({@code database}, {@code table}) and open where it fills it with none. A
     * table without partitions makes no partition request. None for a statement the table gives no requests.
     */
    public static List<StatementRequest> statementRequests(String operation, String statement,
                                                           Map<String, String> names, boolean partitioned,
                                                           String partition, String region, String accountId) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        return rendered(table, table.statements().getOrDefault(operation, Map.of()).getOrDefault(statement, List.of())
                .stream().filter(request -> partitioned || !request.partitioned()).toList(), names, partition, region,
                accountId);
    }

    /**
     * An example the guide of {@code namespace}'s service gives of the statements the service runs against another
     * service as a role its caller names, as the table's {@code roleStatements} give it from the page vendored for
     * them: the statements as the page writes them, for the service's own parser to read, and the names the example's
     * policy fills the ARNs of its requests with ({@link #roleStatementRequests}). {@code index} is the example's place
     * among its service's.
     */
    public record RoleStatementExample(String namespace, int index, List<String> statements, Set<String> names) {
    }

    /** The examples of {@code namespace}'s service ({@link RoleStatementExample}), none for a service with none. */
    public static List<RoleStatementExample> roleStatementExamples(String namespace) {
        List<RequestResourceMembers.RoleStatement> examples = RequestResourceMembers.table().roleStatements()
                .getOrDefault(namespace, List.of());
        List<RoleStatementExample> found = new ArrayList<>();
        for (int index = 0; index < examples.size(); index++) {
            Set<String> names = new LinkedHashSet<>();
            examples.get(index).requests().forEach(request -> request.resources()
                    .forEach(resource -> names.addAll(resource.fill().values())));
            found.add(new RoleStatementExample(namespace, index, examples.get(index).statements(), Set.copyOf(names)));
        }
        return List.copyOf(found);
    }

    /**
     * The requests the policy of {@code example} allows, each action on each of its resources, in the partition,
     * Region and account given, a variable the example fills with a name taking what {@code names} gives that name,
     * and open where it gives it none.
     */
    public static List<StatementRequest> roleStatementRequests(RoleStatementExample example, Map<String, String> names,
                                                               String partition, String region, String accountId) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        return rendered(table, table.roleStatements().get(example.namespace()).get(example.index()).requests(), names,
                partition, region, accountId);
    }

    /**
     * Each action of {@code requests} on each of its resources, in the partition, Region and account given, a variable
     * taking what {@code names} gives the word the table fills it with, and open where it gives it none.
     */
    private static List<StatementRequest> rendered(RequestResourceMembers.Table table,
                                                   List<RequestResourceMembers.StatementRequest> requests,
                                                   Map<String, String> names, String partition, String region,
                                                   String accountId) {
        List<StatementRequest> rendered = new ArrayList<>();
        for (RequestResourceMembers.StatementRequest request : requests) {
            Map<String, RequestResourceMembers.ArnFormat> formats = table.formats()
                    .getOrDefault(request.action().substring(0, request.action().indexOf(':')), Map.of());
            for (RequestResourceMembers.StatementResource resource : request.resources()) {
                Map<String, String> filling = new HashMap<>();
                resource.fill().forEach((variable, word) -> {
                    if (names.get(word) != null) {
                        filling.put(variable, names.get(word));
                    }
                });
                rendered.add(new StatementRequest(request.action(),
                        render(formats.get(resource.type()).format(), filling, partition, region, accountId)));
            }
        }
        return List.copyOf(rendered);
    }

    /**
     * Whether {@code operation}'s request names its resources by the keys of a map member, each key's entry the request
     * for what the key names, as the request-resources table reads it: a DynamoDB {@code BatchGetItem}'s
     * {@code RequestItems}, keyed by table.
     */
    public static boolean namedByMapKeys(String operation) {
        return mapKeyedMember(operation).isPresent();
    }

    /**
     * The map member of {@code operation}'s request whose keys name its resources, each key's entry the request for
     * what the key names, as the request-resources table reads it: a DynamoDB {@code BatchGetItem}'s
     * {@code RequestItems}. Empty for a request naming its resources otherwise.
     */
    public static Optional<String> mapKeyedMember(String operation) {
        List<RequestResourceMembers.Resource> resources = RequestResourceMembers.table().operations().get(operation);
        return resources == null ? Optional.empty() : resources.stream()
                .flatMap(resource -> resource.fill().values().stream())
                .filter(member -> member.map() && member.field() == null)
                .map(RequestResourceMembers.Member::name)
                .findFirst();
    }

    /**
     * The one member of {@code operation}'s request every resource of it filled by name is filled from, as the
     * request-resources table reads it: a DynamoDB {@code GetItem}'s or {@code Query}'s {@code TableName}, which a
     * query's index is named with too, and {@code CreateTable}'s beside the source table its ARN names whole. Empty
     * where those share no single member of the request itself.
     */
    public static Optional<String> namingMember(String operation) {
        return sharedMember(RequestResourceMembers.table().operations().get(operation),
                member -> member.list() || member.map() || member.field() != null ? null : member.name());
    }

    /**
     * The one member of a part of {@code operation}'s request checked as {@code action} every resource it is checked on
     * by name is filled from, within the part, as the request-resources table reads it: the {@code TableName} of a
     * DynamoDB {@code TransactWriteItems} item checked as {@code dynamodb:ConditionCheckItem}. Empty where they share
     * none.
     */
    public static Optional<String> partNamingMember(String operation, String action) {
        return sharedMember(RequestResourceMembers.table().checkedAs().getOrDefault(operation, Map.of()).get(action),
                member -> {
            if (!member.list() || member.field() == null) {
                return null;
            }
            RequestResourceMembers.Member innermost = member.field();
            while (innermost.field() != null) {
                innermost = innermost.field();
            }
            return innermost.name();
        });
    }

    private static Optional<String> sharedMember(List<RequestResourceMembers.Resource> resources,
                                                 Function<RequestResourceMembers.Member, String> named) {
        if (resources == null || resources.isEmpty()) {
            return Optional.empty();
        }
        Set<String> shared = null;
        for (RequestResourceMembers.Resource resource : resources) {
            if (resource.fill().isEmpty()) {
                continue;
            }
            Set<String> names = new HashSet<>();
            resource.fill().values().stream().map(named).filter(Objects::nonNull).forEach(names::add);
            if (shared == null) {
                shared = names;
            } else {
                shared.retainAll(names);
            }
        }
        return shared != null && shared.size() == 1 ? Optional.of(shared.iterator().next()) : Optional.empty();
    }

    /**
     * Whether {@code arn} is the ARN of a resource of {@code type} of {@code namespace}, by its ARN format, as the
     * Service Reference names both.
     */
    public static boolean isOfType(String namespace, String type, String arn) {
        RequestResourceMembers.ArnFormat format = RequestResourceMembers.table().formats()
                .getOrDefault(namespace, Map.of()).get(type);
        return format != null && arn != null && format.pattern().matcher(arn).matches();
    }

    /**
     * The one action the request-resources table checks requests of {@code namespace} as on a resource {@code arn}
     * names, by the types its format makes it of: {@code lambda:GetLayerVersion} on a layer version, which
     * CreateFunction and UpdateFunctionConfiguration are checked as on each layer their {@code Layers} give, as
     * Lambda's guide says ("Make sure that you have permission to call the GetLayerVersion API on the layer version").
     * Empty where the table checks none of the namespace's requests as an action on such a resource, or checks them as
     * several.
     */
    public static Optional<String> actionCheckedOn(String namespace, String arn) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Set<String> found = new HashSet<>();
        table.checkedAs().forEach((operation, actions) -> {
            if (operation.startsWith(namespace + ":") && readable(table, operation)) {
                actions.forEach((action, resources) -> {
                    if (resources.stream().anyMatch(resource -> resource.types().stream()
                            .anyMatch(type -> isOfType(namespace, type, arn)))) {
                        found.add(action);
                    }
                });
            }
        });
        return found.size() == 1 ? Optional.of(found.iterator().next()) : Optional.empty();
    }

    /**
     * {@code arn} as a check on a resource of {@code type} of {@code namespace} names it: without its qualifier for a
     * type the table checks unqualified (a state machine's version ARN names the state machine), else as it is.
     */
    public static String checkedAs(String namespace, String type, String arn) {
        RequestResourceMembers.ArnFormat format = RequestResourceMembers.table().formats()
                .getOrDefault(namespace, Map.of()).get(type);
        return format == null || arn == null ? arn : format.checked(arn);
    }

    /** The ARN format of each resource type of {@code namespace}, by its type; empty for a namespace not read. */
    public static Map<String, String> typeFormats(String namespace) {
        Map<String, String> formats = new LinkedHashMap<>();
        RequestResourceMembers.table().formats().getOrDefault(namespace, Map.of())
                .forEach((type, format) -> formats.put(type, format.format()));
        return Map.copyOf(formats);
    }

    /**
     * The other ARN a policy names {@code resource} by for {@code action}, given in lower case ({@code
     * suffixedFormats}): a CloudWatch Logs log group's with a trailing {@code :*}, which botocore says is the one "to
     * refer to the ARN in IAM policies when specifying permissions for most API actions", or the one without it when
     * {@code resource} has it; empty for an action or a resource no such suffix is documented for, and for an ARN
     * naming no one resource by a name its type can have.
     */
    public static Optional<String> otherPolicyArn(String action, String resource) {
        if (action == null || !AwsArnUtils.isArn(resource)) {
            return Optional.empty();
        }
        for (RequestResourceMembers.SuffixedFormat format : RequestResourceMembers.table().suffixedFormats()) {
            if (!format.actions().contains(action)) {
                continue;
            }
            boolean suffixed = resource.endsWith(format.suffix());
            String bare = suffixed ? resource.substring(0, resource.length() - format.suffix().length()) : resource;
            if (format.names(bare)) {
                return Optional.of(suffixed ? bare : bare + format.suffix());
            }
        }
        return Optional.empty();
    }

    /**
     * The resource types the Service Reference lists each action of {@code namespace} as acting on, by the action's
     * name in lower case, action names not being case-sensitive ({@code policyActions}): what a resource policy of the
     * namespace may name as an action, and what each acts on. An action the namespace's policies alone name, as a
     * vendored source gives it, acts on none. Empty for a namespace the table does not read.
     */
    public static Map<String, List<String>> policyActions(String namespace) {
        return RequestResourceMembers.table().policyActions().getOrDefault(namespace, Map.of());
    }

    /**
     * The actions of {@link #policyActions}, each spelled as the Service Reference, or the vendored source of an
     * action the namespace's policies alone name, spells it. Empty for a namespace the table does not read.
     */
    public static Set<String> policyActionNames(String namespace) {
        return RequestResourceMembers.table().policyActionNames().getOrDefault(namespace, Set.of());
    }

    /**
     * Whether the Service Reference lists {@code key} among the condition keys of {@code namespace}
     * ({@code policyConditionKeys}), in any case, condition key names not being case-sensitive, and any nonempty text
     * standing in the place of a placeholder of a key holding one ({@code s3:ExistingObjectTag/<key>}).
     */
    public static boolean listsConditionKey(String namespace, String key) {
        RequestResourceMembers.PolicyConditionKeys keys = RequestResourceMembers.table().policyConditionKeys()
                .get(namespace);
        return keys != null && key != null && keys.lists(key);
    }

    /**
     * The resource of a type a resource lies in, or is: its ARN, and the value that ARN gives each variable of the
     * type's format, by the variable's name.
     */
    public record Within(String arn, Map<String, String> variables) {
    }

    /**
     * The resource of {@code type} the resource {@code arn} names is or lies in, of the ARN's namespace, as the Service
     * Reference gives their ARN formats: a DynamoDB index's table, or the table itself. Empty for an ARN of no one type
     * of its namespace, or one whose format gives not every variable of {@code type}'s.
     */
    public static Optional<Within> within(String arn, String type) {
        return RequestResourceMembers.table().within(arn, type);
    }

    /** Whether the Service Reference gives {@code namespace} each of {@code types}, by its ARN format. */
    public static boolean hasTypes(String namespace, Collection<String> types) {
        Map<String, RequestResourceMembers.ArnFormat> formats = RequestResourceMembers.table().formats().get(namespace);
        return formats != null && formats.keySet().containsAll(types);
    }

    /**
     * The qualifier {@code value} gives a resource of {@code type} of {@code namespace} that the table checks without
     * one: what an ARN of one of the type's narrower formats adds past the type's own, a state machine's version number
     * or alias name. Null for an ARN of the type itself, an ARN of no narrower format, or no ARN.
     */
    public static String qualifier(String namespace, String type, String value) {
        RequestResourceMembers.ArnFormat format = RequestResourceMembers.table().formats()
                .getOrDefault(namespace, Map.of()).get(type);
        if (format == null || format.narrower().stream().noneMatch(narrower -> isOfType(namespace, narrower, value))) {
            return null;
        }
        return format.qualifier(value);
    }

    /** Whether the table holds the operation as one with no resource of its own, which is checked on {@code *}. */
    public static boolean actsOnNoResource(String operation) {
        return reads(operation) && !hasIndividualTargets(operation)
                && RequestResourceMembers.table().operations().get(operation).isEmpty();
    }

    /** Whether the generated operation names targets in request order, one context per target. */
    public static boolean hasIndividualTargets(String operation) {
        return operation != null && RequestResourceMembers.table().targets().containsKey(operation);
    }

    /**
     * Whether the table's entry for {@code operation} gives a resource of {@code type} it makes ({@code made}: a
     * RunInstances' instance) or uses with its id open ({@code used}: a RunInstances' volumes, which its service says
     * it makes), so that its service is asked what it makes of the type.
     */
    public static boolean makesOrUses(String operation, String type) {
        return RequestResourceMembers.table().operations().getOrDefault(operation, List.of()).stream()
                .anyMatch(resource -> (resource.made() || resource.used()) && resource.types().contains(type));
    }

    /**
     * Those of {@code resources} a caller of {@code operation} needs only one of, each with the value it is of: an
     * Amazon MWAA login's Airflow roles by their name. Empty for an operation the table gives no such resource.
     */
    public static Map<String, String> oneOf(String operation, List<String> resources) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Map<String, String> found = new LinkedHashMap<>();
        for (RequestResourceMembers.Resource row : operation == null
                ? List.<RequestResourceMembers.Resource>of() : table.operations().getOrDefault(operation, List.of())) {
            for (String variable : row.oneOf().keySet()) {
                RequestResourceMembers.ArnFormat format = formats(table, operation).get(row.types().getFirst());
                resources.stream().filter(resource -> format.pattern().matcher(resource).matches())
                        .forEach(resource -> found.put(resource, format.variable(resource, variable)));
            }
        }
        return found;
    }

    /**
     * Whether {@code resource} is one of the targets an {@code operation} read through them names: an ARN of a type it
     * reads them as, or {@code *} for an id of none. A resource its own rows give (the flow log
     * {@code CreateFlowLogs} makes) is of a type none of its targets is, as the table makes it.
     */
    public static boolean isTarget(String operation, String resource) {
        RequestResourceMembers.Targets targets = operation == null ? null
                : RequestResourceMembers.table().targets().get(operation);
        if (targets == null) {
            return false;
        }
        return !AwsArnUtils.isArn(resource)
                || targets.prefixes().containsKey(AwsArnUtils.parse(resource).resourceType());
    }

    private static List<String> targetArns(RequestResourceMembers.Targets targets,
                                           Map<String, RequestResourceMembers.ArnFormat> formats,
                                           Map<String, String> form, JsonNode body,
                                           String partition, String region, String accountId) {
        List<String> ids = new ArrayList<>();
        if (!form.isEmpty()) {
            for (int i = 1; form.containsKey(targets.query() + "." + i); i++) {
                ids.add(form.get(targets.query() + "." + i));
            }
        } else if (body != null && body.path(targets.member().name()).isArray()) {
            body.path(targets.member().name()).forEach(id -> ids.add(JsonNodes.asText(id)));
        }
        List<String> arns = new ArrayList<>();
        for (String id : ids) {
            arns.add(prefixedArn(targets.prefixes(), formats, id, partition, region, accountId).orElse("*"));
        }
        return List.copyOf(arns);
    }

    /**
     * The ARN of the resource an id names, of the type whose id prefix it begins with ({@code prefixes}), by that
     * type's format; empty for an id beginning with none.
     */
    private static Optional<String> prefixedArn(Map<String, String> prefixes,
                                                Map<String, RequestResourceMembers.ArnFormat> formats, String id,
                                                String partition, String region, String accountId) {
        for (Map.Entry<String, String> prefix : prefixes.entrySet()) {
            // A longer, uncovered resource prefix must not borrow a shorter covered type's ARN.
            if (id.startsWith(prefix.getValue()) && id.indexOf('-', prefix.getValue().length()) < 0) {
                return Optional.of(idArn(formats.get(prefix.getKey()).format(), id, partition, region, accountId));
            }
        }
        return Optional.empty();
    }

    /**
     * Whether a resource the table reads for some APIs alone is read for a request of {@code api}: one of its APIs is
     * {@code api}, or {@code api} is none the operation's resources are read for, or not known, as {@link #served}
     * reads every resource then.
     */
    private static Predicate<String> apiReads(RequestResourceMembers.Table table, String operation, Api api) {
        if (api == null || Stream.concat(table.operations().getOrDefault(operation, List.of()).stream()
                        .flatMap(resource -> resource.apis().stream()),
                table.keyResources().getOrDefault(operation, List.of()).stream()
                        .flatMap(resource -> resource.apis().stream())).noneMatch(api::reads)) {
            return given -> true;
        }
        return api::reads;
    }

    /** {@code named}, followed by the resources a condition key's value names that it holds not. */
    private static List<String> withKeyed(List<String> named, List<String> keyed) {
        if (keyed.isEmpty()) {
            return named;
        }
        Set<String> all = new LinkedHashSet<>(named);
        all.addAll(keyed);
        return List.copyOf(all);
    }

    /**
     * The resources the table names by the value of a condition key the request carries
     * ({@link RequestResourceMembers.KeyResource}), for a request of an API {@code reads} accepts, where none of the
     * members naming the resource instead gives the ARN of one of its type, read as {@link #arnValues} reads it, a
     * header of the raw message standing in for a member it leaves out: a v1 SendEmail from
     * {@code Sender <sender@example.com>} naming no SourceArn is checked on {@code identity/sender@example.com}. A
     * member covering a header line of the raw message counts only where the key is read from that line
     * ({@link IamConditionContextResolver#readsFromHeaders}), so a SendRawEmail from that Source whose FromArn covers
     * its message's From line is checked on the Source's identity still; one covering a member covers the header
     * lines standing in for it too. A member giving no such ARN names no resource, so the key's stands, as the handler
     * sends from the caller's own identity then. The key is read as {@link IamConditionContextResolver#keyValues}
     * reads it from {@code request} for the operation the resource is read as
     * ({@link RequestResourceMembers.KeyResource#readAs}): a v2 SendBulkEmail's as its v2 SendEmail's. What the
     * resource records by default that the request uses is read first, whatever names the resource
     * ({@link #defaulted}).
     */
    private static List<String> keyed(RequestResourceMembers.Table table, String operation, Predicate<String> reads,
                                      Map<String, String> form, JsonNode body, SentRequest request, String partition,
                                      String region, String accountId, StoredResourceArns stored) {
        List<RequestResourceMembers.KeyResource> keyed = operation == null ? List.of()
                : table.keyResources().getOrDefault(operation, List.of());
        Set<String> arns = new LinkedHashSet<>();
        for (RequestResourceMembers.KeyResource resource : keyed) {
            RequestResourceMembers.ArnFormat format = formats(table, operation).get(resource.type());
            // A request whose API is not known is read for the resources of its own wire shape's APIs alone, as the
            // key is read from their members alone: a v2 SendEmail's JSON body gives v1's none.
            boolean query = !request.form().isEmpty();
            if (resource.apis().stream().noneMatch(reads)
                    || resource.apis().stream().noneMatch(api -> Api.sends(api, query))) {
                continue;
            }
            List<String> values = IamConditionContextResolver.keyValues(resource.readAs(), resource.key(), request);
            defaulted(arns, resource, values, formats(table, operation), form, body,
                    request.only(namingInstead(table, operation, resource)), region, stored);
            boolean fromHeaders = IamConditionContextResolver.readsFromHeaders(resource.readAs(), resource.key(),
                    request);
            if (resource.unless().stream().filter(unless -> !unless.header() || fromHeaders)
                    .flatMap(unless -> arnValues(operation, form, body, unless.member()).stream())
                    .anyMatch(value -> format.pattern().matcher(value).matches())) {
                continue;
            }
            for (String value : values) {
                addNamed(arns, render(format.format(), Map.of(resource.variable(), value), partition, region,
                        accountId), format.awsOwned(), partition, region, accountId, stored);
            }
        }
        return List.copyOf(arns);
    }

    /**
     * The resources that what each of {@code values} names records by default
     * ({@link RequestResourceMembers.KeyDefault} of {@code resource}), as {@code stored} reads them, for a request
     * leaving out each member a default gives ({@link #givesNone}): a send naming no configuration set is checked on
     * its sending identity's default, which SES's own reading leaves out for a delegate sender's send or one whose raw
     * message names a set ({@link StoredResourceArns#describedByKey}). {@code stored} is given only the members
     * {@code naming} holds of the request, those naming the resource instead ({@link #namingInstead}), so a member
     * the operation does not read (a {@code RawMessage.Data} on a v1 SendEmail) withholds no default its send uses.
     */
    private static void defaulted(Set<String> arns, RequestResourceMembers.KeyResource resource, List<String> values,
                                  Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form,
                                  JsonNode body, SentRequest naming, String region, StoredResourceArns stored) {
        if (stored == null) {
            return;
        }
        for (RequestResourceMembers.KeyDefault given : resource.defaults()) {
            if (!given.absent().stream().allMatch(member -> givesNone(form, body, member))) {
                continue;
            }
            RequestResourceMembers.ArnFormat format = formats.get(given.type());
            for (String value : values) {
                stored.describedByKey(resource.key(), value, given.described(), naming, region)
                        .filter(arn -> format.pattern().matcher(arn).matches()).ifPresent(arns::add);
            }
        }
    }

    /**
     * The top-level members of {@code operation}'s request naming a key resource instead of the key's value: the
     * members it is named {@code unless} by, and those holding the raw message whose headers stand in for them
     * ({@code headerArns}): a v1 SendEmail's {@code SourceArn}, a SendRawEmail's {@code SourceArn}, {@code FromArn}
     * and {@code RawMessage}, a v2 SendEmail's {@code FromEmailAddressIdentityArn} and {@code Content}.
     */
    private static Set<String> namingInstead(RequestResourceMembers.Table table, String operation,
                                             RequestResourceMembers.KeyResource resource) {
        Set<String> members = new LinkedHashSet<>();
        for (RequestResourceMembers.Unless unless : resource.unless()) {
            members.add(unless.member().name());
        }
        for (RequestResourceMembers.HeaderArn header : table.headerArns().getOrDefault(operation, List.of())) {
            if (resource.unless().stream().anyMatch(unless -> unless.member().path().equals(header.arn().path()))) {
                members.add(header.in().name());
            }
        }
        return members;
    }

    /** The ARNs of the resources the request names, as {@link #of} reads them, none of them the user signing it. */
    private static List<String> named(String operation, List<RequestResourceMembers.Resource> resources,
                                      Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form,
                                      JsonNode body, String partition, String region, String accountId,
                                      StoredResourceArns stored) {
        return named(operation, resources, formats, form, body, partition, region, accountId, stored, null);
    }

    /**
     * The ARNs of the resources the request names, as {@link #of} reads them, {@code signer} being the user whose key
     * signs it, or null for none.
     */
    private static List<String> named(String operation, List<RequestResourceMembers.Resource> resources,
                                      Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form,
                                      JsonNode body, String partition, String region, String accountId,
                                      StoredResourceArns stored, String signer) {
        Set<String> arns = new LinkedHashSet<>();
        Map<String, Map<String, Set<String>>> givenArns = givenArns(operation, resources, formats, form, body, region,
                stored);
        for (RequestResourceMembers.Resource resource : resources) {
            if (!applies(resource, form, body, formats) || !onDefault(resource, form, body, formats, region, stored)) {
                continue;
            }
            if (resource.arn() != null) {
                for (String named : arnValues(operation, form, body, resource.arn())) {
                    if (narrowerFormat(named, resource.types(), formats)) {
                        continue;
                    }
                    // An ARN fitting a customer's format and one AWS owns is AWS's: the account `aws` tells them apart.
                    resource.types().stream().map(formats::get).filter(format -> format.pattern().matcher(named).matches())
                            .min(Comparator.comparing(format -> !format.awsOwned()))
                            .ifPresent(format -> addNamed(arns, format.checked(named), format.awsOwned(),
                                    resource.inItsAccount(), partition, region, accountId, stored));
                }
            } else if (resource.statement() != null) {
                statement(arns, resource, formats, form, body, partition, region, accountId, stored);
            } else if (resource.signer()) {
                // The user whose key signs the request, as its service stores it; none for a key of no user.
                if (signer != null) {
                    arns.add(signer);
                }
            } else if (resource.path() != null) {
                pathed(arns, resource, formats, form, body, partition, region, accountId, stored);
            } else if (resource.through() != null && !resource.prefixes().isEmpty()) {
                // A member giving a resource's id names it by the type whose prefix the id begins with.
                if (!isNull(body, resource.through())) {
                    values(form, body, resource.through()).forEach(id -> prefixedArn(resource.prefixes(), formats,
                            id, partition, region, accountId).ifPresent(arns::add));
                }
            } else if (resource.through() != null) {
                through(arns, resource, formats, form, body, region, stored);
            } else if (!resource.find().isEmpty()) {
                found(arns, resource, formats, form, body, partition, region, accountId, stored);
            } else if (resource.used()) {
                // Read apart, from the request as sent, which its service applies (used).
                continue;
            } else if (resource.byDefault()) {
                // The one its service acts on for a request naming none, as it finds it; none when it has none.
                if (stored != null) {
                    stored.findDefault(resource.types().getFirst(), region).ifPresent(arns::add);
                }
            } else {
                fill(arns, resource, formats, form, body, partition, region, accountId, stored, givenArns);
            }
        }
        return List.copyOf(arns);
    }

    /**
     * The values each member an ARN resource of the request reads gives as the ARN of one or more of its types, as
     * {@link #named} reads them, with those types: a fill of the same member reads such a value as that resource alone
     * ({@link #asAnother}).
     */
    private static Map<String, Map<String, Set<String>>> givenArns(
            String operation, List<RequestResourceMembers.Resource> resources,
            Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form, JsonNode body,
            String region, StoredResourceArns stored) {
        Map<String, Map<String, Set<String>>> given = new HashMap<>();
        for (RequestResourceMembers.Resource resource : resources) {
            if (resource.arn() == null || !applies(resource, form, body, formats)
                    || !onDefault(resource, form, body, formats, region, stored)) {
                continue;
            }
            for (String value : arnValues(operation, form, body, resource.arn())) {
                if (narrowerFormat(value, resource.types(), formats)) {
                    continue;
                }
                for (String type : resource.types()) {
                    RequestResourceMembers.ArnFormat format = formats.get(type);
                    if (format != null && format.pattern().matcher(value).matches()) {
                        given.computeIfAbsent(resource.arn().path(), path -> new HashMap<>())
                                .computeIfAbsent(value, arn -> new HashSet<>()).add(type);
                    }
                }
            }
        }
        return given;
    }

    /**
     * Whether a value a fill reads from a member is one an ARN resource of the request reads from that member as the
     * ARN of other types alone ({@link #givenArns}), which names that resource and no name of the fill's type:
     * RestoreDBClusterFromSnapshot's {@code SnapshotIdentifier} gives a DB cluster snapshot by its name or its ARN
     * and a DB snapshot by its ARN alone, as its documentation says. A value the fill reads another type's ARN from
     * ({@code arnOf}) is its own.
     */
    private static boolean asAnother(RequestResourceMembers.Resource resource, RequestResourceMembers.Member member,
                                     String value, Map<String, Map<String, Set<String>>> givenArns,
                                     Map<String, RequestResourceMembers.ArnFormat> formats) {
        Set<String> types = givenArns.getOrDefault(member.path(), Map.of()).getOrDefault(value, Set.of());
        return !types.isEmpty() && !types.contains(resource.types().getFirst())
                && !isArnOf(arnOf(resource, member.path(), formats), value);
    }

    /**
     * The ARNs of the resources a create makes under a parent its action acts on, from the parent's ARN in the
     * request, read as the operation's own resource reads that member, their ids open; for a create making none
     * that way, the ones its request names that the table marks {@code made}, beside others it names (a webhook,
     * not the pipeline it connects to; Cloud Map's {@code service/*}, not the namespace it is created in); empty
     * when it makes neither, so its tags go where the operation is checked. The operation is the one the request
     * is dispatched as, as for {@link #of}.
     */
    public static List<String> created(String operation, ContainerRequestContext ctx, String partition, String region,
                                       String accountId) {
        return created(operation, ctx, partition, region, accountId, Map.of());
    }

    /**
     * As {@link #created(String, ContainerRequestContext, String, String, String)}, with the path's labels as for
     * {@link #of(String, ContainerRequestContext, String, String, String, StoredResourceArns, Map)}.
     */
    public static List<String> created(String operation, ContainerRequestContext ctx, String partition, String region,
                                       String accountId, Map<String, String> labels) {
        return created(operation, null, ctx, partition, region, accountId, labels);
    }

    /**
     * As {@link #created(String, ContainerRequestContext, String, String, String, Map)}, for a request whose tags need
     * the {@code tagging} action: a create whose action acts on no resource type, or on other types alone (Glue's
     * {@code CreateConnection}), tags the resource it makes ({@code makes}) where that action acts on the resource's
     * type, as AWS checks a tagging action on the resource being tagged; a resource it makes of a type the action does
     * not take is tagged as the narrower type of it the action takes ({@link #taggedAs}), and its tags go where the
     * operation is checked otherwise (a Cloud Map namespace, whose {@code TagResource} acts on no type, on {@code *});
     * a null {@code tagging}, or one the table does not hold, acts on it.
     */
    public static List<String> created(String operation, String tagging, ContainerRequestContext ctx, String partition,
                                       String region, String accountId, Map<String, String> labels) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        return created(table, operation, tagging, resources -> served(operation, resources, ctx),
                () -> queryForm(table, operation, IamConditionContextResolver.formParameters(ctx), ctx, labels),
                () -> IamConditionContextResolver.formParameters(ctx).isEmpty()
                        ? located(table, operation, PassedRoles.jsonBody(ctx), ctx, labels) : null,
                partition, region, accountId);
    }

    /**
     * The resources an action taking {@code types} is checked on beside the operation's own, as AWS checks an action on
     * the resource it acts on: those of {@code checkedOn}, the operation's own, of one of the types, or else those of
     * them the operation creates ({@link #created(String, String, ContainerRequestContext, String, String, String,
     * Map)}); {@code checkedOn} where neither holds one. An S3 Tables Iceberg createTable is checked as
     * {@code s3tables:CreateTable} on its table bucket, and as {@code s3tables:PutTableData}, which acts on a table, on
     * the table it creates.
     */
    public static List<String> ofTypes(String operation, List<String> types, List<String> checkedOn,
                                       ContainerRequestContext ctx, String partition, String region, String accountId,
                                       Map<String, String> labels) {
        return ofTypes(operation, types, checkedOn,
                () -> created(operation, null, ctx, partition, region, accountId, labels));
    }

    /**
     * As {@link #ofTypes(String, List, List, ContainerRequestContext, String, String, String, Map)}, for a request that
     * is not an HTTP request of its own, what it creates read as {@link #created(String, String, SentRequest, String,
     * String, String)} reads it.
     */
    public static List<String> ofTypes(String operation, List<String> types, List<String> checkedOn,
                                       SentRequest request, String partition, String region, String accountId) {
        return ofTypes(operation, types, checkedOn,
                () -> created(operation, null, request, partition, region, accountId));
    }

    private static List<String> ofTypes(String operation, List<String> types, List<String> checkedOn,
                                        Supplier<List<String>> created) {
        Predicate<String> ofType = ofType(operation, types);
        List<String> own = checkedOn.stream().filter(ofType).toList();
        if (!own.isEmpty()) {
            return own;
        }
        List<String> made = created.get().stream().filter(ofType).toList();
        return made.isEmpty() ? checkedOn : made;
    }

    /**
     * Each of {@code resources} in {@code region} rather than the Region its ARN names, in the partition that Region
     * is in, or {@code partition} where no partition holds it, as a companion with {@code regions} is checked on the
     * operation's resource in the Region the request's value names: a replica identity's parent, in the parent's
     * Region. What is no ARN is kept as it is.
     */
    public static List<String> inRegion(List<String> resources, String region, String partition) {
        String placed = AwsPartitions.forRegion(region).map(AwsPartition::id).orElse(partition);
        return resources.stream().map(resource -> {
            if (!AwsArnUtils.isArn(resource)) {
                return resource;
            }
            AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
            return new AwsArnUtils.Arn(placed, arn.service(), region, arn.accountId(), arn.resource()).toString();
        }).distinct().toList();
    }

    /**
     * The resources a request names in the members at {@code paths}, each an ARN of one of {@code types} of
     * {@code action}'s namespace, for an action a companion checks on what they name ({@code Companion#on}): a Rerank
     * needs {@code bedrock:InvokeModel} on the reranker model it names. A value that is no ARN of those types names
     * none of them: the members say they hold an ARN, and no source says what another value names.
     */
    public static List<String> namedIn(String operation, String action, List<String> types, List<String> paths,
                                       String credentialScope, ContainerRequestContext ctx) {
        return namedIn(action, types, paths, path -> routedValues(operation, path, credentialScope, ctx));
    }

    /**
     * The values a request of {@code operation} gives the member at {@code path}, as
     * {@link IamConditionContextResolver#requestValues} reads them, but for a label of the URI whose member the
     * request carries elsewhere: where the route it matched, a generated alternative of the operation's own, locates
     * it ({@link IamActionRegistry.RouteMembers#located}), or, for a request of a protocol other than REST, in its
     * body under the member's name ({@link #locatedMembers}). API Gateway's bare {@code /tags} names the resource a v1
     * {@code TagResource} tags in its body's {@code resourceArn}, which the modeled route carries as
     * {@code {resource_arn}}; v2's {@code TagResource} sent as JSON, in its body's {@code ResourceArn}.
     */
    public static List<String> routedValues(String operation, String path, String credentialScope,
                                            ContainerRequestContext ctx) {
        if (path.startsWith("/")) {
            boolean unrouted = ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                    && claim.protocol() != null && claim.protocol() != WireProtocol.REST;
            Map<String, String> moved = unrouted ? Map.of() : IamActionRegistry.routeMembers(operation, ctx).located();
            String label = "{" + path.substring(1) + "}";
            for (Map.Entry<String, String> member : RequestResourceMembers.table().located()
                    .getOrDefault(operation, Map.of()).entrySet()) {
                String where = unrouted ? "body" : moved.get(member.getKey());
                if (where == null || !label.equals(member.getValue())) {
                    continue;
                }
                if ("body".equals(where)) {
                    return IamConditionContextResolver.bodyValues(member.getKey(), PassedRoles.jsonBody(ctx));
                }
                String value = locatedValues(Map.of(member.getKey(), where), ctx, Map.of()).get(member.getKey());
                return value == null ? List.of() : List.of(value);
            }
        }
        return IamConditionContextResolver.requestValues(credentialScope, path, ctx);
    }

    /**
     * As {@link #namedIn(String, String, List, List, String, ContainerRequestContext)}, for a request that is not an
     * HTTP request of its own, which names nothing in a query parameter, a header or a label of a URI.
     */
    public static List<String> namedIn(String action, List<String> types, List<String> paths, SentRequest request) {
        return namedIn(action, types, paths, request::values);
    }

    /**
     * The ARNs among {@code values} of a resource of {@code types} of the namespace of {@code action}, by their ARN
     * format, as {@link #namedIn} keeps those a request names: the portal products a portal's record includes.
     */
    public static List<String> arnsOfTypes(String action, List<String> types, List<String> values) {
        Predicate<String> ofType = ofType(action, types);
        return values.stream().filter(ofType).distinct().toList();
    }

    /**
     * The resources of {@code types} of the namespace of {@code action} among {@code values}, which the record of the
     * resource {@code holder} names holds: an ARN as {@link #arnsOfTypes} keeps it, and an identifier of a resource of
     * the one type, where its format takes one variable past partition, Region and account, filled into it in the
     * holder's partition, Region and account: the DB instances an RDS cluster's {@code DBClusterMembers} name.
     */
    public static List<String> heldOfTypes(String action, List<String> types, List<String> values, String holder) {
        AwsArnUtils.Arn held = AwsArnUtils.parse(holder);
        RequestResourceMembers.ArnFormat format = types.size() != 1 ? null
                : formats(RequestResourceMembers.table(), action).get(types.getFirst());
        boolean byIdentifier = format != null && VARIABLE.matcher(format.format()).results()
                .map(match -> match.group(1)).filter(variable -> !PLACED.contains(variable)).count() == 1;
        List<String> named = values.stream()
                .map(value -> AwsArnUtils.isArn(value) || !byIdentifier ? value
                        : idArn(format.format(), value, held.partition(), held.region(), held.accountId()))
                .toList();
        return arnsOfTypes(action, types, named);
    }

    /**
     * Whether a request of the operation is one of {@code apis}, each a protocol and its API version, as a resource
     * naming them is read for it ({@link #served(String, List, ContainerRequestContext)}), or, where its wire protocol
     * gives no API version, one a client of {@code endpoints} serves: Floci serves API Gateway v2 as JSON too, as its
     * {@code apigatewayv2} client. A request neither tells apart is read for each.
     */
    public static boolean readFor(String operation, ContainerRequestContext ctx, List<String> apis,
                                  List<String> endpoints) {
        Api api = requestApi(operation, ctx);
        if (api != null) {
            return apis.stream().anyMatch(api::reads);
        }
        String endpoint = ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                && claim.service() != null ? claim.service().externalKey() : null;
        return endpoint == null || endpoints.contains(endpoint);
    }

    /**
     * The resources {@code tagOperation}, the namespace's operation tagging the resource its request names, is checked
     * on for each of {@code tagged}, for a request of the API {@code operation}'s request reached its service by: where
     * AWS checks the action that operation is authorized as when a request of {@code operation} tags what it creates
     * ({@link TagOnCreateMembers.Through}). Each is read as the tagging operation's request naming it is, from the
     * row reading the request's API, its one variable filled from its one member: API Gateway v1's
     * {@code TagResource} names its resource by the ARN its path carries, so a v1 {@code CreateStage}'s tags need
     * {@code apigateway:PUT} on {@code /tags/} and the stage's ARN, URL-encoded. {@code *} stays as it is, as does a
     * resource no such row names.
     */
    public static List<String> taggedThrough(String operation, String tagOperation, List<String> tagged,
                                             ContainerRequestContext ctx, String partition, String region,
                                             String accountId) {
        return taggedThrough(tagOperation, tagged, requestApi(operation, ctx), partition, region, accountId);
    }

    /**
     * As {@link #taggedThrough(String, String, List, ContainerRequestContext, String, String, String)}, for a request
     * that is not an HTTP request of its own, whose API is not known: read from every row of the tagging operation.
     */
    public static List<String> taggedThrough(String tagOperation, List<String> tagged, String partition,
                                             String region, String accountId) {
        return taggedThrough(tagOperation, tagged, null, partition, region, accountId);
    }

    private static List<String> taggedThrough(String tagOperation, List<String> tagged, Api api, String partition,
                                              String region, String accountId) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        List<RequestResourceMembers.Resource> rows = table.operations().getOrDefault(tagOperation, List.of()).stream()
                .filter(row -> row.arn() == null && row.fill().size() == 1)
                .filter(row -> {
                    RequestResourceMembers.Member member = row.fill().values().iterator().next();
                    return !member.list() && !member.map() && member.field() == null;
                })
                .toList();
        List<RequestResourceMembers.Resource> read = api == null ? rows : rows.stream()
                .filter(row -> row.apis().stream().anyMatch(api::reads)).toList();
        Map<String, RequestResourceMembers.ArnFormat> formats = formats(table, tagOperation);
        Set<String> arns = new LinkedHashSet<>();
        for (String resource : tagged) {
            List<String> named = new ArrayList<>();
            for (RequestResourceMembers.Resource row : "*".equals(resource) ? List.<RequestResourceMembers.Resource>of()
                    : read.isEmpty() ? rows : read) {
                ObjectNode body = JsonNodeFactory.instance.objectNode()
                        .put(row.fill().values().iterator().next().name(), resource);
                named.addAll(named(tagOperation, List.of(row), formats, Map.of(), body, partition, region, accountId,
                        null));
            }
            arns.addAll(named.isEmpty() ? List.of(resource) : named);
        }
        return List.copyOf(arns);
    }

    private static List<String> namedIn(String action, List<String> types, List<String> paths,
                                        Function<String, List<String>> values) {
        Predicate<String> ofType = ofType(action, types);
        Set<String> found = new LinkedHashSet<>();
        for (String path : paths) {
            for (String value : values.apply(path)) {
                if (ofType.test(value)) {
                    found.add(value);
                }
            }
        }
        return List.copyOf(found);
    }

    /** Whether an ARN is one of a resource of {@code types} of the namespace of {@code action}, by its ARN format. */
    private static Predicate<String> ofType(String action, List<String> types) {
        Map<String, RequestResourceMembers.ArnFormat> formats = formats(RequestResourceMembers.table(), action);
        return arn -> types.stream().map(formats::get)
                .anyMatch(format -> format != null && format.pattern().matcher(arn).matches());
    }

    /**
     * As {@link #created(String, String, ContainerRequestContext, String, String, String, Map)}, for a JSON request
     * body that is not an HTTP request of its own (a state machine's task to its integrated service): its members
     * the table locates in a path given in the body, and every resource applying, whatever endpoint it would reach.
     */
    public static List<String> created(String operation, String tagging, JsonNode body, String partition,
                                       String region, String accountId) {
        return created(operation, tagging, SentRequest.json(body), partition, region, accountId);
    }

    /**
     * As {@link #created(String, String, JsonNode, String, String, String)}, for a JSON request or a Query request's
     * form ({@link SentRequest}), the form read as {@link #of} reads the same request's.
     */
    public static List<String> created(String operation, String tagging, SentRequest request, String partition,
                                       String region, String accountId) {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        return created(table, operation, tagging, resources -> resources,
                () -> readForm(table, operation, request.form()), request::body, partition, region, accountId);
    }

    private static List<String> created(RequestResourceMembers.Table table, String operation, String tagging,
                                        UnaryOperator<List<RequestResourceMembers.Resource>> serving,
                                        Supplier<Map<String, String>> sentForm, Supplier<JsonNode> sentBody,
                                        String partition, String region, String accountId) {
        List<RequestResourceMembers.Created> creates = operation == null ? null : table.creates().get(operation);
        List<RequestResourceMembers.Resource> made = operation == null || creates != null ? List.of()
                : serving.apply(table.operations().getOrDefault(operation, List.of())).stream()
                        .filter(RequestResourceMembers.Resource::made)
                        .map(resource -> taggedAs(table, operation, tagging, resource)).toList();
        if (creates == null && made.isEmpty() && operation != null) {
            made = serving.apply(table.makes().getOrDefault(operation, List.of())).stream()
                    .filter(resource -> tagging == null || table.types().getOrDefault(tagging, resource.types())
                            .contains(resource.types().getFirst()))
                    .toList();
        }
        if (creates == null && made.isEmpty()) {
            return List.of();
        }
        JsonNode body = sentBody.get();
        Map<String, String> form = sentForm.get();
        Map<String, RequestResourceMembers.ArnFormat> formats = formats(table, operation);
        if (creates == null) {
            return named(operation, made, formats, form, body, partition, region, accountId, null);
        }
        Set<String> arns = new LinkedHashSet<>();
        for (RequestResourceMembers.Created created : creates) {
            RequestResourceMembers.ArnFormat parentFormat = formats.get(created.parent());
            for (String named : values(form, body, created.arn())) {
                if (!parentFormat.pattern().matcher(named).matches()) {
                    continue;
                }
                AwsArnUtils.Arn parent = AwsArnUtils.parse(parentFormat.checked(named));
                String under = parent.resource().substring(created.parentWord().length());
                addNamed(arns, new AwsArnUtils.Arn(parent.partition(), parent.service(), parent.region(),
                        parent.accountId(), created.childWord() + under + created.infix() + "*").toString(),
                        false, partition, region, accountId, null);
            }
        }
        return List.copyOf(arns);
    }

    /**
     * The resource a create makes as {@code tagging} takes it: itself where the action takes its type, or where no
     * tagging action is asked about; otherwise as the one type the action takes whose format lies within its own
     * ({@code narrowerFormats}), each variable that type adds left open. Batch's RegisterJobDefinition makes a
     * {@code job-definition}, while {@code batch:TagResource} takes the {@code job-definition-revision} it registers,
     * {@code job-definition/<name>:*}.
     */
    private static RequestResourceMembers.Resource taggedAs(RequestResourceMembers.Table table, String operation,
                                                            String tagging, RequestResourceMembers.Resource resource) {
        List<String> taken = tagging == null ? null : table.types().get(tagging);
        String type = resource.types().getFirst();
        if (taken == null || taken.contains(type)) {
            return resource;
        }
        RequestResourceMembers.ArnFormat format = formats(table, operation).get(type);
        List<String> narrower = format == null ? List.of()
                : format.narrower().stream().filter(taken::contains).sorted().toList();
        return narrower.size() == 1 ? resource.withTypes(narrower) : resource;
    }

    /**
     * The request's body with each member the table locates in a REST request's path or query laid over it under the
     * member's name, so a resource reads it as it reads a member of the body: a path label's value from {@code labels},
     * a query parameter's first value; the body itself when the operation locates none. A member of a member, by its
     * dotted path ({@code TableInput.Name}), is laid in the structure it names. A located member is read from where it
     * is alone, as its handler reads it: one the body also gives is dropped, so a body naming a domain the query does
     * not name names nothing.
     */
    private static JsonNode located(RequestResourceMembers.Table table, String operation, JsonNode body,
                                    ContainerRequestContext ctx, Map<String, String> labels) {
        Map<String, String> located = locatedMembers(table, operation, ctx);
        if (located.isEmpty()) {
            return body;
        }
        ObjectNode overlaid = body instanceof ObjectNode object ? object.deepCopy() : JsonNodeFactory.instance.objectNode();
        located.keySet().forEach(member -> {
            String[] steps = member.split("\\.");
            ObjectNode holder = holderOf(overlaid, steps, false);
            if (holder != null) {
                holder.remove(steps[steps.length - 1]);
            }
        });
        locatedValues(located, ctx, labels).forEach((member, value) -> {
            String[] steps = member.split("\\.");
            holderOf(overlaid, steps, true).put(steps[steps.length - 1], value);
        });
        return overlaid;
    }

    /**
     * The structure of {@code body} holding the last of a member path's {@code steps}, making each structure on the
     * way where {@code make} is set; null where one is missing, or is no structure, and it is not.
     */
    private static ObjectNode holderOf(ObjectNode body, String[] steps, boolean make) {
        ObjectNode holder = body;
        for (int step = 0; step < steps.length - 1 && holder != null; step++) {
            holder = holder.get(steps[step]) instanceof ObjectNode structure ? structure
                    : make ? holder.putObject(steps[step]) : null;
        }
        return holder;
    }

    /**
     * The request's form with each member the table locates laid over it, as a body has them laid over it: a REST
     * request sent as a form, to a handler that does not refuse one, is still routed by its path, so a member its path
     * or query carries is read from there alone, never from the form. The form itself when the request sends none or
     * the operation locates none.
     */
    private static Map<String, String> located(RequestResourceMembers.Table table, String operation,
                                               Map<String, String> form, ContainerRequestContext ctx,
                                               Map<String, String> labels) {
        Map<String, String> located = locatedMembers(table, operation, ctx);
        if (form.isEmpty() || located.isEmpty()) {
            return form;
        }
        Map<String, String> overlaid = new HashMap<>(form);
        overlaid.keySet().removeAll(located.keySet());
        overlaid.putAll(locatedValues(located, ctx, labels));
        return overlaid;
    }

    /**
     * The members the table locates for the request, none for one a protocol other than REST carries, whose body or
     * form holds every member under its name (an Athena request sent as JSON 1.1 names its {@code WorkGroup} in the
     * body, where the REST-JSON model its SDKs use since botocore 1.44.17 puts it in the path).
     */
    private static Map<String, String> locatedMembers(RequestResourceMembers.Table table, String operation,
                                                       ContainerRequestContext ctx) {
        if (ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                && claim.protocol() != null && claim.protocol() != WireProtocol.REST) {
            return Map.of();
        }
        IamActionRegistry.RouteMembers route = IamActionRegistry.routeMembers(operation, ctx);
        if (route.documented()) {
            return route.located();
        }
        return locatedMembers(table, operation, route.modelKey(), route.located());
    }

    /**
     * The members the table locates for a request of the operation whose route is the {@code model}'s, the key the
     * table gives the API version of the route under ({@code <model>@<apiVersion>} for an older one): those every
     * client locates alike, those it locates apart for that model ({@code locatedApart}: S3 Control's CreateBucket
     * carries its {@code Bucket} as {@code {name}}, S3's as {@code {Bucket}}), and those a generated alternative route
     * locates ({@code alternatives}), {@code body} for one its body carries there.
     */
    static Map<String, String> locatedMembers(RequestResourceMembers.Table table, String operation, String model,
                                              Map<String, String> alternatives) {
        Map<String, String> located = table.located().getOrDefault(operation, Map.of());
        Map<String, String> apart = model == null ? Map.of()
                : table.locatedApart().getOrDefault(operation, Map.of()).getOrDefault(model, Map.of());
        if (alternatives.isEmpty() && apart.isEmpty()) {
            return located;
        }
        Map<String, String> merged = new HashMap<>(located);
        merged.putAll(apart);
        alternatives.forEach((member, source) -> {
            if ("body".equals(source)) {
                merged.remove(member);
            } else {
                merged.put(member, source);
            }
        });
        return merged;
    }

    /**
     * The value the request gives each member the route of {@code operation} it matched locates, by the member's name:
     * a path label's from {@code labels}, a query parameter's first value; none for one the request does not give.
     */
    static Map<String, String> routeLocatedValues(String operation, ContainerRequestContext ctx,
                                                  Map<String, String> labels) {
        return locatedValues(IamActionRegistry.routeMembers(operation, ctx).located(), ctx, labels);
    }

    /**
     * The value the request gives each member the table locates, by the member's name: a path label's from
     * {@code labels}, a query parameter's first value, a header's value, the value at a position of its JSON body
     * ({@link #bodyValue}); none for one the request does not give, or gives an empty header.
     */
    static Map<String, String> locatedValues(Map<String, String> located, ContainerRequestContext ctx,
                                                     Map<String, String> labels) {
        MultivaluedMap<String, String> query = ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters();
        Map<String, String> values = new HashMap<>();
        located.forEach((member, where) -> {
            Matcher position = IamActionRegistry.RouteMembers.BODY_POSITION.matcher(where);
            String value = position.matches() ? bodyValue(ctx, position.group(1).substring(1).split("\\."))
                    : where.startsWith("{") ? labels.get(where.substring(1, where.length() - 1))
                    : where.startsWith("^") ? headerValue(ctx, where.substring(1))
                    : query == null ? null : query.getFirst(where.substring(1));
            if (value != null) {
                values.put(member, value);
            }
        });
        return values;
    }

    /** The value of the request's header {@code name}; none for one it does not send, or sends empty. */
    static String headerValue(ContainerRequestContext ctx, String name) {
        String value = ctx.getHeaderString(name);
        return value == null || value.isEmpty() ? null : value;
    }

    /**
     * The scalar the JSON body a request sends holds under {@code keys}, or the one scalar of a list there, as an
     * Iceberg {@code Namespace} gives S3 Tables' namespace of one level, as text whatever its JSON type, a JSON null
     * as {@code null}, as the Iceberg handlers read it with {@code asText} ({@link #addValue}); none for anything
     * else, a blank, or a body that is no JSON. Read from the body as sent, since a route a page documents locates the
     * member there itself.
     */
    private static String bodyValue(ContainerRequestContext ctx, String[] keys) {
        JsonNode node = PassedRoles.sentJsonBody(ctx);
        for (String key : keys) {
            node = node == null ? null : node.get(key);
        }
        if (node != null && node.isArray() && node.size() == 1) {
            node = node.get(0);
        }
        List<String> found = new ArrayList<>();
        if (node != null) {
            addValue(found, node);
        }
        return found.isEmpty() ? null : found.getFirst();
    }

    /**
     * The resources that apply to a request of the operation: those of the service serving it
     * ({@link #served(List, ContainerRequestContext)}), and of them, where the request's API is known and some resource
     * names it, those read for it ({@code apis}), so a request of one API is never read for a member only another
     * API's request has (SES v1's {@code SourceArn} in an SES v2 request). The API is the one the request reached the
     * service by, never a member a caller could add: the {@code Version} a Query request's handler dispatches it by,
     * its form's on a POST, or the version of the vendored model whose route a REST request matched. A request whose API neither gives,
     * or one no resource names, keeps them all.
     */
    private static List<RequestResourceMembers.Resource> served(String operation,
                                                                List<RequestResourceMembers.Resource> resources,
                                                                ContainerRequestContext ctx) {
        List<RequestResourceMembers.Resource> served = served(resources, ctx);
        Api api = served == null ? null : requestApi(operation, ctx);
        if (api == null || served.stream().noneMatch(resource -> resource.apis().stream().anyMatch(api::reads))) {
            return served;
        }
        return served.stream().filter(resource -> resource.apis().isEmpty()
                || resource.apis().stream().anyMatch(api::reads)).toList();
    }

    /**
     * A request's API: its protocol's family and the API version it names. The request condition keys reader reads a
     * member the table gives for some APIs alone in a request of one of them ({@link RequestConditionKeys#memberApis}).
     */
    record Api(String family, String version) {

        /** Whether a resource read for {@code api}, a protocol and its API version, is read for this one. */
        boolean reads(String api) {
            int slash = api.indexOf('/');
            return slash > 0 && family(api.substring(0, slash)).equals(family)
                    && api.substring(slash + 1).equals(version);
        }

        /**
         * Whether a request one service sends another as the caller ({@link SentRequest}), a form or a JSON body, is of
         * the family of {@code api}, a protocol and its API version: a form of Query's, a JSON body of the others'.
         * Such a request names no API version apart from its members.
         */
        static boolean sends(String api, boolean form) {
            int slash = api.indexOf('/');
            return slash > 0 && "query".equals(family(api.substring(0, slash))) == form;
        }

        /** A protocol botocore gives a model, as the family a request's wire protocol is one of. */
        static String family(String protocol) {
            return switch (protocol) {
                case "query", "ec2" -> "query";
                case "rest-json", "rest-xml" -> "rest";
                default -> protocol;
            };
        }
    }

    /** The API a request of the operation reached its service by, null where its wire protocol does not give one. */
    static Api requestApi(String operation, ContainerRequestContext ctx) {
        if (!(ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim)
                || claim.protocol() == null) {
            return null;
        }
        String version = switch (claim.protocol()) {
            case AWS_QUERY -> queryVersion(operation, ctx);
            case REST -> IamActionRegistry.routeMembers(operation, ctx).apiVersion();
            default -> null;
        };
        if (version == null) {
            return null;
        }
        return new Api(claim.protocol() == WireProtocol.AWS_QUERY ? "query" : "rest", version);
    }

    /** Whether the request reached its service in Query's wire protocol, which names its API by a Version alone. */
    static boolean queryWire(ContainerRequestContext ctx) {
        return ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                && claim.protocol() == WireProtocol.AWS_QUERY;
    }

    /**
     * The {@code Version} a Query request's handler dispatches it by, read as {@link AwsQueryController} reads it: a
     * POST's from its form alone, never its URL, and a GET's from its query string, each its first value. For Elastic
     * Load Balancing, whose two APIs share one service, that of the API the controller runs the request in, whatever
     * Version it declares, or none.
     */
    private static String queryVersion(String operation, ContainerRequestContext ctx) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        return operation.startsWith("elasticloadbalancing:")
                ? AwsQueryController.elbApiVersion(operation.substring(operation.indexOf(':') + 1),
                        new MultivaluedHashMap<>(form))
                : form.get("Version");
    }

    /**
     * The resources that apply to a request of the service serving it: one with an {@code endpoint} applies only to
     * a request the service of that endpoint prefix serves, read from the claim of the service whose handler runs it
     * and never from the request's members, which a caller could add to a request of the other API. A request no
     * service is known to serve keeps them all, which can only check it on more. Of them, those {@link #routedAt} the
     * path the router matched the request on.
     */
    private static List<RequestResourceMembers.Resource> served(List<RequestResourceMembers.Resource> resources,
                                                                ContainerRequestContext ctx) {
        if (resources == null) {
            return null;
        }
        List<RequestResourceMembers.Resource> routed = routedAt(resources, IamActionRegistry.matchedPath(ctx));
        String endpoint = ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                && claim.service() != null ? claim.service().externalKey() : null;
        return servedBy(endpoint, routed);
    }

    private static List<RequestResourceMembers.Resource> servedBy(String endpoint,
                                                                  List<RequestResourceMembers.Resource> resources) {
        return endpoint == null ? resources : resources.stream().filter(resource -> resource.endpoint() == null
                || resource.endpoint().equals(endpoint)).toList();
    }

    /**
     * The resources that apply to a request routed at {@code path}: one with a {@code route} applies only to a request
     * routed at that path, which the router matched it on and no member of its body can change, and so to no call
     * that is not an HTTP request of its own ({@code path} null), as a state machine's task to its integrated service.
     */
    private static List<RequestResourceMembers.Resource> routedAt(List<RequestResourceMembers.Resource> resources,
                                                                  String path) {
        if (resources == null || resources.stream().allMatch(resource -> resource.route() == null)) {
            return resources;
        }
        return resources.stream().filter(resource -> resource.route() == null || resource.route().equals(path))
                .toList();
    }

    /**
     * Whether an ARN fits the format of a type of the namespace the resource does not read, which the table gives as
     * lying within every one of its own that it fits ({@code narrowerFormats}): an endpoint group's ARN under its
     * accelerator's, {@code accelerator/<id>/listener/...}, is the endpoint group's, not the accelerator's.
     */
    private static boolean narrowerFormat(String arn, List<String> types,
                                          Map<String, RequestResourceMembers.ArnFormat> formats) {
        List<RequestResourceMembers.ArnFormat> fits = types.stream().map(formats::get)
                .filter(format -> format != null && format.pattern().matcher(arn).matches()).toList();
        // A type checked without its qualifier takes the longer ARNs of its versions and aliases on purpose.
        if (fits.isEmpty() || fits.stream().anyMatch(RequestResourceMembers.ArnFormat::unqualified)) {
            return false;
        }
        return formats.entrySet().stream().anyMatch(other -> !types.contains(other.getKey())
                && fits.stream().allMatch(own -> own.narrower().contains(other.getKey()))
                && other.getValue().pattern().matcher(arn).matches());
    }

    /**
     * Whether a resource marked {@code whenDefault} or {@code unlessDefault} applies: the one without the variable when
     * its member is absent or names the default resource of its type, which the service gives ({@code findDefault}),
     * the other otherwise; true for a resource marked neither. With no service, only an absent member is the default.
     */
    private static boolean onDefault(RequestResourceMembers.Resource resource, Map<String, String> form, JsonNode body,
                                     Map<String, RequestResourceMembers.ArnFormat> formats, String region,
                                     StoredResourceArns stored) {
        Map<String, String> pair = resource.whenDefault().isEmpty() ? resource.unlessDefault() : resource.whenDefault();
        if (pair.isEmpty()) {
            return true;
        }
        Map.Entry<String, String> member = pair.entrySet().iterator().next();
        RequestResourceMembers.ArnFormat format = formats.get(member.getValue());
        List<String> given = isNull(body, new RequestResourceMembers.Member(member.getKey(), false)) ? List.of()
                : values(form, body, new RequestResourceMembers.Member(member.getKey(), false));
        String value = given.isEmpty() ? "" : given.getFirst();
        if (format != null && format.pattern().matcher(value).matches()) {
            value = format.variable(value);
        }
        Optional<String> fallback = stored == null ? Optional.empty() : stored.findDefault(member.getValue(), region);
        boolean isDefault = value.isEmpty() || fallback.map(arn -> format != null && format.pattern().matcher(arn).matches()
                ? format.variable(arn) : arn).filter(value::equals).isPresent();
        return resource.whenDefault().isEmpty() != isDefault;
    }

    /**
     * Whether each member the resource is named {@code when} has one of its values and no member it is named
     * {@code unless} has one of those, an empty one for absent, or given a JSON null that the resource reads as no
     * value of its own, as a handler reading it with {@code asText(null)} does (Cloud Map's {@code NamespaceId}). A
     * field of each of a list's structures holds for each of them apart, as {@link #found} reads them.
     */
    private static boolean applies(RequestResourceMembers.Resource resource, Map<String, String> form, JsonNode body,
                                   Map<String, RequestResourceMembers.ArnFormat> formats) {
        return holds(resource, false, member -> first(resource, form, body, member, formats));
    }

    /**
     * Whether each member the resource is named {@code when} by, among those that are a field of each of a list's
     * structures or among the others as {@code elementWise} says, has one of its values as {@code read} reads it, and
     * none it is named {@code unless} by has one of those ({@link #among}).
     */
    private static boolean holds(RequestResourceMembers.Resource resource, boolean elementWise,
                                 UnaryOperator<String> read) {
        for (Map.Entry<String, List<String>> member : resource.when().entrySet()) {
            if (RequestResourceMembers.elementWise(member.getKey()) == elementWise
                    && !among(member.getValue(), read.apply(member.getKey()))) {
                return false;
            }
        }
        for (Map.Entry<String, List<String>> member : resource.unless().entrySet()) {
            if (RequestResourceMembers.elementWise(member.getKey()) == elementWise
                    && among(member.getValue(), read.apply(member.getKey()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a request's {@code given} value is one of {@code values}: the same text, or, for a flag's {@code true} or
     * {@code false}, the same flag letter case aside, as a handler reads it: a Redshift GetClusterCredentials sending
     * {@code AutoCreate=TRUE} creates its user as one sending {@code true} does. The one reading of a value both this
     * table's conditions and the authorized-actions table's flags ({@code IamAuthorizedActions.Companion#setTo}) use.
     */
    public static boolean among(List<String> values, String given) {
        return values.contains(given) || given != null
                && values.stream().anyMatch(value -> FLAG_VALUES.contains(value) && value.equalsIgnoreCase(given));
    }

    private static String first(RequestResourceMembers.Resource resource, Map<String, String> form, JsonNode body,
                                String member, Map<String, RequestResourceMembers.ArnFormat> formats) {
        RequestResourceMembers.Member read = RequestResourceMembers.conditionMember(member);
        return givesNone(form, body, read) ? "" : given(resource, form, body, read, formats).getFirst();
    }

    /**
     * Whether a request gives {@code member} no value: none, an empty first one, or a JSON null on its path. The one
     * reading of a member left out, for a resource named {@code when} it is {@code [null]} ({@link #applies}) and for
     * a default ({@link #defaulted}).
     */
    private static boolean givesNone(Map<String, String> form, JsonNode body, RequestResourceMembers.Member member) {
        return nullOnPath(body, member) || values(form, body, member).stream().findFirst().orElse("").isEmpty();
    }

    /**
     * Whether each field of {@code element}, one of a list's structures, the resource is named {@code when} by has one
     * of its values and none it is named {@code unless} by has one of those, an empty one for absent or a JSON null.
     */
    private static boolean appliesTo(RequestResourceMembers.Resource resource, Map<String, String> form,
                                     Element element) {
        return holds(resource, true, member -> element.first(form,
                RequestResourceMembers.listed(RequestResourceMembers.conditionMember(member)).list().field()));
    }

    /**
     * One of a list's structures: where a form gives its fields ({@code prefix}, {@code Name.member.N.}) and the path
     * the table names them under ({@code path}, {@code Name[].}), or the body's structure ({@code node}).
     */
    private record Element(String prefix, String path, JsonNode node) {

        /** The first value it gives {@code field}, any deep, or {@code ""} for none or a JSON null. */
        String first(Map<String, String> form, RequestResourceMembers.Member field) {
            List<String> values = new ArrayList<>();
            if (node == null) {
                addFormValues(values, form, prefix, path, field);
            } else if (!nullOnPath(node, field)) {
                addElement(values, node, field);
            }
            return values.isEmpty() ? "" : values.getFirst();
        }
    }

    /**
     * Each of the structures of the list {@code member} reads each of ({@link RequestResourceMembers#listed}), past the
     * structures before it: in a form, from 1 to the first the request gives nothing of, whichever of its fields the
     * others give, or each a {@link ReadPastAGap} numbers; each a body's list holds.
     */
    private static List<Element> elements(Map<String, String> form, JsonNode body,
                                          RequestResourceMembers.Member member) {
        RequestResourceMembers.Listed listed = RequestResourceMembers.listed(member);
        String name = listed.name();
        List<Element> elements = new ArrayList<>();
        if (form instanceof ReadPastAGap read) {
            for (AwsQueryLists.IndexedMember element : read.members(name, name)) {
                elements.add(new Element(element.prefix() + ".", name + "[].", null));
            }
        } else if (!form.isEmpty()) {
            Set<String> given = form instanceof Ec2Form ec2 ? ec2.elements : AwsQueryLists.members(form.keySet(), name,
                    null).stream().map(AwsQueryLists.IndexedMember::prefix).collect(Collectors.toSet());
            String key = name + ".member.";
            for (int i = 1; given.contains(key + i); i++) {
                elements.add(new Element(key + i + ".", name + "[].", null));
            }
        } else if (body != null) {
            JsonNode node = body;
            for (RequestResourceMembers.Member structure : listed.structures()) {
                node = node.path(structure.name());
            }
            if (node.isObject() && node.path(listed.list().name()).isArray()) {
                for (JsonNode element : node.path(listed.list().name())) {
                    elements.add(new Element(null, null, element));
                }
            }
        }
        return elements;
    }

    /**
     * The values a request gives a member, and, for a member that may give an ARN of a type instead of its name, that
     * type's one variable of such an ARN.
     */
    private static List<String> given(RequestResourceMembers.Resource resource, Map<String, String> form,
                                      JsonNode body, RequestResourceMembers.Member member,
                                      Map<String, RequestResourceMembers.ArnFormat> formats) {
        RequestResourceMembers.ArnFormat named = arnOf(resource, member.path(), formats);
        List<String> values = values(form, body, member);
        return named == null ? values : values.stream()
                .map(value -> named.pattern().matcher(value).matches() ? named.variable(value) : value).toList();
    }

    /** The values of a member, a JSON null, or one in an element of a list, giving none. */
    private static List<String> namingNoneWhenNull(Map<String, String> form, JsonNode body,
                                                   RequestResourceMembers.Member member) {
        if (member.eachElement()) {
            return eachElement(form, body, member, "").stream().filter(value -> !value.isEmpty()).toList();
        }
        return isNull(body, member) ? List.of() : values(form, body, member);
    }

    /**
     * Each value the strings {@code given} of a member hold, split at the separator the resource's table gives the
     * member ({@code separated}) and stripped, blank ones dropped: a spot fleet's
     * {@code subnet-1234abcdeexample1, subnet-0987cdef6example2}; a string holding nothing but blanks between its
     * separators as it is, as its handler takes it ({@code ,} names the subnet {@code ,}); {@code given} as it is for
     * a member given none.
     */
    private static List<String> separated(RequestResourceMembers.Resource resource,
                                          RequestResourceMembers.Member member, List<String> given) {
        String separator = resource.separated().get(member.path());
        if (separator == null) {
            return given;
        }
        return given.stream().flatMap(value -> {
            List<String> parts = Arrays.stream(value.split(Pattern.quote(separator), -1)).map(String::strip)
                    .filter(part -> !part.isEmpty()).toList();
            return parts.isEmpty() ? Stream.of(value) : parts.stream();
        }).toList();
    }

    /** The format of the type whose ARN a member of the resource may give instead of its name; null for none. */
    private static RequestResourceMembers.ArnFormat arnOf(RequestResourceMembers.Resource resource, String member,
                                                          Map<String, RequestResourceMembers.ArnFormat> formats) {
        String type = resource.arnOf().get(member);
        return type == null ? null : formats.get(type);
    }

    /**
     * The ARN a request gives for a name in a member of the resource that may give one and fills none of its
     * variables, which puts the resource in that ARN's account and Region (a rule on the default event bus of the
     * account the bus's ARN names); null for none. A member filling a variable puts each resource it names in the
     * account and Region of the ARN it gives for it, as {@link #fill} reads it.
     */
    private static AwsArnUtils.Arn arnGiven(RequestResourceMembers.Resource resource, Map<String, String> form,
                                            JsonNode body, Map<String, RequestResourceMembers.ArnFormat> formats) {
        Set<String> filled = new HashSet<>();
        resource.fill().values().forEach(member -> filled.add(member.path()));
        for (String member : resource.arnOf().keySet()) {
            if (filled.contains(member)) {
                continue;
            }
            RequestResourceMembers.ArnFormat named = arnOf(resource, member, formats);
            for (String value : values(form, body, new RequestResourceMembers.Member(member, false))) {
                if (named.pattern().matcher(value).matches()) {
                    return AwsArnUtils.parse(value);
                }
            }
        }
        return null;
    }

    /** The ARN formats of the operation's namespace, the part of {@code <namespace>:<Operation>} before its colon. */
    private static Map<String, RequestResourceMembers.ArnFormat> formats(RequestResourceMembers.Table table,
                                                                       String operation) {
        return table.formats().getOrDefault(operation.substring(0, operation.indexOf(':')), Map.of());
    }

    /**
     * The ARNs of a type the request names through the variables it fills: one for each value of a list member,
     * none when it gives none of them. A value that is itself an ARN of the type names that resource, and the others
     * in the same list their own, as a handler taking a name or an ARN for each reads them (CodeBuild's
     * {@code BatchGetProjects}); for a type of several variables it also gives the variable it fills its own value
     * there, beside what the request's other members fill, as a handler may read the one or the other (an ECS
     * service ARN of another cluster than the request's names that service and the one of its name in that cluster). They are in the account the resource's account member gives, and none when that
     * member holds no account id; in the request's without one, or with a JSON null for it. A resource that member
     * puts in another account than the caller's is named as an ARN the request gives is ({@link #addNamed}): as the
     * caller's resource of that name too, whichever its handler acts on, unless {@code stored} says its service acts
     * on it in that account. An ARN given for a name puts the
     * resource in that ARN's account and Region, the caller's and the request's where it leaves them empty, as its
     * handler then acts on the caller's resource of that name, and it is named as an ARN the request gives is; for
     * a member naming one resource for each of a list's structures, each in the account and Region of the ARN its
     * structure gives, the request's for a name (a {@code PutEvents} entry, on the bus it names). Each value is read
     * without the type's own path when it begins with one, as Route 53 returns its ids ({@code /hostedzone/Z1} names
     * hosted zone {@code Z1}). A value filling a {@code ...WithoutLeadingSlash} variable is a Parameter Store name
     * instead, read as {@link #asVariable} reads it, and one filling a variable its format takes without one leading
     * {@code /} ({@code withoutLeadingSlash}) is read without it, as an SSM service setting's {@code /ssm/x} is
     * {@code servicesetting/ssm/x}. A name filling a variable its service stores in lower case ({@code lowercased}) fills
     * it so, an RDS {@code PROD} as {@code prod}, as the resource is stored; an ARN a request gives keeps its
     * spelling, so one for the name as an older build stored it still names that. A value rendered past a type's format, when its service checks
     * the type without a qualifier, is cut where the format ends, as an ARN given is. A variable no member fills
     * takes the value the resource gives it {@code fixed}. A type
     * whose service mints an id after its name is the caller's resource {@code stored} finds under that name, or
     * else has that id open. A member the request leaves out that names its service's default of another type
     * ({@code defaults}) fills its variable from the ARN of that default, which {@code stored} gives in the caller's
     * account: an ECS service a request names with no cluster is on the default cluster. A resource whose
     * {@code region} member gives its Region is the one the others name, in that Region ({@link #inItsRegion}).
     * A resource of two or more variables, one or more filled from fields of each of a JSON list's structures, names
     * one resource for each structure, each from its own fields (a BatchDescribeEntities entry's {@code Catalog} and
     * {@code EntityId}) beside what the request names outside the list, so each is read from the request with that
     * structure alone in its list, as a request of one entry is: a StartChangeSet change naming no entity, as one
     * creating it does, is checked on the catalog's open entity beside those the other changes name.
     */
    private static void fill(Set<String> arns, RequestResourceMembers.Resource resource,
                             Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form,
                             JsonNode body, String partition, String region, String accountId,
                             StoredResourceArns stored, Map<String, Map<String, Set<String>>> givenArns) {
        String entries = sharedList(resource);
        if (entries != null && body != null && body.isObject() && body.path(entries).isArray()
                && body.path(entries).size() > 1) {
            for (JsonNode entry : body.path(entries)) {
                ObjectNode alone = JsonNodeFactory.instance.objectNode();
                alone.setAll((ObjectNode) body);
                alone.putArray(entries).add(entry);
                fill(arns, resource, formats, form, alone, partition, region, accountId, stored, givenArns);
            }
            return;
        }
        if (resource.region() != null) {
            inItsRegion(arns, resource, formats, form, body, partition, region, accountId, stored, givenArns);
            return;
        }
        RequestResourceMembers.ArnFormat format = formats.get(resource.types().getFirst());
        String account = accountOf(resource, form, body, accountId);
        if (account == null) {
            return;
        }
        AwsArnUtils.Arn fromRequest = arnGiven(resource, form, body, formats);
        List<Filling> fillings = new ArrayList<>(List.of(new Filling(resource.fixed(), fromRequest)));
        // The path of the nested catalog the request names goes before the variable the catalog says it does.
        String inCatalog = resource.catalog() == null || resource.catalog().variable() == null ? null
                : catalogId(resource, form, body).path();
        // A member that is a JSON null names none, as a request leaving it out and as a handler reading it with
        // asText(null) does: an EventBridge rule with a null EventBusName is on the default bus, and an EMR request
        // with a null ClusterId names no cluster of its own.
        boolean given = false;
        for (Map.Entry<String, RequestResourceMembers.Member> variable : resource.fill().entrySet()) {
            List<String> values = separated(resource, variable.getValue(),
                    namingNoneWhenNull(form, body, variable.getValue())).stream()
                    .filter(value -> !asAnother(resource, variable.getValue(), value, givenArns, formats))
                    .map(value -> variable.getKey().endsWith(WITHOUT_LEADING_SLASH)
                            ? asVariable(variable.getKey(), value)
                            : format != null && format.withoutLeadingSlash().contains(variable.getKey())
                            ? withoutLeadingSlash(value)
                            : format != null && format.lowercased().contains(variable.getKey())
                            && !AwsArnUtils.isArn(value) ? value.toLowerCase(Locale.ROOT)
                            : withoutTypePath(value, resource.types().getFirst()))
                    // A variable named Encoded and the shape its member holds is in the ARN as its service encodes it.
                    .map(value -> !variable.getKey().startsWith(ENCODED) ? value
                            : stored != null ? stored.encoded(variable.getKey(), value)
                            : StoredResourceArns.percentEncoded(value, false))
                    .map(value -> resource.partialArn() ? completed(value, variable.getValue(), resource, formats,
                            format, partition, region, accountId) : value)
                    .toList();
            // An element of a list naming no resource names its service's default where the member's documentation
            // says its service uses it then ({@code defaults}): a PutEvents entry with no bus.
            String elementDefault = resource.defaults().get(variable.getValue().path());
            if (variable.getValue().eachElement() && elementDefault != null && stored != null
                    && resource.fill().size() == 1) {
                List<String> elements = eachElement(form, body, variable.getValue(), "");
                if (elements.contains("")) {
                    stored.findDefault(elementDefault, region).ifPresent(arns::add);
                }
            }
            // A member the request leaves out naming its service's default of another type then fills the variable
            // from that resource's ARN: an ECS service of a request with no cluster is on the default cluster. A
            // list's elements each name their own (above), so a list of none names nothing (a PutEvents of no
            // entries).
            String defaulted = variable.getValue().eachElement() ? null
                    : resource.defaults().get(variable.getValue().path());
            Optional<String> fallback = values.isEmpty() && defaulted != null && formats.containsKey(defaulted)
                    && stored != null && account.equals(accountId) ? stored.findDefault(defaulted, region)
                    : Optional.empty();
            if (fallback.isPresent()) {
                values = List.of(fallback.get());
            }
            RequestResourceMembers.ArnFormat named = fallback.isPresent() ? formats.get(defaulted)
                    : arnOf(resource, variable.getValue().path(), formats);
            if (values.isEmpty()) {
                continue;
            }
            given = true;
            List<String> asArns = fromRequest != null ? List.of() : values.stream()
                    .filter(value -> !isArnOf(named, value) && format.pattern().matcher(value).matches()).toList();
            asArns.forEach(value -> addNamed(arns, format.checked(value), format.awsOwned(), resource.inItsAccount(),
                    partition, region, accountId, stored));
            if (resource.fill().size() == 1) {
                values = values.stream().filter(value -> !asArns.contains(value)).toList();
                if (values.isEmpty()) {
                    return;
                }
            }
            List<Filling> next = new ArrayList<>();
            for (Filling filling : fillings) {
                for (String value : values) {
                    // The type's own ARN, for a type of several variables, names that resource and gives this variable
                    // its value too, beside what the request's other members fill: a handler may read the one or the
                    // other (an ECS service ARN of another cluster than the request's).
                    next.add(isArnOf(named, value)
                            ? filling.with(variable.getKey(), named.variable(value), AwsArnUtils.parse(value))
                            : asArns.contains(value)
                            ? filling.with(variable.getKey(), format.variable(value, variable.getKey()),
                                    AwsArnUtils.parse(value))
                            : filling.with(variable.getKey(), inCatalog != null
                                    && variable.getKey().equals(resource.catalog().variable())
                                    ? inCatalog + "/" + value : value, null));
                }
            }
            fillings = next;
        }
        if (!resource.fill().isEmpty() && !given) {
            // A request leaving out every member naming the resource names none, unless a member's documentation says
            // its service uses its default then ({@code defaults}, above).
            return;
        }
        for (Map.Entry<String, List<String>> variable : resource.oneOf().entrySet()) {
            fillings = fillings.stream().flatMap(filling -> variable.getValue().stream()
                    .map(value -> filling.with(variable.getKey(), value, null))).toList();
        }
        for (Filling filling : fillings) {
            AwsArnUtils.Arn from = filling.from();
            if (from == null && (account.equals(accountId) || resource.accountOnly())) {
                arns.add(withId(format.checked(render(format.format(), filling.variables(), partition, region,
                        account)), format, resource.types().getFirst(), filling.variables(),
                        account.equals(accountId) ? stored : null, region));
            } else if (from == null) {
                // Another account's resource the account member names is named as an ARN the request gives is: in
                // that account and as the caller's of that name, whichever its handler acts on.
                addNamed(arns, withId(format.checked(render(format.format(), filling.variables(), partition, region,
                        account)), format, resource.types().getFirst(), filling.variables(), null, region),
                        format.awsOwned(), resource.inItsAccount(), partition, region, accountId, stored);
            } else {
                addNamed(arns, withId(format.checked(render(format.format(), filling.variables(), from.partition(),
                        from.region().isEmpty() ? region : from.region(),
                        from.accountId().isEmpty() ? accountId : from.accountId())), format,
                        resource.types().getFirst(), filling.variables(), null, region), format.awsOwned(),
                        resource.inItsAccount(), partition,
                        region, accountId, stored);
            }
        }
    }

    /**
     * The list of a body's own a variable of a resource of two or more is filled from a field of each structure of,
     * any deep; null for none.
     */
    private static String sharedList(RequestResourceMembers.Resource resource) {
        if (resource.fill().size() < 2) {
            return null;
        }
        return resource.fill().values().stream()
                .filter(member -> member.list() && member.field() != null && !member.field().list()
                        && !member.field().map())
                .map(RequestResourceMembers.Member::name).sorted().findFirst().orElse(null);
    }

    /**
     * The ARN of a resource whose one variable is a name after its path ({@code user/<path><name>}): the name the
     * member filling it gives, after the path its {@code path} member gives, the root {@code /} where it gives none, as
     * a create names what it makes; none when the request gives no name. A resource the request {@code renames} is the
     * one the member it names gives, as {@code stored} finds it in the caller's account, or under the root path where
     * it finds none, with the name and the path the request gives each in place of its own, in that resource's
     * partition and account; none when the request names no resource to rename.
     */
    private static void pathed(Set<String> arns, RequestResourceMembers.Resource resource,
                               Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form,
                               JsonNode body, String partition, String region, String accountId,
                               StoredResourceArns stored) {
        String type = resource.types().getFirst();
        RequestResourceMembers.ArnFormat format = formats.get(type);
        Map.Entry<String, RequestResourceMembers.Member> variable = resource.fill().entrySet().iterator().next();
        String name = firstGiven(form, body, variable.getValue());
        String path = firstGiven(form, body, resource.path());
        if (resource.renames() == null) {
            if (name != null) {
                arns.add(format.checked(render(format.format(), Map.of(variable.getKey(), underPath(path) + name),
                        partition, region, accountId)));
            }
            return;
        }
        String renamed = firstGiven(form, body, resource.renames());
        if (renamed == null) {
            return;
        }
        String held = (stored == null ? Optional.<String>empty() : stored.find(type, List.of(renamed), region))
                .filter(arn -> format.pattern().matcher(arn).matches())
                .orElseGet(() -> format.checked(render(format.format(), Map.of(variable.getKey(), renamed), partition,
                        region, accountId)));
        AwsArnUtils.Arn source = AwsArnUtils.parse(held);
        String own = format.variable(held);
        String ownPath = own.endsWith("/" + renamed) ? "/" + own.substring(0, own.length() - renamed.length()) : "/";
        arns.add(format.checked(render(format.format(), Map.of(variable.getKey(),
                underPath(path == null ? ownPath : path) + (name == null ? renamed : name)), source.partition(), region,
                source.accountId())));
    }

    /**
     * A catalog ID as a request's catalog member gives it ({@link RequestResourceMembers.Catalog}): the account it
     * leads with, none when it leads with none, and the path of nested catalogs after it, none for an ID naming an
     * account alone ({@code 123456789012} and {@code s3tablescatalog/<bucket>} of
     * {@code 123456789012:s3tablescatalog/<bucket>}). Both are none for a request naming no catalog.
     */
    private record CatalogId(String account, String path) {
    }

    /** The catalog ID the request's catalog member gives ({@link CatalogId}). */
    private static CatalogId catalogId(RequestResourceMembers.Resource resource, Map<String, String> form,
                                       JsonNode body) {
        String catalog = firstGiven(form, body, resource.catalog().member());
        if (catalog == null) {
            return new CatalogId(null, null);
        }
        Matcher leading = CATALOG_ACCOUNT.matcher(catalog);
        if (!leading.matches()) {
            return new CatalogId(null, catalog);
        }
        String path = leading.group(2);
        return new CatalogId(leading.group(1), path == null || path.isEmpty() ? null : path);
    }

    /** The first value a request gives a member, none for a JSON null or an empty one. */
    private static String firstGiven(Map<String, String> form, JsonNode body, RequestResourceMembers.Member member) {
        return namingNoneWhenNull(form, body, member).stream().filter(value -> !value.isEmpty()).findFirst()
                .orElse(null);
    }

    /**
     * A path as it precedes a name in a variable holding both: without its leading {@code /} and with a trailing one,
     * the root {@code /} as nothing ({@code /team/} as {@code team/}).
     */
    private static String underPath(String path) {
        if (path == null || path.isBlank() || "/".equals(path)) {
            return "";
        }
        String inner = path.startsWith("/") ? path.substring(1) : path;
        return inner.endsWith("/") ? inner : inner + "/";
    }

    /**
     * The value of a member of a {@code partialArn} type as an ARN: one giving its account and resource
     * ({@code 123456789012:function:my-function}), or its Region too, completed in the request's partition and, where
     * it leaves the Region out, the request's; one giving the resource alone ({@code function:my-function}) in the
     * caller's account too; as given otherwise, a name or a whole ARN. A member that may give the ARN of another type
     * ({@code arnOf}) is completed as that type's.
     */
    static String completed(String value, RequestResourceMembers.Member member,
                            RequestResourceMembers.Resource resource,
                            Map<String, RequestResourceMembers.ArnFormat> formats,
                            RequestResourceMembers.ArnFormat format, String partition, String region,
                            String accountId) {
        RequestResourceMembers.ArnFormat named = arnOf(resource, member.path(), formats);
        RequestResourceMembers.ArnFormat type = named == null ? format : named;
        String[] parts = type.format().split(":", 6);
        int variable = parts.length < 6 ? -1 : parts[5].indexOf("${");
        if (variable <= 0) {
            return value;
        }
        String word = parts[5].substring(0, variable);
        Matcher partial = PARTIAL_ARN.matcher(value);
        String arn;
        if (partial.matches() && partial.group(3).startsWith(word)) {
            arn = new AwsArnUtils.Arn(partition, parts[2], partial.group(1) == null ? region : partial.group(1),
                    partial.group(2), partial.group(3)).toString();
        } else if (value.startsWith(word) && value.length() > word.length()) {
            arn = new AwsArnUtils.Arn(partition, parts[2], region, accountId, value).toString();
        } else {
            return value;
        }
        return type.pattern().matcher(arn).matches() ? arn : value;
    }

    /**
     * The value as the variable takes it: a variable named for leaving out the leading {@code /} takes a Parameter
     * Store name without the whitespace around it, which a put drops, and without one leading {@code /}, as an SSM
     * parameter's ARN names {@code /team/x} as {@code parameter/team/x}. A name of two leading slashes keeps the
     * second, and a name beginning {@code /parameter/} keeps that, being no type path.
     */
    static String asVariable(String variable, String value) {
        if (!variable.endsWith(WITHOUT_LEADING_SLASH)) {
            return value;
        }
        return withoutLeadingSlash(value.strip());
    }

    /** The value without one leading {@code /}. */
    static String withoutLeadingSlash(String value) {
        return value.startsWith("/") ? value.substring(1) : value;
    }

    /** The value without a leading {@code /<type>/}, the path a service may return an id of that type under. */
    static String withoutTypePath(String value, String type) {
        String path = "/" + type + "/";
        return value.length() > path.length() && value.startsWith(path) ? value.substring(path.length()) : value;
    }

    /**
     * The ARNs of a resource in the Region its {@code region} member gives: those its other members name, found in the
     * request's Region, each in that one. A multi-Region KMS key has one key ID in every Region, so the replica a
     * request names by its {@code PrimaryRegion} is the key its {@code KeyId} names there. None when the member gives no
     * Region name, which its handler refuses.
     */
    private static void inItsRegion(Set<String> arns, RequestResourceMembers.Resource resource,
                                    Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form,
                                    JsonNode body, String partition, String region, String accountId,
                                    StoredResourceArns stored, Map<String, Map<String, Set<String>>> givenArns) {
        List<String> given = isNull(body, resource.region()) ? List.of() : values(form, body, resource.region());
        if (given.isEmpty() || !REGION_NAME.matcher(given.getFirst()).matches()) {
            return;
        }
        Set<String> named = new LinkedHashSet<>();
        fill(named, resource.withRegion(null), formats, form, body, partition, region, accountId, stored,
                givenArns);
        named.stream().map(AwsArnUtils::parse)
                .map(arn -> new AwsArnUtils.Arn(arn.partition(), arn.service(), given.getFirst(), arn.accountId(),
                        arn.resource()).toString())
                .forEach(arns::add);
    }

    /**
     * The account the resource is in: the one its account member gives, the request's without one or with a JSON null
     * for it; null when that member holds no account id, which its handler refuses. A resource in a catalog is in the
     * account its catalog ID leads with ({@link RequestResourceMembers.Catalog}), the request's for one leading with
     * none or a request naming none.
     */
    private static String accountOf(RequestResourceMembers.Resource resource, Map<String, String> form, JsonNode body,
                                    String accountId) {
        if (resource.catalog() != null) {
            String account = catalogId(resource, form, body).account();
            return account != null ? account : accountId;
        }
        if (resource.account() == null) {
            return accountId;
        }
        List<String> given = isNull(body, resource.account()) ? List.of() : values(form, body, resource.account());
        if (given.isEmpty()) {
            return accountId;
        }
        return ACCOUNT_ID.matcher(given.getFirst()).matches() ? given.getFirst() : null;
    }

    /**
     * The resource of a type whose ARN is all an id its service mints, named by the members the table gives it
     * ({@code find}), when the request gives each one value: the caller's resource {@code stored} finds under those
     * values in the Region, or else its ARN with that id open, as for a create; in the account its account member gives
     * when it has one, which {@code stored} finds the resource of as {@code findInAccount}; none when it leaves one out
     * or gives it a JSON null, which its handler reads as none. A find by one list member finds each of its values
     * (ECS's {@code taskDefinitions[]}).
     */
    private static void found(Set<String> arns, RequestResourceMembers.Resource resource,
                              Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form,
                              JsonNode body, String partition, String region, String accountId,
                              StoredResourceArns stored) {
        RequestResourceMembers.Listed listed = resource.find().size() == 1
                ? RequestResourceMembers.listed(resource.find().getFirst()) : null;
        if (listed != null) {
            String account = accountOf(resource, form, body, accountId);
            if (account == null) {
                return;
            }
            RequestResourceMembers.Member find = resource.find().getFirst();
            if (!RequestResourceMembers.elementWiseMembers(resource.when(), resource.unless()).isEmpty()) {
                // Each structure of the list its own: a config naming a template by its name, giving no id of it.
                for (Element element : elements(form, body, find)) {
                    String value = element.first(form, listed.list().field());
                    if (!value.isEmpty() && appliesTo(resource, form, element)) {
                        foundOne(arns, resource.types().getFirst(), List.of(find.path()), List.of(value), Map.of(),
                                formats, partition, region, account, accountId, stored);
                    }
                }
                return;
            }
            for (String value : values(form, body, resource.find().getFirst())) {
                foundOne(arns, resource.types().getFirst(), List.of(resource.find().getFirst().path()),
                        List.of(value), Map.of(), formats, partition, region, account, accountId, stored);
            }
            return;
        }
        List<String> names = new ArrayList<>();
        for (RequestResourceMembers.Member member : resource.find()) {
            List<String> values = values(form, body, member);
            if (isNull(body, member) || values.size() != 1) {
                if (stored != null) {
                    stored.findByMembers(resource.types().getFirst(), List.of(), region);
                }
                return;
            }
            names.add(values.getFirst());
        }
        String account = accountOf(resource, form, body, accountId);
        if (account == null) {
            return;
        }
        Map<String, String> filled = new HashMap<>();
        resource.fill().forEach((variable, member) -> filled.put(variable,
                names.get(resource.find().indexOf(member))));
        foundOne(arns, resource.types().getFirst(), resource.find().stream().map(RequestResourceMembers.Member::path)
                .toList(), names, filled, formats, partition, region, account, accountId, stored);
    }

    /**
     * The resource of the type {@code stored} finds by the values of the members in the account, or else its ARN with
     * the variables {@code filled} gives filled (an access entry's cluster) and the others open.
     */
    private static void foundOne(Set<String> arns, String type, List<String> members, List<String> names,
                                 Map<String, String> filled, Map<String, RequestResourceMembers.ArnFormat> formats,
                                 String partition, String region, String account, String accountId,
                                 StoredResourceArns stored) {
        Optional<String> found = stored == null ? Optional.empty()
                : account.equals(accountId) ? stored.findByMembers(type, members, names, region)
                : stored.findInAccount(type, names, account, region);
        arns.add(found.orElseGet(() -> render(formats.get(type).format(), filled, partition, region, account)));
    }

    /**
     * The resources of the types a request names through a member naming another of its service's own, which runs on
     * them, is in them or reaches them ({@code through}), for each value the request gives it: the ARNs
     * {@code stored} gives for the caller's resource of that name, or, where the resource is {@code described}, the
     * ARN of the one that resource records in that member of its description (an SQS message move task's source
     * queue); none for a value naming no such resource, which its handler refuses.
     */
    private static void through(Set<String> arns, RequestResourceMembers.Resource resource,
                                Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form,
                                JsonNode body, String region, StoredResourceArns stored) {
        if (stored == null || isNull(body, resource.through())) {
            return;
        }
        for (String value : values(form, body, resource.through())) {
            List<String> found = resource.described() == null ? stored.through(resource.through().path(), value, region)
                    : stored.described(resource.through().path(), value, resource.described(), body, region)
                            .stream().toList();
            found.stream()
                    .filter(arn -> resource.types().stream().map(formats::get)
                            .anyMatch(format -> format.pattern().matcher(arn).matches()))
                    .forEach(arns::add);
        }
    }

    /** Whether a member that may give an ARN of a type instead of its name gives one. */
    private static boolean isArnOf(RequestResourceMembers.ArnFormat named, String value) {
        return named != null && named.pattern().matcher(value).matches();
    }

    /**
     * The resources the statements a {@code statement} resource reads name, as the service parses each: for one of
     * the resource's verb, the first of its types, most variables first, whose every variable the parse names by the
     * word the table gives it (a DynamoDB index's {@code TableName} and {@code IndexName} by its {@code table} and
     * {@code index}, else its table); none for another verb, a statement the service cannot parse, or no service.
     */
    private static void statement(Set<String> arns, RequestResourceMembers.Resource resource,
                                  Map<String, RequestResourceMembers.ArnFormat> formats, Map<String, String> form,
                                  JsonNode body, String partition, String region, String accountId,
                                  StoredResourceArns stored) {
        if (stored == null) {
            return;
        }
        List<String> types = resource.types().stream()
                .sorted(Comparator.comparingLong((String type) -> VARIABLE.matcher(formats.get(type).format())
                        .results().count()).reversed()).toList();
        for (String value : values(form, body, resource.statement())) {
            Optional<StoredResourceArns.Statement> parsed = stored.statement(value);
            if (parsed.isEmpty() || !resource.verb().equals(parsed.get().verb())) {
                continue;
            }
            for (String type : types) {
                Map<String, String> filling = new LinkedHashMap<>();
                VARIABLE.matcher(formats.get(type).format()).results().map(match -> match.group(1))
                        .filter(resource.names()::containsKey)
                        .forEach(variable -> Optional.ofNullable(parsed.get().names()
                                .get(resource.names().get(variable))).ifPresent(name -> filling.put(variable, name)));
                if (filling.keySet().containsAll(resource.names().keySet().stream().filter(variable ->
                        formats.get(type).format().contains("${" + variable + "}")).toList())) {
                    arns.add(formats.get(type).checked(render(formats.get(type).format(), filling, partition, region,
                            accountId)));
                    break;
                }
            }
        }
    }

    /**
     * The ARN of a resource the namespace's service stores under the name the request gives: the one {@code stored}
     * finds the caller's resource of that name under in the Region.
     *
     * <p>The service is asked for every type of the namespace, not only for the ones whose ARN carries an id it
     * mints, so a service may answer for a type whose ARN it does not mint: a key an alias names is the key the
     * alias points at. Any type's ARN, of one variable or several, is the one the service reads it as when it
     * resolves it to a resource it stores under another spelling ({@link StoredResourceArns#resolveStoredArn}): an
     * AppConfig environment a name names is that environment's id, a CodeArtifact PyPI package a name names is its
     * normalized name, as AWS writes it in the ARN. A type whose service follows its name with an id it mints has
     * that id open when the service stores none, one whose service follows it with characters it mints those
     * characters open (a secret's {@code -??????}, as a create names the secret it makes), and any other type's is
     * as rendered.
     */
    private static String withId(String arn, RequestResourceMembers.ArnFormat format, String type,
                                 Map<String, String> filling, StoredResourceArns stored, String region) {
        if (stored != null && filling.size() == 1) {
            Optional<String> found = stored.find(type, List.of(filling.values().iterator().next()), region);
            if (found.isPresent()) {
                return found.get();
            }
        }
        if (stored != null) {
            Optional<String> resolved = stored.resolveStoredArn(arn);
            if (resolved.isPresent()) {
                return resolved.get();
            }
        }
        if (format.minted()) {
            return arn + "/*";
        }
        return format.mintedSuffix() != null ? arn + format.mintedSuffix() : arn;
    }

    /**
     * Whether a body gives the member a JSON null, which a handler reading it with {@code asText(null)} reads as
     * none (ECR's {@code registryId}, its caller's registry then; EventBridge's {@code EventBusName}, the default bus).
     */
    private static boolean isNull(JsonNode body, RequestResourceMembers.Member member) {
        return body != null && body.isObject() && body.path(member.name()).isNull();
    }

    /**
     * As {@link #isNull}, for the member a condition reads, any deep: whether a body gives it, or a structure it is a
     * field of, a JSON null.
     */
    private static boolean nullOnPath(JsonNode body, RequestResourceMembers.Member member) {
        JsonNode node = body;
        for (RequestResourceMembers.Member step = member; step != null && !step.list(); step = step.field()) {
            if (node == null || !node.isObject()) {
                return false;
            }
            node = node.path(step.name());
            if (node.isNull()) {
                return true;
            }
        }
        return false;
    }

    /**
     * The ARN of the namespace's resource of {@code type} named by {@code id}, the one variable of its format past
     * partition, Region and account, as a request naming the resource by its id gives it.
     */
    public static String idArn(String namespace, String type, String id, String partition, String region,
                               String accountId) {
        return idArn(RequestResourceMembers.table().formats().get(namespace).get(type).format(), id, partition, region,
                accountId);
    }

    private static String idArn(String format, String id, String partition, String region, String accountId) {
        Map<String, String> filling = new HashMap<>();
        VARIABLE.matcher(format).results().map(match -> match.group(1)).forEach(variable -> filling.put(variable, id));
        return render(format, filling, partition, region, accountId);
    }

    /**
     * The ARN of the namespace's resource of {@code type} in {@code region} and {@code accountId}, each other variable
     * of its format past the partition taking its value in {@code filling}, or else {@code *}.
     */
    public static String filledArn(String namespace, String type, Map<String, String> filling, String partition,
                                   String region, String accountId) {
        return render(RequestResourceMembers.table().formats().get(namespace).get(type).format(), filling, partition,
                region, accountId);
    }

    /**
     * The ARN of the namespace's resource of {@code type}, each of its {@code variables} taking its value in
     * {@code filling}, the Region and account those of {@code region} and {@code accountId} it leaves out, in the
     * partition {@code partitionOf} gives the Region it takes; null when it leaves out another variable, or when a
     * Region or account it is given would move the ARN's other parts (a {@code PeerRegion} of
     * {@code eu-west-1:111111111111:vpc/x} is no Region).
     */
    public static String filledArn(String namespace, String type, Set<String> variables, Map<String, String> filling,
                                   String region, String accountId, UnaryOperator<String> partitionOf) {
        Map<String, String> others = new HashMap<>(filling);
        String arnRegion = others.remove("Region");
        String arnAccount = others.remove("Account");
        if (!others.keySet().containsAll(variables.stream()
                .filter(variable -> !"Region".equals(variable) && !"Account".equals(variable)).toList())) {
            return null;
        }
        arnRegion = arnRegion == null ? region : arnRegion;
        arnAccount = arnAccount == null ? accountId : arnAccount;
        String arn = filledArn(namespace, type, others, partitionOf.apply(arnRegion), arnRegion, arnAccount);
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return parsed.region().equals(arnRegion) && parsed.accountId().equals(arnAccount) ? arn : null;
    }

    /**
     * The ARN a structure key's {@code structure} gives, each variable of the key's type filled by the field of it the
     * key's {@code fill} names, as {@link #filledArn(String, String, Set, Map, String, String, UnaryOperator)} fills
     * it (a peering connection's {@code AccepterVpcInfo}, the accepter VPC in its own Region and account); null when
     * the structure is absent or leaves a field out.
     */
    static String structureArn(String namespace, RequestResourceMembers.ResourceKey spec, JsonNode structure,
                               String region, String accountId, UnaryOperator<String> partitionOf) {
        if (structure == null || !structure.isObject()) {
            return null;
        }
        Map<String, String> filling = new HashMap<>();
        spec.fill().forEach((variable, field) -> {
            String value = RecordMembers.scalar(structure, field);
            if (value != null && !value.isBlank()) {
                filling.put(variable, value);
            }
        });
        return filling.size() != spec.fill().size() ? null
                : filledArn(namespace, spec.arn(), spec.fill().keySet(), filling, region, accountId, partitionOf);
    }

    /**
     * The ARN of the resource a record of one of the namespace's types gives in its {@code described} member, as
     * botocore names it, filled by the structure key the table reads from that member of the type's record
     * ({@link #structureArn}: a peering connection's {@code AccepterVpcInfo}, by {@code ec2:AccepterVpc}, the accepter
     * VPC in its own Region and account); {@code held} gives the record of a type the caller holds, null for none.
     * Empty when no type's structure key reads that member, the caller holds no record of such a type, or the
     * structure leaves out a field the ARN needs.
     */
    public static Optional<String> describedArn(String namespace, String described, Function<String, Object> held,
                                                String region, String accountId, UnaryOperator<String> partitionOf) {
        for (Map.Entry<String, Map<String, RequestResourceMembers.ResourceKey>> type : RequestResourceMembers.table()
                .resourceKeys().getOrDefault(namespace, Map.of()).entrySet()) {
            for (RequestResourceMembers.ResourceKey key : type.getValue().values()) {
                Object record = key.member().equals(described) && !key.fill().isEmpty() ? held.apply(type.getKey())
                        : null;
                if (record != null) {
                    return Optional.ofNullable(structureArn(namespace, key,
                            RecordMembers.member(RecordMembers.tree(record), described), region, accountId,
                            partitionOf));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The ARN of the namespace's resource of {@code type} in {@code region} and {@code accountId}, each other variable
     * of its format past the partition taking its value in {@code filling}, an empty one included (an npm package with
     * no scope "has the empty string for the namespace field"); empty when the table gives the namespace no such type
     * or {@code filling} leaves one of its variables out, so the caller names nothing rather than every resource.
     */
    public static Optional<String> namedArn(String namespace, String type, Map<String, String> filling,
                                            String partition, String region, String accountId) {
        RequestResourceMembers.ArnFormat format = RequestResourceMembers.table().formats()
                .getOrDefault(namespace, Map.of()).get(type);
        return format == null ? Optional.empty() : namedArn(format.format(), filling, partition, region, accountId);
    }

    /**
     * The values {@code arn} gives the variables of {@code format}, an ARN format of a generated table
     * ({@code arn:${Partition}:kafka:${Region}:${Account}:cluster/${ClusterName}/${ClusterUuid}}), by the variable's
     * name, each as short as the ARN allows; empty when the format does not describe the ARN. What {@link #namedArn}
     * fills a related format with.
     */
    public static Optional<Map<String, String>> variablesOf(String format, String arn) {
        return arn == null ? Optional.empty() : RequestResourceMembers.variables(format, arn);
    }

    /**
     * The id the ARN {@code arn} names its resource of the namespace's {@code type} by: the value it gives the one
     * variable of the type's generated ARN format past its partition, Region and account. Empty when the format does
     * not describe the ARN, or has no such single variable.
     */
    public static Optional<String> idOf(String namespace, String type, String arn) {
        String format = typeFormats(namespace).get(type);
        return format == null ? Optional.empty() : variablesOf(format, arn).flatMap(variables -> {
            List<String> own = variables.keySet().stream().filter(variable -> !PLACED.contains(variable)).toList();
            return own.size() == 1 ? Optional.ofNullable(variables.get(own.getFirst())) : Optional.empty();
        });
    }

    /**
     * The ARN of the resource of {@code namespace}'s {@code type} whose id is {@code id}, in the partition, Region and
     * account given: the type's generated format with its one variable past its partition, Region and account taking
     * the id, as {@link #idOf} reads it back. Empty for a type of no format, or of another number of such variables.
     */
    public static Optional<String> arnOf(String namespace, String type, String id, String partition, String region,
                                         String accountId) {
        String format = typeFormats(namespace).get(type);
        if (format == null) {
            return Optional.empty();
        }
        List<String> own = VARIABLE.matcher(format).results().map(match -> match.group(1))
                .filter(variable -> !PLACED.contains(variable)).distinct().toList();
        return own.size() == 1 ? namedArn(format, Map.of(own.getFirst(), id), partition, region, accountId)
                : Optional.empty();
    }

    /**
     * The ARN a generated table's {@code format} gives in {@code region} and {@code accountId}, each other variable of
     * it past the partition taking its value in {@code filling}; empty when {@code filling} leaves one of its variables
     * out, so the caller names nothing rather than every resource.
     */
    public static Optional<String> namedArn(String format, Map<String, String> filling, String partition,
                                            String region, String accountId) {
        if (!VARIABLE.matcher(format).results().map(match -> match.group(1))
                .allMatch(variable -> PLACED.contains(variable) || filling.containsKey(variable))) {
            return Optional.empty();
        }
        return Optional.of(render(format, filling, partition, region, accountId));
    }

    /**
     * Whether {@code arn} is the ARN a request of the operation names by giving {@code id} in its top-level
     * {@code member}, which the table reads as the one variable of a resource it fills: an SSM
     * {@code UpdateServiceSetting} giving {@code SettingId} as {@code /ssm/x} names
     * {@code arn:aws:ssm:<region>:<account>:servicesetting/ssm/x}, in the ARN's own partition, Region and account.
     */
    static boolean namesFilled(String operation, String member, String id, String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return false;
        }
        AwsArnUtils.Arn given = AwsArnUtils.parse(arn);
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        Map<String, RequestResourceMembers.ArnFormat> formats = table.formats()
                .getOrDefault(operation.substring(0, operation.indexOf(':')), Map.of());
        for (RequestResourceMembers.Resource resource : table.operations().getOrDefault(operation, List.of())) {
            if (resource.types().size() != 1 || resource.fill().size() != 1) {
                continue;
            }
            Map.Entry<String, RequestResourceMembers.Member> variable = resource.fill().entrySet().iterator().next();
            RequestResourceMembers.Member read = variable.getValue();
            RequestResourceMembers.ArnFormat format = formats.get(resource.types().getFirst());
            if (format == null || !read.name().equals(member) || read.list() || read.field() != null || read.map()) {
                continue;
            }
            String filled = format.withoutLeadingSlash().contains(variable.getKey()) ? withoutLeadingSlash(id) : id;
            if (render(format.format(), Map.of(variable.getKey(), filled), given.partition(), given.region(),
                    given.accountId()).equalsIgnoreCase(arn)) {
                return true;
            }
        }
        return false;
    }

    /** The format with each variable replaced once: the partition, Region and account, a value, or else {@code *}. */
    private static String render(String format, Map<String, String> filling, String partition, String region,
                                 String accountId) {
        Matcher variable = VARIABLE.matcher(format);
        boolean path = isPath(format);
        StringBuilder arn = new StringBuilder();
        while (variable.find()) {
            String value = switch (variable.group(1)) {
                case "Partition" -> partition;
                case "Region" -> region;
                case "Account" -> accountId;
                default -> filling.containsKey(variable.group(1))
                        ? spelled(variable.group(1), filling.get(variable.group(1)), path) : "*";
            };
            variable.appendReplacement(arn, Matcher.quoteReplacement(value));
        }
        return variable.appendTail(arn).toString();
    }

    /** Whether a format's resource is a path, as API Gateway's are: {@code ::/restapis/${RestApiId}}. */
    private static boolean isPath(String format) {
        String[] parts = format.split(":", 6);
        return parts.length == 6 && parts[5].startsWith("/");
    }

    /**
     * A value as its variable holds it: URL-encoded, in SigV4 canonical form, for a variable the format names
     * {@code UrlEncoded...}, as AWS names a tagged API Gateway resource {@code /tags/<UrlEncodedResourceARN>}; with its
     * {@code %} and {@code /} escaped in a path, so a value given as one segment of it cannot pass for more than one;
     * as given otherwise.
     */
    private static String spelled(String variable, String value, boolean path) {
        if (variable.startsWith(URL_ENCODED)) {
            return SigV4Canonicalization.uriEncode(value);
        }
        return path ? value.replace("%", "%25").replace("/", "%2F") : value;
    }

    /**
     * An ARN the request names: as given, and, when it names another partition, account or Region than the
     * request's, as each resource of that name in the request's partition, in the ARN's account or the caller's and
     * the ARN's Region or the request's, whichever its handler acts on. An ARN with no account or Region keeps none,
     * and one of a type AWS owns ({@code awsOwned}) its account, {@code aws}, which is no caller's. One naming another
     * account whose resource {@code stored} says the service acts on there (an OAM sink a link is made to, a RAM
     * invitation sent to the caller) is that resource alone. When the service resolves the complete ARN to a stored
     * resource, that stored ARN alone is checked: a layer version in its own coordinates, or the secret a full or
     * partial ARN names in the ARN's Region, as its handler reads it.
     */
    private static void addNamed(Set<String> arns, String arn, boolean awsOwned, String partition, String region,
                                 String accountId, StoredResourceArns stored) {
        addNamed(arns, arn, awsOwned, false, partition, region, accountId, stored);
    }

    /**
     * {@link #addNamed}, for a resource the table reads in the account its ARN names where {@code inItsAccount}: an ARN
     * of another account then names that account's resource alone, in each Region it would name otherwise, and never
     * the caller's of that name, the resource its service acts on being that account's.
     */
    private static void addNamed(Set<String> arns, String arn, boolean awsOwned, boolean inItsAccount,
                                 String partition, String region, String accountId, StoredResourceArns stored) {
        if (stored != null) {
            Optional<String> resolved = stored.resolveStoredArn(arn);
            if (resolved.isPresent()) {
                arns.add(resolved.get());
                return;
            }
        }
        arns.add(arn);
        if (!AwsArnUtils.isArn(arn)) {
            return;
        }
        AwsArnUtils.Arn named = AwsArnUtils.parse(arn);
        if (!awsOwned && stored != null && !named.accountId().isEmpty() && !named.accountId().equals(accountId)
                && stored.reachedInItsAccount(arn, accountId)) {
            return;
        }
        List<String> accounts = named.accountId().isEmpty() || awsOwned || inItsAccount ? List.of(named.accountId())
                : List.of(named.accountId(), accountId);
        List<String> regions = named.region().isEmpty() ? List.of("") : List.of(named.region(), region);
        for (String account : accounts) {
            for (String inRegion : regions) {
                arns.add(new AwsArnUtils.Arn(partition, named.service(), inRegion, account, named.resource()).toString());
            }
        }
    }

    /** A request's form as the table reads it ({@link #readForm}), its located members overlaid. */
    private static Map<String, String> queryForm(RequestResourceMembers.Table table, String operation,
                                                 Map<String, String> sent, ContainerRequestContext ctx,
                                                 Map<String, String> labels) {
        return readForm(table, operation, located(table, operation, sent, ctx, labels));
    }

    /**
     * A form as the table reads it: EC2's wire members normalized, and, for an operation whose lists a handler may read
     * through {@link AwsQueryLists}, marked so they are read as it does, the widest a handler reads a list, so no
     * member one takes escapes the check: one the table gives botocore's name of the members of a list for
     * ({@code queryLists}), as Redshift's GetClusterCredentials reads its {@code DbGroups}, and one of a namespace
     * whose handler reads every list so ({@link #READ_PAST_A_GAP}).
     */
    private static Map<String, String> readForm(RequestResourceMembers.Table table, String operation,
                                                Map<String, String> sent) {
        Map<String, String> form = ec2Query(table, operation, sent);
        Map<String, String> lists = operation == null ? null : table.queryLists().get(operation);
        boolean pastAGap = operation != null && (lists != null
                || READ_PAST_A_GAP.contains(operation.substring(0, operation.indexOf(':') + 1)));
        return form.isEmpty() || !pastAGap ? form : new ReadPastAGap(form, lists == null ? Map.of() : lists);
    }

    /**
     * A Query form whose handler reads each list through {@link AwsQueryLists}: every member the request numbers, in
     * the order the indexes read, as spelled, past a gap and in each spelling, {@code List.member.N}, {@code List.N}
     * and, for a list botocore names the members of ({@code queryLists}, by the list's path, {@code []} after each list
     * it passes through), {@code List.Name.N}: GetClusterCredentials' {@code DbGroups.DbGroup.N}, as an SDK sends it.
     * Two spellings of one index are two members, as the handler reads both.
     */
    private static final class ReadPastAGap extends HashMap<String, String> {

        private final Map<String, String> lists;

        ReadPastAGap(Map<String, String> form, Map<String, String> lists) {
            super(form);
            this.lists = Map.copyOf(lists);
        }

        /** The numbered members of the list at {@code key}, whose path the table names it by is {@code path}. */
        List<AwsQueryLists.IndexedMember> members(String key, String path) {
            return AwsQueryLists.members(keySet(), key, lists.get(path));
        }
    }

    /**
     * An EC2 Query form, its members under the names the reader takes them by, with each element of a list of
     * structures the request sends anything of, under those names ({@code LaunchTemplateConfigs.member.2.Overrides
     * .member.1}). Its lists of structures are read as they are normalized, from 1 to the first element the request
     * sends nothing of, so an element giving none of the members read does not hide the ones after it: a CreateFleet
     * override naming an instance type alone, before one naming a subnet.
     */
    private static final class Ec2Form extends HashMap<String, String> {
        private final Set<String> elements = new HashSet<>();

        Ec2Form(Map<String, String> form) {
            super(form);
        }
    }

    /** Normalize only generated EC2 wire members; JSON task inputs keep their SDK names. */
    private static Map<String, String> ec2Query(RequestResourceMembers.Table table, String operation,
                                               Map<String, String> sent) {
        Map<RequestResourceMembers.Member, String> members = table.ec2Query().get(operation);
        if (sent.isEmpty() || members == null) {
            return sent;
        }
        Ec2Form form = new Ec2Form(sent);
        // Ignore forged SDK/Query spellings the EC2 handler itself does not read.
        members.keySet().forEach(member -> form.keySet().removeIf(
                key -> key.equals(member.name()) || key.startsWith(member.name() + ".")));
        Set<String> sentUnder = sentUnder(sent);
        members.forEach((member, wire) -> fromWire(sent, sentUnder, form, member, List.of(wire.split("\\.")), "", ""));
        return form;
    }

    /**
     * Each prefix a form sends a parameter under, up to and with a dot ({@code LaunchTemplateConfigs.2.} and
     * {@code LaunchTemplateConfigs.2.Overrides.3.} for {@code LaunchTemplateConfigs.2.Overrides.3.SubnetId}), read
     * once, so finding a list's elements takes one lookup each rather than a pass over the form.
     */
    private static Set<String> sentUnder(Map<String, String> sent) {
        Set<String> prefixes = new HashSet<>();
        for (String key : sent.keySet()) {
            for (int dot = key.indexOf('.'); dot >= 0; dot = key.indexOf('.', dot + 1)) {
                prefixes.add(key.substring(0, dot + 1));
            }
        }
        return prefixes;
    }

    /**
     * Puts each value of a member a form sends under its EC2 wire names, a list's elements as {@code Name.N}, under
     * the member's own, {@code Name.member.N}, as the reader takes it: RunInstances'
     * {@code NetworkInterface.1.SecurityGroupId.2} as {@code NetworkInterfaces.member.1.Groups.member.2}. A list is
     * read as the EC2 handler reads it, from 1 to its first missing element.
     */
    private static void fromWire(Map<String, String> sent, Set<String> sentUnder, Map<String, String> form,
                                 RequestResourceMembers.Member member, List<String> wire, String from, String to) {
        String sentKey = from + wire.getFirst();
        String formKey = to + member.name();
        List<String> rest = wire.subList(1, wire.size());
        if (!member.list()) {
            fromWireAt(sent, sentUnder, form, member.field(), rest, sentKey, formKey);
            return;
        }
        // An element of a list of structures is sent when any of its fields is (sentUnder).
        for (int index = 1; member.field() == null ? sent.containsKey(sentKey + "." + index)
                : sentUnder.contains(sentKey + "." + index + "."); index++) {
            if (member.field() != null && form instanceof Ec2Form ec2) {
                ec2.elements.add(formKey + ".member." + index);
            }
            fromWireAt(sent, sentUnder, form, member.field(), rest, sentKey + "." + index,
                    formKey + ".member." + index);
        }
    }

    private static void fromWireAt(Map<String, String> sent, Set<String> sentUnder, Map<String, String> form,
                                   RequestResourceMembers.Member field, List<String> wire, String sentKey,
                                   String formKey) {
        if (field == null) {
            if (sent.containsKey(sentKey)) {
                form.put(formKey, sent.get(sentKey));
            }
        } else {
            fromWire(sent, sentUnder, form, field, wire, sentKey + ".", formKey + ".");
        }
    }

    /**
     * The values of the member {@code member} an ARN of {@code operation} is read from; for a request leaving it out,
     * the first instance of each header of its raw message standing in for it, where the table gives any
     * ({@link RequestResourceMembers.HeaderArn}): SES v2's {@code FromEmailAddressIdentityArn} has two,
     * {@code X-SES-SOURCE-ARN} and {@code X-SES-FROM-ARN}, each naming an identity the send uses. A member such a
     * header stands in for is left out where the request gives it nothing but a JSON null or blank values, as the send
     * reads it, taking the header's ARN in place of one it has no non-blank value of.
     */
    private static List<String> arnValues(String operation, Map<String, String> form, JsonNode body,
                                          RequestResourceMembers.Member member) {
        List<String> values = values(form, body, member);
        Map<RequestResourceMembers.Member, List<String>> headersIn = new LinkedHashMap<>();
        for (RequestResourceMembers.HeaderArn header : RequestResourceMembers.table().headerArns()
                .getOrDefault(operation, List.of())) {
            if (header.arn().equals(member)) {
                headersIn.computeIfAbsent(header.in(), in -> new ArrayList<>()).add(header.header());
            }
        }
        boolean nulled = form.isEmpty() && body != null && member.field() == null
                && body.path(member.name()).isNull();
        if (headersIn.isEmpty() || !nulled && values.stream().anyMatch(value -> !value.isBlank())) {
            return values;
        }
        Set<String> named = new LinkedHashSet<>();
        headersIn.forEach((in, headers) -> {
            for (String raw : values(form, body, in)) {
                named.addAll(MimeMessages.firstHeaders(raw, headers));
            }
        });
        return List.copyOf(named);
    }

    /**
     * The non-empty strings a request gives a member, read as its handler reads them: a form's parameter, or its
     * list numbered under {@code member} from 1 to the first missing (each member, for a {@link ReadPastAGap}), or a
     * body's value, as text whether a string, a number, a boolean or a null, and a list member's only from a list, a
     * single value giving none. A member with a field gives that field of its structure, or of each of its list's
     * structures.
     */
    private static List<String> values(Map<String, String> form, JsonNode body, RequestResourceMembers.Member member) {
        List<String> values = new ArrayList<>();
        if (!form.isEmpty()) {
            addFormValues(values, form, "", "", member);
        } else if (body != null && body.isObject()) {
            addBodyValues(values, body, member);
        }
        return values;
    }

    /**
     * The value of a field of each of a list's structures, {@code absent} for one that gives none or a JSON null, as
     * a handler reading it with {@code asText(null)} does: a body's list, or a form's list numbered from 1 to the
     * first structure it gives nothing of, or each it numbers for a {@link ReadPastAGap}; none for no list.
     */
    private static List<String> eachElement(Map<String, String> form, JsonNode body,
                                            RequestResourceMembers.Member member, String absent) {
        List<String> values = new ArrayList<>();
        if (form instanceof ReadPastAGap read) {
            for (AwsQueryLists.IndexedMember element : read.members(member.name(), member.name())) {
                List<String> found = new ArrayList<>();
                add(found, form.get(element.prefix() + "." + member.field().name()));
                values.add(found.isEmpty() ? absent : found.getFirst());
            }
        } else if (!form.isEmpty()) {
            String key = member.name() + ".member.";
            for (int i = 1; hasElement(form, key + i + "."); i++) {
                List<String> found = new ArrayList<>();
                add(found, form.get(key + i + "." + member.field().name()));
                values.add(found.isEmpty() ? absent : found.getFirst());
            }
        } else if (body != null && body.isObject() && body.path(member.name()).isArray()) {
            for (JsonNode element : body.path(member.name())) {
                List<String> found = new ArrayList<>();
                JsonNode value = element.path(member.field().name());
                if (!value.isNull()) {
                    addValue(found, value);
                }
                values.add(found.isEmpty() ? absent : found.getFirst());
            }
        }
        return values;
    }

    /** Whether a form gives anything of a list's structure under {@code prefix}. */
    private static boolean hasElement(Map<String, String> form, String prefix) {
        return form.keySet().stream().anyMatch(key -> key.startsWith(prefix));
    }

    /**
     * A form's values of a member under {@code prefix}: each element of a list from 1 to the first that does not
     * give the member, or its field, as a handler loops over them; for an {@link Ec2Form}'s list of structures, each
     * element from 1 to the first the request sends nothing of, one not giving the field giving nothing; for a
     * {@link ReadPastAGap}, each element it numbers, one that does not give the field giving nothing. {@code path} is
     * where the table names the member's parent ({@code ""}, {@code List[].}), which a {@link ReadPastAGap} finds the
     * name botocore gives a list's members by.
     */
    private static void addFormValues(List<String> values, Map<String, String> form, String prefix, String path,
                                      RequestResourceMembers.Member member) {
        if (member.map()) {
            return;
        }
        String key = prefix + member.name();
        String at = path + member.name();
        if (!member.list()) {
            if (member.field() == null) {
                add(values, form.get(key));
            } else {
                addFormValues(values, form, key + ".", at + ".", member.field());
            }
            return;
        }
        if (form instanceof ReadPastAGap read) {
            for (AwsQueryLists.IndexedMember element : read.members(key, at)) {
                if (member.field() == null) {
                    add(values, form.get(element.prefix()));
                } else {
                    addFormValues(values, form, element.prefix() + ".", at + "[].", member.field());
                }
            }
            return;
        }
        for (int i = 1; given(form, key + ".member." + i, member.field()); i++) {
            if (member.field() == null) {
                add(values, form.get(key + ".member." + i));
            } else {
                addFormValues(values, form, key + ".member." + i + ".", at + "[].", member.field());
            }
        }
    }

    /** Whether a form gives a list's element, or the field of it that is read, any deep. */
    private static boolean given(Map<String, String> form, String element, RequestResourceMembers.Member field) {
        if (field == null) {
            return form.containsKey(element);
        }
        if (form instanceof Ec2Form ec2) {
            return ec2.elements.contains(element);
        }
        StringBuilder key = new StringBuilder(element);
        for (RequestResourceMembers.Member step = field; step != null; step = step.list() ? null : step.field()) {
            key.append('.').append(step.name()).append(step.list() ? ".member.1" : "");
        }
        return form.containsKey(key.toString());
    }

    /** A body's selector values, traversing structures, array elements and map values. */
    private static void addBodyValues(List<String> values, JsonNode node, RequestResourceMembers.Member member) {
        JsonNode value = node.get(member.name());
        if (value == null) {
            return;
        }
        if (member.map()) {
            // A map's keys name what its values describe (DynamoDB's RequestItems, keyed by table); a field of its
            // values, what each names.
            if (value.isObject() && member.field() == null) {
                value.propertyNames().iterator().forEachRemaining(key -> add(values, key));
            } else if (value.isObject()) {
                for (JsonNode element : value) {
                    addElement(values, element, member.field());
                }
            }
        } else if (!member.list()) {
            addElement(values, value, member.field());
        } else if (value.isArray()) {
            for (JsonNode element : value) {
                addElement(values, element, member.field());
            }
        }
    }

    private static void addElement(List<String> values, JsonNode element, RequestResourceMembers.Member field) {
        if (field == null) {
            addValue(values, element);
        } else if (element.isObject()) {
            addBodyValues(values, element, field);
        }
    }

    /**
     * A body's value as text, as a handler's {@code asText()} reads it, a null as {@code null}, and nothing for a
     * structure, which a handler reads as blank.
     */
    private static void addValue(List<String> values, JsonNode value) {
        if (value.isValueNode()) {
            add(values, JsonNodes.asText(value));
        }
    }

    private static void add(List<String> values, String value) {
        if (value != null && !value.isBlank()) {
            values.add(value);
        }
    }
}
