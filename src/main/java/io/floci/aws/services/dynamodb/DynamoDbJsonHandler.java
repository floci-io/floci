package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The public DynamoDB entry point used by the JSON and CBOR controllers, API Gateway AWS
 * integrations, AppSync and Step Functions. It resolves the caller's account and region and
 * dispatches through the selected backend. CRC32, JSON 1.0 and CBOR conversion stay in the controllers.
 */
@ApplicationScoped
public class DynamoDbJsonHandler {

    private static final String NAMESPACE = "dynamodb";
    /**
     * The table calls that check their table before anything else: its account, against the account the call acts in
     * ({@link #accountActedIn}), its ARN and its name.
     */
    private static final Set<String> CALLS_REFUSING_ANOTHER_ACCOUNT_FIRST = Set.of("CreateTable", "DeleteTable",
            "DescribeTable", "UpdateTable", "DescribeTimeToLive", "UpdateTimeToLive", "DescribeContinuousBackups",
            "UpdateContinuousBackups", "DescribeContributorInsights", "UpdateContributorInsights",
            "ListContributorInsights", "CreateBackup", "ListBackups", "DescribeKinesisStreamingDestination",
            "EnableKinesisStreamingDestination", "DisableKinesisStreamingDestination",
            "UpdateKinesisStreamingDestination");
    private static final Set<String> REPLICA_AUTO_SCALING_CALLS =
            Set.of("DescribeTableReplicaAutoScaling", "UpdateTableReplicaAutoScaling");

    private final DynamoDbOperations operations;
    private final RegionResolver regionResolver;
    private final CreatedServiceLinkedRoles createdRoles;
    private final DynamoDbCallerAccess callerAccess;

    @Inject
    public DynamoDbJsonHandler(DynamoDbOperations operations, RegionResolver regionResolver,
                               CreatedServiceLinkedRoles createdRoles, DynamoDbCallerAccess callerAccess) {
        this.operations = operations;
        this.regionResolver = regionResolver;
        this.createdRoles = createdRoles;
        this.callerAccess = callerAccess;
    }

    /**
     * {@link #handle} for a request a service makes as a role it acts as, an API Gateway integration's, an AppSync data
     * source's or a Step Functions task's: that service decided beforehand what the role needs for it, the
     * service-linked roles the operation has DynamoDB create among them ({@code RoleResourceAccessAuthorizer}), and
     * DynamoDB creates them once the operation succeeds, where the account has none yet
     * ({@link CreatedServiceLinkedRoles#create}).
     */
    public Response handle(String action, JsonNode input, String region) throws Exception {
        return handle(action, input, region, false);
    }

    /**
     * As {@link #handle(String, JsonNode, String)}, for an operation another service calls as the role
     * {@code roleArn} it acts as, which is the caller the operation reads and writes Amazon S3 as while it runs
     * ({@link DynamoDbCallerAccess#asRole}): an import's source, an export's destination.
     */
    public Response handleAsRole(String action, JsonNode input, String region, String roleArn) throws Exception {
        return callerAccess.asRole(roleArn, region != null ? region : regionResolver.getDefaultRegion(),
                () -> handle(action, input, region, false));
    }

    /**
     * {@link #handle} for a request a caller sends DynamoDB itself, over its JSON or CBOR protocol: the operation has
     * DynamoDB create each service-linked role it creates when the account has none yet
     * ({@link CreatedServiceLinkedRoles}), decided as the caller before the operation runs, refused with
     * {@code AccessDeniedException} where the caller may not have it made, and made once the operation succeeds. API
     * Gateway integrations, AppSync and Step Functions call {@link #handle} as the role they act as, which is not the
     * caller of the request they serve, and decide the role themselves.
     */
    public Response handleCallerRequest(String action, JsonNode input, String region) throws Exception {
        return handle(action, input, region, true);
    }

