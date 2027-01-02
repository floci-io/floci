package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.RequestPathLabels;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.StoredResourceArnsByNamespace;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Constructs the target resource ARN for a request so the policy evaluator
 * can match it against Resource patterns in policy documents.
 *
 * Returns {@code *} when the resource cannot be determined, which matches
 * permissive wildcard policies.
 */
@ApplicationScoped
public class ResourceArnBuilder {

    private final ObjectMapper objectMapper;
    /**
     * Looked up lazily through a provider, to read the ARN a resource the request-resources table names by a name its
     * service follows with a minted id, or by members its minted ARN does not hold, is stored under: this builder is
     * constructed by the enforcement filter, which the services themselves do not depend on, and a direct injection
     * would close that loop.
     */
    private final StoredResourceArnsByNamespace arnProviders;
    /**
     * Looked up lazily as well, to read a path's labels as the namespace's handlers read them where the router's
     * normalized path gives them otherwise (an S3 key's own slashes).
     */
    private final Instance<RequestPathLabels> requestPathLabels;

    @Inject
    public ResourceArnBuilder(ObjectMapper objectMapper, Instance<StoredResourceArns> storedResourceArns,
                              Instance<RequestPathLabels> requestPathLabels) {
        this.objectMapper = objectMapper;
        this.arnProviders = new StoredResourceArnsByNamespace(storedResourceArns);
        this.requestPathLabels = requestPathLabels;
    }

    public ResourceArnBuilder(ObjectMapper objectMapper, Instance<StoredResourceArns> storedResourceArns) {
        this(objectMapper, storedResourceArns, null);
    }

    public ResourceArnBuilder() {
        this(JacksonConfig.jsonMapper());
    }

    public ResourceArnBuilder(ObjectMapper objectMapper) {
        this(objectMapper, null);
    }

    public String build(String credentialScope, ContainerRequestContext ctx,
                        String region, String accountId) {
        List<String> list = buildResources(credentialScope, ctx, region, accountId);
        return list.isEmpty() ? "*" : list.getFirst();
    }

    public List<String> buildResources(String credentialScope, ContainerRequestContext ctx,
                                       String region, String accountId) {
        return buildResources(credentialScope, ctx, region, accountId, AwsRegions.partitionFor(region));
    }

    /**
     * The resources a request is checked against, minted in {@code partition}, the request's, as its service mints its
     * own, so a Region no partition publishes gets the deployment's partition rather than {@code aws}.
     */
    public List<String> buildResources(String credentialScope, ContainerRequestContext ctx,
                                       String region, String accountId, String partition) {
        return buildResources(credentialScope, null, ctx, region, accountId, partition);
    }

    /**
     * The resources a request is checked against, {@code operation} the one it is dispatched as, as
     * {@code <namespace>:<Operation>}: the resources its request names for that operation (see
     * {@link RequestResources}), and {@code *} without one.
     */
    public List<String> buildResources(String credentialScope, String operation, ContainerRequestContext ctx,
                                       String region, String accountId, String partition) {
        return resources(credentialScope, operation, ctx, null, region, accountId, partition);
    }

    /**
     * The resources each entry of a request whose entries AWS authorizes one by one names, in the order of its
     * entries, each read as {@link #buildResources} reads the request with that entry as its only one (see
     * {@link RequestResources#entryRequests}); null for any other request.
     */
    public List<List<String>> eachEntryResources(String credentialScope, String operation, String action,
                                                 ContainerRequestContext ctx, String region, String accountId,
                                                 String partition) {
        List<ObjectNode> entries = RequestResources.entryRequests(operation, action, ctx);
        return entries == null ? null : entries.stream()
                .map(entry -> resources(credentialScope, operation, ctx, entry, region, accountId, partition))
                .toList();
    }

    /** As {@link #buildResources}, the request's JSON body being {@code entryBody}, or its own where that is null. */
    private List<String> resources(String credentialScope, String operation, ContainerRequestContext ctx,
                                   JsonNode entryBody, String region, String accountId, String partition) {
        if (credentialScope == null) {
            return List.of("*");
        }
        return namedResources(credentialScope, operation, ctx, entryBody, region, accountId, partition);
    }

