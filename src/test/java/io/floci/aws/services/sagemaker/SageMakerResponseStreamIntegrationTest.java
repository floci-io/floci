package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsEventStreamDecoder;
import io.floci.aws.core.common.AwsEventStreamDecoder.Message;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.StreamedReply;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@QuarkusTest
class SageMakerResponseStreamIntegrationTest {
    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=AKID/20261226/us-east-1/sagemaker/aws4_request";
    private static final String PATH = "/endpoints/llm/invocations-response-stream";

    @InjectMock
    SageMakerRuntimeInvoker invoker;

    @Test
    void theAnswerIsAnEventStream() {
        when(invoker.stream(any(), eq("us-east-1"), eq("llm"), any(), eq("trace-1"), eq("AllTraffic")))
                .thenReturn(new StreamedReply("application/jsonlines", null, "AllTraffic",
                        new ByteArrayInputStream("{\"outputs\":[\" a\"]}\n".getBytes(StandardCharsets.UTF_8)),
                        Duration.ofMinutes(8)));

        Response response = given().header("Authorization", AUTH).contentType("application/json")
                .header("X-Amzn-SageMaker-Accept", "application/jsonlines")
                .header("X-Amzn-SageMaker-Custom-Attributes", "trace-1")
                .header("X-Amzn-SageMaker-Target-Variant", "AllTraffic")
                .body("{\"inputs\":\"say a\"}").post(PATH);

        response.then().statusCode(200)
                .header("Content-Type", equalTo("application/vnd.amazon.eventstream"))
                .header("X-Amzn-SageMaker-Content-Type", equalTo("application/jsonlines"))
                .header("X-Amzn-SageMaker-Custom-Attributes", nullValue())
                .header("x-Amzn-Invoked-Production-Variant", equalTo("AllTraffic"));
        List<Message> messages = AwsEventStreamDecoder.decode(response.asByteArray());
        assertEquals(1, messages.size());
        assertEquals("{\"outputs\":[\" a\"]}\n", new String(messages.getFirst().payload(), StandardCharsets.UTF_8));
        ArgumentCaptor<Invocation> sent = ArgumentCaptor.forClass(Invocation.class);
        verify(invoker).stream(any(), any(), any(), sent.capture(), any(), any());
        assertEquals("application/jsonlines", sent.getValue().accept());
        assertEquals("{\"inputs\":\"say a\"}", new String(sent.getValue().body(), StandardCharsets.UTF_8));
    }

    @Test
    void aSynchronousInvocationNamesTheVariantThatAnswered() {
        when(invoker.invoke(any(), eq("us-east-1"), eq("llm"), any(), eq("AllTraffic")))
                .thenReturn(new SageMakerRuntimeInvoker.Reply(200, "text/plain", new byte[0], "AllTraffic"));

        given().header("Authorization", AUTH).contentType("application/json")
                .header("X-Amzn-SageMaker-Target-Variant", "AllTraffic")
                .body("{}").post("/endpoints/llm/invocations")
                .then().statusCode(200)
                .header("x-Amzn-Invoked-Production-Variant", equalTo("AllTraffic"));
    }

    @Test
    void aSynchronousInvocationOfAVariantThatIsNotHostedIsRefused() {
        when(invoker.invoke(any(), any(), any(), any(), eq("Other")))
                .thenThrow(new AwsException("ValidationError", "Variant Other of endpoint llm is not hosted.", 400));

        given().header("Authorization", AUTH).contentType("application/json")
                .header("X-Amzn-SageMaker-Target-Variant", "Other")
                .body("{}").post("/endpoints/llm/invocations")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationError"))
                .body("message", equalTo("Variant Other of endpoint llm is not hosted."));
    }

    @Test
    void anErrorBeforeTheStreamIsAModelError() {
        when(invoker.stream(any(), any(), any(), any(), any(), any()))
                .thenThrow(new SageMakerModelErrorException(400, "bad input"));

        given().header("Authorization", AUTH).contentType("application/json").body("{}").post(PATH)
                .then().statusCode(424)
                .body("__type", equalTo("ModelError"))
                .body("OriginalStatusCode", equalTo(400))
                .body("OriginalMessage", equalTo("bad input"));
    }
}
