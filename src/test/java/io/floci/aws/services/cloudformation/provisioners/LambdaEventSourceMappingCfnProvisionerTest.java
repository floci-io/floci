package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaEventSourceMappingCfnProvisionerTest {

    private static final List<String> CLEARABLE_OPTIONS = List.of(
            "MaximumBatchingWindowInSeconds", "MaximumRetryAttempts", "MaximumRecordAgeInSeconds",
            "BisectBatchOnFunctionError", "FilterCriteria", "DestinationConfig", "ScalingConfig");

    private final LambdaService lambdaService = mock(LambdaService.class);
    private final LambdaEventSourceMappingCfnProvisioner provisioner =
            new LambdaEventSourceMappingCfnProvisioner(lambdaService);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    LambdaEventSourceMappingCfnProvisionerTest() {
        when(lambdaService.updateEventSourceMapping(anyString(), any()))
                .thenAnswer(inv -> storedMapping(inv.getArgument(0), "us-east-1"));
    }

    private static EventSourceMapping storedMapping(String uuid, String region) {
        EventSourceMapping esm = new EventSourceMapping();
        esm.setUuid(uuid);
        esm.setRegion(region);
        esm.setAccountId("000000000000");
        return esm;
    }

    private ProvisionContext ctx() {
        return ctx(false, null);
    }

    private ProvisionContext ctx(boolean isUpdate, String priorPhysicalId) {
        return ctx(isUpdate, priorPhysicalId, null);
    }

    private ProvisionContext ctx(boolean isUpdate, String priorPhysicalId, JsonNode priorProperties) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            if (node == null) {
                return null;
            }
            if (node.isObject() && node.has("Ref")) {
                return "resolved-" + node.get("Ref").asString();
            }
            if (node.isObject() && node.has("Fn::GetAtt")) {
                JsonNode getAtt = node.get("Fn::GetAtt");
                return "resolved-" + getAtt.get(0).asString() + "." + getAtt.get(1).asString();
            }
            return node.asString();
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> resolveMockNode((JsonNode) inv.getArgument(0), engine));

        ProvisionContext context = inlineMock(ProvisionContext.class);
        when(context.engine()).thenReturn(engine);
        when(context.region()).thenReturn("us-east-1");
        when(context.accountId()).thenReturn("000000000000");
        when(context.stackName()).thenReturn("test-stack");
        when(context.changes(anyString(), any())).thenAnswer(inv -> PropertyChanges.between(
                inv.getArgument(0), isUpdate, priorProperties, inv.getArgument(1)));
        when(context.isUpdate()).thenReturn(isUpdate);
        when(context.priorPhysicalId()).thenReturn(priorPhysicalId);

        when(context.resolveOptional(any(), anyString())).thenAnswer(inv -> {
            JsonNode props = inv.getArgument(0);
            String propName = inv.getArgument(1);
            return (props != null && props.has(propName)) ? engine.resolve(props.get(propName)) : null;
        });
        when(context.resolveStringList(any(), anyString())).thenAnswer(inv -> {
            JsonNode props = inv.getArgument(0);
            String propName = inv.getArgument(1);
            if (props == null || !props.has(propName) || !props.get(propName).isArray()) {
                return List.of();
            }
            List<String> list = new ArrayList<>();
            for (JsonNode elem : props.get(propName)) {
                list.add(elem.isString() ? elem.asString() : engine.resolve(elem));
            }
            return list;
        });

        return context;
    }

    private JsonNode resolveMockNode(JsonNode node, CloudFormationTemplateEngine engine) {
        if (node == null || node.isNull() || node.isMissingNode() || node.isValueNode()) {
            return node;
        }
        if (node.isObject()) {
            if (node.has("Ref") || node.has("Fn::GetAtt")) {
                return mapper.getNodeFactory().textNode(engine.resolve(node));
            }
            ObjectNode resolved = mapper.createObjectNode();
            node.properties().iterator().forEachRemaining(e -> resolved.set(e.getKey(), resolveMockNode(e.getValue(), engine)));
            return resolved;
        }
        if (node.isArray()) {
            ArrayNode arr = mapper.createArrayNode();
            for (JsonNode item : node) {
                arr.add(resolveMockNode(item, engine));
            }
            return arr;
        }
        return node;
    }

    @Test
    void resourceTypesReturnsEventSourceMapping() {
        assertEquals(Set.of("AWS::Lambda::EventSourceMapping"), provisioner.resourceTypes());
    }

    @Test
    void provisionCreatesConventionalEventSourceMapping() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:my-queue");
        props.put("BatchSize", "5");
        props.put("Enabled", "true");
        props.put("StartingPosition", "TRIM_HORIZON");

        EventSourceMapping esm = storedMapping("test-esm-uuid-1234", "us-east-1");
        when(lambdaService.createEventSourceMapping(eq("us-east-1"), any())).thenReturn(esm);

        provisioner.provision(r, props, ctx());

        assertEquals("test-esm-uuid-1234", r.getPhysicalId());
        assertEquals("test-esm-uuid-1234", r.getAttributes().get("Id"));
        assertEquals("arn:aws:lambda:us-east-1:000000000000:event-source-mapping:test-esm-uuid-1234",
                r.getAttributes().get("EventSourceMappingArn"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).createEventSourceMapping(eq("us-east-1"), captor.capture());
        Map<String, Object> req = captor.getValue();
        assertEquals("my-function", req.get("FunctionName"));
        assertEquals("arn:aws:sqs:us-east-1:000000000000:my-queue", req.get("EventSourceArn"));
        assertEquals(5, req.get("BatchSize"));
        assertEquals(true, req.get("Enabled"));
        assertEquals("TRIM_HORIZON", req.get("StartingPosition"));
    }

    @Test
    void eventSourceMappingArnUsesTheRegionTheMappingIsStoredIn() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:eu-west-1:000000000000:my-queue");

        EventSourceMapping esm = storedMapping("cross-region-esm-uuid", "eu-west-1");
        when(lambdaService.createEventSourceMapping(eq("us-east-1"), any())).thenReturn(esm);

        provisioner.provision(r, props, ctx());

        assertEquals("arn:aws:lambda:eu-west-1:000000000000:event-source-mapping:cross-region-esm-uuid",
                r.getAttributes().get("EventSourceMappingArn"));
    }

    @Test
    void provisionResolvesNestedIntrinsicsForKafka() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-kafka-function");

        ObjectNode selfManaged = mapper.createObjectNode();
        ObjectNode endpoints = mapper.createObjectNode();
        endpoints.putObject("KAFKA_BOOTSTRAP_SERVERS");
        // Nested Ref in Endpoints
        ObjectNode refNode = mapper.createObjectNode();
        refNode.put("Ref", "MyBootstrapParam");
        endpoints.set("KAFKA_BOOTSTRAP_SERVERS", mapper.createArrayNode().add(refNode));
        selfManaged.set("Endpoints", endpoints);
        props.set("SelfManagedEventSource", selfManaged);

        props.set("Topics", mapper.createArrayNode().add("my-topic"));

        EventSourceMapping esm = storedMapping("kafka-esm-uuid", "us-east-1");
        when(lambdaService.createEventSourceMapping(eq("us-east-1"), any())).thenReturn(esm);

        provisioner.provision(r, props, ctx());

        assertEquals("kafka-esm-uuid", r.getPhysicalId());
        assertEquals("kafka-esm-uuid", r.getAttributes().get("Id"));
        assertEquals("arn:aws:lambda:us-east-1:000000000000:event-source-mapping:kafka-esm-uuid",
                r.getAttributes().get("EventSourceMappingArn"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).createEventSourceMapping(eq("us-east-1"), captor.capture());
        Map<String, Object> req = captor.getValue();

        @SuppressWarnings("unchecked")
        Map<String, Object> source = (Map<String, Object>) req.get("SelfManagedEventSource");
        assertNotNull(source);
        @SuppressWarnings("unchecked")
        Map<String, Object> eps = (Map<String, Object>) source.get("Endpoints");
        assertNotNull(eps);
        @SuppressWarnings("unchecked")
        List<String> servers = (List<String>) eps.get("KAFKA_BOOTSTRAP_SERVERS");
        assertEquals(List.of("resolved-MyBootstrapParam"), servers);
    }

    @Test
    void provisionUpdatesExistingEventSourceMapping() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");
        r.getAttributes().put("Id", "existing-esm-uuid");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("BatchSize", "20");
        props.put("Enabled", "false");

        provisioner.provision(r, props, ctx(true, "existing-esm-uuid"));

        assertEquals("existing-esm-uuid", r.getPhysicalId());
        assertEquals("existing-esm-uuid", r.getAttributes().get("Id"));
        assertEquals("arn:aws:lambda:us-east-1:000000000000:event-source-mapping:existing-esm-uuid",
                r.getAttributes().get("EventSourceMappingArn"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).updateEventSourceMapping(eq("existing-esm-uuid"), captor.capture());
        verify(lambdaService, never()).createEventSourceMapping(anyString(), any());
        Map<String, Object> req = captor.getValue();
        assertEquals(20, req.get("BatchSize"));
        assertEquals(false, req.get("Enabled"));
    }

    @Test
    void deleteDeletesEventSourceMapping() {
        provisioner.delete("AWS::Lambda::EventSourceMapping", "uuid-to-delete", "us-east-1");
        verify(lambdaService).deleteEventSourceMapping("uuid-to-delete");
    }

    @Test
    void deleteToleratesResourceNotFound() {
        doThrow(new AwsException("ResourceNotFoundException", "ESM not found", 404))
                .when(lambdaService).deleteEventSourceMapping("absent-uuid");

        provisioner.delete("AWS::Lambda::EventSourceMapping", "absent-uuid", "us-east-1");
        verify(lambdaService).deleteEventSourceMapping("absent-uuid");
    }

    @Test
    void deletePropagatesNonResourceNotFoundExceptions() {
        doThrow(new AwsException("InternalError", "boom", 500))
                .when(lambdaService).deleteEventSourceMapping("broken-uuid");

        assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::Lambda::EventSourceMapping", "broken-uuid", "us-east-1"));
    }

    @Test
    void provisionRejectsMissingFunctionName() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        AwsException ex = assertThrows(AwsException.class,
                () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("Property FunctionName is required for AWS::Lambda::EventSourceMapping", ex.getMessage());
    }

    @Test
    void provisionRejectsWrongResourceType() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::Function");
        assertThrows(IllegalStateException.class, () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));
    }

    @Test
    void provisionRejectsInvalidBatchSize() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("BatchSize", "not-a-number");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("Value of property BatchSize must be an integer.", ex.getMessage());
    }

    private Map<String, Object> provisionAndCaptureCreateRequest(ObjectNode props) {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        EventSourceMapping esm = storedMapping("options-esm-uuid", "us-east-1");
        when(lambdaService.createEventSourceMapping(eq("us-east-1"), any())).thenReturn(esm);

        provisioner.provision(r, props, ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).createEventSourceMapping(eq("us-east-1"), captor.capture());
        return captor.getValue();
    }

    @Test
    void provisionForwardsBatchingRetryAndStructureOptionsOnCreate() {
        String pattern = "{\"body\":{\"kind\":[\"order\"]}}";
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:my-queue");
        props.put("MaximumBatchingWindowInSeconds", 10);
        props.put("MaximumRetryAttempts", 3);
        props.put("MaximumRecordAgeInSeconds", 120);
        props.put("BisectBatchOnFunctionError", true);
        props.putObject("FilterCriteria").putArray("Filters").addObject().put("Pattern", pattern);
        props.putObject("DestinationConfig").putObject("OnFailure")
                .put("Destination", "arn:aws:sqs:us-east-1:000000000000:my-dlq");
        props.putObject("ScalingConfig").put("MaximumConcurrency", 5);

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertEquals(Integer.valueOf(10), req.get("MaximumBatchingWindowInSeconds"));
        assertEquals(Integer.valueOf(3), req.get("MaximumRetryAttempts"));
        assertEquals(Integer.valueOf(120), req.get("MaximumRecordAgeInSeconds"));
        assertEquals(Boolean.TRUE, req.get("BisectBatchOnFunctionError"));
        assertEquals(Map.of("Filters", List.of(Map.of("Pattern", pattern))), req.get("FilterCriteria"));
        assertEquals(Map.of("OnFailure", Map.of("Destination", "arn:aws:sqs:us-east-1:000000000000:my-dlq")),
                req.get("DestinationConfig"));
        assertEquals(Map.of("MaximumConcurrency", 5), req.get("ScalingConfig"));
    }

    @Test
    void provisionResolvesGetAttInDestinationConfig() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        ObjectNode getAtt = mapper.createObjectNode();
        getAtt.set("Fn::GetAtt", mapper.createArrayNode().add("MyDlq").add("Arn"));
        props.putObject("DestinationConfig").putObject("OnFailure").set("Destination", getAtt);

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertEquals(Map.of("OnFailure", Map.of("Destination", "resolved-MyDlq.Arn")), req.get("DestinationConfig"));
    }

    @Test
    void provisionOmitsAbsentOptionsOnCreate() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:my-queue");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        for (String option : CLEARABLE_OPTIONS) {
            assertFalse(req.containsKey(option), option + " must not be sent when absent");
        }
    }

    @Test
    void provisionTreatsNoValueStructureAsAbsentOnCreate() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("DestinationConfig", "");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertFalse(req.containsKey("DestinationConfig"));
    }

    @Test
    void provisionClearsNoValueStructureOnUpdate() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("DestinationConfig", "");

        provisioner.provision(r, props, ctx(true, "existing-esm-uuid"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).updateEventSourceMapping(eq("existing-esm-uuid"), captor.capture());
        assertTrue(captor.getValue().containsKey("DestinationConfig"));
        assertNull(captor.getValue().get("DestinationConfig"));
    }

    @Test
    void provisionTreatsNoValueScalarsAsAbsentOnCreate() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("MaximumRetryAttempts", "");
        props.put("BisectBatchOnFunctionError", "");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertFalse(req.containsKey("MaximumRetryAttempts"));
        assertFalse(req.containsKey("BisectBatchOnFunctionError"));
    }

    @Test
    void provisionRejectsWhitespaceBatchSize() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("BatchSize", " ");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("Value of property BatchSize must be an integer.", ex.getMessage());
    }

    @Test
    void provisionRejectsNonBooleanBisectBatchOnFunctionError() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("BisectBatchOnFunctionError", "yes");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("BisectBatchOnFunctionError must be a boolean", ex.getMessage());
    }

    @Test
    void provisionRejectsNonObjectDestinationConfig() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("DestinationConfig", "arn:aws:sqs:us-east-1:000000000000:my-dlq");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("DestinationConfig must be an object", ex.getMessage());
    }

    @Test
    void provisionKeepsWhitespaceMemberForLambdaValidation() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.putObject("DestinationConfig").put("OnFailure", " ");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertEquals(Map.of("OnFailure", " "), req.get("DestinationConfig"));
    }

    @Test
    void provisionDropsNestedNoValueFromDestinationConfig() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.putObject("DestinationConfig").put("OnFailure", "");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        // LambdaService treats a DestinationConfig without OnFailure as no destination.
        assertEquals(Map.of(), req.get("DestinationConfig"));
    }

    @Test
    void provisionDropsNoValueFilterElement() {
        String pattern = "{\"body\":{\"kind\":[\"order\"]}}";
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        ArrayNode filters = props.putObject("FilterCriteria").putArray("Filters");
        filters.addObject().put("Pattern", pattern);
        filters.add("");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertEquals(Map.of("Filters", List.of(Map.of("Pattern", pattern))), req.get("FilterCriteria"));
    }

    @Test
    void provisionDropsNestedNoValueMaximumConcurrency() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:my-queue");
        props.putObject("ScalingConfig").put("MaximumConcurrency", "");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        // LambdaService treats an empty ScalingConfig on an SQS mapping as clearing the cap.
        assertEquals(Map.of(), req.get("ScalingConfig"));
    }

    @Test
    void provisionCoercesTextMaximumConcurrencyToInteger() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.putObject("ScalingConfig").put("MaximumConcurrency", "5");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertEquals(Map.of("MaximumConcurrency", 5), req.get("ScalingConfig"));
    }

    @Test
    void provisionRejectsInvalidMaximumConcurrency() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.putObject("ScalingConfig").put("MaximumConcurrency", "many");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("Value of property ScalingConfig.MaximumConcurrency must be an integer.", ex.getMessage());
    }

    @Test
    void provisionRejectsInvalidMaximumRetryAttempts() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("MaximumRetryAttempts", "not-a-number");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("Value of property MaximumRetryAttempts must be an integer.", ex.getMessage());
    }

    @Test
    void provisionUpdateClearsRemovedBatchingRetryAndStructureOptions() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");

        provisioner.provision(r, props, ctx(true, "existing-esm-uuid"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).updateEventSourceMapping(eq("existing-esm-uuid"), captor.capture());
        Map<String, Object> req = captor.getValue();
        for (String option : CLEARABLE_OPTIONS) {
            assertTrue(req.containsKey(option), option + " must be sent so the update clears it");
            assertNull(req.get(option), option + " must be cleared");
        }
    }

    @Test
    void provisionUpdatesClearsSourceAccessConfigurationsWhenRemoved() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");

        provisioner.provision(r, props, ctx(true, "existing-esm-uuid"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).updateEventSourceMapping(eq("existing-esm-uuid"), captor.capture());
        Map<String, Object> req = captor.getValue();
        assertTrue(req.containsKey("SourceAccessConfigurations"));
        assertNull(req.get("SourceAccessConfigurations"));
    }

    @Test
    void provisionReplacesTheMappingWhenUpdatingSelfManagedEventSource() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-kafka-esm-uuid");

        ObjectNode prior = mapper.createObjectNode();
        prior.putObject("SelfManagedEventSource").putObject("Endpoints")
                .putArray("KAFKA_BOOTSTRAP_SERVERS").add("localhost:9092");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-kafka-function");
        ObjectNode selfManaged = mapper.createObjectNode();
        ObjectNode endpoints = mapper.createObjectNode();
        endpoints.set("KAFKA_BOOTSTRAP_SERVERS", mapper.createArrayNode().add("localhost:9093"));
        selfManaged.set("Endpoints", endpoints);
        props.set("SelfManagedEventSource", selfManaged);

        Map<String, Object> req = provisionReplacement(r, prior, props);
        assertEquals(Map.of("Endpoints", Map.of("KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9093"))),
                req.get("SelfManagedEventSource"));
    }

    @Test
    void provisionReplacesTheMappingWhenUpdatingEventSourceArn() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");

        ObjectNode prior = mapper.createObjectNode();
        prior.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:old-queue");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:new-queue");

        Map<String, Object> req = provisionReplacement(r, prior, props);
        assertEquals("arn:aws:sqs:us-east-1:000000000000:new-queue", req.get("EventSourceArn"));
    }

    @Test
    void provisionReplacesTheMappingWhenUpdatingStartingPosition() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");

        ObjectNode prior = mapper.createObjectNode();
        prior.put("StartingPosition", "TRIM_HORIZON");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("StartingPosition", "LATEST");

        Map<String, Object> req = provisionReplacement(r, prior, props);
        assertEquals("LATEST", req.get("StartingPosition"));
    }

    @Test
    void provisionReplacesTheMappingWhenUpdatingStartingPositionTimestamp() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");

        ObjectNode prior = mapper.createObjectNode();
        prior.put("StartingPositionTimestamp", "1000000");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("StartingPositionTimestamp", "2000000");

        Map<String, Object> req = provisionReplacement(r, prior, props);
        assertEquals(2000000.0, req.get("StartingPositionTimestamp"));
    }

    @Test
    void provisionKeepsTheMappingWhenNoCreateOnlyPropertyChanges() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode prior = mapper.createObjectNode();
        prior.put("EventSourceArn", "arn:aws:dynamodb:us-east-1:000000000000:table/t/stream/1");
        prior.put("StartingPosition", "LATEST");
        prior.put("StartingPositionTimestamp", "1.5");
        ObjectNode props = prior.deepCopy();
        props.put("FunctionName", "my-function");
        props.put("BatchSize", 7);

        provisioner.provision(r, props, ctx(true, "existing-esm-uuid", prior));

        assertEquals("existing-esm-uuid", r.getPhysicalId());
        verify(lambdaService, never()).createEventSourceMapping(anyString(), any());
    }

    /** Updates {@code r}, checks that a new mapping took its place, and returns the request that created it. */
    private Map<String, Object> provisionReplacement(StackResource r, ObjectNode prior, ObjectNode props) {
        when(lambdaService.createEventSourceMapping(anyString(), any()))
                .thenReturn(storedMapping("new-esm-uuid", "us-east-1"));

        provisioner.provision(r, props, ctx(true, r.getPhysicalId(), prior));

        assertEquals("new-esm-uuid", r.getPhysicalId());
        assertEquals("new-esm-uuid", r.getAttributes().get("Id"));
        verify(lambdaService, never()).updateEventSourceMapping(anyString(), any());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).createEventSourceMapping(eq("us-east-1"), captor.capture());
        assertFalse(captor.getValue().containsValue(null), "a new mapping has no option to clear");
        return captor.getValue();
    }
}
