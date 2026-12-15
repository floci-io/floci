package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Submits the SQL of a Redshift Data API target of an AWS service that runs it on the customer's behalf,
 * such as an EventBridge rule or a pipe: it builds the Data API request from the target's parameters,
 * has the caller's role checked for everything the submission needs, and then calls the Data API under the
 * owning account and region. The caller decides which service principal assumes the role and how a dynamic
 * parameter path is read, so the two stay with the service whose semantics they are.
 */
@ApplicationScoped
public class RedshiftDataTargetSubmitter {

    private static final Logger LOG = Logger.getLogger(RedshiftDataTargetSubmitter.class);

    /** The Data API fields of a target, as the service stored them, before any dynamic path is resolved. */
    public record Statement(String database, String dbUser, String secretArn, String sql, List<String> sqls,
                            String statementName, Boolean withEvent) {
    }

    /** Whether the role may submit what the permissions name; a present result is why it may not. */
    @FunctionalInterface
    public interface RoleCheck {
        Optional<String> refusal(List<Permission> permissions);
    }

    private final RedshiftDataService redshiftDataService;
    private final ObjectMapper objectMapper;

    @Inject
    public RedshiftDataTargetSubmitter(RedshiftDataService redshiftDataService, ObjectMapper objectMapper) {
        this.redshiftDataService = redshiftDataService;
        this.objectMapper = objectMapper;
    }

    /**
     * Submits the statement to the cluster or workgroup {@code targetArn} names. A statement with {@code Sqls}
     * is a batch, run as one transaction; the rest is a single statement.
     *
     * @param resolver turns a parameter value into the value to send, which is where a dynamic path is read
     * @param roleCheck refuses the submission when the role lacks a permission; an {@code AccessDeniedException}
     */
    public void submit(String targetArn, Statement statement, String roleArn, String account, String region,
                       UnaryOperator<String> resolver, RoleCheck roleCheck) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(targetArn);
        ObjectNode request = objectMapper.createObjectNode();
        String resource = arn.resource();
        if ("redshift".equals(arn.service()) && resource.startsWith("cluster:")) {
            request.put("ClusterIdentifier", resource.substring("cluster:".length()));
        } else if ("redshift-serverless".equals(arn.service()) && resource.startsWith("workgroup/")) {
            request.put("WorkgroupName", targetArn);
        } else {
            LOG.warnv("Redshift Data target has an unsupported resource ARN: {0}", targetArn);
            return;
        }
        putIfPresent(request, "Database", resolver.apply(statement.database()));
        putIfPresent(request, "DbUser", resolver.apply(statement.dbUser()));
        putIfPresent(request, "SecretArn", resolver.apply(statement.secretArn()));

        boolean batch = statement.sqls() != null;
        // The SQL does not change what the role needs, so the role is checked before a bad path in it is reported.
        authorize(targetArn, request, batch, account, region, roleCheck);
        putIfPresent(request, "Sql", resolver.apply(statement.sql()));
        putIfPresent(request, "StatementName", resolver.apply(statement.statementName()));
        if (batch) {
            ArrayNode sqls = request.putArray("Sqls");
            for (String sql : statement.sqls()) {
                sqls.add(resolver.apply(sql));
            }
        }
        if (statement.withEvent() != null) {
            request.put("WithEvent", statement.withEvent());
        }

        // Whoever signed the request that set the delivery off is not who the call runs as.
        if (batch) {
            RequestScopes.callAsService(account, region,
                    () -> redshiftDataService.batchExecuteStatement(request, region, roleArn));
        } else {
            RequestScopes.callAsService(account, region,
                    () -> redshiftDataService.executeStatement(request, region, roleArn));
        }
        LOG.debugv("Submitted SQL to Redshift Data API: {0}", targetArn);
    }

    /**
     * The service assumes the target's role to call the Data API, so the role has to be allowed the Data
     * API action and whatever authenticates it: a secret, temporary credentials for the database user,
     * or the Serverless workgroup's credentials. A refusal is an {@code AccessDeniedException}.
     */
    private void authorize(String targetArn, ObjectNode request, boolean batch, String account, String region,
                           RoleCheck roleCheck) {
        // A cluster runs by name in the owning account, whatever account the target ARN names, so that is the
        // cluster the role has to be allowed on.
        String statementTarget = request.has("ClusterIdentifier")
                ? AwsArnUtils.Arn.of("redshift", region, account,
                        "cluster:" + JsonNodes.asText(request.path("ClusterIdentifier"))).toString()
                : targetArn;
        List<Permission> permissions = permissions(
                batch ? "redshift-data:BatchExecuteStatement" : "redshift-data:ExecuteStatement",
                statementTarget, request, account, region);
        Optional<String> refusal = roleCheck.refusal(permissions);
        if (refusal.isPresent()) {
            throw new AwsException("AccessDeniedException", refusal.get(), 403);
        }
    }

    /**
     * What a Data API call on {@code target} needs: its action there and whatever authenticates it, read from the
     * request. A call on a session's target, which names neither a cluster nor a workgroup, has a session's own
     * credentials, so it needs only the action.
     */
    public static List<Permission> permissions(String action, String target, JsonNode request, String account,
                                               String region) {
        List<Permission> permissions = new ArrayList<>();
        permissions.add(new Permission(action, target));
        // The Data API ignores a blank value, so it picks the credentials the same way.
        String secret = JsonNodes.asText(request.path("SecretArn"), "");
        if (!secret.isBlank()) {
            // A secret named without its ARN has no resource to authorize against, and the Data API
            // rejects it as an invalid SecretArn before reading it, so no permission is checked for it.
            if (AwsArnUtils.isArn(secret)) {
                permissions.add(new Permission("secretsmanager:GetSecretValue", secret));
            }
        } else if (request.has("WorkgroupName")) {
            permissions.add(new Permission("redshift-serverless:GetCredentials", target));
        } else if (request.has("ClusterIdentifier") && !JsonNodes.asText(request.path("DbUser"), "").isBlank()) {
            String cluster = JsonNodes.asText(request.path("ClusterIdentifier"));
            permissions.add(new Permission("redshift:GetClusterCredentials",
                    AwsArnUtils.Arn.of("redshift", region, account,
                            "dbuser:" + cluster + "/" + JsonNodes.asText(request.path("DbUser"))).toString()));
            permissions.add(new Permission("redshift:GetClusterCredentials",
                    AwsArnUtils.Arn.of("redshift", region, account,
                            "dbname:" + cluster + "/" + JsonNodes.asText(request.path("Database"))).toString()));
        }
        return permissions;
    }

    private static void putIfPresent(ObjectNode request, String field, String value) {
        if (value != null) {
            request.put(field, value);
        }
    }
}
