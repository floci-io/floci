package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.core.storage.InMemoryStorage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** Requests DynamoDB refuses, sent to a handler without any table. */
final class DynamoDbRefusals {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private DynamoDbRefusals() {}

    /** The message for {@code body}, in which a bare {@code A} stands for {@code {"S":"a"}}. */
    static String messageOf(String action, String body) {
        NativeDynamoDbJsonHandler handler = new NativeDynamoDbJsonHandler(
                new DynamoDbService(new InMemoryStorage<>()), null, null, MAPPER);
        JsonNode request = MAPPER.readTree(body.replaceAll("([:\\[,])A(?=[,}\\]])", "$1{\"S\":\"a\"}"));
        return assertThrows(AwsException.class, () -> handler.handle(action, request, "us-east-1")).getMessage();
    }
}
