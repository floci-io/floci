package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.Role;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3Integration;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.IntegrationGrant;
import io.floci.aws.services.iam.IamAuthorizedActions.RoleGrant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The role a deployment runs as. In the permission mode {@code SCOPED} a session policy limits its servers to the
 * integrations of the environment and the branches of its backend (User Guide, "Permission modes"). The guide also
 * names the writing of logs and the refreshing of the cache, but no actions for them.
 */
@ApplicationScoped
public class Gen3SessionPolicies {

    /** "up to 2,048 bytes" (User Guide, "Quotas"). */
    static final int MAX_BYTES = 2048;

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]+)}");

    private final Gen3ConnectStore connect;
    private final BedrockService bedrock;

    @Inject
    public Gen3SessionPolicies(Gen3ConnectStore connect, BedrockService bedrock) {
        this.connect = connect;
        this.bedrock = bedrock;
    }

    /** The role a deployment that is made now runs as. */
    Role roleOf(Gen3Environment environment, boolean backend, String region) {
        String arn = environment.settings().path("EnvironmentRoleArn").stringValue(null);
        boolean full = "FULL".equals(environment.settings().path("EnvironmentRolePermissionMode").stringValue(null));
        return new Role(arn, environment.arn(), full ? null : policy(environment, backend, region));
    }

    static boolean tooLarge(Role role) {
        return role.sessionPolicy() != null
                && role.sessionPolicy().getBytes(StandardCharsets.UTF_8).length > MAX_BYTES;
    }

    private String policy(Gen3Environment environment, boolean backend, String region) {
        ObjectNode policy = MAPPER.createObjectNode().put("Version", "2012-10-17");
        ArrayNode statements = policy.putArray("Statement");
        for (Gen3Integration integration : connect.integrationsOf(region, environment)) {
            // The service of a type such as aws:s3:bucket. A custom integration has none, and is for the mode FULL.
            String[] type = integration.typeId().split(":");
            if (type.length == 3) {
                List<IntegrationGrant> grants = IamAuthorizedActions.integrationGrants(type[1]);
                for (IntegrationGrant grant : grants) {
                    if (applies(grant, grants, integration)) {
                        allow(statements, grant.actions(),
                                grant.anywhere() ? List.of("*") : resourcesOf(integration, region));
                    }
                }
            }
        }
        if (backend) {
            for (RoleGrant grant : IamAuthorizedActions.roleGrantsFor(AmplifyGen3Service.SERVICE, environment.arn())) {
                allow(statements, grant.actions(),
                        grant.arnFormats().stream().map(format -> within(environment.arn(), format)).toList());
            }
        }
        return policy.toString();
    }

    private static void allow(ArrayNode statements, List<String> actions, List<String> resources) {
        ObjectNode statement = statements.addObject().put("Effect", "Allow");
        statement.set("Action", MAPPER.valueToTree(actions));
        statement.set("Resource", MAPPER.valueToTree(resources));
    }

    /** Whether the integration connects as the user the grant is for, if it is for one. */
    private static boolean applies(IntegrationGrant grant, List<IntegrationGrant> all, Gen3Integration integration) {
        String user = integration.resource().path("Dsql").path("DatabaseUser").stringValue("admin");
        return grant.otherUser() ? all.stream().noneMatch(other -> user.equals(other.user()))
                : grant.user() == null || grant.user().equals(user);
    }

    private List<String> resourcesOf(Gen3Integration integration, String region) {
        ObjectNode resource = integration.resource();
        if (resource.has("S3")) {
            String bucket = resource.get("S3").get("BucketArn").stringValue();
            return List.of(bucket, bucket + "/*");
        }
        if (resource.has("Dsql")) {
            return List.of(resource.get("Dsql").get("ClusterArn").stringValue());
        }
        return modelsOf(resource.get("Bedrock").path("ModelId").stringValue(null),
                resource.get("Bedrock").path("RegionName").stringValue(region));
    }

    /** A pinned model, or a pinned inference profile with "each model that it routes to", or all when none is. */
    private List<String> modelsOf(String id, String region) {
        if (id == null) {
            return List.of("*");
        }
        return bedrock.heldProfile(id, region).map(profile -> {
            Set<String> arns = new LinkedHashSet<>(List.of(profile.inferenceProfileArn()));
            arns.addAll(profile.models());
            return List.copyOf(arns);
        }).orElseGet(() -> List.of(AwsArnUtils.Arn.of("bedrock", region, "", "foundation-model/" + id).toString()));
    }

    /**
     * The ARNs of {@code format} that are the environment's: each variable of the environment's own ARN has its value
     * there, the principal is Amplify's, and any other variable is a wildcard.
     */
    private static String within(String environmentArn, String format) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(environmentArn);
        Map<String, String> values = new HashMap<>(Map.of("Partition", arn.partition(),
                "ServicePrincipalName", ServicePrincipals.of(arn.service())));
        if (format.contains(":" + arn.service() + ":")) {
            String[] path = arn.resource().split("/");
            values.putAll(Map.of("Region", arn.region(), "Account", arn.accountId(), "AppName", path[1],
                    "EnvironmentName", path[3]));
        }
        return VARIABLE.matcher(format).replaceAll(match ->
                Matcher.quoteReplacement(values.getOrDefault(match.group(1), "*")));
    }
}
