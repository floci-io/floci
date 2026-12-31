package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import tools.jackson.databind.ObjectMapper;

import static org.mockito.Mockito.mock;

/** The handler requests reach first, over the native engine. */
final class DynamoDbHandlerFixture {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private DynamoDbHandlerFixture() {}

    static DynamoDbJsonHandler handler(DynamoDbService service, DynamoDbStreamService streams, RegionResolver regions) {
        NativeDynamoDbJsonHandler nativeHandler = new NativeDynamoDbJsonHandler(service, streams, null, MAPPER);
        return new DynamoDbJsonHandler(
                new NativeDynamoDbBackend(nativeHandler, null, null, service, streams, null, MAPPER),
                regions, mock(CreatedServiceLinkedRoles.class), mock(DynamoDbCallerAccess.class));
    }
}
