package io.floci.aws.services.appsync.graphql.datasource;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.appsync.model.DataSource;
import io.floci.aws.services.appsync.model.DataSourceType;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Checks the data source role before a resolver accesses a backing AWS resource. */
@ApplicationScoped
public class AppSyncDataSourceAuthorizer {

    /** The namespace of AppSync, whose guide gives the policies of the role a data source is accessed as. */
    private static final String SERVICE = "appsync";

    private final IamService iamService;
    private final AssumeRolePolicyEvaluator trustEvaluator;
    private final IamPolicyEvaluator policyEvaluator;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final RegionResolver regionResolver;
    private final EmulatorConfig config;

    @Inject
    public AppSyncDataSourceAuthorizer(IamService iamService,
                                       AssumeRolePolicyEvaluator trustEvaluator,
                                       IamPolicyEvaluator policyEvaluator,
                                       RoleResourceAccessAuthorizer roleAccess,
                                       RegionResolver regionResolver,
                                       EmulatorConfig config) {
        this.iamService = iamService;
        this.trustEvaluator = trustEvaluator;
        this.policyEvaluator = policyEvaluator;
        this.roleAccess = roleAccess;
        this.regionResolver = regionResolver;
        this.config = config;
    }

    /**
     * Checks {@code dataSource}'s role before a resolver reaches the resource behind it: that the role is one AppSync
     * may take on for the data source, and that it may act on the resource a Lambda or relational database data source
     * names. A DynamoDB data source's role is decided on each request its invoker sends
     * ({@link #authorizeRequest}).
     */
    public void authorize(DataSource dataSource, String region) {
        // HTTP authorization depends on its optional signing configuration and is handled by its invoker.
        if (dataSource.getType() == DataSourceType.NONE || dataSource.getType() == DataSourceType.HTTP
                || !config.services().iam().enforcementEnabled()) {
            return;
        }
        Optional<AwsArnUtils.Arn> roleId = assumableRole(dataSource);
        if (roleId.isEmpty()) {
            return;
        }
        List<Permission> permissions = permissions(dataSource, region);
        if (permissions.isEmpty()) {
            // Let the invoker report a malformed/unsupported operation or missing configuration.
            return;
        }
        CallerContext caller = iamService.resolvePrincipalContext(dataSource.getServiceRoleArn());
        Map<String, List<String>> conditionContext = IamConditionContextResolver.regionCalledContext(region);
        for (Permission permission : permissions) {
            if (policyEvaluator.simulatePrincipalPolicy(caller, permission.action(),
                    permission.resource(), conditionContext) != IamPolicyEvaluator.SimulationDecision.ALLOWED) {
                throw denied(dataSource, "service role cannot perform " + permission.action()
                        + " on " + permission.resource());
            }
        }
    }

    /**
     * Refuses the request for {@code operation}, as {@code <namespace>:<Operation>}, that a resolver has its data
     * source's service make as the data source's role, unless the role may make it as the same request made directly
     * may be made ({@link RoleResourceAccessAuthorizer#requestRefusal}): the action, its resources and their keys come
     * from the generated tables, a query of an index on the index, and the role also needs what the request has its
     * service ask of another as the caller, a table's customer managed key among them. Nothing is checked with IAM
     * enforcement off, or for a role IAM does not hold, as {@link #authorize} leaves it.
     */
    public void authorizeRequest(DataSource dataSource, String operation, JsonNode request, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        Optional<AwsArnUtils.Arn> roleId = assumableRole(dataSource);
        if (roleId.isEmpty()) {
            return;
        }
        roleAccess.requestRefusal(dataSource.getServiceRoleArn(), operation, SentRequest.json(request),
                roleId.get().partition(), region, roleId.get().accountId()).ifPresent(reason -> {
                    throw denied(dataSource, reason);
                });
    }

    /**
     * The ARN of {@code dataSource}'s role, when it is a role of the data source's account IAM holds that trusts
     * AppSync for the data source's API; empty for one IAM does not hold, which is left unchecked. Refuses a data
     * source with no role, one not of an IAM role, of another account or partition, or not trusting AppSync for it.
     */
    private Optional<AwsArnUtils.Arn> assumableRole(DataSource dataSource) {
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
            return Optional.empty();
        }
        if (!roleArn.equals(role.get().getArn())) {
            throw denied(dataSource, "service role does not exist");
        }
        String servicePrincipal = ServicePrincipals.of(SERVICE);
        if (!trustEvaluator.allowsService(role.get(), servicePrincipal, sourceArn, sourceAccount)) {
            throw denied(dataSource, "service role does not trust " + servicePrincipal);
        }
        return Optional.of(roleId);
    }

    private List<Permission> permissions(DataSource dataSource, String region) {
        return switch (dataSource.getType()) {
            case AMAZON_DYNAMODB -> List.of();
            case AWS_LAMBDA -> lambdaPermissions(dataSource);
            case RELATIONAL_DATABASE -> relationalPermissions(dataSource, region);
            default -> throw denied(dataSource, "data source type is not supported for role authorization");
        };
    }

    private List<Permission> lambdaPermissions(DataSource dataSource) {
        String functionArn = text(dataSource.getLambdaConfig(), "lambdaFunctionArn");
        return functionArn == null ? List.of() : List.of(new Permission(roleAction(functionArn), functionArn));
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
        permissions.add(new Permission(roleAction(clusterArn), clusterArn));
        permissions.add(new Permission(roleAction(secret), secret));
        return permissions;
    }

    /**
     * The action the data source's role needs on {@code arn}: the one the AppSync guide's data source role policies
     * allow on a resource of the service the ARN names, as the generated table gives it.
     */
    private static String roleAction(String arn) {
        String service = AwsArnUtils.parse(arn).service();
        return IamAuthorizedActions.dataSourceRoleAction(SERVICE, service).orElseThrow(() -> new IllegalStateException(
                "The generated table gives AppSync's data source role no action on a resource of " + service));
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
