package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.bedrockagentcorecontrol.model.AgentRuntime;
import io.floci.aws.services.bedrockagentcorecontrol.model.AgentRuntimeEndpoint;
import io.floci.aws.services.bedrockagentcorecontrol.model.AgentRuntimeVersion;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Business logic for the Amazon Bedrock AgentCore control plane (runtime registry).
 *
 * <p>Stateful CRUD only: no real agent execution. Runtimes reach {@code READY}
 * immediately. Each {@code UpdateAgentRuntime} appends an immutable version snapshot.
 */
@ApplicationScoped
public class BedrockAgentCoreControlService {

    private static final Logger LOG = Logger.getLogger(BedrockAgentCoreControlService.class);

    static final String STATUS_READY = "READY";
    static final String STATUS_DELETING = "DELETING";
    /** The endpoint an invocation naming none reaches, for a runtime and a harness alike. */
    static final String DEFAULT_ENDPOINT = "DEFAULT";
    private static final String ARN_SERVICE = BedrockAgentCoreArns.SERVICE;
    private static final Pattern NAME_PATTERN = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{0,47}");
    private static final List<String> NETWORK_MODES = List.of("PUBLIC", "VPC");
    private static final List<String> SERVER_PROTOCOLS = List.of("MCP", "HTTP", "A2A", "AGUI");
    private static final String ID_ALPHABET =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final int MAX_PAGE = 100;
    private static final int RUNTIME_LOCK_STRIPES = 256;

    private final StorageBackend<String, AgentRuntime> storage;
    private final RegionResolver regionResolver;
    private final StripedLocks runtimeLocks = new StripedLocks(RUNTIME_LOCK_STRIPES);
    private final BedrockAgentCoreIdentityService identityService;
    private final BedrockAgentCoreHarnessRegistry harnessRegistry;
    // clientToken idempotency: tokens of completed deletes, so a replayed delete succeeds
    // instead of 404ing. In-memory only (reset on restart), and each entry expires after
    // DeletedTokenLedger.TTL, after which a replay 404s like an unknown token.
    private final DeletedTokenLedger deletedRuntimeTokens;
    private final DeletedTokenLedger deletedEndpointTokens;

    @Inject
    public BedrockAgentCoreControlService(StorageFactory storageFactory, RegionResolver regionResolver,
                                          BedrockAgentCoreIdentityService identityService, Clock clock,
                                          BedrockAgentCoreHarnessRegistry harnessRegistry) {
        this(storageFactory.create("bedrockagentcore", "bedrock-agentcore-runtimes.json",
                new TypeReference<Map<String, AgentRuntime>>() {}), regionResolver, identityService, clock, harnessRegistry);
    }

    BedrockAgentCoreControlService(StorageBackend<String, AgentRuntime> storage, RegionResolver regionResolver) {
        this(storage, regionResolver, null);
    }

    BedrockAgentCoreControlService(StorageBackend<String, AgentRuntime> storage, RegionResolver regionResolver,
                                   BedrockAgentCoreIdentityService identityService) {
        this(storage, regionResolver, identityService, Clock.systemUTC());
    }

    BedrockAgentCoreControlService(StorageBackend<String, AgentRuntime> storage, RegionResolver regionResolver,
                                   BedrockAgentCoreIdentityService identityService, Clock clock) {
        this(storage, regionResolver, identityService, clock, null);
    }

    BedrockAgentCoreControlService(StorageBackend<String, AgentRuntime> storage, RegionResolver regionResolver,
                                   BedrockAgentCoreIdentityService identityService, Clock clock,
                                   BedrockAgentCoreHarnessRegistry harnessRegistry) {
        this.storage = storage;
        this.regionResolver = regionResolver;
        this.identityService = identityService;
        this.harnessRegistry = harnessRegistry;
        this.deletedRuntimeTokens = new DeletedTokenLedger(clock);
        this.deletedEndpointTokens = new DeletedTokenLedger(clock);
    }

    public AgentRuntime createAgentRuntime(String name, JsonNode artifact, JsonNode networkConfiguration,
                                           String roleArn, String description, Map<String, String> environmentVariables,
                                           JsonNode authorizerConfiguration, JsonNode protocolConfiguration,
                                           String clientToken, String region) {
        return createAgentRuntime(name, artifact, networkConfiguration, roleArn, description, environmentVariables,
                authorizerConfiguration, protocolConfiguration, null, clientToken, region);
    }

