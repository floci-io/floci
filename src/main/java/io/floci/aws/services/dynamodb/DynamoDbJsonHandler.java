package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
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

    private static final Set<String> CALLS_REFUSING_ANOTHER_ACCOUNT_FIRST = Set.of("CreateTable", "DeleteTable",
            "DescribeTable", "UpdateTable", "DescribeTimeToLive", "UpdateTimeToLive", "DescribeContinuousBackups",
            "UpdateContinuousBackups", "DescribeContributorInsights", "UpdateContributorInsights",
            "ListContributorInsights", "CreateBackup", "ListBackups", "DescribeKinesisStreamingDestination",
            "EnableKinesisStreamingDestination", "DisableKinesisStreamingDestination",
            "UpdateKinesisStreamingDestination");

    private final DynamoDbOperations operations;
    private final RegionResolver regionResolver;

    @Inject
    public DynamoDbJsonHandler(DynamoDbOperations operations, RegionResolver regionResolver) {
        this.operations = operations;
        this.regionResolver = regionResolver;
    }

    public Response handle(String action, JsonNode input, String region) throws Exception {
        JsonNode request = DynamoDbLoneSurrogates.replace(input);
        Scope scope = new Scope(regionResolver.getAccountId(),
                region != null ? region : regionResolver.getDefaultRegion());
        if (CALLS_REFUSING_ANOTHER_ACCOUNT_FIRST.contains(action) && request != null) {
            DynamoDbTableNames.requireTableCallArn(JsonNodes.asText(request.path("TableName"), null),
                    scope.region(), regionResolver.partitionForRegion(scope.region()), scope.accountId());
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
        return toResponse(operations.execute(new Call(scope, Api.DYNAMODB, action, request)));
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
