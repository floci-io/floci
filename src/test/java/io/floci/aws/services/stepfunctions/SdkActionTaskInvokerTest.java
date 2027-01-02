package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SdkActionCaller;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SdkActionTaskInvokerTest {

    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/r";
    private static final Duration TIMEOUT = Duration.ofSeconds(7);

    private final SdkActionCaller caller = mock(SdkActionCaller.class);
    private final SdkActionTaskInvoker invoker = new SdkActionTaskInvoker(caller);

    private static StatesIntegration integration(String api) {
        return StatesIntegration.parse("arn:aws:states:::aws-sdk:" + api).orElseThrow();
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text.replace('\'', '"'));
    }

    private JsonNode invoke(String api, String input) {
        return invoker.invoke(integration(api), json(input), REGION, ROLE, TIMEOUT);
    }

    private AslExecutor.FailStateException failure(String api, String input) {
        return assertThrows(AslExecutor.FailStateException.class, () -> invoke(api, input));
    }

    @ParameterizedTest
    @CsvSource({"aws-sdk:kms:listAliases, true", "aws-sdk:kms:nope, false", "aws-sdk:nope:listAliases, false",
            "kms:listAliases, false", "aws-sdk:kms:listAliases.sync, false",
            "aws-sdk:codedeploy:getDeployment, true", "aws-sdk:codedeploy:getDeploymentInstance, false",
            "aws-sdk:globalaccelerator:listAccelerators, false"})
    void onlyAnSdkActionStepFunctionsHas_isSupported(String resource, boolean expected) {
        assertEquals(expected, SdkActionTaskInvoker.supports(
                StatesIntegration.parse("arn:aws:states:::" + resource).orElseThrow()));
    }

    @Test
    void theResponse_isTheResultOfTheTask() {
        when(caller.call(any(), any(), any(), any(), any(), any())).thenReturn(json("{'Aliases':[]}"));

        assertEquals(json("{'Aliases':[]}"), invoke("kms:listAliases", "{'Limit':1,'Marker':null}"));
        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(caller).call(any(), any(), request.capture(), any(), any(), eq(TIMEOUT));
        assertEquals(json("{'Limit':1}"), request.getValue());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "{'Limit':'5'}|The Parameters '{\"Limit\":\"5\"}' could not be used to start the Task: [The value for the field 'Limit' must be an INTEGER]",
            "{'Bogus':'5'}|The Parameters '{\"Bogus\":\"5\"}' could not be used to start the Task: [The field \"Bogus\" is not supported by Step Functions. Did you mean 'Limit'?]",
            "5|The Parameters '5' could not be used to start the Task: [The value for the 'Arguments' field must be an object]",
    })
    void aRequestThatDoesNotRead_failsBeforeTheCall(String input, String cause) {
        AslExecutor.FailStateException failure = failure("cloudwatchlogs:describeLogGroups", input);

        assertEquals("States.Runtime", failure.error);
        assertEquals(cause, failure.cause);
        verifyNoInteractions(caller);
    }

    @Test
    void anErrorOfTheService_isTheExceptionOfTheSdk() {
        when(caller.call(any(), any(), any(), any(), any(), any())).thenThrow(
                new SdkActionCaller.ServiceException("ssm", "ParameterNotFound", "", 400, "r", null));

        AslExecutor.FailStateException failure = failure("ssm:getParameter", "{'Name':'/none'}");

        assertEquals("Ssm.ParameterNotFoundException", failure.error);
        assertEquals("Service returned error code ParameterNotFound (Service: Ssm, Status Code: 400, Request ID: r) "
                + "(SDK Attempt Count: 1)", failure.cause);
    }

    @Test
    void aCallThatDoesNotComplete_failsTheTask() {
        when(caller.call(any(), any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("ServiceUnavailable", "The call did not complete: reset", 503));

        AslExecutor.FailStateException failure = failure("kms:listAliases", "{}");

        assertEquals("States.TaskFailed", failure.error);
        assertEquals("The call did not complete: reset", failure.cause);
    }

    @Test
    void aBodyThatIsNotText_failsTheTask() {
        when(caller.call(any(), any(), any(), any(), any(), any()))
                .thenThrow(new SdkActionCaller.UnreadableBodyException("Asset"));

        AslExecutor.FailStateException failure = failure("codeartifact:getPackageVersionAsset", "{}");

        assertEquals("Codeartifact.InvalidContent", failure.error);
        assertEquals("Failed to convert 'Asset' to string", failure.cause);
    }

    @Test
    void aRequestThatCannotBeWritten_isAClientErrorOfTheSdk() {
        when(caller.call(any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalArgumentException("Name cannot be empty."));

        AslExecutor.FailStateException failure = failure("scheduler:getSchedule", "{'Name':''}");

        assertEquals("Scheduler.SdkClientException", failure.error);
        assertEquals("Unable to marshall request to JSON: Name cannot be empty.", failure.cause);
    }

    @Test
    void everyCall_isMadeAsTheRoleInASessionOfItsOwn() {
        invoke("kms:listAliases", "{}");
        invoke("kms:listAliases", "{}");

        ArgumentCaptor<SdkActionCaller.Caller> callers = ArgumentCaptor.forClass(SdkActionCaller.Caller.class);
        verify(caller, times(2)).call(any(), any(), any(), any(), callers.capture(), any());
        List<SdkActionCaller.Caller> made = callers.getAllValues();
        assertEquals(ROLE, made.getFirst().roleArn());
        assertTrue(made.getFirst().sessionName().matches("[0-9a-f]{32}"), made.getFirst().sessionName());
        assertNotEquals(made.get(0).sessionName(), made.get(1).sessionName());
    }
}
