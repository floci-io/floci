package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/** Reads and checks a {@code TestState} request, has the executor run the state, and words the answer. */
final class StateTester {

    /** The name AWS gives a state sent without a state machine around it. */
    static final String LONE_STATE = "StateName";

    private static final Set<String> MOCKED_TYPES = Set.of("Task", "Map", "Parallel");
    private static final Pattern VARIABLE_NAME = Pattern.compile("[\\p{L}_][\\p{L}\\p{N}\\p{M}_]*");

    /** The state a request names, and the definition it is part of. */
    private record Located(String name, JsonNode state, boolean iterated) {
    }

    private final AslExecutor executor;
    private final ObjectMapper mapper;
    private final BiFunction<String, Boolean, String> definitionProblem;

    /**
     * @param definitionProblem gives why a definition is refused, or null, taking whether it only holds a state sent
     *                          by itself
     */
    StateTester(AslExecutor executor, ObjectMapper mapper,
                BiFunction<String, Boolean, String> definitionProblem) {
        this.executor = executor;
        this.mapper = mapper;
        this.definitionProblem = definitionProblem;
    }

    ObjectNode test(JsonNode request, String region, String accountId) {
        StepFunctionsRequestShapes.checkTestState(request);
        JsonNode definition = readDefinition(JsonNodes.asText(request.path("definition")));
        String stateName = JsonNodes.asText(request.path("stateName"), null);
        boolean lone = stateName == null;
        if (lone && !definition.path("Type").isString()) {
            throw invalidDefinition("Missing required field: 'Type'");
        }
        JsonNode machineDefinition = lone ? wrapped(definition) : definition;
        Located located = lone ? new Located(LONE_STATE, definition, false)
                : locate(machineDefinition.path("States"), stateName, false);
        if (located == null) {
            throw invalid("State not found in definition");
        }
        String type = JsonNodes.asText(located.state().path("Type"));
        JsonNode mock = request.path("mock");
        boolean mocked = mock.isObject();
        if (!mocked && ("Map".equals(type) || "Parallel".equals(type))) {
            throw invalidDefinition("TestState API does not support Map or Parallel states. Supported state types "
                    + "include: [Task, Wait, Pass, Succeed, Fail, Choice]");
        }
        String problem = definitionProblem.apply(machineDefinition.toString(), lone);
        if (problem != null) {
            throw invalidDefinition(problem);
        }
        String roleArn = JsonNodes.asText(request.path("roleArn"), null);
        checkRequest(request, located, type, mocked, roleArn);

        String level = JsonNodes.asText(request.path("inspectionLevel"), "INFO");
        StateInspection inspection = new StateInspection(mapper,
                executor.isJsonata(located.state(), JsonNodes.asText(definition.path("QueryLanguage"), null)),
                "TRACE".equals(level), JsonNodes.asBoolean(request.path("revealSecrets"), false));
        JsonNode input = readInput(inspection, JsonNodes.asText(request.path("input"), "{}"));
        inspection.record("input", input);
        StateTest.Mock stateMock = mocked ? readMock(inspection, mock, located, type) : null;
        JsonNode configuration = request.path("stateConfiguration");
        ObjectNode variables = request.hasNonNull("variables")
                ? readVariables(JsonNodes.asText(request.path("variables"))) : mapper.createObjectNode();
        JsonNode context = request.hasNonNull("context")
                ? readObject("context", JsonNodes.asText(request.path("context"))) : null;
        StateTest test = new StateTest(located.name(), located.state(),
                lone ? null : JsonNodes.asText(definition.path("QueryLanguage"), null),
                machine(roleArn, region, accountId), input, context, located.iterated(), variables, stateMock,
                JsonNodes.asInt(configuration.path("retrierRetryCount"), 0),
                configuration.hasNonNull("mapIterationFailureCount")
                        ? JsonNodes.asInt(configuration.path("mapIterationFailureCount"), 0) : null,
                JsonNodes.asText(configuration.path("mapItemReaderData"), null), inspection);
        StateTest.Outcome outcome = run(test);
        if (request.hasNonNull("variables") || !variables.isEmpty()) {
            inspection.record("variables", variables);
        }
        return answer(outcome, inspection, !"INFO".equals(level));
    }

    private StateTest.Outcome run(StateTest test) {
        try {
            return executor.testState(test);
        } catch (AwsException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return StateTest.Outcome.failed("States.Timeout", null);
        } catch (Exception e) {
            return StateTest.Outcome.failed("States.Runtime", e.getMessage());
        }
    }

    private ObjectNode answer(StateTest.Outcome outcome, StateInspection inspection, boolean inspected) {
        ObjectNode response = mapper.createObjectNode();
        if (outcome.output() != null) {
            response.put("output", inspection.text(outcome.output()));
        }
        if (outcome.error() != null) {
            response.put("error", outcome.error());
        }
        if (outcome.cause() != null) {
            response.put("cause", outcome.cause());
        }
        if (inspected) {
            response.set("inspectionData", inspection.data());
        }
        if (outcome.nextState() != null) {
            response.put("nextState", outcome.nextState());
        }
        response.put("status", outcome.status());
        return response;
    }

