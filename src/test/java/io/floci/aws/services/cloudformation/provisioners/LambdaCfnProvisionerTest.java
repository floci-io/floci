package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Lambda function CFN provisioner in isolation, for the {@code Tags} property: the create
 * request carries the template's tags, and an in-place update applies the template's set and removes
 * only the keys the previous template had, keeping tags added outside the template.
 */
class LambdaCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:";
    private static final String TEMPLATE_TAG_KEYS_ATTR = "FlociLambdaTemplateTagKeys";
    private static final String CSC_ARN =
            "arn:aws:lambda:us-east-1:000000000000:code-signing-config:csc-0123456789abcdef0";

    private final LambdaService lambda = mock(LambdaService.class);
    private final LambdaCfnProvisioner provisioner = new LambdaCfnProvisioner(
            lambda, mock(LambdaLayerService.class), mock(S3Service.class), null);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        // Literal properties only, so a passthrough engine keeps this isolated.
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack");
    }

    private ProvisionContext updateCtx(String priorPhysicalId) {
        ProvisionContext create = ctx();
        return new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), priorPhysicalId);
    }

    private StackResource function(String physicalId, String templateTagKeys) {
        StackResource r = function(physicalId);
        r.getAttributes().put(TEMPLATE_TAG_KEYS_ATTR, templateTagKeys);
        return r;
    }

    private StackResource function(String physicalId) {
        StackResource r = new StackResource();
        r.setLogicalId("MyFunction");
        r.setResourceType("AWS::Lambda::Function");
        r.setAttributes(new HashMap<>());
        if (physicalId != null) {
            r.setPhysicalId(physicalId);
            r.getAttributes().put("FlociLambdaFunctionNameMode", "explicit");
            r.getAttributes().put("FlociLambdaPackageType", "Zip");
        }
        return r;
    }

    private ObjectNode props(String functionName, String... keyValues) {
        ObjectNode props = mapper.createObjectNode().put("FunctionName", functionName);
        if (keyValues.length > 0) {
            ArrayNode tags = props.putArray("Tags");
            for (int i = 0; i < keyValues.length; i += 2) {
                tags.add(mapper.createObjectNode().put("Key", keyValues[i]).put("Value", keyValues[i + 1]));
            }
        }
        return props;
    }

    private static LambdaFunction lambdaFunction(String name) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName(name);
        fn.setFunctionArn(FUNCTION_ARN + name);
        fn.setPackageType("Zip");
        return fn;
    }

    private LambdaFunction stubInPlaceUpdate(String name, Map<String, String> currentTags) {
        LambdaFunction existing = lambdaFunction(name);
        when(lambda.getFunction(REGION, name)).thenReturn(existing);
        when(lambda.updateFunctionConfiguration(anyString(), anyString(), anyMap())).thenReturn(existing);
        when(lambda.updateFunctionCode(anyString(), anyString(), anyMap())).thenReturn(existing);
        when(lambda.listTags(FUNCTION_ARN + name)).thenReturn(new HashMap<>(currentTags));
        return existing;
    }

    @Test
    void createAppliesRecursiveLoopThroughTheLambdaRecursionApi() {
        when(lambda.createFunction(eq(REGION), anyMap())).thenReturn(lambdaFunction("my-fn"));
        provisioner.provision(function(null), props("my-fn").put("RecursiveLoop", "Allow"), ctx());

        assertFalse(capturedCreateRequest().containsKey("RecursiveLoop"));
        verify(lambda).putFunctionRecursionConfig(REGION, "my-fn", "Allow");
    }

    @Test
    void invalidRecursiveLoopLeavesTheExistingFunctionInPlace() {
        stubInPlaceUpdate("my-fn", Map.of());
        ObjectNode replacement = props("replacement").put("RecursiveLoop", "allow");
        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(function("my-fn"), replacement, updateCtx("my-fn")));

        assertEquals("ValidationException", error.getErrorCode());
        verify(lambda, never()).createFunction(anyString(), anyMap());
        verify(lambda, never()).deleteFunction(anyString(), anyString());
        verify(lambda, never()).putFunctionRecursionConfig(anyString(), anyString(), anyString());
    }

    @Test
    void functionTagsFromTheTemplateReachCreateFunction() {
        when(lambda.createFunction(eq(REGION), anyMap())).thenReturn(lambdaFunction("my-fn"));
        StackResource r = function(null);

        provisioner.provision(r, props("my-fn", "team", "a", "env", "dev"), ctx());

        assertEquals(Map.of("team", "a", "env", "dev"), capturedCreateRequest().get("Tags"));
        assertEquals("env,team", r.getAttributes().get(TEMPLATE_TAG_KEYS_ATTR));
        verify(lambda, never()).tagResource(anyString(), anyMap());
        verify(lambda, never()).untagResource(anyString(), any());
    }

    @Test
    void adoptedFunctionKeepsItsOwnTags() {
        when(lambda.createFunction(eq(REGION), anyMap())).thenThrow(
                new AwsException("ResourceConflictException", "Function already exist: my-fn", 409));
        when(lambda.getFunction(REGION, "my-fn")).thenReturn(lambdaFunction("my-fn"));
        StackResource r = function(null);

        provisioner.provision(r, props("my-fn", "team", "a", "env", "dev"), ctx());

        verify(lambda, never()).tagResource(any(), any());
        assertFalse(r.getAttributes().containsKey(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void replacementCarriesTheTemplateTagsOnTheNewFunction() {
        when(lambda.getFunction(REGION, "old-fn")).thenReturn(lambdaFunction("old-fn"));
        when(lambda.createFunction(eq(REGION), anyMap())).thenReturn(lambdaFunction("new-fn"));

        provisioner.provision(function("old-fn"), props("new-fn", "team", "b"), updateCtx("old-fn"));

        assertEquals(Map.of("team", "b"), capturedCreateRequest().get("Tags"));
        verify(lambda).deleteFunction(REGION, "old-fn");
        verify(lambda, never()).tagResource(anyString(), anyMap());
    }

    @Test
    void inPlaceUpdateUntagsOnlyTheKeyTheTemplateDropped() {
        stubInPlaceUpdate("my-fn", Map.of("team", "a", "env", "dev", "oob", "x"));
        StackResource r = function("my-fn", "env,team");

        provisioner.provision(r, props("my-fn", "team", "b"), updateCtx("my-fn"));

        verify(lambda).untagResource(FUNCTION_ARN + "my-fn", List.of("env"));
        verify(lambda).tagResource(FUNCTION_ARN + "my-fn", Map.of("team", "b"));
        verify(lambda, never()).createFunction(anyString(), anyMap());
        assertEquals("team", r.getAttributes().get(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void unrelatedUpdateOmitsAnUnchangedLegacyOversizedEnvironment() {
        Map<String, String> variables = Map.of("BIG", "x".repeat(5000));
        stubInPlaceUpdate("my-fn", Map.of()).setEnvironment(variables);
        ObjectNode props = props("my-fn").put("Description", "updated description");
        props.putObject("Environment").set("Variables", mapper.valueToTree(variables));

        provisioner.provision(function("my-fn"), props, updateCtx("my-fn"));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"), argThat(request ->
                !request.containsKey("Environment") && "updated description".equals(request.get("Description"))));
    }

    @Test
    void changedEnvironmentStillReachesLambdaValidation() {
        stubInPlaceUpdate("my-fn", Map.of()).setEnvironment(Map.of("MARKER", "original"));
        Map<String, String> variables = Map.of("BIG", "x".repeat(5000));
        ObjectNode props = props("my-fn");
        props.putObject("Environment").set("Variables", mapper.valueToTree(variables));

        provisioner.provision(function("my-fn"), props, updateCtx("my-fn"));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"), argThat(request ->
                Map.of("Variables", variables).equals(request.get("Environment"))));
    }

    @Test
    void removingEnvironmentStillClearsStoredVariables() {
        stubInPlaceUpdate("my-fn", Map.of()).setEnvironment(Map.of("MARKER", "original"));

        provisioner.provision(function("my-fn"), props("my-fn"), updateCtx("my-fn"));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"), argThat(request ->
                Map.of("Variables", Map.of()).equals(request.get("Environment"))));
    }

    @Test
    void inPlaceUpdateWithTheTagsPropertyGoneUntagsOnlyTheTemplateKeys() {
        stubInPlaceUpdate("my-fn", Map.of("team", "a", "env", "dev", "oob", "x"));
        StackResource r = function("my-fn", "env,team");

        provisioner.provision(r, props("my-fn"), updateCtx("my-fn"));

        verify(lambda).untagResource(eq(FUNCTION_ARN + "my-fn"),
                argThat(keys -> keys.size() == 2 && keys.containsAll(List.of("team", "env"))));
        verify(lambda, never()).tagResource(anyString(), anyMap());
        assertEquals("", r.getAttributes().get(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void inPlaceUpdateWithoutRecordedTemplateKeysUntagsNothing() {
        stubInPlaceUpdate("my-fn", Map.of("legacy", "x"));

        provisioner.provision(function("my-fn"), props("my-fn", "team", "b"), updateCtx("my-fn"));

        verify(lambda, never()).untagResource(anyString(), any());
        verify(lambda).tagResource(FUNCTION_ARN + "my-fn", Map.of("team", "b"));
    }

    @Test
    void addingDurableConfigToANamedFunctionCannotReplaceIt() {
        stubInPlaceUpdate("my-fn", Map.of());
        ObjectNode props = props("my-fn");
        props.putObject("DurableConfig").put("ExecutionTimeout", 60);

        AwsException rejected = assertThrows(AwsException.class,
                () -> provisioner.provision(function("my-fn"), props, updateCtx("my-fn")));

        assertEquals("Cannot replace Lambda function my-fn without a new FunctionName", rejected.getMessage());
        verify(lambda, never()).updateFunctionConfiguration(anyString(), anyString(), anyMap());
    }

    @Test
    void aDurableConfigThatIsNotAnObjectLeavesTheFunctionAlone() {
        // A generated name, so treating the value as removed would replace and delete the function.
        String generated = "my-stack-MyFunction-ABCDEFGHIJKL";
        LambdaFunction existing = lambdaFunction(generated);
        existing.setDurableExecutionTimeout(60);
        when(lambda.getFunction(REGION, generated)).thenReturn(existing);
        when(lambda.createFunction(eq(REGION), anyMap())).thenReturn(lambdaFunction("replacement"));
        for (JsonNode malformed : List.of(mapper.getNodeFactory().textNode("abc"), mapper.getNodeFactory().textNode(""),
                mapper.getNodeFactory().numberNode(5), mapper.createArrayNode())) {
            StackResource r = function(generated);
            r.getAttributes().put("FlociLambdaFunctionNameMode", "generated");
            ObjectNode props = mapper.createObjectNode();
            props.set("DurableConfig", malformed);

            AwsException rejected = assertThrows(AwsException.class,
                    () -> provisioner.provision(r, props, updateCtx(generated)));

            assertEquals("ValidationError", rejected.getErrorCode());
        }
        verify(lambda, never()).createFunction(anyString(), anyMap());
        verify(lambda, never()).updateFunctionConfiguration(anyString(), anyString(), anyMap());
        verify(lambda, never()).deleteFunction(anyString(), anyString());
    }

    @Test
    void aDurableConfigWithoutExecutionTimeoutOrWithAnUnknownMemberIsRejectedOnUpdate() {
        LambdaFunction existing = lambdaFunction("my-fn");
        existing.setDurableExecutionTimeout(60);
        when(lambda.getFunction(REGION, "my-fn")).thenReturn(existing);
        ObjectNode withoutTimeout = props("my-fn");
        withoutTimeout.putObject("DurableConfig").put("RetentionPeriodInDays", 5);
        ObjectNode unknownMember = props("my-fn");
        unknownMember.putObject("DurableConfig").put("ExecutionTimeout", 90).put("executionTimeout", 1);

        AwsException missing = assertThrows(AwsException.class,
                () -> provisioner.provision(function("my-fn"), withoutTimeout, updateCtx("my-fn")));
        AwsException unknown = assertThrows(AwsException.class,
                () -> provisioner.provision(function("my-fn"), unknownMember, updateCtx("my-fn")));

        assertEquals("AWS::Lambda::Function DurableConfig requires ExecutionTimeout", missing.getMessage());
        assertEquals("AWS::Lambda::Function DurableConfig does not allow the member executionTimeout",
                unknown.getMessage());
        verify(lambda, never()).updateFunctionConfiguration(anyString(), anyString(), anyMap());
    }

    @Test
    void anExecutionTimeoutBeyondAnIntegerReachesLambdaUnchanged() {
        when(lambda.createFunction(eq(REGION), anyMap())).thenReturn(lambdaFunction("my-fn"));
        ObjectNode props = props("my-fn");
        props.putObject("DurableConfig").put("ExecutionTimeout", 4_294_967_356L);

        provisioner.provision(function(null), props, ctx());

        assertEquals(4_294_967_356L, ((Map<?, ?>) capturedCreateRequest().get("DurableConfig")).get("ExecutionTimeout"));
    }

    @Test
    void aKmsKeyArnTheTemplateDropsIsClearedOnUpdate() {
        LambdaFunction existing = lambdaFunction("my-fn");
        existing.setDurableExecutionTimeout(60);
        existing.setDurableRetentionPeriodInDays(14);
        existing.setDurableKmsKeyArn("arn:aws:kms:us-east-1:000000000000:key/k1");
        when(lambda.getFunction(REGION, "my-fn")).thenReturn(existing);
        when(lambda.updateFunctionConfiguration(anyString(), anyString(), anyMap())).thenReturn(existing);
        when(lambda.updateFunctionCode(anyString(), anyString(), anyMap())).thenReturn(existing);
        when(lambda.listTags(FUNCTION_ARN + "my-fn")).thenReturn(new HashMap<>());
        ObjectNode props = props("my-fn");
        props.putObject("DurableConfig").put("ExecutionTimeout", 60);

        provisioner.provision(function("my-fn"), props, updateCtx("my-fn"));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"),
                argThat(request -> "".equals(((Map<?, ?>) request.get("DurableConfig")).get("KMSKeyArn"))));
        verify(lambda, times(1)).getFunction(REGION, "my-fn");
    }

    @Test
    void codeSigningConfigFromTheTemplateReachesCreateFunction() {
        LambdaFunction created = lambdaFunction("my-fn");
        created.setCodeSigningConfigArn(CSC_ARN);
        when(lambda.createFunction(eq(REGION), anyMap())).thenReturn(created);

        provisioner.provision(function(null), props("my-fn").put("CodeSigningConfigArn", CSC_ARN), ctx());

        assertEquals(CSC_ARN, capturedCreateRequest().get("CodeSigningConfigArn"));
        verify(lambda, never()).attachFunctionCodeSigningConfig(anyString(), anyString(), anyString());
    }

    @Test
    void inPlaceUpdateAttachesANewCodeSigningConfig() {
        stubInPlaceUpdate("my-fn", Map.of());

        provisioner.provision(function("my-fn"), props("my-fn").put("CodeSigningConfigArn", CSC_ARN),
                updateCtx("my-fn"));

        verify(lambda).attachFunctionCodeSigningConfig(REGION, "my-fn", CSC_ARN);
    }

    @Test
    void inPlaceUpdateWithTheSameCodeSigningConfigLeavesItAttached() {
        stubInPlaceUpdate("my-fn", Map.of()).setCodeSigningConfigArn(CSC_ARN);

        provisioner.provision(function("my-fn"), props("my-fn").put("CodeSigningConfigArn", CSC_ARN),
                updateCtx("my-fn"));

        verify(lambda, never()).attachFunctionCodeSigningConfig(anyString(), anyString(), anyString());
        verify(lambda, never()).deleteFunctionCodeSigningConfig(anyString(), anyString());
    }

    @Test
    void blankCodeSigningConfigArnIsLeftForLambdaToReject() {
        when(lambda.createFunction(eq(REGION), anyMap())).thenReturn(lambdaFunction("my-fn"));

        provisioner.provision(function(null), props("my-fn").put("CodeSigningConfigArn", " "), ctx());

        assertEquals(" ", capturedCreateRequest().get("CodeSigningConfigArn"));
    }

    @Test
    void inPlaceUpdateWithTheCodeSigningConfigGoneDetachesIt() {
        stubInPlaceUpdate("my-fn", Map.of()).setCodeSigningConfigArn(CSC_ARN);
        ProvisionContext update = updateCtx("my-fn");

        provisioner.provision(function("my-fn"), props("my-fn"), new ProvisionContext(update.engine(), REGION,
                update.accountId(), update.stackName(), "my-fn", event -> {},
                props("my-fn").put("CodeSigningConfigArn", CSC_ARN)));

        verify(lambda).deleteFunctionCodeSigningConfig(REGION, "my-fn");
    }

    @Test
    void inPlaceUpdateKeepsACodeSigningConfigTheStackNeverDeclared() {
        stubInPlaceUpdate("my-fn", Map.of()).setCodeSigningConfigArn(CSC_ARN);

        provisioner.provision(function("my-fn"), props("my-fn"), updateCtx("my-fn"));

        verify(lambda, never()).deleteFunctionCodeSigningConfig(anyString(), anyString());
    }

    @Test
    void reservedConcurrencyFromTheTemplateIsAppliedOnCreate() {
        when(lambda.createFunction(eq(REGION), anyMap())).thenReturn(lambdaFunction("my-fn"));

        provisioner.provision(function(null), props("my-fn").put("ReservedConcurrentExecutions", 50), ctx());

        verify(lambda).putFunctionConcurrency(REGION, "my-fn", 50);
    }

    @Test
    void reservedConcurrencyLeftOutByNoValueCreatesAnUnreservedFunction() {
        when(lambda.createFunction(eq(REGION), anyMap())).thenReturn(lambdaFunction("my-fn"));
        ObjectNode props = props("my-fn");
        ProvisionContext ctx = noValueCtx(props, "ReservedConcurrentExecutions");

        provisioner.provision(function(null), props, ctx);

        verify(lambda).createFunction(eq(REGION), anyMap());
        verify(lambda, never()).putFunctionConcurrency(anyString(), anyString(), any());
    }

    @Test
    void reservedConcurrencyLeftOutByNoValueRemovesTheReservationOnUpdate() {
        stubInPlaceUpdate("my-fn", Map.of()).setReservedConcurrentExecutions(50);
        ObjectNode props = props("my-fn");
        ProvisionContext update = updateCtx("my-fn");
        noValueIf(update.engine(), props, "ReservedConcurrentExecutions");

        provisioner.provision(function("my-fn"), props, update);

        verify(lambda).deleteFunctionConcurrency(REGION, "my-fn");
        verify(lambda, never()).putFunctionConcurrency(anyString(), anyString(), any());
    }

    @Test
    void blankReservedConcurrencyWrittenIntoTheTemplateIsRejected() {
        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(function(null),
                props("my-fn").put("ReservedConcurrentExecutions", ""), ctx()));

        assertEquals("Value of property ReservedConcurrentExecutions must be an integer.", error.getMessage());
        verify(lambda, never()).createFunction(anyString(), anyMap());
    }

    private ProvisionContext noValueCtx(ObjectNode props, String property) {
        ProvisionContext ctx = ctx();
        noValueIf(ctx.engine(), props, property);
        return ctx;
    }

    /**
     * Sets {@code property} to {@code Fn::If [cond, 50, AWS::NoValue]} with the condition false: the
     * real engine resolves that branch to blank, which the stub reproduces.
     */
    private void noValueIf(CloudFormationTemplateEngine engine, ObjectNode props, String property) {
        ObjectNode ifNode = props.putObject(property);
        ifNode.putArray("Fn::If").add("HasReservation").add(50)
                .add(mapper.createObjectNode().put("Ref", "AWS::NoValue"));
        when(engine.resolve(ifNode)).thenReturn("");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> capturedCreateRequest() {
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(lambda).createFunction(eq(REGION), request.capture());
        return request.getValue();
    }
}