    public AgentRuntime createAgentRuntime(String name, JsonNode artifact, JsonNode networkConfiguration,
                                           String roleArn, String description, Map<String, String> environmentVariables,
                                           JsonNode authorizerConfiguration, JsonNode protocolConfiguration,
                                           Map<String, String> tags, String clientToken, String region) {
        if (clientToken != null) {
            Optional<AgentRuntime> replay = storage.scan(k -> k.startsWith(keyPrefix(region))).stream()
                    .filter(r -> clientToken.equals(r.getClientToken()))
                    .findFirst();
            if (replay.isPresent()) {
                return replay.get();
            }
        }
        if (name == null || !NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("ValidationException",
                    "agentRuntimeName must match [a-zA-Z][a-zA-Z0-9_]{0,47}", 400);
        }
        if (artifact == null || artifact.isNull()) {
            throw new AwsException("ValidationException", "agentRuntimeArtifact is required", 400);
        }
        if (networkConfiguration == null || networkConfiguration.isNull()) {
            throw new AwsException("ValidationException", "networkConfiguration is required", 400);
        }
        if (roleArn == null || roleArn.isBlank()) {
            throw new AwsException("ValidationException", "roleArn is required", 400);
        }
        validateConfiguration(networkConfiguration, protocolConfiguration);

        Instant now = Instant.now();
        String id = name + "-" + randomId();
        String uuid = UUID.randomUUID().toString();

        AgentRuntime runtime = new AgentRuntime();
        runtime.setAgentRuntimeId(id);
        runtime.setAgentRuntimeName(name);
        runtime.setUuid(uuid);
        runtime.setRoleArn(roleArn);
        runtime.setDescription(description);
        runtime.setStatus(STATUS_READY);
        runtime.setLatestVersion(1);
        runtime.setCreatedAt(now);
        runtime.setLastUpdatedAt(now);
        runtime.setAccountId(regionResolver.getAccountId());
        runtime.setAgentRuntimeArtifact(artifact);
        runtime.setNetworkConfiguration(networkConfiguration);
        runtime.setAuthorizerConfiguration(authorizerConfiguration);
        runtime.setProtocolConfiguration(protocolConfiguration);
        runtime.setEnvironmentVariables(environmentVariables != null ? new HashMap<>(environmentVariables) : new HashMap<>());
        runtime.setClientToken(clientToken);
        String workloadName = name + "-" + randomId();
        if (identityService != null) {
            runtime.setWorkloadIdentityArn(
                    identityService.createForRuntime(workloadName, region).getWorkloadIdentityArn());
        } else {
            runtime.setWorkloadIdentityArn(regionResolver.buildArn(ARN_SERVICE, region,
                    "workload-identity-directory/default/workload-identity/" + workloadName));
        }
        runtime.getVersions().add(snapshot(runtime, "1", now));
        runtime.getEndpoints().add(newEndpoint(DEFAULT_ENDPOINT, "1", null, now));
        if (tags != null) {
            runtime.getTags().putAll(tags);
        }

        storage.put(key(region, id), runtime);
        LOG.infov("Created AgentCore runtime {0} (id={1})", name, id);
        return runtime;
    }

