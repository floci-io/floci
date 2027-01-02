package io.floci.aws.services.stepfunctions;

import io.floci.aws.services.stepfunctions.model.StateMachine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A state {@code TestState} runs by itself.
 *
 * @param machine       stands for the state machine the state would run in, with the role the test gives
 * @param givenContext  what the request sets of the Context Object, or null
 * @param iterated      whether the state is one of a Map's, which reads an item from the Context Object
 * @param mock          what stands in for the state's work, or null to do it
 * @param retryCount    how often the retrier that matches the state's error has been used already
 * @param failureCount  how many of a Map's iterations fail, or null
 * @param readerData    what a Map's {@code ItemReader} reads, or null
 */
record StateTest(String name, JsonNode definition, String topLevelQueryLanguage, StateMachine machine, JsonNode input,
                 JsonNode givenContext, boolean iterated, ObjectNode variables, Mock mock, int retryCount,
                 Integer failureCount, String readerData, StateInspection inspection) {

    /** The result of the work, or the error it fails with when {@code result} is null. */
    record Mock(JsonNode result, String error, String cause) {
    }

    /** How the test ended. {@code output} and {@code nextState} are null where AWS leaves them out. */
    record Outcome(String status, JsonNode output, String nextState, String error, String cause) {

        static Outcome succeeded(AslExecutor.StateResult result) {
            return new Outcome("SUCCEEDED", result.output(), result.nextState(), null, null);
        }

        static Outcome caught(AslExecutor.StateResult result, AslExecutor.FailStateException failure) {
            return new Outcome("CAUGHT_ERROR", result.output(), result.nextState(), failure.error, failure.cause);
        }

        static Outcome retriable(AslExecutor.FailStateException failure) {
            return new Outcome("RETRIABLE", null, null, failure.error, failure.cause);
        }

        static Outcome failed(String error, String cause) {
            return new Outcome("FAILED", null, null, error, cause);
        }
    }

    /** The mocked result, or the mocked error thrown as the state's own. */
    JsonNode mockedResult() {
        if (mock.result() == null) {
            throw new AslExecutor.FailStateException(mock.error(), mock.cause());
        }
        return mock.result();
    }
}