    /**
     * The resources a request of a namespace this builder has no branch for names, from the vendored table of
     * request resources (see {@link RequestResources}); {@code *} when it names none, or the operation is not one
     * the namespace serves ({@link #servedUnder}). A resource whose service mints an id after its name, or as all of
     * its ARN, is the one the operation's namespace's {@link StoredResourceArns} finds under that name or the members
     * naming it. A label of the request's path is read as the serving namespace's {@link RequestPathLabels} reads it,
     * where it reads one otherwise.
     */
    private List<String> namedResources(String credentialScope, String operation, ContainerRequestContext ctx,
                                        JsonNode entryBody, String region, String accountId, String partition) {
        if (!servedUnder(credentialScope, operation)) {
            return List.of("*");
        }
        StoredResourceArns stored = storedResourceArns(operation.substring(0, operation.indexOf(':')));
        Map<String, String> labels = labels(credentialScope, ctx);
        List<String> named = entryBody == null
                ? RequestResources.of(operation, ctx, partition, region, accountId, stored, labels)
                : RequestResources.of(operation, ctx, entryBody, partition, region, accountId, stored, labels);
        return named.isEmpty() ? List.of("*") : named;
    }

    /**
     * Whether a request served under {@code credentialScope} calls {@code operation}, as
     * {@code <namespace>:<Operation>}: one of the scope's own, or the one its operation of that name is authorized as
     * under another namespace ({@link IamAuthorizedActions#authorizingNamespace(String, String)}), as the Jobs data
     * plane's StartCommandExecution, served under {@code iotjobsdata}, is {@code iot:StartCommandExecution}.
     */
    private static boolean servedUnder(String credentialScope, String operation) {
        if (operation == null) {
            return false;
        }
        if (operation.startsWith(credentialScope + ":")) {
            return true;
        }
        String name = operation.substring(operation.indexOf(':') + 1);
        return operation.equals(IamAuthorizedActions.authorizingNamespace(credentialScope, name) + ":" + name);
    }

    /**
     * The checks an operation AWS authorizes by actions its request's parts each take is made of, each action on the
     * resources its part names (see {@link RequestResources#targets}), read as {@link #buildResources} reads the
     * others: KMS's ReEncrypt, a DynamoDB transaction's items or PartiQL statements. Empty for every other operation.
     */
    public List<RequestResources.Target> targets(String credentialScope, String operation, ContainerRequestContext ctx,
                                                 String region, String accountId, String partition) {
        if (credentialScope == null || !servedUnder(credentialScope, operation)
                || !RequestResources.reads(operation)) {
            return List.of();
        }
        return RequestResources.targets(operation, ctx, partition, region, accountId,
                storedResourceArns(operation.substring(0, operation.indexOf(':'))), labels(credentialScope, ctx));
    }

    /**
     * The launches a request makes from things it names whose resources the table checks as another action (see
     * {@link RequestResources#launches}): CreateFleet's, each config's launch template's resources as
     * {@code ec2:RunInstances}. Empty for every other operation.
     */
    public List<RequestResources.Launch> launches(String credentialScope, String operation,
                                                  ContainerRequestContext ctx, String region, String accountId,
                                                  String partition) {
        if (credentialScope == null || !servedUnder(credentialScope, operation)
                || !RequestResources.reads(operation)) {
            return List.of();
        }
        return RequestResources.launches(operation, ctx, partition, region, accountId,
                storedResourceArns(operation.substring(0, operation.indexOf(':'))));
    }

    /**
     * The resources a request reaches through a thing it names that its route checks as an action of its own (see
     * {@link RequestResources#routed}): a Converse naming one of some models' cross-Region inference profiles, the
     * account's default project as {@code bedrock:InvokeModel}. Empty for every other operation.
     */
    public List<RequestResources.Routed> routedChecks(String credentialScope, String operation,
                                                      ContainerRequestContext ctx, String region, String accountId,
                                                      String partition) {
        if (credentialScope == null || !servedUnder(credentialScope, operation)
                || !RequestResources.routes(operation)) {
            return List.of();
        }
        return RequestResources.routed(operation, ctx, partition, region, accountId,
                        storedResourceArns(operation.substring(0, operation.indexOf(':'))), labels(credentialScope, ctx))
                .stream().filter(reached -> reached.action() != null).toList();
    }

    /**
     * The labels of the request's path, as the route it was routed by gives them, each read as the namespace's
     * {@link RequestPathLabels} reads it where it reads one otherwise.
     */
    private Map<String, String> labels(String credentialScope, ContainerRequestContext ctx) {
        Map<String, String> labels = IamActionRegistry.pathLabels(credentialScope, ctx);
        RequestPathLabels read = requestPathLabels(credentialScope);
        Map<String, String> otherwise = read == null ? Map.of() : read.labels(ctx, labels);
        if (otherwise.isEmpty()) {
            return labels;
        }
        Map<String, String> merged = new HashMap<>(labels);
        merged.putAll(otherwise);
        return Map.copyOf(merged);
    }

