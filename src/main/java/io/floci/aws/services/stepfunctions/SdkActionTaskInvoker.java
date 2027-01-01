package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsSdkActions;
import io.floci.aws.core.common.SdkActionCaller;
import io.floci.aws.core.common.SdkRequestReader;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.UUID;

/** Runs an {@code aws-sdk:<service>:<action>} task that no other code serves, through {@link SdkActionCaller}. */
@ApplicationScoped
public class SdkActionTaskInvoker {

    private final SdkActionCaller caller;

    @Inject
    public SdkActionTaskInvoker(SdkActionCaller caller) {
        this.caller = caller;
    }

    static boolean supports(StatesIntegration integration) {
        return integration.sdk() && integration.suffix().isEmpty()
                && AwsSdkActions.requiredMembers(integration.service(), integration.api()) != null
                && SdkActionCaller.answers(integration.service(), integration.api());
    }

    /** Throws {@link SdkActionCaller.TimedOutException} when the service does not answer within {@code timeout}. */
    JsonNode invoke(StatesIntegration integration, JsonNode input, String region, String roleArn, Duration timeout) {
        JsonNode request = request(integration, input);
        try {
            return caller.call(integration.service(), integration.api(), request, region,
                    new SdkActionCaller.Caller(roleArn, UUID.randomUUID().toString().replace("-", "")), timeout);
        } catch (SdkActionCaller.TimedOutException e) {
            throw e;
        } catch (SdkActionCaller.UnreadableBodyException e) {
            throw new AslExecutor.FailStateException(
                    AwsSdkActions.sdkName(integration.service()) + ".InvalidContent", e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new AslExecutor.FailStateException(
                    AwsSdkActions.sdkName(integration.service()) + ".SdkClientException",
                    "Unable to marshall request to JSON: " + e.getMessage());
        } catch (AwsException e) {
            throw failure(e);
        }
    }

    static AslExecutor.FailStateException failure(AwsException e) {
        return e instanceof SdkActionCaller.ServiceException answered
                ? new AslExecutor.FailStateException(answered.exceptionName(), answered.sdkMessage())
                : new AslExecutor.FailStateException("States.TaskFailed", e.getMessage());
    }

    private static JsonNode request(StatesIntegration integration, JsonNode input) {
        if (!input.isObject()) {
            throw unusable(input, "The value for the 'Arguments' field must be an object");
        }
        try {
            return SdkRequestReader.read(SdkRequestReader.Reader.STEP_FUNCTIONS, integration.service(),
                    integration.api(), input);
        } catch (SdkRequestReader.UnreadableException e) {
            throw unusable(input, e.getMessage());
        }
    }

    private static AslExecutor.FailStateException unusable(JsonNode input, String reason) {
        return new AslExecutor.FailStateException("States.Runtime",
                "The Parameters '" + input + "' could not be used to start the Task: [" + reason + "]");
    }
}
