package io.floci.aws.core.common;

import io.floci.aws.services.lambda.LambdaController;
import io.floci.aws.services.s3.S3Controller;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * A request holds one ID, in the shape of the service the first to ask names, whoever asks next.
 */
class AwsRequestIdsTest {

    private static final String S3_REQUEST_ID = "[0-9ABCDEFGHJKMNPQRSTVWXYZ]{16}";
    private static final String UUID_REQUEST_ID =
            "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";

    @Test
    void anS3RouteAskingFirstKeepsOneS3ShapedIdWhoeverAsksNext() {
        RoutingContext request = request();

        String id = AwsRequestIds.of(request, S3Controller.class);

        assertThat(id, matchesPattern(S3_REQUEST_ID));
        assertThat(AwsRequestIds.of(request, S3Controller.class), equalTo(id));
        assertThat(AwsRequestIds.of(request, LambdaController.class), equalTo(id));
        assertThat(AwsRequestIds.of(request, null), equalTo(id));
    }

    @Test
    void anotherRouteAskingFirstKeepsOneUuidWhoeverAsksNext() {
        RoutingContext request = request();

        String id = AwsRequestIds.of(request, LambdaController.class);

        assertThat(id, matchesPattern(UUID_REQUEST_ID));
        assertThat(AwsRequestIds.of(request, S3Controller.class), equalTo(id));
    }

    private static RoutingContext request() {
        Map<String, Object> data = new HashMap<>();
        RoutingContext request = mock(RoutingContext.class);
        doAnswer(invocation -> data.get(invocation.<String>getArgument(0))).when(request).get(anyString());
        doAnswer(invocation -> {
            data.put(invocation.getArgument(0), invocation.getArgument(1));
            return request;
        }).when(request).put(anyString(), any());
        return request;
    }
}
