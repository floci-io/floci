package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amplifygen3.model.Gen3App;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3Integration;
import io.floci.aws.services.amplifygen3.model.Gen3Integration.Variable;
import io.floci.aws.services.amplifygen3.model.Gen3IntegrationConnection;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.dsql.DsqlService;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The integrations of the account and the environments connected to them. The variables of a first-party type are of
 * its resource, which has to exist, and the caller can only rename them. Those of a custom one are the caller's.
 */
@ApplicationScoped
public class Gen3Integrations {

    /** Amplify User Guide, "Quotas". */
    private static final int MAX_PER_ACCOUNT = 100;
    private static final int MAX_VARIABLES = 50;
    private static final String PLAINTEXT = "PLAINTEXT";
    private static final String INFERENCE_PROFILE = "SYSTEM_DEFINED";

    private final AmplifyGen3Service gen3;
    private final Gen3ConnectStore store;
    private final S3Service s3;
    private final DsqlService dsql;
    private final BedrockService bedrock;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Inject
    public Gen3Integrations(AmplifyGen3Service gen3, Gen3ConnectStore store, S3Service s3, DsqlService dsql,
                            BedrockService bedrock, RegionResolver regionResolver, ObjectMapper objectMapper,
                            Clock clock) {
        this.gen3 = gen3;
        this.store = store;
        this.s3 = s3;
        this.dsql = dsql;
        this.bedrock = bedrock;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /** The types with the member of {@code ResourceConfiguration} and the variables each has. */
    public enum Type {
        BEDROCK("aws:bedrock:model", "Amazon Bedrock", "Bedrock", List.of("BEDROCK_REGION", "BEDROCK_MODEL_ID")),
        DSQL("aws:dsql:cluster", "Amazon Aurora DSQL", "Dsql", List.of("PGHOST", "PGPORT", "PGDATABASE", "PGUSER",
                "PGSSLMODE", "DSQL_REGION", "DSQL_ADMIN_USER")),
        S3("aws:s3:bucket", "Amazon S3", "S3", List.of("BUCKET_NAME", "BUCKET_REGION")),
        CUSTOM("custom", "Custom", "Custom", List.of());

        private final String id;
        private final String title;
        private final String member;
        private final List<String> variables;

        Type(String id, String title, String member, List<String> variables) {
            this.id = id;
            this.title = title;
            this.member = member;
            this.variables = variables;
        }

        public String id() {
            return id;
        }

        public String title() {
            return title;
        }

        public List<String> variables() {
            return variables;
        }

        private static Type of(String id) {
            for (Type type : values()) {
                if (type.id.equals(id)) {
                    return type;
                }
            }
            throw Gen3Settings.invalid("Integration type '" + id + "' does not exist.");
        }
    }

    public PaginatedResult<Type> types(Integer maxResults, String nextToken) {
        AmplifyGen3RequestShapes.check("ListIntegrationTypes",
                AmplifyGen3Service.paged(objectMapper.createObjectNode(), maxResults, nextToken));
        return AmplifyGen3Service.page(List.of(Type.values()), Type::id, maxResults, nextToken);
    }

    // ---------------------------------------------------------- integrations

    public Gen3Integration create(JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("CreateIntegrationConfiguration", request);
        String name = request.get("IntegrationName").stringValue();
        Type type = Type.of(request.get("IntegrationTypeId").stringValue());
        ObjectNode resource = resource(type, request.path("ResourceConfiguration"));
        Map<String, Variable> variables = changed(type, resourceVariables(type, resource, region, Map.of()),
                request.path("EnvironmentVariables"));
        Map<String, String> tags = AmplifyGen3Service.tags(request);
        synchronized (gen3.lock()) {
            if (store.integration(region, name).isPresent()) {
                throw new AwsException("ConflictException", "Integration '" + name + "' already exists", 409);
            }
            if (store.integrationsOfAccount() >= MAX_PER_ACCOUNT) {
                throw new AwsException("ServiceQuotaExceededException",
                        "An account can have up to " + MAX_PER_ACCOUNT + " integrations.", 402,
                        Map.of("serviceCode", AmplifyGen3Service.SERVICE));
            }
            Gen3Integration integration = new Gen3Integration(region, name, regionResolver.buildArn(
                    AmplifyGen3Service.SERVICE, region, "integration-configuration/" + name), type.id, resource,
                    variables, now(), null, tags);
            store.put(integration);
            return integration;
        }
    }

    public Gen3Integration get(String name, String region) {
        AmplifyGen3RequestShapes.check("GetIntegrationConfiguration", named(name));
        return require(name, region);
    }

    public PaginatedResult<Gen3Integration> list(Integer maxResults, String nextToken, String region) {
        AmplifyGen3RequestShapes.check("ListIntegrationConfigurations",
                AmplifyGen3Service.paged(objectMapper.createObjectNode(), maxResults, nextToken));
        return AmplifyGen3Service.page(store.integrations(region), Gen3Integration::name, maxResults, nextToken);
    }

    /** Changes the variables, and of a Bedrock integration also the model. Another resource needs another one. */
    public Gen3Integration update(String name, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("UpdateIntegrationConfiguration",
                AmplifyGen3Service.with(request, "IntegrationName", name));
        synchronized (gen3.lock()) {
            Gen3Integration before = require(name, region);
            Type type = Type.of(before.typeId());
            if (!type.id.equals(request.path("IntegrationTypeId").stringValue(type.id))) {
                throw Gen3Settings.invalid("The type of integration '" + name + "' cannot be changed.");
            }
            ObjectNode resource = before.resource();
            Map<String, Variable> variables = new TreeMap<>(before.variables());
            if (request.hasNonNull("ResourceConfiguration")) {
                ObjectNode given = resource(type, request.get("ResourceConfiguration"));
                if (type == Type.BEDROCK) {
                    resource = given;
                    variables = resourceVariables(type, given, region, before.variables());
                } else if (!given.equals(before.resource())) {
                    throw Gen3Settings.invalid("The resource of integration '" + name + "' cannot be changed.");
                }
            }
            for (JsonNode key : request.path("RemoveEnvironmentVariableKeys")) {
                if (type != Type.CUSTOM) {
                    throw Gen3Settings.invalid("Amplify sets the environment variables of type '" + type.id
                            + "', so none of them can be removed.");
                }
                variables.remove(key.stringValue());
            }
            Gen3Integration changed = before.with(resource,
                    changed(type, variables, request.path("EnvironmentVariables")), now());
            store.put(changed);
            return changed;
        }
    }

    /** Puts an integration back as {@code before} has it. */
    public void restore(Gen3Integration before) {
        synchronized (gen3.lock()) {
            require(before.name(), before.region());
            store.put(before);
        }
    }

    public void delete(String name, String region) {
        AmplifyGen3RequestShapes.check("DeleteIntegrationConfiguration", named(name));
        synchronized (gen3.lock()) {
            Gen3Integration integration = require(name, region);
            if (store.connections(region).stream().anyMatch(found -> found.integrationName().equals(name))) {
                throw new AwsException("ConflictException",
                        "Integration '" + name + "' is connected to one or more environments", 409);
            }
            store.delete(integration);
        }
    }

    // ----------------------------------------------------------- connections

    public Gen3IntegrationConnection connect(JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("CreateIntegrationConnection", request);
        String integrationArn = request.get("IntegrationArn").stringValue();
        String environmentArn = request.get("EnvironmentArn").stringValue();
        synchronized (gen3.lock()) {
            // The operation has no error for what is not found.
            Gen3Integration integration = store.integrationOfArn(region, integrationArn).orElseThrow(() ->
                    Gen3Settings.invalid("Integration '" + integrationArn + "' not found"));
            Gen3Environment environment = environmentOfArn(environmentArn, region).orElseThrow(() ->
                    Gen3Settings.invalid("Environment '" + environmentArn + "' not found"));
            String mode = environment.settings().path("EnvironmentRolePermissionMode").stringValue("SCOPED");
            if (Type.CUSTOM.id.equals(integration.typeId()) && !"FULL".equals(mode)) {
                throw Gen3Settings.invalid("A custom integration needs an environment with the role permission mode "
                        + "FULL, and that of '" + environment.name() + "' is " + mode + ".");
            }
            if (store.connections(region).stream().anyMatch(found -> found.integrationArn().equals(integrationArn)
                    && found.environmentArn().equals(environmentArn))) {
                throw new AwsException("ConflictException", "Integration '" + integration.name()
                        + "' is already connected to environment '" + environment.name() + "'", 409);
            }
            Gen3IntegrationConnection connection = new Gen3IntegrationConnection(region,
                    UUID.randomUUID().toString(), integration.name(), integrationArn, environmentArn, now());
            store.put(connection);
            return connection;
        }
    }

    public Gen3IntegrationConnection getConnection(String id, String region) {
        AmplifyGen3RequestShapes.check("GetIntegrationConnection", identified(id));
        return requireConnection(id, region);
    }

    public PaginatedResult<Gen3IntegrationConnection> listConnections(String integrationArn, String environmentArn,
                                                                      Integer maxResults, String nextToken,
                                                                      String region) {
        ObjectNode request = objectMapper.createObjectNode();
        if (integrationArn != null) {
            request.put("IntegrationArn", integrationArn);
        }
        if (environmentArn != null) {
            request.put("EnvironmentArn", environmentArn);
        }
        AmplifyGen3RequestShapes.check("ListIntegrationConnections",
                AmplifyGen3Service.paged(request, maxResults, nextToken));
        List<Gen3IntegrationConnection> found = store.connections(region).stream()
                .filter(connection -> integrationArn == null || integrationArn.equals(connection.integrationArn()))
                .filter(connection -> environmentArn == null || environmentArn.equals(connection.environmentArn()))
                .toList();
        return AmplifyGen3Service.page(found, Gen3IntegrationConnection::id, maxResults, nextToken);
    }

    public void disconnect(String id, String region) {
        AmplifyGen3RequestShapes.check("DeleteIntegrationConnection", identified(id));
        synchronized (gen3.lock()) {
            store.delete(requireConnection(id, region));
        }
    }

    // --------------------------------------------------------------- helpers

    /** The {@code ResourceConfiguration} of {@code type}, which only a custom integration can do without. */
    private static ObjectNode resource(Type type, JsonNode given) {
        if (!given.isObject() || given.isEmpty()) {
            if (type == Type.CUSTOM) {
                return null;
            }
            throw Gen3Settings.invalid("Integration type '" + type.id + "' needs a ResourceConfiguration.");
        }
        if (given.size() != 1 || !given.path(type.member).isObject()) {
            throw Gen3Settings.invalid("The ResourceConfiguration of integration type '" + type.id + "' has to be "
                    + type.member + ".");
        }
        return given.deepCopy().asObject();
    }

    /** What the resource gives, under the names {@code before} has for it. */
    private Map<String, Variable> resourceVariables(Type type, ObjectNode resource, String region,
                                                    Map<String, Variable> before) {
        Map<String, String> values = switch (type) {
            case S3 -> ofBucket(resource.get("S3").path("BucketArn").stringValue(""), region);
            case DSQL -> ofCluster(resource.get("Dsql"));
            case BEDROCK -> ofModel(resource.get("Bedrock"));
            case CUSTOM -> {
                checkCustom(resource);
                yield Map.of();
            }
        };
        Map<String, Variable> variables = new TreeMap<>();
        for (String key : type.variables) {
            Variable prior = before.get(key);
            variables.put(key, new Variable(values.get(key), PLAINTEXT, prior == null ? null : prior.override()));
        }
        return variables;
    }

    private Map<String, String> ofBucket(String arn, String region) {
        String bucket = AwsArnUtils.isArnFor(arn, "s3") ? AwsArnUtils.parse(arn).resource() : "";
        if (!s3.ownsBucket(bucket)) {
            throw Gen3Settings.invalid("The bucket '" + arn + "' does not exist in this account.");
        }
        String home = s3.getBucketRegion(bucket);
        return Map.of("BUCKET_NAME", bucket, "BUCKET_REGION", home == null ? region : home);
    }

    private Map<String, String> ofCluster(JsonNode cluster) {
        String arn = cluster.path("ClusterArn").stringValue("");
        String user = cluster.path("DatabaseUser").stringValue("admin");
        Supplier<AwsException> missing = () ->
                Gen3Settings.invalid("The cluster '" + arn + "' does not exist in this account.");
        if (!AwsArnUtils.isArnFor(arn, "dsql")) {
            throw missing.get();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(regionResolver.getAccountId()) || !parsed.resource().startsWith("cluster/")) {
            throw missing.get();
        }
        String id = parsed.resource().substring("cluster/".length());
        String host;
        try {
            host = dsql.getCluster(parsed.region(), id).getEndpoint();
        } catch (AwsException e) {
            throw missing.get();
        }
        return Map.of("PGHOST", host, "PGPORT", "5432", "PGDATABASE", "postgres", "PGUSER", user, "PGSSLMODE",
                "require", "DSQL_REGION", parsed.region(), "DSQL_ADMIN_USER", "admin");
    }

    private Map<String, String> ofModel(JsonNode model) {
        String region = model.get("RegionName").stringValue();
        if (!model.hasNonNull("ModelId")) {
            return Map.of("BEDROCK_REGION", region);
        }
        String id = model.get("ModelId").stringValue();
        if (!isFoundationModel(id, region) && !isSystemProfile(id, region)) {
            throw Gen3Settings.invalid("'" + id + "' is no foundation model or system-defined inference profile in "
                    + region + ".");
        }
        return Map.of("BEDROCK_REGION", region, "BEDROCK_MODEL_ID", id);
    }

    private boolean isFoundationModel(String id, String region) {
        try {
            bedrock.getFoundationModel(id, region);
            return true;
        } catch (AwsException e) {
            return false;
        }
    }

    private boolean isSystemProfile(String id, String region) {
        try {
            return INFERENCE_PROFILE.equals(bedrock.getInferenceProfile(id, region).type());
        } catch (AwsException e) {
            return false;
        }
    }

    /** Amplify does not look whether the resource exists, but it has to be one of the account. */
    private void checkCustom(ObjectNode resource) {
        String arn = resource == null ? null : resource.path("Custom").path("ResourceArn").stringValue(null);
        if (arn == null) {
            return;
        }
        String account = AwsArnUtils.parseOrThrow(arn, () -> Gen3Settings.invalid("'" + arn + "' is not an ARN."))
                .accountId();
        if (!account.isEmpty() && !account.equals(regionResolver.getAccountId())) {
            throw Gen3Settings.invalid("The resource '" + arn + "' is not in this account.");
        }
    }

    /** {@code variables} with what a request gives. What it leaves out of one stays, as the AWS CLI relies on. */
    private static Map<String, Variable> changed(Type type, Map<String, Variable> variables, JsonNode given) {
        Map<String, Variable> changed = new TreeMap<>(variables);
        for (JsonNode variable : given) {
            String key = variable.get("Key").stringValue();
            Variable before = changed.get(key);
            if (type != Type.CUSTOM && (before == null || variable.hasNonNull("Value"))) {
                throw Gen3Settings.invalid("Amplify sets the environment variables of type '" + type.id
                        + "', so '" + key + "' cannot be set.");
            }
            String kind = variable.path("Type").stringValue(before == null ? PLAINTEXT : before.type());
            if (type != Type.CUSTOM && !kind.equals(before.type())) {
                throw Gen3Settings.invalid("The environment variable '" + key + "' of type '" + type.id
                        + "' can only be renamed.");
            }
            String value = variable.path("Value").stringValue(before == null ? null : before.value());
            if (type == Type.CUSTOM && value == null) {
                throw Gen3Settings.invalid("Environment variable '" + key + "' needs a value.");
            }
            changed.put(key, new Variable(value, kind,
                    variable.path("KeyOverride").stringValue(before == null ? null : before.override())));
        }
        if (changed.size() > MAX_VARIABLES) {
            throw Gen3Settings.invalid("An integration can have up to " + MAX_VARIABLES + " environment variables.");
        }
        List<String> names = new ArrayList<>();
        changed.forEach((key, variable) -> names.add(variable.override() == null ? key : variable.override()));
        for (String name : names) {
            AmplifyGen3Service.checkVariableName(name);
        }
        if (names.stream().distinct().count() != names.size()) {
            throw Gen3Settings.invalid("Two environment variables of an integration cannot have the same name.");
        }
        return changed;
    }

    private Optional<Gen3Environment> environmentOfArn(String arn, String region) {
        String[] path = AwsArnUtils.isArn(arn) ? AwsArnUtils.parse(arn).resource().split("/") : new String[0];
        return path.length != 4 ? Optional.empty()
                : gen3.findApp(path[1], region).map(Gen3App::environments).map(all -> all.get(path[3]))
                        .filter(environment -> environment.arn().equals(arn));
    }

    private Gen3Integration require(String name, String region) {
        return store.integration(region, name).orElseThrow(() ->
                AmplifyGen3Service.notFound("Integration '" + name + "' not found"));
    }

    private Gen3IntegrationConnection requireConnection(String id, String region) {
        return store.connection(region, id).orElseThrow(() ->
                AmplifyGen3Service.notFound("Integration connection '" + id + "' not found"));
    }

    private ObjectNode named(String name) {
        return objectMapper.createObjectNode().put("IntegrationName", name);
    }

    private ObjectNode identified(String id) {
        return objectMapper.createObjectNode().put("ConnectionId", id);
    }

    private double now() {
        return EpochSeconds.fromInstant(clock.instant());
    }
}