    public AgentRuntime getAgentRuntime(String id, String region) {
        return storage.get(key(region, id))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "AgentCore runtime not found: " + id, 404));
    }

    /** Returns the snapshot matching {@code version}, or the latest when {@code version} is null. */
    public AgentRuntimeVersion resolveVersion(AgentRuntime runtime, String version) {
        String wanted = version != null ? version : String.valueOf(runtime.getLatestVersion());
        return runtime.getVersions().stream()
                .filter(v -> wanted.equals(v.getVersion()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "AgentCore runtime version not found: " + wanted, 404));
    }

    /**
     * UpdateAgentRuntime is a PUT that publishes a new version holding exactly the configuration
     * the request carries, so an omitted (null) description, authorizer, protocol or environment
     * is cleared on the new version rather than carried over from the previous one.
     */
    public AgentRuntime updateAgentRuntime(String id, JsonNode artifact, JsonNode networkConfiguration,
                                           String roleArn, String description, Map<String, String> environmentVariables,
                                           JsonNode authorizerConfiguration, JsonNode protocolConfiguration,
                                           String region) {
        synchronized (runtimeLock(region, id)) {
            if (artifact == null || artifact.isNull()) {
                throw new AwsException("ValidationException", "agentRuntimeArtifact is required", 400);
            }
            if (networkConfiguration == null || networkConfiguration.isNull()) {
                throw new AwsException("ValidationException", "networkConfiguration is required", 400);
            }
            if (roleArn == null || roleArn.isBlank()) {
                throw new AwsException("ValidationException", "roleArn is required", 400);
            }
            validateConfiguration(networkConfiguration, protocolConfiguration);
            AgentRuntime runtime = getAgentRuntime(id, region);
            Instant now = Instant.now();

            int newVersion = runtime.getLatestVersion() + 1;
            runtime.setLatestVersion(newVersion);
            runtime.setRoleArn(roleArn);
            runtime.setDescription(description);
            runtime.setAgentRuntimeArtifact(artifact);
            runtime.setNetworkConfiguration(networkConfiguration);
            runtime.setAuthorizerConfiguration(authorizerConfiguration);
            runtime.setProtocolConfiguration(protocolConfiguration);
            runtime.setEnvironmentVariables(environmentVariables != null ? new HashMap<>(environmentVariables) : new HashMap<>());
            runtime.setLastUpdatedAt(now);
            runtime.getVersions().add(snapshot(runtime, String.valueOf(newVersion), now));

            storage.put(key(region, id), runtime);
            LOG.infov("Updated AgentCore runtime {0} to version {1}", id, newVersion);
            return runtime;
        }
    }

    /**
     * The enum members of a runtime's network and protocol configuration, rejected with the API's
     * ValidationException wording. The artifact and the rest of each blob stay opaque.
     */
    private static void validateConfiguration(JsonNode networkConfiguration, JsonNode protocolConfiguration) {
        requireEnum(networkConfiguration.path("networkMode"), "networkConfiguration.networkMode", NETWORK_MODES);
        if (protocolConfiguration != null && !protocolConfiguration.isNull()) {
            requireEnum(protocolConfiguration.path("serverProtocol"), "protocolConfiguration.serverProtocol",
                    SERVER_PROTOCOLS);
        }
    }

    private static void requireEnum(JsonNode value, String member, List<String> allowed) {
        if (value.isMissingNode() || value.isNull()) {
            throw new AwsException("ValidationException", member + " is required", 400);
        }
        if (!value.isString() || !allowed.contains(JsonNodes.asText(value))) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + JsonNodes.asText(value) + "' at '" + member
                            + "' failed to satisfy constraint: Member must satisfy enum value set: "
                            + allowed);
        }
    }

    public AgentRuntime deleteAgentRuntime(String id, String clientToken, String region) {
        synchronized (runtimeLock(region, id)) {
            Optional<AgentRuntime> found = storage.get(key(region, id));
            if (found.isEmpty()) {
                if (clientToken != null && deletedRuntimeTokens.contains(tokenKey(region, clientToken))) {
                    AgentRuntime marker = new AgentRuntime();
                    marker.setAgentRuntimeId(id);
                    marker.setStatus(STATUS_DELETING);
                    return marker;
                }
                throw new AwsException("ResourceNotFoundException",
                        "AgentCore runtime not found: " + id, 404);
            }
            AgentRuntime runtime = found.get();
            storage.delete(key(region, id));
            if (clientToken != null) {
                deletedRuntimeTokens.record(tokenKey(region, clientToken));
            }
            runtime.setStatus(STATUS_DELETING);
            LOG.infov("Deleted AgentCore runtime {0}", id);
            return runtime;
        }
    }

    private static String tokenKey(String region, String clientToken) {
        return region + " " + clientToken;
    }

    public PaginatedResult<AgentRuntime> listAgentRuntimes(Integer maxResults, String nextToken, String region) {
        String prefix = keyPrefix(region);
        List<AgentRuntime> all = storage.scan(k -> k.startsWith(prefix));
        return Pagination.paginate(all, AgentRuntime::getAgentRuntimeId, maxResults, nextToken,
                MAX_PAGE, "ValidationException");
    }

    public PaginatedResult<AgentRuntimeVersion> listAgentRuntimeVersions(String id, Integer maxResults, String nextToken,
                                                                    String region) {
        AgentRuntime runtime = getAgentRuntime(id, region);
        // Cursor must be zero-padded so lexicographic order matches numeric version order;
        // Pagination.paginate() sorts by the cursor, keeping sort order and resume order consistent.
        return Pagination.paginate(runtime.getVersions(), v -> pad(v.getVersion()), maxResults, nextToken,
                MAX_PAGE, "ValidationException");
    }

    private static String pad(String version) {
        return String.format("%05d", Integer.parseInt(version));
    }

    public String arn(AgentRuntime runtime, String region) {
        return regionResolver.buildArn(ARN_SERVICE, region, "runtime/" + runtime.getAgentRuntimeId());
    }

    /**
     * Whether a runtime referenced by an invoke ARN exists. Returns {@code true} for
     * inputs that aren't a full runtime ARN (e.g. a bare agent id), since those can't be
     * validated here — the data plane treats them permissively. An {@code agent/<uuid>} ARN,
     * the form Floci minted before it wrote AgentCore's own {@code runtime/<id>}, names no runtime.
     */
    public boolean runtimeArnExists(String region, String arn) {
        String resource = BedrockAgentCoreArns.resource(arn);
        if (resource != null && resource.startsWith("agent/")) {
            return false;
        }
        if (resource == null || !resource.startsWith("runtime/")) {
            return true;
        }
        return findRuntimeByResource(region, resource).isPresent()
                || (harnessRegistry != null && harnessRegistry.runtimeArnExists(region, arn));
    }

    /**
     * Whether the runtime an invocation names takes a JWT bearer token in place of a SigV4 signature, read in the
     * account and Region its ARN names: whether the version {@code qualifier}'s endpoint serves holds a
     * {@code customJWTAuthorizer}. The developer guide: "An AgentCore Runtime can support either IAM SigV4 or JWT
     * Bearer Token based inbound auth, but not both simultaneously". The {@code DEFAULT} endpoint, which an
     * invocation without a qualifier reaches, "automatically updates to reference" each new version, so it serves
     * the newest.
     */
    public boolean takesJwtBearerToken(String runtimeArn, String qualifier) {
        return BedrockAgentCoreArns.named(runtimeArn, "runtime")
                .flatMap(named -> AccountAwareStorageBackend.readInAccount(storage, named.accountId(),
                        key(named.region(), named.id())))
                .map(runtime -> servedAuthorizer(runtime, qualifier))
                .filter(authorizer -> authorizer.hasNonNull("customJWTAuthorizer"))
                .isPresent();
    }

    /** The inbound authorizer of the version {@code qualifier}'s endpoint serves; null when it names none. */
    private static JsonNode servedAuthorizer(AgentRuntime runtime, String qualifier) {
        if (qualifier == null || qualifier.isEmpty() || DEFAULT_ENDPOINT.equals(qualifier)) {
            return runtime.getAuthorizerConfiguration();
        }
        return runtime.getEndpoints().stream()
                .filter(endpoint -> qualifier.equals(endpoint.getName()))
                .findFirst()
                .flatMap(endpoint -> runtime.getVersions().stream()
                        .filter(version -> version.getVersion().equals(endpoint.getLiveVersion()))
                        .findFirst())
                .map(AgentRuntimeVersion::getAuthorizerConfiguration)
                .orElse(null);
    }

    private Optional<AgentRuntime> findRuntimeByResource(String region, String resource) {
        String id = resource.substring("runtime/".length());
        return storage.scan(k -> k.startsWith(keyPrefix(region))).stream()
                .filter(runtime -> id.equals(runtime.getAgentRuntimeId()))
                .findFirst();
    }

    public String endpointArn(String runtimeId, AgentRuntimeEndpoint endpoint, String region) {
        return regionResolver.buildArn(ARN_SERVICE, region,
                "runtime/" + runtimeId + "/runtime-endpoint/" + endpoint.getName());
    }

    // ──────────────────────────── Tagging (Phase 4) ────────────────────────────

    public Map<String, String> getTagsByArn(String region, String arn) {
        Map<String, String> snapshot = new HashMap<>();
        updateRuntimeTags(region, arn, snapshot::putAll, false);
        return snapshot;
    }

    public void tagByArn(String region, String arn, Map<String, String> tags) {
        updateRuntimeTags(region, arn, runtimeTags -> runtimeTags.putAll(tags), true);
    }

    public void untagByArn(String region, String arn, List<String> keys) {
        updateRuntimeTags(region, arn, runtimeTags -> keys.forEach(runtimeTags::remove), true);
    }

    private void updateRuntimeTags(String region, String arn, Consumer<Map<String, String>> change,
                                   boolean persist) {
        String runtimeId = getAgentRuntimeByArn(region, arn).getAgentRuntimeId();
        synchronized (runtimeLock(region, runtimeId)) {
            AgentRuntime runtime = getAgentRuntime(runtimeId, region);
            change.accept(runtime.getTags());
            if (persist) {
                storage.put(key(region, runtimeId), runtime);
            }
        }
    }

    /** The runtime a runtime ARN names; ResourceNotFoundException when none does. */
    public AgentRuntime getAgentRuntimeByArn(String region, String arn) {
        return findRuntimeByResource(region, runtimeResourceFromArn(arn))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "AgentCore resource not found: " + arn, 404));
    }

    public Map<String, String> getEndpointTagsByArn(String region, String arn) {
        Map<String, String> snapshot = new HashMap<>();
        updateEndpointTags(region, arn, snapshot::putAll, false);
        return snapshot;
    }

    public void tagEndpointByArn(String region, String arn, Map<String, String> tags) {
        updateEndpointTags(region, arn, endpointTags -> endpointTags.putAll(tags), true);
    }

    public void untagEndpointByArn(String region, String arn, List<String> keys) {
        updateEndpointTags(region, arn, endpointTags -> keys.forEach(endpointTags::remove), true);
    }

    private void updateEndpointTags(String region, String arn, Consumer<Map<String, String>> change,
                                    boolean persist) {
        EndpointLocation located = requireEndpointByArn(region, arn);
        String runtimeId = located.runtime().getAgentRuntimeId();
        synchronized (runtimeLock(region, runtimeId)) {
            AgentRuntime runtime = getAgentRuntime(runtimeId, region);
            AgentRuntimeEndpoint endpoint = runtime.getEndpoints().stream()
                    .filter(e -> e.getUuid().equals(located.endpoint().getUuid()))
                    .findFirst()
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "AgentCore resource not found: " + arn, 404));
            change.accept(endpoint.getTags());
            if (persist) {
                storage.put(key(region, runtimeId), runtime);
            }
        }
    }

    private EndpointLocation requireEndpointByArn(String region, String arn) {
        return findEndpointByArn(region, arn)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "AgentCore resource not found: " + arn, 404));
    }

    private static String runtimeResourceFromArn(String arn) {
        String resource = BedrockAgentCoreArns.resource(arn);
        if (resource == null || !resource.startsWith("runtime/")) {
            throw new AwsException("ValidationException", "Unsupported resource ARN: " + arn, 400);
        }
        return resource;
    }

    // ──────────────────────────── Endpoints (Phase 2) ────────────────────────────

    public AgentRuntimeEndpoint createEndpoint(String runtimeId, String name, String agentRuntimeVersion,
                                               String description, String clientToken, String region) {
        return createEndpoint(runtimeId, name, agentRuntimeVersion, description, null, clientToken, region);
    }

    public AgentRuntimeEndpoint createEndpoint(String runtimeId, String name, String agentRuntimeVersion,
                                               String description, Map<String, String> tags, String clientToken,
                                               String region) {
        synchronized (runtimeLock(region, runtimeId)) {
            AgentRuntime runtime = getAgentRuntime(runtimeId, region);
            if (clientToken != null) {
                Optional<AgentRuntimeEndpoint> replay = runtime.getEndpoints().stream()
                        .filter(e -> clientToken.equals(e.getClientToken()))
                        .findFirst();
                if (replay.isPresent()) {
                    return replay.get();
                }
            }
            if (name == null || !NAME_PATTERN.matcher(name).matches()) {
                throw new AwsException("ValidationException",
                        "endpoint name must match [a-zA-Z][a-zA-Z0-9_]{0,47}", 400);
            }
            boolean exists = runtime.getEndpoints().stream().anyMatch(e -> name.equals(e.getName()));
            if (exists) {
                throw new AwsException("ConflictException",
                        "AgentCore runtime endpoint already exists: " + name, 409);
            }
            String version = agentRuntimeVersion != null ? agentRuntimeVersion
                    : String.valueOf(runtime.getLatestVersion());
            requirePublishedVersion(runtime, version);
            AgentRuntimeEndpoint endpoint = newEndpoint(name, version, description, Instant.now());
            endpoint.setClientToken(clientToken);
            if (tags != null) {
                endpoint.getTags().putAll(tags);
            }
            runtime.getEndpoints().add(endpoint);
            storage.put(key(region, runtimeId), runtime);
            LOG.infov("Created AgentCore endpoint {0} on runtime {1}", name, runtimeId);
            return endpoint;
        }
    }

    public AgentRuntimeEndpoint getEndpoint(String runtimeId, String name, String region) {
        synchronized (runtimeLock(region, runtimeId)) {
            AgentRuntime runtime = getAgentRuntime(runtimeId, region);
            return findEndpoint(runtime, name);
        }
    }

    /** UpdateAgentRuntimeEndpoint on the API: a null version or description is left as it is. */
    public AgentRuntimeEndpoint updateEndpoint(String runtimeId, String name, String agentRuntimeVersion,
                                               String description, String region) {
        return updateEndpoint(runtimeId, name, agentRuntimeVersion, description, false, region);
    }

    /**
     * Updates an endpoint from arguments that are its whole declared configuration when
     * {@code replaceOmitted} is true: a null description then clears the stored one, which the API
     * call leaves alone. A null version keeps the endpoint on the version it serves either way, as
     * UpdateAgentRuntimeEndpoint does.
     */
    public AgentRuntimeEndpoint updateEndpoint(String runtimeId, String name, String agentRuntimeVersion,
                                               String description, boolean replaceOmitted, String region) {
        synchronized (runtimeLock(region, runtimeId)) {
            AgentRuntime runtime = getAgentRuntime(runtimeId, region);
            AgentRuntimeEndpoint endpoint = findEndpoint(runtime, name);
            if (agentRuntimeVersion != null) {
                requirePublishedVersion(runtime, agentRuntimeVersion);
                endpoint.setTargetVersion(agentRuntimeVersion);
                endpoint.setLiveVersion(agentRuntimeVersion);
            }
            if (description != null || replaceOmitted) {
                endpoint.setDescription(description);
            }
            endpoint.setLastUpdatedAt(Instant.now());
            storage.put(key(region, runtimeId), runtime);
            return endpoint;
        }
    }

    /**
     * An endpoint can only target a version the runtime actually published. Storing an unknown one
     * produced a READY endpoint whose generated runtime ARN resolves to nothing.
     */
    private void requirePublishedVersion(AgentRuntime runtime, String version) {
        boolean published = runtime.getVersions().stream()
                .anyMatch(v -> version.equals(v.getVersion()));
        if (!published) {
            throw new AwsException("ValidationException",
                    "AgentCore runtime has no version " + version, 400);
        }
    }

    public AgentRuntimeEndpoint deleteEndpoint(String runtimeId, String name, String clientToken, String region) {
        synchronized (runtimeLock(region, runtimeId)) {
            AgentRuntime runtime = getAgentRuntime(runtimeId, region);
            Optional<AgentRuntimeEndpoint> found = runtime.getEndpoints().stream()
                    .filter(e -> e.getName().equals(name)).findFirst();
            if (found.isEmpty()) {
                if (clientToken != null && deletedEndpointTokens.contains(tokenKey(region, clientToken))) {
                    AgentRuntimeEndpoint marker = new AgentRuntimeEndpoint();
                    marker.setName(name);
                    marker.setStatus(STATUS_DELETING);
                    return marker;
                }
                throw new AwsException("ResourceNotFoundException",
                        "AgentCore runtime endpoint not found: " + name, 404);
            }
            AgentRuntimeEndpoint endpoint = found.get();
            runtime.getEndpoints().removeIf(e -> name.equals(e.getName()));
            if (clientToken != null) {
                deletedEndpointTokens.record(tokenKey(region, clientToken));
            }
            endpoint.setStatus(STATUS_DELETING);
            storage.put(key(region, runtimeId), runtime);
            return endpoint;
        }
    }

    public PaginatedResult<AgentRuntimeEndpoint> listEndpoints(String runtimeId, Integer maxResults, String nextToken,
                                                          String region) {
        synchronized (runtimeLock(region, runtimeId)) {
            AgentRuntime runtime = getAgentRuntime(runtimeId, region);
            return Pagination.paginate(runtime.getEndpoints(), AgentRuntimeEndpoint::getName, maxResults, nextToken,
                    MAX_PAGE, "ValidationException");
        }
    }

    /** An endpoint together with the runtime that holds it. */
    public record EndpointLocation(AgentRuntime runtime, AgentRuntimeEndpoint endpoint) {
    }

    /**
     * The endpoint and parent runtime named by a runtime endpoint ARN, or empty when absent. An
     * {@code agentEndpoint/<uuid>} ARN, the form Floci minted before it wrote AgentCore's own, still
     * resolves here for the CloudFormation stacks that hold one as an endpoint's physical id; the
     * tag routes refuse it before it gets here.
     */
    public Optional<EndpointLocation> findEndpointByArn(String region, String arn) {
        String resource = BedrockAgentCoreArns.resource(arn);
        if (resource == null) {
            return Optional.empty();
        }
        if (resource.startsWith("agentEndpoint/")) {
            String uuid = resource.substring("agentEndpoint/".length());
            for (AgentRuntime candidate : storage.scan(k -> k.startsWith(keyPrefix(region)))) {
                Optional<EndpointLocation> found = findEndpoint(region, candidate.getAgentRuntimeId(),
                        endpoint -> uuid.equals(endpoint.getUuid()));
                if (found.isPresent()) {
                    return found;
                }
            }
            return Optional.empty();
        }
        String[] parts = resource.split("/", -1);
        if (parts.length != 4 || !"runtime".equals(parts[0]) || !"runtime-endpoint".equals(parts[2])) {
            return Optional.empty();
        }
        return findEndpoint(region, parts[1], endpoint -> parts[3].equals(endpoint.getName()));
    }

    private Optional<EndpointLocation> findEndpoint(String region, String runtimeId,
                                                    Predicate<AgentRuntimeEndpoint> matches) {
        synchronized (runtimeLock(region, runtimeId)) {
            return storage.get(key(region, runtimeId)).flatMap(runtime -> runtime.getEndpoints().stream()
                    .filter(matches)
                    .map(endpoint -> new EndpointLocation(runtime, endpoint))
                    .findFirst());
        }
    }

    private Object runtimeLock(String region, String runtimeId) {
        String lockKey = regionResolver.getAccountId() + ":" + key(region, runtimeId);
        return runtimeLocks.lockFor(lockKey);
    }

    private AgentRuntimeEndpoint findEndpoint(AgentRuntime runtime, String name) {
        return runtime.getEndpoints().stream()
                .filter(e -> e.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "AgentCore runtime endpoint not found: " + name, 404));
    }

    private AgentRuntimeEndpoint newEndpoint(String name, String version, String description, Instant now) {
        AgentRuntimeEndpoint endpoint = new AgentRuntimeEndpoint();
        endpoint.setName(name);
        endpoint.setUuid(UUID.randomUUID().toString());
        endpoint.setTargetVersion(version);
        endpoint.setLiveVersion(version);
        endpoint.setStatus(STATUS_READY);
        endpoint.setDescription(description);
        endpoint.setCreatedAt(now);
        endpoint.setLastUpdatedAt(now);
        return endpoint;
    }

    private AgentRuntimeVersion snapshot(AgentRuntime runtime, String version, Instant now) {
        AgentRuntimeVersion snap = new AgentRuntimeVersion();
        snap.setVersion(version);
        snap.setCreatedAt(now);
        snap.setRoleArn(runtime.getRoleArn());
        snap.setDescription(runtime.getDescription());
        snap.setAgentRuntimeArtifact(runtime.getAgentRuntimeArtifact());
        snap.setNetworkConfiguration(runtime.getNetworkConfiguration());
        snap.setAuthorizerConfiguration(runtime.getAuthorizerConfiguration());
        snap.setProtocolConfiguration(runtime.getProtocolConfiguration());
        snap.setEnvironmentVariables(runtime.getEnvironmentVariables() != null
                ? new HashMap<>(runtime.getEnvironmentVariables()) : null);
        return snap;
    }


    private static String key(String region, String id) {
        return keyPrefix(region) + id;
    }

    private static String keyPrefix(String region) {
        return "runtime:" + region + ":";
    }

    private static String randomId() {
        StringBuilder sb = new StringBuilder(10);
        for (int i = 0; i < 10; i++) {
            sb.append(ID_ALPHABET.charAt(ThreadLocalRandom.current().nextInt(ID_ALPHABET.length())));
        }
        return sb.toString();
    }
}