    /**
     * The registered reader of the namespace's path labels; null when there is none, a reader naming no namespace
     * serving none.
     */
    private RequestPathLabels requestPathLabels(String namespace) {
        if (requestPathLabels == null || requestPathLabels.isUnsatisfied()) {
            return null;
        }
        for (RequestPathLabels read : requestPathLabels) {
            if (namespace != null && namespace.equals(read.namespace())) {
                return read;
            }
        }
        return null;
    }

    /**
     * The requests the service of {@code operation}, the one the request is dispatched as, makes to another service as
     * the caller on what the resources it is checked on hold (see {@link RequestResources#forwarded}), each resource
     * looked up in its own service's stored state; none when the table gives the operation none.
     */
    public List<RequestResources.Forwarded> forwarded(String operation, List<String> resources, String accountId) {
        if (operation == null || operation.indexOf(':') < 0) {
            return List.of();
        }
        return RequestResources.forwarded(operation, resources, accountId,
                storedResourceArns(operation.substring(0, operation.indexOf(':'))), this::storedResourceArns);
    }

    /**
     * The checks the JSON request for {@code operation}, as {@code <namespace>:<Operation>}, needs when made directly
     * ({@link RequestChecks#of}), what it names found in its namespace's stored state, for a call a service makes to
     * another as a role, which is no HTTP request of its own.
     */
    public List<RequestChecks.Check> requestChecks(String operation, JsonNode request, String partition, String region,
                                                   String accountId) {
        return requestChecks(operation, request, partition, region, accountId, null);
    }

    /** As {@link #requestChecks(String, JsonNode, String, String, String)}, {@code roles} finding the roles it passes. */
    public List<RequestChecks.Check> requestChecks(String operation, JsonNode request, String partition, String region,
                                                   String accountId, PassedRoleLookups roles) {
        return requestChecks(operation, SentRequest.json(request), partition, region, accountId, roles);
    }

    /**
     * As {@link #requestChecks(String, JsonNode, String, String, String, PassedRoleLookups)}, for a JSON request or a
     * Query request's form ({@link SentRequest}).
     */
    public List<RequestChecks.Check> requestChecks(String operation, SentRequest request, String partition,
                                                   String region, String accountId, PassedRoleLookups roles) {
        return RequestChecks.of(operation, request, partition, region, accountId,
                storedResourceArns(operation.substring(0, operation.indexOf(':'))), roles);
    }

    /**
     * Whether the service of {@code namespace} acts on the resource {@code arn} names in the account the ARN names,
     * another than the caller's {@code accountId}, as its {@link StoredResourceArns#reachedInItsAccount} answers, so
     * whether the caller may use it is that service's handler's to answer; false when the namespace registers no
     * finder.
     */
    public boolean reachedInItsAccount(String namespace, String arn, String accountId) {
        if (!AwsArnUtils.isArn(arn)) {
            return false;
        }
        String owner = AwsArnUtils.parse(arn).accountId();
        if (owner.isEmpty() || owner.equals(accountId)) {
            return false;
        }
        StoredResourceArns stored = storedResourceArns(namespace);
        return stored != null && stored.reachedInItsAccount(arn, accountId);
    }

    /**
     * The registered finder of the namespace's stored ARNs; null when there is none, a finder naming no namespace
     * serving none.
     */
    public StoredResourceArns storedResourceArns(String namespace) {
        return arnProviders.find(namespace);
    }

    /**
     * The service a request one service makes to another as the caller goes to, as it holds its resources: the
     * namespace of {@code use}'s action; null for one holding none by name.
     */
    public StoredResourceArns forwardedService(IamAuthorizedActions.Forwarded use) {
        return storedResourceArns(use.action().substring(0, use.action().indexOf(':')));
    }

    /**
     * The resource {@code held}'s request is made on for {@code holder}: what the service of its action holds under the
     * value the record of {@code holder} holds in the held member, read in the holder's account and Region, where its
     * own record holds the manager {@code held} is made on (a customer managed key); empty where the record holds
     * nothing there, the value names nothing that service holds, or it holds another manager.
     */
    public Optional<String> heldTarget(IamAuthorizedActions.HeldUse held, RequestResources.Within holder) {
        StoredResourceArns service = forwardedService(held.use());
        AwsArnUtils.Arn arn = AwsArnUtils.parse(holder.arn());
        StoredResourceArns stored = storedResourceArns(arn.service());
        if (service == null || stored == null) {
            return Optional.empty();
        }
        return stored.recordedValues(holder.arn(), List.of(held.held())).getOrDefault(held.held(), List.of())
                .stream().findFirst()
                .flatMap(value -> service.findInAccount(held.use().type(), List.of(value), arn.accountId(),
                        arn.region()))
                .filter(found -> service.recorded(found, held.managerMember()).filter(held.manager()::equals)
                        .isPresent());
    }

