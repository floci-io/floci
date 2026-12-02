package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.lambda.LambdaController;
import io.floci.aws.services.secretsmanager.SecretsManagerJsonHandler;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SdkManagementTaskInvokerTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final EcsJsonHandler ecs = mock(EcsJsonHandler.class);
    private final LambdaController lambda = mock(LambdaController.class);
    private final ServiceRegistry registry = mock(ServiceRegistry.class);
    private final SdkManagementTaskInvoker invoker = new SdkManagementTaskInvoker(ecs,
            lambda, mock(SecretsManagerJsonHandler.class), registry, mapper);

    /**
     * The Lambda request a task sends, as the API models it: the mapping's UUID, its path label, from the task's
     * Uuid alone, the rest of the input its body; a UUID in the input is no member the body holds, so it names none.
     */
    @Test
    void aLambdaTasksRequestTakesTheMappingsUuidAsTheApisUuid() throws Exception {
        assertEquals(mapper.readTree("{\"UUID\":\"u-2\",\"BatchSize\":5}"),
                SdkManagementTaskInvoker.lambdaRequest(mapper.readTree("{\"Uuid\":\"u-2\",\"BatchSize\":5}")));
        assertEquals(mapper.readTree("{\"BatchSize\":5}"),
                SdkManagementTaskInvoker.lambdaRequest(mapper.readTree("{\"UUID\":\"u-1\",\"BatchSize\":5}")));
        assertEquals(mapper.readTree("{}"), SdkManagementTaskInvoker.lambdaRequest(mapper.readTree("[]")));
    }

    @Test
    void lambdaMappingUpdateUsesSdkUuidWithoutMutatingTheTaskInput() throws Exception {
        when(registry.isServiceEnabled("lambda")).thenReturn(true);
        when(lambda.updateEventSourceMapping(eq("mapping-id"), anyString()))
                .thenReturn(Response.ok(mapper.readTree("{\"UUID\":\"mapping-id\",\"State\":\"Disabled\"}")).build());
        JsonNode request = mapper.readTree("{\"Uuid\":\"mapping-id\",\"Enabled\":false,\"BatchSize\":3}");

        JsonNode result = invoker.invoke(lambdaMappingIntegration(), request, "eu-west-2");

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(lambda).updateEventSourceMapping(eq("mapping-id"), body.capture());
        assertEquals(mapper.readTree("{\"Enabled\":false,\"BatchSize\":3}"), mapper.readTree(body.getValue()));
        assertEquals("mapping-id", request.path("Uuid").asString());
        assertEquals("mapping-id", result.path("UUID").asString());
        assertEquals("Disabled", result.path("State").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"Uuid\":null}", "{\"Uuid\":\"\"}", "{\"Uuid\":\" \"}",
            "{\"UUID\":\"mapping-id\"}"})
    void lambdaMappingUpdateRejectsInvalidSdkUuidRequests(String requestJson) throws Exception {
        when(registry.isServiceEnabled("lambda")).thenReturn(true);
        JsonNode request = mapper.readTree(requestJson);

        AslExecutor.FailStateException error = assertThrows(AslExecutor.FailStateException.class,
                () -> invoker.invoke(lambdaMappingIntegration(), request, "eu-west-2"));

        assertEquals("Lambda.InvalidParameterValueException", error.error);
        assertEquals("Uuid is required.", error.cause);
        verifyNoInteractions(lambda);
    }

    @Test
    void recasesModeledEcsMembersWithoutChangingLogOptionKeysOrValues() throws Exception {
        when(registry.isServiceEnabled("ecs")).thenReturn(true);
        JsonNode response = mapper.readTree("""
                {"service":{"createdAt":1.5,"serviceConnectConfiguration":{
                  "logConfiguration":{"options":{"CreatedAt":42,"lowercase-key":"value"}}}}}
                """);
        when(ecs.handle(eq("UpdateService"), any(), eq("eu-west-2")))
                .thenReturn(Response.ok(response).build());
        JsonNode request = mapper.readTree("""
                {"Cluster":"example","Service":"example","ServiceConnectConfiguration":{
                  "LogConfiguration":{"Options":{"CreatedAt":42,"lowercase-key":"value"}}}}
                """);
        JsonNode result = invoker.invoke(integration(), request, "eu-west-2");

        ArgumentCaptor<JsonNode> input = ArgumentCaptor.forClass(JsonNode.class);
        verify(ecs).handle(eq("UpdateService"), input.capture(), eq("eu-west-2"));
        assertEquals(request.path("ServiceConnectConfiguration").path("LogConfiguration").path("Options"),
                input.getValue().path("serviceConnectConfiguration").path("logConfiguration").path("options"));
        assertEquals("1970-01-01T00:00:01.500Z", result.path("Service").path("CreatedAt").asString());
        assertEquals(response.path("service").path("serviceConnectConfiguration").path("logConfiguration").path("options"),
                result.path("Service").path("ServiceConnectConfiguration").path("LogConfiguration").path("Options"));
    }

    @Test
    void rendersTaskSetTimestampsAsIsoStrings() throws Exception {
        when(registry.isServiceEnabled("ecs")).thenReturn(true);
        JsonNode response = mapper.readTree("""
                {"services":[{"serviceName":"example","taskSets":[{"id":"ecs-svc/1",
                  "createdAt":1.5,"updatedAt":2,"stabilityStatusAt":3.25}]}]}
                """);
        when(ecs.handle(eq("DescribeServices"), any(), eq("us-east-1")))
                .thenReturn(Response.ok(response).build());
        JsonNode result = invoker.invoke(
                StatesIntegration.parse("arn:aws:states:::aws-sdk:ecs:describeServices").orElseThrow(),
                mapper.readTree("{\"Cluster\":\"example\",\"Services\":[\"example\"]}"), "us-east-1");

        JsonNode taskSet = result.path("Services").path(0).path("TaskSets").path(0);
        assertEquals("1970-01-01T00:00:01.500Z", taskSet.path("CreatedAt").asString());
        assertEquals("1970-01-01T00:00:02.000Z", taskSet.path("UpdatedAt").asString());
        assertEquals("1970-01-01T00:00:03.250Z", taskSet.path("StabilityStatusAt").asString());
    }

    @Test
    void aDisabledServiceFailsBeforeCallingItsHandler() {
        AslExecutor.FailStateException error = assertThrows(AslExecutor.FailStateException.class,
                () -> invoker.invoke(integration(), mapper.createObjectNode(), "us-east-1"));
        assertEquals("Ecs.ServiceNotAvailableException", error.error);
        verifyNoInteractions(ecs);
    }

    @Test
    void handlerErrorResponsesBecomeCatchableSdkExceptions() {
        when(registry.isServiceEnabled("ecs")).thenReturn(true);
        when(ecs.handle(anyString(), any(), anyString())).thenReturn(Response.status(400)
                .entity(new AwsErrorResponse("ClientException", "synthetic failure")).build());
        AslExecutor.FailStateException error = assertThrows(AslExecutor.FailStateException.class,
                () -> invoker.invoke(integration(), mapper.createObjectNode(), "us-east-1"));
        assertEquals("Ecs.ClientException", error.error);
        assertEquals("synthetic failure", error.cause);
    }

    private static StatesIntegration integration() {
        return StatesIntegration.parse("arn:aws:states:::aws-sdk:ecs:updateService").orElseThrow();
    }

    private static StatesIntegration lambdaMappingIntegration() {
        return StatesIntegration.parse("arn:aws:states:::aws-sdk:lambda:updateEventSourceMapping").orElseThrow();
    }
}