    private void checkRequest(JsonNode request, Located located, String type, boolean mocked, String roleArn) {
        if (roleArn != null && !isRole(roleArn)) {
            throw new AwsException("InvalidArn", "Invalid Role Arn: '" + roleArn + "'", 400);
        }
        if (!mocked) {
            if (request.hasNonNull("context")) {
                throw invalid("TestState does not support context when a mock is not specified.");
            }
            if ("Task".equals(type)) {
                String resource = JsonNodes.asText(located.state().path("Resource"), "");
                if (needsMock(resource)) {
                    throw invalid("TestState requires a mock to test a Task state with the resource " + resource);
                }
                if (roleArn == null) {
                    throw invalid("RoleArn must be specified when testing a Task state");
                }
            }
            return;
        }
        if (!MOCKED_TYPES.contains(type)) {
            throw invalid("State type '" + type + "' is not supported when a mock is specified");
        }
        JsonNode mock = request.path("mock");
        if (mock.hasNonNull("result") && mock.hasNonNull("errorOutput")) {
            throw invalid("A test mock should have only one of the following fields: [result, errorOutput].");
        }
        if (!mock.hasNonNull("result") && !mock.hasNonNull("errorOutput")) {
            throw invalid("A test mock should have one of the following fields: [result, errorOutput].");
        }
        if (JsonNodes.asBoolean(request.path("revealSecrets"), false)) {
            throw invalid("TestState does not support RevealSecrets when a mock is specified.");
        }
        String cause = JsonNodes.asText(request.path("stateConfiguration").path("errorCausedByState"), null);
        if (cause != null && locateInside(located.state(), cause) == null) {
            throw invalid("The ErrorCausedByState specified was not found in the state definition");
        }
    }

    /** Activities, {@code .sync} jobs and task tokens are waited for, which a test does not do. */
    private boolean needsMock(String resource) {
        return executor.isActivityArn(resource) || StatesIntegration.isCallback(resource)
                || StatesIntegration.parse(resource).filter(task -> !task.suffix().isEmpty()).isPresent();
    }

    private static boolean isRole(String roleArn) {
        try {
            return AwsArnShapes.isIamRole(AwsArnUtils.parse(roleArn));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private JsonNode readDefinition(String text) {
        try {
            JsonNode definition = mapper.readTree(text);
            if (definition.isObject()) {
                return definition;
            }
        } catch (JacksonException e) {
            throw invalidDefinition("The state definition must be valid JSON");
        }
        throw invalidDefinition("The state definition must be valid JSON");
    }

    private JsonNode wrapped(JsonNode state) {
        ObjectNode definition = mapper.createObjectNode();
        definition.put("StartAt", LONE_STATE);
        definition.putObject("States").set(LONE_STATE, state);
        return definition;
    }

    /** The state called {@code name} among {@code states} or inside one of them. */
    private static Located locate(JsonNode states, String name, boolean iterated) {
        if (states.path(name).isObject()) {
            return new Located(name, states.get(name), iterated);
        }
        for (JsonNode state : states) {
            Located inside = locateInside(state, name);
            if (inside != null) {
                return new Located(inside.name(), inside.state(), iterated || inside.iterated());
            }
        }
        return null;
    }

    private static Located locateInside(JsonNode state, String name) {
        for (String field : List.of("ItemProcessor", "Iterator")) {
            Located inside = locate(state.path(field).path("States"), name, true);
            if (inside != null) {
                return inside;
            }
        }
        for (JsonNode branch : state.path("Branches")) {
            Located inside = locate(branch.path("States"), name, false);
            if (inside != null) {
                return inside;
            }
        }
        return null;
    }

    private static JsonNode readInput(StateInspection inspection, String text) {
        String problem = ExecutionInputs.problem(text);
        if (problem == null) {
            try {
                return inspection.read(text);
            } catch (JacksonException e) {
                problem = e.getOriginalMessage();
            }
        }
        throw new AwsException("InvalidExecutionInput",
                "Invalid State Machine Execution Input: '" + problem + "'", 400);
    }

    private static StateTest.Mock readMock(StateInspection inspection, JsonNode mock, Located located, String type) {
        if (mock.hasNonNull("errorOutput")) {
            JsonNode error = mock.path("errorOutput");
            return new StateTest.Mock(null, JsonNodes.asText(error.path("error"), null),
                    JsonNodes.asText(error.path("cause"), null));
        }
        JsonNode result;
        try {
            result = inspection.read(JsonNodes.asText(mock.path("result")));
        } catch (JacksonException e) {
            throw notJson("mock.result");
        }
        if ("Task".equals(type)) {
            MockedResults.check(JsonNodes.asText(located.state().path("Resource"), null), result,
                    JsonNodes.asText(mock.path("fieldValidationMode"), MockedResults.STRICT));
        }
        return new StateTest.Mock(result, null, null);
    }

    private ObjectNode readVariables(String text) {
        ObjectNode variables = readObject("variables", text);
        for (String name : variables.propertyNames()) {
            if (!VARIABLE_NAME.matcher(name).matches()) {
                throw invalid("Invalid variable name '" + name
                        + "': the variable name contains invalid characters.");
            }
        }
        return variables;
    }

    private ObjectNode readObject(String member, String text) {
        try {
            if (mapper.readTree(text) instanceof ObjectNode object) {
                return object;
            }
        } catch (JacksonException e) {
            throw notJson(member);
        }
        throw invalid("The value of '" + member + "' must be a valid JSON object.");
    }

    private static StateMachine machine(String roleArn, String region, String accountId) {
        StateMachine machine = new StateMachine();
        machine.setName("TestState");
        machine.setStateMachineArn(AwsArnUtils.Arn.of("states", region, accountId, "stateMachine:TestState")
                .toString());
        machine.setRoleArn(roleArn);
        return machine;
    }

    private static AwsException notJson(String member) {
        return invalid("The value of '" + member + "' is not valid JSON.");
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException invalidDefinition(String message) {
        return new AwsException("InvalidDefinition", message, 400);
    }
}