    /**
     * The error of its own ({@link IamAuthorizedActions.HeldUse#refusals}) the operation {@code held} is made for
     * answers with where the service of {@code held}'s action does not act on what the record of {@code holder} holds,
     * whatever any policy says: a key KMS holds no longer, or one it will not use (disabled, or pending deletion).
     * Empty for an operation with no such errors, a holder whose record holds nothing there, and a usable target.
     */
    public Optional<AwsException> heldRefusal(IamAuthorizedActions.HeldUse held, RequestResources.Within holder) {
        StoredResourceArns service = forwardedService(held.use());
        AwsArnUtils.Arn arn = AwsArnUtils.parse(holder.arn());
        StoredResourceArns stored = storedResourceArns(arn.service());
        if (held.refusals().isEmpty() || service == null || stored == null) {
            return Optional.empty();
        }
        return stored.recordedValues(holder.arn(), List.of(held.held())).getOrDefault(held.held(), List.of())
                .stream().findFirst()
                .flatMap(value -> service.findInAccount(held.use().type(), List.of(value), arn.accountId(),
                                arn.region())
                        .map(service::unusableError)
                        .orElseGet(() -> service.missingError(held.use().type(), value, arn.accountId(),
                                arn.region())))
                .filter(error -> held.refusals().containsKey(error.getErrorCode()))
                .map(error -> new AwsException(held.refusals().get(error.getErrorCode()), error.getMessage(), 400));
    }

    /**
     * The ARN a shared tagging route acts on, read where its controller reads it: after {@code /tags/} or
     * {@code /v1/tags/} in the path; on {@code POST /tags}, the body's {@code resourceArn}; and on the other
     * bare routes, the {@code resourceArn} query parameter. Null for any other route, or when the request
     * names none.
     */
    public String taggedArn(ContainerRequestContext ctx) {
        String path = IamActionRegistry.decodedPath(ctx);
        for (String route : List.of("/tags", "/v1/tags")) {
            if (path.startsWith(route + "/")) {
                return path.substring(route.length() + 1);
            }
        }
        if ("/tags".equals(path) && "POST".equalsIgnoreCase(ctx.getMethod())) {
            JsonNode body = readJsonBody(ctx);
            return body == null ? null : JsonNodes.asText(body.path("resourceArn"), null);
        }
        if ("/tags".equals(path) || "/v1/tags".equals(path)) {
            return ctx.getUriInfo().getQueryParameters().getFirst("resourceArn");
        }
        return null;
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────

    /** The request's JSON or CBOR body, buffered so the handler still reads it, or null when it has none. */
    public JsonNode readJsonBody(ContainerRequestContext ctx) {
        Object cached = ctx.getProperty("floci.bufferedJsonBody");
        if (cached instanceof JsonNode node) {
            return node;
        }
        if (IamConditionContextResolver.sendsNoJsonBody(ctx)) {
            return null;
        }
        InputStream in = ctx.getEntityStream();
        if (in == null) {
            return null;
        }
        byte[] body;
        try {
            body = in.readAllBytes();
        } catch (IOException e) {
            ctx.setEntityStream(new ByteArrayInputStream(new byte[0]));
            return null;
        }
        ctx.setEntityStream(new ByteArrayInputStream(body));
        JsonNode node = RequestBodyReader.document(ctx, body, objectMapper);
        if (node != null) {
            ctx.setProperty("floci.bufferedJsonBody", node);
        }
        return node;
    }

    /**
     * A Query-protocol parameter, read from the same place the handler reads it. For a form POST
     * that is the body alone: {@code AwsQueryController} dispatches on the form parameters and never
     * sees the URL query, so authorizing a URL value would check one resource and act on another.
     * An invalid percent escape is rejected by the shared form decoder before authorization.
     */
    private String firstFormParam(ContainerRequestContext ctx, String name) {
        if (RequestBodyReader.isForm(ctx)) {
            return RequestBodyReader.formField(ctx, name);
        }
        return ctx.getUriInfo().getQueryParameters().getFirst(name);
    }
}
