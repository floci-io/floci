package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbJsonHandler;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * An AWS integration calls its service as who it says it calls as: the role its credentials name, or the caller of
 * the API it passes through, or nobody.
 */
class AwsServiceRouterInvokeTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/api";

    private final DynamoDbJsonHandler dynamoDb = mock(DynamoDbJsonHandler.class);
    private final AwsServiceRouter router = new AwsServiceRouter(
            null, dynamoDb, null, null, null, null, null, null, null, null, null, null, null, null, null);
    private final JsonNode request = JacksonConfig.jsonMapper().createObjectNode().put("TableName", "orders");

    /**
     * A DynamoDB integration with a role calls DynamoDB as that role, so what an import or export it starts reads and
     * writes in Amazon S3 is decided for the role.
     */
    @Test
    void aDynamoDbIntegrationWithARoleCallsDynamoDbAsTheRole() throws Exception {
        router.invoke("dynamodb", "ImportTable", request, "us-east-1", new IntegrationCaller(ROLE, null));

        verify(dynamoDb).handleAsRole("ImportTable", request, "us-east-1", ROLE);
        verify(dynamoDb, never()).handle("ImportTable", request, "us-east-1");
    }

    /** One without a role calls DynamoDB as the request it serves, its caller where it passes the caller through. */
    @Test
    void aDynamoDbIntegrationWithoutARoleCallsDynamoDbAsTheRequestItServes() throws Exception {
        router.invoke("dynamodb", "ImportTable", request, "us-east-1", IntegrationCaller.NOBODY);

        verify(dynamoDb).handle("ImportTable", request, "us-east-1");
        verify(dynamoDb, never()).handleAsRole("ImportTable", request, "us-east-1", ROLE);
    }
}
