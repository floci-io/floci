package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.iam.ServiceCaller;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Who a Redshift statement assumes an IAM role for: a database user of a cluster or of a serverless workgroup. What the
 * role's trust policy sees of them comes from {@code aws/redshift-role-trust.json}, which
 * {@code tools/aws/fetch_redshift_role_trust.py} vendors from the Amazon Redshift Management Guide.
 *
 * @param accountId the account of the cluster or workgroup; null when a role is used on no cluster's behalf, which is
 *                  not Redshift assuming it
 * @param associatedRoleArns the roles attached to it; null when they are not known, and so not checked
 * @param resourceArn the ARN of the cluster or workgroup; null when it is not known, and then no Region is either
 * @param databaseUser the database user running the statement; null when it is not known, and then the role is assumed
 *                     with no external ID
 * @param callerAccessKeyId the access key of the IAM identity the connection signed in as, which
 *                          {@code IAM_ROLE 'SESSION'} reaches Amazon S3 as; null when a database user signed in
 */
public record RedshiftRoleCaller(String accountId, List<String> associatedRoleArns, String resourceArn,
                                 String databaseUser, String callerAccessKeyId) {

    static final String RESOURCE = "aws/redshift-role-trust.json";
    private static final JsonNode TABLE = VendoredResources.read(RESOURCE, "Redshift role trust",
            input -> JacksonConfig.jsonMapper().readTree(input));
    private static final String CLUSTERS = "redshift";
    private static final Pattern REPLACEABLE = Pattern.compile("\\$\\{([^}]+)}");
    private static final Pattern RESOURCE_TYPE = Pattern.compile("^[^:/]+[:/]");

    /** A role another service uses on no cluster's behalf, whose trust that service has already had checked. */
    public static final RedshiftRoleCaller NO_CLUSTER = new RedshiftRoleCaller(null, null);

    /** A caller of whom only the account and its roles are known. */
    public RedshiftRoleCaller(String accountId, List<String> associatedRoleArns) {
        this(accountId, associatedRoleArns, null, null);
    }

    /** A caller whose connection is not known to be an IAM identity's. */
    public RedshiftRoleCaller(String accountId, List<String> associatedRoleArns, String resourceArn,
                              String databaseUser) {
        this(accountId, associatedRoleArns, resourceArn, databaseUser, null);
    }

    /**
     * The action the role of {@code command} must be allowed, as the paragraph of the guides giving its permission
     * names it ({@code commandRoles}): {@code lambda:InvokeFunction} for {@code CREATE EXTERNAL FUNCTION}.
     *
     * @throws IllegalStateException when the vendored file gives the command no action, or more than one
     */
    public static String commandAction(String command) {
        List<String> actions = given(TABLE, "commandRoles").valueStream()
                .filter(entry -> command.equals(entry.path("command").asString()))
                .map(entry -> entry.path("action").asString()).distinct().toList();
        if (actions.size() != 1) {
            throw new IllegalStateException(RESOURCE + " gives " + actions + " for " + command + ", not one action");
        }
        return actions.getFirst();
    }

    /** Redshift assuming a role for this caller. */
    public ServiceCaller service() {
        AwsArnUtils.Arn resource = resourceArn == null ? null : AwsArnUtils.parse(resourceArn);
        JsonNode caller = given(TABLE.path("callers"), resource == null ? CLUSTERS : resource.service());
        List<String> principals = given(caller, "principals").valueStream().map(JsonNode::asString).toList();
        if (resource == null) {
            return new ServiceCaller(principals, null, null, accountId, Map.of());
        }
        String regional = filled(given(TABLE, "regionalPrincipal").asString(), resource);
        return new ServiceCaller(principals, regional, resourceArn, accountId, requestKeys(caller, resource));
    }

    private Map<String, List<String>> requestKeys(JsonNode caller, AwsArnUtils.Arn resource) {
        if (databaseUser == null) {
            return Map.of();
        }
        AwsArnUtils.Arn user = AwsArnUtils.parse(filled(given(caller, "externalId").asString(), resource));
        String externalId = new AwsArnUtils.Arn(resource.partition(), user.service(), user.region(), user.accountId(),
                user.resource()).toString();
        return IamConditionContextResolver.withCarriedMember(Map.of(), given(TABLE, "action").asString(),
                given(TABLE, "externalIdMember").asString(), externalId);
    }

    /** {@code format} with what the guide marks as replaceable: a name or an ID is the resource's own. */
    private String filled(String format, AwsArnUtils.Arn resource) {
        return REPLACEABLE.matcher(format).replaceAll(name -> Matcher.quoteReplacement(switch (name.group(1)) {
            case "region" -> resource.region();
            case "account-id" -> resource.accountId();
            case "user-name" -> databaseUser;
            case "cluster-name", "workgroup-id" -> RESOURCE_TYPE.matcher(resource.resource()).replaceFirst("");
            default -> throw new IllegalStateException(RESOURCE + " has a value it is not known how to give: "
                    + name.group());
        }));
    }

    private static JsonNode given(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (value.isMissingNode()) {
            throw new IllegalStateException(RESOURCE + " carries no " + name);
        }
        return value;
    }
}
