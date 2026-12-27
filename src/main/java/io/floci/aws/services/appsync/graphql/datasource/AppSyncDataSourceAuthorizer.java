package io.floci.aws.services.appsync.graphql.datasource;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.appsync.model.DataSource;
import io.floci.aws.services.appsync.model.DataSourceType;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Checks the data source role before a resolver accesses a backing AWS resource. */
@ApplicationScoped
public class AppSyncDataSourceAuthorizer {

    private final IamService iamService;
    private final AssumeRolePolicyEvaluator trustEvaluator;
    private final IamPolicyEvaluator policyEvaluator;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final EmulatorConfig config;

    @Inject
    public AppSyncDataSourceAuthorizer(IamService iamService,
                                       AssumeRolePolicyEvaluator trustEvaluator,
                                       IamPolicyEvaluator policyEvaluator,
                                       RegionResolver regionResolver,
                                       ObjectMapper objectMapper,
                                       EmulatorConfig config) {
        this.iamService = iamService;
        this.trustEvaluator = trustEvaluator;
        this.policyEvaluator = policyEvaluator;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.config = config;
    }

    public void authorize(DataSource dataSource, Object request, String region) {
        // HTTP authorization depends on its optional signing configuration and is handled by its invoker.
        if (dataSource.getType() == DataSourceType.NONE || dataSource.getType() == DataSourceType.HTTP
                || !config.services().iam().enforcementEnabled()) {
            return;
        }
        String roleArn = dataSource.getServiceRoleArn();
        if (roleArn == null || roleArn.isBlank()) {
            throw denied(dataSource, "no serviceRoleArn is configured");
        }
        AwsArnUtils.Arn roleId;
        try {
            roleId = AwsArnUtils.parse(roleArn);
        } catch (IllegalArgumentException e) {
            throw denied(dataSource, "serviceRoleArn is not an IAM role ARN");
        }
        if (!AwsArnShapes.isIamRole(roleId)
                || roleId.resource().endsWith("/")) {
            throw denied(dataSource, "serviceRoleArn is not an IAM role ARN");
        }
        AwsArnUtils.Arn sourceId;
        try {
            sourceId = AwsArnUtils.parse(dataSource.getDataSourceArn());
        } catch (IllegalArgumentException e) {
            throw denied(dataSource, "data source ARN is invalid");
        }
        if (!"appsync".equals(sourceId.service()) || !sourceId.partition().equals(roleId.partition())
                || !sourceId.accountId().equals(roleId.accountId())) {
            throw denied(dataSource, "service role belongs to a different account or partition");
        }
        int suffix = sourceId.resource().indexOf("/datasources/");
        if (!sourceId.resource().startsWith("apis/") || suffix < 0) {
            throw denied(dataSource, "data source ARN is invalid");
        }
        String sourceArn = dataSource.getDataSourceArn().substring(0,
                dataSource.getDataSourceArn().indexOf("/datasources/"));
        String sourceAccount = sourceId.accountId();
        String roleName = roleId.resource().substring(roleId.resource().lastIndexOf('/') + 1);
        Optional<IamRole> role = iamService.findRole(roleId.accountId(), roleName);
        if (role.isEmpty()) {
            return;
        }
        if (!roleArn.equals(role.get().getArn())) {
            throw denied(dataSource, "service role does not exist");
        }
        String servicePrincipal = ServicePrincipals.of("appsync");
        if (!trustEvaluator.allowsService(role.get(), servicePrincipal, sourceArn, sourceAccount)) {
            throw denied(dataSource, "service role does not trust " + servicePrincipal);
        }

        List<Permission> permissions = permissions(dataSource, request, region, roleId);
        if (permissions.isEmpty()) {
            // Let the invoker report a malformed/unsupported operation or missing configuration.
            return;
        }
        CallerContext caller = iamService.resolvePrincipalContext(roleArn);
        Map<String, List<String>> conditionContext = IamConditionContextResolver.regionCalledContext(region);
        for (Permission permission : permissions) {
            if (policyEvaluator.simulatePrincipalPolicy(caller, permission.action(),
                    permission.resource(), conditionContext) != IamPolicyEvaluator.SimulationDecision.ALLOWED) {
                throw denied(dataSource, "service role cannot perform " + permission.action()
                        + " on " + permission.resource());
            }
        }
    }