    private Response handle(String action, JsonNode input, String region, boolean callers) throws Exception {
        JsonNode request = DynamoDbLoneSurrogates.replace(input);
        String inRegion = region != null ? region : regionResolver.getDefaultRegion();
        String account = accountActedIn(regionResolver, operation(action), request, inRegion, null);
        return account == null ? handleIn(action, request, inRegion, callers)
                : RequestScopes.callAsChecked(account, inRegion, () -> handleIn(action, request, inRegion, callers));
    }

    /**
     * The other account whose resources the request names by ARN, where the generated request resources read the
     * operation's resources in the account their ARN names ({@code inItsAccount}), as the DynamoDB guide gives the
     * operation cross-account support ("If you only provide the table name parameter instead of a complete ARN, the API
     * operation will be performed on the table in the account to which the requestor belongs"): the operation acts in
     * that account. Null where it names the caller's alone, those of two accounts, which it refuses, or an account that
     * is none; a table of another account is then refused, as for every other operation. {@code stored} resolves a
     * resource named through a member, a stream through its {@code ShardIterator}.
     */
    static String accountActedIn(RegionResolver regionResolver, String operation, JsonNode request, String region,
                                 DynamoDbStoredResourceArns stored) {
        return RequestResources.otherAccountActedIn(regionResolver, operation, request, region, stored);
    }

    private Response handleIn(String action, JsonNode request, String region, boolean callers) throws Exception {
        Scope scope = new Scope(regionResolver.getAccountId(), region);
        boolean refusesAnotherAccount = CALLS_REFUSING_ANOTHER_ACCOUNT_FIRST.contains(action);
        if (request != null && (refusesAnotherAccount || REPLICA_AUTO_SCALING_CALLS.contains(action))) {
            String table = request.hasNonNull("TableName") ? JsonNodes.asText(request.get("TableName")) : null;
            if (refusesAnotherAccount) {
                DynamoDbTableNames.requireTableCallAccount(table, scope.accountId());
            }
            DynamoDbTableNames.requireTableCallArn(table, scope.region(),
                    regionResolver.partitionForRegion(scope.region()));
            DynamoDbTableNames.requireTableCallName(table);
        }
        // Null writes make DynamoDB check the account ahead of the request's other faults.
        if ("BatchWriteItem".equals(action) && request != null
                && DynamoDbBatchRequestItems.holdsNullWrites(request.path("RequestItems"))) {
            Collection<String> tables = request.path("RequestItems").propertyNames();
            DynamoDbTableNames.requireOneAccount(tables, scope.accountId());
            for (String table : tables) {
                DynamoDbTableNames.requireCallerAccount(table, scope.accountId());
            }
        }
        String operation = operation(action);
        if (callers) {
            createdRoles.refusal(operation, request).ifPresent(refusal -> {
                throw new AwsException("AccessDeniedException", refusal, 400);
            });
        }
        Reply reply = operations.execute(new Call(scope, Api.DYNAMODB, action, request));
        if (reply.status() / 100 == 2) {
            createdRoles.create(operation, request);
        }
        return toResponse(reply);
    }

    /**
     * The operation a request for {@code action} is, as {@code <namespace>:<Operation>}, by which the generated IAM
     * tables read it: the name {@link #handle} gives its own request, for a service sending one through it.
     */
    public static String operation(String action) {
        return NAMESPACE + ":" + action;
    }

    public Response handleLegacy(String action, JsonNode request, String region) throws Exception {
        Scope scope = new Scope(regionResolver.getAccountId(),
                region != null ? region : regionResolver.getDefaultRegion());
        return toResponse(new DynamoDbLegacyProtocol(operations, scope)
                .execute(action, DynamoDbLoneSurrogates.replace(request)));
    }

    static Response toResponse(Reply reply) {
        Response.ResponseBuilder builder = Response.status(reply.status()).entity(reply.body());
        for (Map.Entry<String, List<String>> header : reply.headers().entrySet()) {
            for (String value : header.getValue()) {
                builder.header(header.getKey(), value);
            }
        }
        return builder.build();
    }
}
