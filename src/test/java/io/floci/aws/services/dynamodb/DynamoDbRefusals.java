package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.function.ThrowingConsumer;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** Requests DynamoDB refuses, sent to a handler without any table. */
final class DynamoDbRefusals {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final ObjectReader BODY_READER =
            MAPPER.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final String REGION = "us-east-1";

    private DynamoDbRefusals() {}

    /** The message for {@code body}, in which a bare {@code A} stands for {@code {"S":"a"}}. */
    static String messageOf(String action, String body) {
        NativeDynamoDbJsonHandler handler = new NativeDynamoDbJsonHandler(
                new DynamoDbService(new InMemoryStorage<>()), null, null, MAPPER);
        return refusal(body, request -> handler.handle(action, request, REGION));
    }

    /** The same through {@link DynamoDbJsonHandler}, which checks the table name of a table call. */
    static String tableCallMessageOf(String action, String body) {
        DynamoDbJsonHandler handler = DynamoDbHandlerFixture.handler(new DynamoDbService(new InMemoryStorage<>()), null,
                new RegionResolver(REGION, "000000000000"));
        return refusal(body, request -> handler.handle(action, request, REGION));
    }

    private static String refusal(String body, ThrowingConsumer<JsonNode> handler) {
        JsonNode request = BODY_READER.readTree(body.replaceAll("([:\\[,])A(?=[,}\\]])", "$1{\"S\":\"a\"}"));
        return assertThrows(AwsException.class, () -> handler.accept(request)).getMessage();
    }
}