    private List<Permission> permissions(DataSource dataSource, Object request, String region,
                                         AwsArnUtils.Arn roleId) {
        return switch (dataSource.getType()) {
            case AMAZON_DYNAMODB -> dynamoDbPermissions(dataSource, request, region, roleId);
            case AWS_LAMBDA -> lambdaPermissions(dataSource);
            case RELATIONAL_DATABASE -> relationalPermissions(dataSource, region);
            default -> throw denied(dataSource, "data source type is not supported for role authorization");
        };
    }

    private List<Permission> dynamoDbPermissions(DataSource dataSource, Object request, String region,
                                                  AwsArnUtils.Arn roleId) {
        String table = text(dataSource.getDynamodbConfig(), "tableName");
        JsonNode normalized = objectMapper.valueToTree(request == null ? Map.of() : request);
        String operation = JsonNodes.asText(normalized.path("operation"), null);
        if (table == null || operation == null) {
            return List.of();
        }
        String action = switch (operation) {
            case "GetItem", "PutItem", "UpdateItem", "DeleteItem", "Query", "Scan" ->
                    IamAuthorizedActions.actionFor("dynamodb", operation);
            default -> throw denied(dataSource, "DynamoDB operation is not supported for role authorization");
        };
        String resource = new AwsArnUtils.Arn(roleId.partition(), "dynamodb", region,
                roleId.accountId(), "table/" + table).toString();
        String index = JsonNodes.asText(normalized.path("index"), null);
        if (index != null && !index.isBlank()
                && ("Query".equals(operation) || "Scan".equals(operation))) {
            resource += "/index/" + index;
        }
        return List.of(new Permission(action, resource));
    }

    private List<Permission> lambdaPermissions(DataSource dataSource) {
        String functionArn = text(dataSource.getLambdaConfig(), "lambdaFunctionArn");
        return functionArn == null ? List.of()
                : List.of(new Permission(IamAuthorizedActions.actionFor("lambda", "Invoke"), functionArn));
    }

    private List<Permission> relationalPermissions(DataSource dataSource, String region) {
        Map<String, Object> config = dataSource.getRelationalDatabaseConfig();
        Object rawEndpoint = config == null ? null : config.get("rdsHttpEndpointConfig");
        if (!(rawEndpoint instanceof Map<?, ?> endpoint)) {
            return List.of();
        }
        String cluster = text(endpoint, "dbClusterIdentifier");
        String secret = text(endpoint, "awsSecretStoreArn");
        if (cluster == null || secret == null) {
            return List.of();
        }
        String endpointRegion = text(endpoint, "awsRegion");
        String clusterArn = AwsArnUtils.looksLikeArn(cluster) ? cluster
                : AwsArnUtils.Arn.of("rds", endpointRegion == null ? region : endpointRegion,
                        regionResolver.getAccountId(), "cluster:" + cluster).toString();
        List<Permission> permissions = new ArrayList<>();
        permissions.add(new Permission(IamAuthorizedActions.actionFor("rds-data", "ExecuteStatement"), clusterArn));
        permissions.add(new Permission(IamAuthorizedActions.actionFor("secretsmanager", "GetSecretValue"), secret));
        return permissions;
    }

    private static String text(Map<?, ?> values, String key) {
        Object value = values == null ? null : values.get(key);
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value);
    }

    private static AwsException denied(DataSource dataSource, String reason) {
        return new AwsException("AccessDeniedException",
                "AppSync data source " + dataSource.getName() + ": " + reason, 403);
    }

    private record Permission(String action, String resource) {}
}
