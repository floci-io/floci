package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfigurationValidatorsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:check";
    private static final String BOOLEAN_FLAG =
            "{\"type\": \"object\", \"properties\": {\"enabled\": {\"type\": \"boolean\"}}}";

    private final AppConfigService service = new AppConfigService(new InMemoryStorageFactory(ACCOUNT),
            new RegionResolver("us-east-1", ACCOUNT));
    private final LambdaService lambda = mock(LambdaService.class);
    private final ConfigurationValidators validators =
            new ConfigurationValidators(service, lambda, JacksonConfig.jsonMapper());
    private final String app = service.createApplication(Map.of("Name", "orders")).getId();
    private final String environment = service.createEnvironment(app, Map.of("Name", "Beta")).getId();

    @Test
    void aSchemaRefusesAWrongTypeInAwsWords() {
        String profile = profile("JSON_SCHEMA", BOOLEAN_FLAG);

        assertEquals("Could not build JSON schema from invalid input:\n " + BOOLEAN_FLAG
                        + ".\n Original error message:\n[message: \"instance type (string) does not match any allowed "
                        + "primitive type (allowed: [\\\"boolean\\\"])\" - parent node: /enabled]",
                refusal(profile, "{\"enabled\": \"yes\"}"));
        assertDoesNotThrow(() -> validate(profile, "{\"enabled\": true}"));
    }

    @Test
    void contentThatIsNotJsonIsCheckedAsAString() {
        assertTrue(refusal(profile("JSON_SCHEMA", BOOLEAN_FLAG), "{not json")
                .endsWith("[message: \"instance type (string) does not match any allowed primitive type "
                        + "(allowed: [\\\"object\\\"])\" - parent node: /]"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"required\": [\"b\", \"a\"]} | {} | object has missing required properties ([\\\"a\\\",\\\"b\\\"])",
        "{\"additionalProperties\": false} | {\"x\": 1} | not allowed by the schema: [\\\"x\\\"]",
        "{\"enum\": [1, 2]} | 3 | instance value (3) not found in enum (possible values: [1,2])",
        "{\"type\": [\"string\", \"null\"]} | 1.5 | instance type (number) does not match any allowed primitive type "
                + "(allowed: [\\\"null\\\",\\\"string\\\"])"})
    void otherRulesAreRefusedWithTheirReason(String schema, String content, String reason) {
        String message = refusal(profile("JSON_SCHEMA", schema), content);

        assertTrue(message.contains(reason), message);
    }

    @Test
    void aSchemaNeverReadsAnotherDocument() {
        String message = refusal(profile("JSON_SCHEMA", "{\"$ref\": \"http://localhost:1/other.json\"}"), "{}");

        assertTrue(message.contains("The schema refers to another document"), message);
    }

    @Test
    void aSchemaThatIsNotJsonIsRefused() {
        assertTrue(refusal(profile("JSON_SCHEMA", "{oops"), "{}").startsWith("Could not build JSON schema"));
    }

    @Test
    void aFunctionGetsTheVersionAndRefusesByFailing() {
        String profile = profile("LAMBDA", FUNCTION);
        when(lambda.invokeArn(eq(FUNCTION), any(), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, "null".getBytes(StandardCharsets.UTF_8), null, "1"))
                .thenReturn(new InvokeResult(200, "Unhandled",
                        "{\"errorMessage\":\"Failure!\"}".getBytes(StandardCharsets.UTF_8), null, "2"));

        validate(profile, "17");
        assertTrue(refusal(profile, "18").contains("Failure!"));

        ArgumentCaptor<byte[]> sent = ArgumentCaptor.forClass(byte[].class);
        verify(lambda, times(2)).invokeArn(eq(FUNCTION), sent.capture(), any());
        JsonNode event = JacksonConfig.jsonMapper().readTree(sent.getAllValues().getFirst());
        assertEquals(JacksonConfig.jsonMapper().readTree("{\"applicationId\":\"" + app
                + "\",\"configurationProfileId\":\"" + profile + "\",\"configurationVersion\":\"1\","
                + "\"content\":\"MTc=\",\"uri\":\"hosted\"}"), event);
    }

    @Test
    void aFunctionThatCannotBeInvokedRefuses() {
        String profile = profile("LAMBDA", FUNCTION);
        when(lambda.invokeArn(any(), any(), any()))
                .thenThrow(new AwsException("ResourceNotFoundException", "Function not found", 404));

        assertTrue(refusal(profile, "17").contains("Function not found"));
    }

    @Test
    void aRefusedDeploymentIsNotRecordedAndAWrongRequestRunsNoFunction() {
        String profile = profile("JSON_SCHEMA", BOOLEAN_FLAG);
        String version = version(profile, "{\"enabled\": 1}");
        Map<String, Object> request = Map.of("ConfigurationProfileId", profile, "ConfigurationVersion", version,
                "DeploymentStrategyId", "AppConfig.AllAtOnce");

        assertThrows(AwsException.class, () -> validators.startDeployment(app, environment, request));
        assertTrue(service.listDeployments(app, environment, 50, null).items().isEmpty());

        String checked = profile("LAMBDA", FUNCTION);
        Map<String, Object> unknownStrategy = Map.of("ConfigurationProfileId", checked,
                "ConfigurationVersion", version(checked, "17"), "DeploymentStrategyId", "abcd123");
        assertThrows(AwsException.class, () -> validators.startDeployment(app, environment, unknownStrategy));
        verify(lambda, never()).invokeArn(any(), any(), any());
    }

    @Test
    void emptyContentIsCheckedAsAnEmptyString() {
        assertTrue(refusal(profile("JSON_SCHEMA", BOOLEAN_FLAG), "").contains("instance type (string)"));
        assertDoesNotThrow(() -> validate(profile("JSON_SCHEMA", "{\"type\": \"string\"}"), ""));
    }

    @Test
    void aFunctionNamedByNoArnRefuses() {
        String profile = profile("LAMBDA", "not-an-arn");
        when(lambda.invokeArn(any(), any(), any())).thenThrow(new IllegalArgumentException("Invalid ARN: not-an-arn"));

        assertTrue(refusal(profile, "17").contains("not-an-arn"));
    }

    @Test
    void aProfileChangedWhileItsFunctionRunsIsNotDeployed() {
        String profile = profile("LAMBDA", FUNCTION);
        Map<String, Object> request = Map.of("ConfigurationProfileId", profile,
                "ConfigurationVersion", version(profile, "17"), "DeploymentStrategyId", "AppConfig.AllAtOnce");
        InvokeResult accepted = new InvokeResult(200, null, "null".getBytes(StandardCharsets.UTF_8), null, "1");
        when(lambda.invokeArn(any(), any(), any()))
                .thenAnswer(call -> {
                    service.updateConfigurationProfile(app, profile, JacksonConfig.jsonMapper().readTree(
                            "{\"Validators\": [{\"Type\": \"JSON_SCHEMA\", \"Content\": \"{}\"}]}"));
                    return accepted;
                });

        AwsException refused = assertThrows(AwsException.class,
                () -> validators.startDeployment(app, environment, request));

        assertEquals("ConflictException", refused.getErrorCode());
        assertTrue(service.listDeployments(app, environment, 50, null).items().isEmpty());
        assertEquals("1", validators.startDeployment(app, environment, request).getConfigurationVersion());
    }

    @Test
    void aLabelMovedWhileItsFunctionRunsIsNotDeployed() {
        String profile = profile("LAMBDA", FUNCTION);
        String label = "stable";
        service.createHostedConfigurationVersion(app, profile, "17".getBytes(StandardCharsets.UTF_8),
                "application/json", null, null, label);
        Map<String, Object> request = Map.of("ConfigurationProfileId", profile, "ConfigurationVersion", label,
                "DeploymentStrategyId", "AppConfig.AllAtOnce");
        when(lambda.invokeArn(any(), any(), any()))
                .thenAnswer(call -> {
                    service.deleteHostedConfigurationVersion(app, profile, 1);
                    service.createHostedConfigurationVersion(app, profile, "18".getBytes(StandardCharsets.UTF_8),
                            "application/json", null, null, label);
                    return new InvokeResult(200, null, "null".getBytes(StandardCharsets.UTF_8), null, "1");
                });

        assertEquals("ConflictException", assertThrows(AwsException.class,
                () -> validators.startDeployment(app, environment, request)).getErrorCode());
    }

    private String profile(String type, String content) {
        return service.createConfigurationProfile(app, Map.of("Name", type, "LocationUri", "hosted",
                "Validators", List.of(Map.of("Type", type, "Content", content)))).getId();
    }

    private String version(String profile, String content) {
        return Integer.toString(service.createHostedConfigurationVersion(app, profile,
                content.getBytes(StandardCharsets.UTF_8), "application/json", null).getVersionNumber());
    }

    private void validate(String profile, String content) {
        validators.validateConfiguration(app, profile, version(profile, content));
    }

    private String refusal(String profile, String content) {
        AwsException refused = assertThrows(AwsException.class, () -> validate(profile, content));
        assertEquals("BadRequestException", refused.getErrorCode());
        return refused.getMessage();
    }
}
