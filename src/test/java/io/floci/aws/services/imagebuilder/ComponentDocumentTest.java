package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.imagebuilder.model.ComponentParameter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** The refusals and their words were recorded from Image Builder in us-east-1. */
class ComponentDocumentTest {

    private static final String BUILD = phase("build", "Hello", "ExecuteBash", "echo hi");

    static String phase(String name, String step, String action, String command) {
        return "  - name: " + name + "\n    steps:\n      - name: " + step + "\n        action: " + action
                + "\n        inputs:\n          commands:\n            - '" + command + "'\n";
    }

    static String document(String phases) {
        return "schemaVersion: 1.0\nphases:\n" + phases;
    }

    static Stream<Arguments> refused() {
        return Stream.of(
                arguments("phases: [", "Failed to parse document. Error: line 1: "),
                arguments("hello",
                        "Failed to parse document. Error: line 1: cannot unmarshal string `hello` into Document."),
                arguments("- a\n- b\n",
                        "Failed to parse document. Error: line 1: cannot unmarshal !!seq into Document."),
                arguments("{}", "Invalid schema version. Supported versions include: 1.0."),
                arguments("phases:\n" + BUILD, "Invalid schema version. Supported versions include: 1.0."),
                arguments("schemaVersion: 2.0\nphases:\n" + BUILD,
                        "Failed to parse document. Error: Invalid 'schemaVersion'. The only supported value is: 1.0."),
                arguments("schemaVersion: 1.0\nnope: 1\nphases:\n" + BUILD,
                        "Failed to parse document. Error: line 2: field nope not found in type Document."),
                arguments("schemaVersion: 1.0\n", "Missing phases."),
                arguments("schemaVersion: 1.0\nphases: []\n", "Missing phases."),
                arguments(document(phase("Test", "Hello", "ExecuteBash", "x")),
                        "At least one phase(s) must have a name that "
                                + "matches either of the following values: 'build', 'validate', 'test'."),
                arguments(document(BUILD + BUILD), "Phase name build is duplicated."),
                arguments(document(BUILD + BUILD.substring(BUILD.indexOf("      - name"))),
                        "Step name 'Hello' is duplicated in phase 'build'."),
                arguments(document(phase("build", "Hello", "Nope", "x")),
                        "Parsing step 'Hello' in phase 'build' failed. Error: Unsupported action Nope for os platform "
                                + "linux."),
                arguments(document(phase("build", "Hello", "ExecuteBash", "echo {{ Missing }}")),
                        "Parameter validation failed for document index '0' phase 'build' step 'Hello'. Error: "
                                + "Parameter 'Missing' not declared but referenced."));
    }

    @ParameterizedTest
    @MethodSource("refused")
    void aDocumentImageBuilderRefusesIsRefusedInItsWords(String document, String reason) {
        AwsException e = assertThrows(AwsException.class, () -> ComponentDocument.parse(document, "Linux"));
        assertEquals("InvalidParameterValueException", e.getErrorCode());
        String expected = "The value supplied for parameter 'data' is not valid. " + reason;
        assertEquals(expected, e.getMessage().substring(0, Math.min(expected.length(), e.getMessage().length())));
    }

    @Test
    void anActionIsReadForThePlatform() {
        String bash = document(BUILD);
        ComponentDocument.parse(bash, "macOS");
        assertThrows(AwsException.class, () -> ComponentDocument.parse(bash, "Windows"));
        String powerShell = document(phase("build", "Hello", "ExecutePowerShell", "x"));
        ComponentDocument.parse(powerShell, "Windows");
        assertThrows(AwsException.class, () -> ComponentDocument.parse(powerShell, "Linux"));
    }

    @Test
    void onlyADocumentWithNothingButATestPhaseIsATest() {
        String test = phase("test", "Hello", "ExecuteBash", "x");
        assertEquals("TEST", ComponentDocument.parse(document(test), "Linux").type());
        assertEquals("BUILD", ComponentDocument.parse(document(BUILD + test), "Linux").type());
        assertEquals("BUILD", ComponentDocument.parse(document(phase("validate", "Hello", "ExecuteBash", "x")),
                "Linux").type());
    }

    @Test
    void jsonAndAQuotedVersionAndAPhaseWithoutStepsAreAccepted() {
        ComponentDocument.parse("{\"schemaVersion\": 1.0, \"phases\": [{\"name\": \"build\"}]}", "Linux");
        ComponentDocument.parse("schemaVersion: \"1.0\"\nphases:\n" + BUILD, "Linux");
    }

    @Test
    void parametersAreReadAndOtherReferencesAreLeftAlone() {
        ComponentDocument document = ComponentDocument.parse("schemaVersion: 1.0\nparameters:\n  - Greeting:\n"
                + "      type: string\n      default: hi\n      description: what to say\nconstants:\n  - Place:\n"
                + "      type: string\n      value: here\nphases:\n" + phase("build", "Hello", "ExecuteBash",
                "{{Greeting}} {{ Place }} {{ build.Other.outputs.stdout }} {{ loop.value }} {{ ssm:name }}"), "Linux");
        assertEquals(List.of(new ComponentParameter("Greeting", "string", List.of("hi"), "what to say")),
                document.parameters());
    }

    @Test
    void anAnchorThatContainsItselfIsReadOnce() {
        ComponentDocument.parse("schemaVersion: 1.0\nphases:\n  - name: build\n    steps:\n      - name: Hello\n"
                + "        action: ExecuteBash\n        inputs: &a\n          commands: [*a]\n", "Linux");
    }
}
