package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.stepfunctions.model.MockedResponseStep;
import io.floci.aws.services.stepfunctions.model.MockedTestCase;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Loads the Step Functions Local compatible mock configuration file
 * ({@code MockConfigFile.json}) referenced by {@code SFN_MOCK_CONFIG} or
 * {@code floci.services.stepfunctions.mock-config-file}. The file is re-read when its
 * modification time changes, so it can be edited without restarting the emulator.
 */
@ApplicationScoped
public class SfnMockLoader {

    private static final Logger LOG = Logger.getLogger(SfnMockLoader.class);

    private final Optional<String> configuredPath;
    private final ObjectMapper objectMapper;
    private volatile CachedMockFile cache;

    private record CachedMockFile(String path, long lastModified, JsonNode root) {
    }

    @Inject
    public SfnMockLoader(EmulatorConfig config, ObjectMapper objectMapper) {
        this(config.services().stepfunctions().mockConfigFile(), objectMapper);
    }

    SfnMockLoader(Optional<String> configuredPath, ObjectMapper objectMapper) {
        this.configuredPath = configuredPath.filter(path -> !path.isBlank());
        this.objectMapper = objectMapper;
    }

    /**
     * Resolves a test case selected via {@code StartExecution} on
     * {@code <stateMachineArn>#<testCaseName>}. Throws {@code ValidationException} when no
     * mock configuration is configured or the test case cannot be resolved from it.
     */
    public MockedTestCase requireTestCase(String stateMachineName, String testCaseName) {
        String path = configuredPath.orElseThrow(() -> new AwsException("ValidationException",
                "Cannot run test case '" + testCaseName + "': no mock configuration file is configured. "
                        + "Set SFN_MOCK_CONFIG to the path of a mock configuration file.", 400));
        JsonNode root = load(path);
        JsonNode testCases = root.path("StateMachines").path(stateMachineName).path("TestCases");
        if (!testCases.isObject()) {
            throw new AwsException("ValidationException",
                    "State machine '" + stateMachineName + "' has no test cases in mock configuration file "
                            + path, 400);
        }
        JsonNode testCase = testCases.path(testCaseName);
        if (!testCase.isObject()) {
            throw new AwsException("ValidationException",
                    "Test case '" + testCaseName + "' is not defined for state machine '" + stateMachineName
                            + "' in mock configuration file " + path, 400);
        }
        JsonNode mockedResponses = root.path("MockedResponses");
        LinkedHashMap<String, List<MockedResponseStep>> stateResponses = new LinkedHashMap<>();
        testCase.properties().iterator().forEachRemaining(entry -> {
            String stateName = entry.getKey();
            JsonNode responseKey = entry.getValue();
            if (!responseKey.isString()) {
                throw new AwsException("ValidationException",
                        "Test case '" + testCaseName + "' state '" + stateName
                                + "' must reference a MockedResponses entry by name", 400);
            }
            JsonNode responseNode = mockedResponses.path(JsonNodes.asText(responseKey));
            if (!responseNode.isObject()) {
                throw new AwsException("ValidationException",
                        "Mocked response '" + JsonNodes.asText(responseKey) + "' referenced by test case '"
                                + testCaseName + "' state '" + stateName + "' is not defined", 400);
            }
            stateResponses.put(stateName, parseSteps(JsonNodes.asText(responseKey), responseNode));
        });
        LOG.debugv("Resolved mock test case {0}#{1} covering states {2}",
                stateMachineName, testCaseName, stateResponses.keySet());
        return new MockedTestCase(stateMachineName, testCaseName, Map.copyOf(stateResponses));
    }

    private JsonNode load(String path) {
        Path file = Path.of(path);
        long lastModified;
        try {
            lastModified = Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            throw new AwsException("ValidationException",
                    "Mock configuration file not found: " + path, 400);
        }
        CachedMockFile cached = cache;
        if (cached != null && cached.path().equals(path) && cached.lastModified() == lastModified) {
            return cached.root();
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(Files.readAllBytes(file));
        } catch (JacksonException | IOException e) {
            throw new AwsException("ValidationException",
                    "Failed to read mock configuration file " + path + ": " + e.getMessage(), 400);
        }
        if (root == null || !root.isObject()) {
            throw new AwsException("ValidationException",
                    "Mock configuration file " + path + " must contain a JSON object", 400);
        }
        cache = new CachedMockFile(path, lastModified, root);
        return root;
    }

    /**
     * An entry with no attempts stays empty instead of being rejected. Step Functions Local
     * treats it as a lookup that finds nothing, so the execution starts and fails with
     * {@code States.Runtime} only if the state that names it is entered.
     */
    private List<MockedResponseStep> parseSteps(String responseKey, JsonNode responseNode) {
        ArrayList<MockedResponseStep> steps = new ArrayList<>();
        responseNode.properties().iterator().forEachRemaining(
                entry -> steps.add(parseStep(responseKey, entry.getKey(), entry.getValue())));
        steps.sort(Comparator.comparingInt(MockedResponseStep::fromAttempt));
        return List.copyOf(steps);
    }

    private MockedResponseStep parseStep(String responseKey, String attemptRange, JsonNode step) {
        int[] range = parseAttemptRange(responseKey, attemptRange);
        JsonNode returnNode = step.get("Return");
        JsonNode throwNode = step.get("Throw");
        if ((returnNode == null) == (throwNode == null)) {
            throw new AwsException("ValidationException",
                    "Mocked response '" + responseKey + "' attempt '" + attemptRange
                            + "' must contain exactly one of Return or Throw", 400);
        }
        if (returnNode != null) {
            return new MockedResponseStep(range[0], range[1], returnNode, null, null);
        }
        String error = JsonNodes.asText(throwNode.path("Error"), null);
        if (error == null || error.isBlank()) {
            throw new AwsException("ValidationException",
                    "Mocked response '" + responseKey + "' attempt '" + attemptRange
                            + "' Throw must contain a non-empty Error", 400);
        }
        return new MockedResponseStep(range[0], range[1], null, error, JsonNodes.asText(throwNode.path("Cause"), ""));
    }

    private int[] parseAttemptRange(String responseKey, String attemptRange) {
        try {
            int separator = attemptRange.indexOf('-');
            int from;
            int to;
            if (separator < 0) {
                from = Integer.parseInt(attemptRange.trim());
                to = from;
            } else {
                from = Integer.parseInt(attemptRange.substring(0, separator).trim());
                to = Integer.parseInt(attemptRange.substring(separator + 1).trim());
            }
            if (from < 0 || to < from) {
                throw new NumberFormatException(attemptRange);
            }
            return new int[] {from, to};
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationException",
                    "Mocked response '" + responseKey + "' has an invalid attempt key '" + attemptRange
                            + "'; expected a number like \"0\" or a range like \"1-2\"", 400);
        }
    }
}
