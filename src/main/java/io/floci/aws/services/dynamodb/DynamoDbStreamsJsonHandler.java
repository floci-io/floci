package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;

/**
 * The public DynamoDB Streams entry point, for requests with X-Amz-Target prefix
 * {@code DynamoDBStreams_20120810.}. It resolves the account and region the operation acts in and dispatches
 * through the selected backend: another account's stream where the operation has cross-account support
 * ({@link DynamoDbJsonHandler#accountActedIn}).
 */
@ApplicationScoped
public class DynamoDbStreamsJsonHandler {

    private final DynamoDbOperations operations;
    private final RegionResolver regionResolver;
    private final DynamoDbStoredResourceArns stored;

    @Inject
    public DynamoDbStreamsJsonHandler(DynamoDbOperations operations, RegionResolver regionResolver,
                                      DynamoDbStoredResourceArns stored) {
        this.operations = operations;
        this.regionResolver = regionResolver;
        this.stored = stored;
    }

    public Response handle(String action, JsonNode request, String region) throws Exception {
        DynamoDbRequestShapes.checkStreams(action, request);
        String inRegion = region != null ? region : regionResolver.getDefaultRegion();
        String account = DynamoDbJsonHandler.accountActedIn(regionResolver, DynamoDbJsonHandler.operation(action),
                request, inRegion, stored);
        return account == null ? handleIn(action, request, inRegion)
                : RequestScopes.callAsChecked(account, inRegion, () -> handleIn(action, request, inRegion));
    }

    private Response handleIn(String action, JsonNode request, String region) throws Exception {
        Scope scope = new Scope(regionResolver.getAccountId(), region);
        return DynamoDbJsonHandler.toResponse(
                operations.execute(new Call(scope, Api.DYNAMODB_STREAMS, action, request)));
    }
}
