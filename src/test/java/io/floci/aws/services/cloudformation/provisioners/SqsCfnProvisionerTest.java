package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.SqsServiceFactory;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.SqsRedrivePolicies.storedRedrivePolicy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The SQS CFN provisioner in isolation — the payoff of item 15's decomposition: one mocked
 * service instead of the ~30 the monolithic provisioner needed.
 */
@ResourceLock(ParallelLocks.PORTS)
class SqsCfnProvisionerTest {

    private final SqsService sqs = mock(SqsService.class);
    private final SqsCfnProvisioner provisioner = new SqsCfnProvisioner(sqs);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        // The engine is a collaborator; for scalar properties it just returns the node's text,
        // which is all these SQS cases exercise. Mocking keeps this a true isolated unit test.
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        // Mirrors the engine's resolveNode contract for the flat objects these tests use:
        // Fn::GetAtt collapses to a text ARN, everything else passes through untouched.
        when(engine.resolveNode(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            if (node == null || !node.isObject()) {
                return node;
            }
            ObjectNode resolved = mapper.createObjectNode();
            node.properties().iterator().forEachRemaining(e -> {
                if (e.getValue().isObject() && e.getValue().has("Fn::GetAtt")) {
                    resolved.put(e.getKey(), "arn:aws:sqs:us-east-1:000000000000:my-stack-Dlq.fifo");
                } else {
                    resolved.set(e.getKey(), e.getValue());
                }
            });
            return resolved;
        });
        when(engine.resolveJsonAttribute(any())).thenAnswer(inv -> {
            JsonNode resolved = engine.resolveNode(inv.getArgument(0));
            return resolved != null && resolved.isString() ? resolved.asString() : resolved.toString();
        });
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> engine.resolveJsonAttribute(inv.getArgument(0)));
        when(engine.resolveStringList(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            List<String> out = new ArrayList<>();
            if (node != null && node.isArray()) {
                for (JsonNode item : node) {
                    out.add(item.asString());
                }
            }
            return out;
        });
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveLiteralList(any())).thenAnswer(inv -> engine.resolveStringList(inv.getArgument(0)));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    /** The real template engine, which resolves intrinsics such as {@code Fn::Split} as a stack does. */
    private ProvisionContext templateCtx() {
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone("000000000000", "us-east-1",
                "my-stack", mapper, UnaryOperator.identity());
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    /** The update path: the same engine plus the physical id the previous provision assigned. */
    private ProvisionContext updateCtx(String priorPhysicalId) {
        ProvisionContext create = ctx();
        return new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), priorPhysicalId);
    }

    private StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    @Test
    void queueSetsPhysicalIdAndGetAttAttributes() {
        when(sqs.createQueue(eq("the-queue"), any(), any(), eq("us-east-1")))
                .thenReturn(new Queue("the-queue", "http://localhost:4566/000000000000/the-queue"));
        StackResource r = resource("AWS::SQS::Queue", "MyQueue");
        ObjectNode props = mapper.createObjectNode().put("QueueName", "the-queue");

        provisioner.provision(r, props, ctx());

        assertEquals("http://localhost:4566/000000000000/the-queue", r.getPhysicalId());
        assertEquals("arn:aws:sqs:us-east-1:000000000000:the-queue", r.getAttributes().get("Arn"));
        assertEquals("the-queue", r.getAttributes().get("QueueName"));
        assertEquals("http://localhost:4566/000000000000/the-queue", r.getAttributes().get("QueueUrl"));
    }

    @Test
    void queueWithoutNameGeneratesPhysicalName() {
        when(sqs.createQueue(anyString(), any(), any(), eq("us-east-1")))
                .thenAnswer(inv -> new Queue(inv.getArgument(0), "http://q/" + inv.getArgument(0)));
        StackResource r = resource("AWS::SQS::Queue", "MyQueue");

        provisioner.provision(r, mapper.createObjectNode(), ctx());

        // <stack>-<logicalId>-<suffix>, capped at 80
        assertEquals("my-stack-MyQueue", r.getAttributes().get("QueueName").replaceAll("-[0-9a-f]{12}$", ""));
    }

    @Test
    void queuePassesFifoScalarAttributesToCreateQueue() {
        // Reproduces #1907: DeduplicationScope and FifoThroughputLimit from the template must
        // reach SqsService.createQueue — the engine already persists them (issue Control 2).
        when(sqs.createQueue(eq("orders.fifo"), any(), any(), eq("us-east-1")))
                .thenReturn(new Queue("orders.fifo", "http://localhost:4566/000000000000/orders.fifo"));
        StackResource r = resource("AWS::SQS::Queue", "MyQueue");
        ObjectNode props = mapper.createObjectNode()
                .put("QueueName", "orders.fifo")
                .put("FifoQueue", true)
                .put("ContentBasedDeduplication", false)
                .put("DeduplicationScope", "messageGroup")
                .put("FifoThroughputLimit", "perMessageGroupId")
                .put("VisibilityTimeout", 30);

        provisioner.provision(r, props, ctx());

        Map<String, String> attrs = capturedCreateQueueAttributes("orders.fifo");
        assertEquals("messageGroup", attrs.get("DeduplicationScope"));
        assertEquals("perMessageGroupId", attrs.get("FifoThroughputLimit"));
        // The two attributes that already worked keep working.
        assertEquals("false", attrs.get("ContentBasedDeduplication"));
        assertEquals("30", attrs.get("VisibilityTimeout"));
    }

    @Test
    void queueSerializesRedrivePolicyWithResolvedDlqArn() {
        // Reproduces #1907: RedrivePolicy is a JSON object in the template (with an intrinsic
        // for the DLQ ARN) and must reach createQueue as the JSON string SqsService parses.
        when(sqs.createQueue(eq("orders.fifo"), any(), any(), eq("us-east-1")))
                .thenReturn(new Queue("orders.fifo", "http://localhost:4566/000000000000/orders.fifo"));
        StackResource r = resource("AWS::SQS::Queue", "MyQueue");
        ObjectNode getAtt = mapper.createObjectNode();
        getAtt.set("Fn::GetAtt", mapper.createArrayNode().add("Dlq").add("Arn"));
        ObjectNode redrive = mapper.createObjectNode();
        redrive.set("deadLetterTargetArn", getAtt);
        redrive.put("maxReceiveCount", 5);
        ObjectNode props = mapper.createObjectNode().put("QueueName", "orders.fifo").put("FifoQueue", true);
        props.set("RedrivePolicy", redrive);

        provisioner.provision(r, props, ctx());

        Map<String, String> attrs = capturedCreateQueueAttributes("orders.fifo");
        assertEquals(
                "{\"deadLetterTargetArn\":\"arn:aws:sqs:us-east-1:000000000000:my-stack-Dlq.fifo\",\"maxReceiveCount\":5}",
                attrs.get("RedrivePolicy"));
    }

    @Test
    void queuePassesThroughAlreadySerializedRedrivePolicyString() {
        // Reported on #1939: CDK commonly emits RedrivePolicy via Fn::Join, which resolveNode
        // collapses to an already-JSON-encoded TextNode. TextNode#toString() re-encodes it (quotes
        // and escapes the string), double-serializing the policy so SqsService can't parse it.
        when(sqs.createQueue(eq("orders.fifo"), any(), any(), eq("us-east-1")))
                .thenReturn(new Queue("orders.fifo", "http://localhost:4566/000000000000/orders.fifo"));
        StackResource r = resource("AWS::SQS::Queue", "MyQueue");
        String serializedRedrive =
                "{\"maxReceiveCount\":5,\"deadLetterTargetArn\":\"arn:aws:sqs:us-east-1:000000000000:my-stack-Dlq.fifo\"}";
        ObjectNode props = mapper.createObjectNode().put("QueueName", "orders.fifo").put("FifoQueue", true);
        props.put("RedrivePolicy", serializedRedrive);

        provisioner.provision(r, props, ctx());

        Map<String, String> attrs = capturedCreateQueueAttributes("orders.fifo");
        assertEquals(serializedRedrive, attrs.get("RedrivePolicy"));
    }

    /** Against the real SqsService, which refuses a broken policy: the shapes templates and CDK send stay valid. */
    @ParameterizedTest
    @ValueSource(strings = {
            "{\"deadLetterTargetArn\": \"arn:aws:sqs:us-east-1:000000000000:Dlq\", \"maxReceiveCount\": 5}",
            "{\"deadLetterTargetArn\": \"arn:aws:sqs:us-east-1:000000000000:Dlq\", \"maxReceiveCount\": \"5\"}",
            "{\"deadLetterTargetArn\": \"arn:aws:sqs:us-east-1:000000000000:Dlq\", \"maxReceiveCount\": {\"Fn::Sub\": \"5\"}}",
            "{\"deadLetterTargetArn\": {\"Fn::Join\": [\":\", [\"arn\", {\"Ref\": \"AWS::Partition\"}, \"sqs\", {\"Ref\": \"AWS::Region\"}, "
                    + "{\"Ref\": \"AWS::AccountId\"}, \"Dlq\"]]}, \"maxReceiveCount\": 5}",
            "{\"Fn::Join\": [\"\", [\"{\\\"deadLetterTargetArn\\\":\\\"\", \"arn:aws:sqs:us-east-1:000000000000:Dlq\", \"\\\",\\\"maxReceiveCount\\\":5}\"]]}"})
    void queueDeploysWithEachFormOfRedrivePolicyATemplateSends(String redrivePolicy) {
        SqsService realSqs = SqsServiceFactory.createInMemory("http://localhost:4566",
                new RegionResolver("us-east-1", "000000000000"));
        SqsCfnProvisioner realProvisioner = new SqsCfnProvisioner(realSqs);
        realProvisioner.provision(resource("AWS::SQS::Queue", "Dlq"),
                mapper.createObjectNode().put("QueueName", "Dlq"), templateCtx());
        ObjectNode props = mapper.createObjectNode().put("QueueName", "orders");
        props.set("RedrivePolicy", mapper.readTree(redrivePolicy));
        StackResource r = resource("AWS::SQS::Queue", "Orders");

        realProvisioner.provision(r, props, templateCtx());

        assertEquals(List.of(r.getPhysicalId()), realSqs.listDeadLetterSourceQueues(
                "http://localhost:4566/000000000000/Dlq", "us-east-1"));
        assertEquals(storedRedrivePolicy("arn:aws:sqs:us-east-1:000000000000:Dlq", 5), realSqs.getQueueAttributes(
                r.getPhysicalId(), List.of("RedrivePolicy"), "us-east-1").get("RedrivePolicy"));
    }

    @Test
    void fifoQueueWithoutNameGetsGeneratedFifoNameAndFifoAttribute() {
        // Like real CloudFormation, a FifoQueue: true resource without a QueueName must get a
        // generated physical name ending in .fifo — SqsService rejects FifoQueue=true otherwise.
        when(sqs.createQueue(anyString(), any(), any(), eq("us-east-1")))
                .thenAnswer(inv -> new Queue(inv.getArgument(0), "http://q/" + inv.getArgument(0)));
        StackResource r = resource("AWS::SQS::Queue", "MyDlq");
        ObjectNode props = mapper.createObjectNode().put("FifoQueue", true);

        provisioner.provision(r, props, ctx());

        String queueName = r.getAttributes().get("QueueName");
        assertTrue(queueName.endsWith(".fifo"),
                "generated FIFO queue name should end with .fifo but was: " + queueName);
        assertTrue(queueName.length() <= 80, "queue name must stay within the 80-char limit");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(sqs).createQueue(eq(queueName), captor.capture(), any(), eq("us-east-1"));
        assertEquals("true", captor.getValue().get("FifoQueue"));
    }

    private Map<String, String> capturedCreateQueueAttributes(String queueName) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(sqs).createQueue(eq(queueName), captor.capture(), any(), eq("us-east-1"));
        return captor.getValue();
    }

    @Test
    void anUnnamedQueueKeepsItsNameAcrossUpdates() {
        // QueueName is createOnly in the registry schema. The physical id is the queue URL, so the
        // prior name is read from the QueueName attribute recorded at create time, not derived
        // from the id; generating a fresh name would create a second queue and orphan the first.
        when(sqs.createQueue(anyString(), any(), any(), eq("us-east-1")))
                .thenAnswer(inv -> new Queue(inv.getArgument(0), "http://q/" + inv.getArgument(0)));
        StackResource created = resource("AWS::SQS::Queue", "MyQueue");
        provisioner.provision(created, mapper.createObjectNode(), ctx());
        String generatedName = created.getAttributes().get("QueueName");
        String queueUrl = created.getPhysicalId();

        StackResource updated = resource("AWS::SQS::Queue", "MyQueue");
        updated.setAttributes(new HashMap<>(created.getAttributes()));
        provisioner.provision(updated, mapper.createObjectNode(), updateCtx(queueUrl));

        assertEquals(queueUrl, updated.getPhysicalId());
        assertEquals(generatedName, updated.getAttributes().get("QueueName"));
        verify(sqs, times(1)).createQueue(anyString(), any(), any(), anyString());
    }

    @Test
    void anUpdateReconcilesAttributesInsteadOfRecreating() {
        // SqsService.createQueue on an existing name answers QueueAlreadyExists when any attribute
        // differs, so a changed VisibilityTimeout must go through SetQueueAttributes, the registry
        // schema's update handler. FifoQueue is createOnly and must not be sent there.
        StackResource r = resource("AWS::SQS::Queue", "MyQueue");
        r.setAttributes(new HashMap<>(Map.of("QueueName", "orders.fifo")));
        ObjectNode props = mapper.createObjectNode()
                .put("QueueName", "orders.fifo")
                .put("FifoQueue", true)
                .put("VisibilityTimeout", 45);

        provisioner.provision(r, props, updateCtx("http://localhost:4566/000000000000/orders.fifo"));

        verify(sqs, never()).createQueue(anyString(), any(), any(), anyString());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(sqs).setQueueAttributes(eq("http://localhost:4566/000000000000/orders.fifo"),
                captor.capture(), eq("us-east-1"));
        assertEquals("45", captor.getValue().get("VisibilityTimeout"));
        assertFalse(captor.getValue().containsKey("FifoQueue"), "FifoQueue is createOnly");
        assertEquals("http://localhost:4566/000000000000/orders.fifo", r.getPhysicalId());
        assertEquals("arn:aws:sqs:us-east-1:000000000000:orders.fifo", r.getAttributes().get("Arn"));
    }

    @Test
    void everyMutableQueuePropertyReachesCreateQueue() {
        when(sqs.createQueue(eq("jobs"), any(), any(), eq("us-east-1")))
                .thenReturn(new Queue("jobs", "http://localhost:4566/000000000000/jobs"));
        ObjectNode props = mapper.createObjectNode()
                .put("QueueName", "jobs")
                .put("DelaySeconds", 5)
                .put("MessageRetentionPeriod", 86400)
                .put("MaximumMessageSize", 2048)
                .put("ReceiveMessageWaitTimeSeconds", 20)
                .put("KmsMasterKeyId", "alias/aws/sqs")
                .put("KmsDataKeyReusePeriodSeconds", 600)
                .put("SqsManagedSseEnabled", false);
        props.putObject("RedriveAllowPolicy").put("redrivePermission", "denyAll");

        provisioner.provision(resource("AWS::SQS::Queue", "Jobs"), props, ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(sqs).createQueue(eq("jobs"), captor.capture(), any(), eq("us-east-1"));
        assertEquals(Map.of(
                "DelaySeconds", "5",
                "MessageRetentionPeriod", "86400",
                "MaximumMessageSize", "2048",
                "ReceiveMessageWaitTimeSeconds", "20",
                "KmsMasterKeyId", "alias/aws/sqs",
                "KmsDataKeyReusePeriodSeconds", "600",
                "SqsManagedSseEnabled", "false",
                "RedriveAllowPolicy", "{\"redrivePermission\":\"denyAll\"}"), captor.getValue());
    }

    @Test
    void aPropertyThatResolvesToNoValueIsAbsentOnCreate() {
        // The engine resolves AWS::NoValue to blank; the mocked engine does the same for an object.
        when(sqs.createQueue(eq("jobs"), any(), any(), eq("us-east-1")))
                .thenReturn(new Queue("jobs", "http://localhost:4566/000000000000/jobs"));
        ObjectNode props = mapper.createObjectNode().put("QueueName", "jobs").put("DelaySeconds", 5);
        props.putObject("MessageRetentionPeriod").put("Ref", "AWS::NoValue");
        props.putObject("VisibilityTimeout").put("Ref", "AWS::NoValue");

        provisioner.provision(resource("AWS::SQS::Queue", "Jobs"), props, ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(sqs).createQueue(eq("jobs"), captor.capture(), any(), eq("us-east-1"));
        assertEquals(Map.of("DelaySeconds", "5"), captor.getValue());
    }

    @Test
    void anUpdateWithATagTheQueueRefusesChangesNoAttribute() {
        StackResource r = resource("AWS::SQS::Queue", "Jobs");
        r.setAttributes(new HashMap<>(Map.of("QueueName", "jobs")));
        ObjectNode props = mapper.createObjectNode().put("QueueName", "jobs").put("MessageRetentionPeriod", 60);
        props.putArray("Tags").addObject().put("Key", "aws:team").put("Value", "a");

        assertRefused("InvalidParameterValue", 400, "Caller is an end user and not allowed to mutate system tags",
                () -> provisioner.provision(r, props, updateCtx("http://localhost:4566/000000000000/jobs")));

        verify(sqs, never()).setQueueAttributes(anyString(), any(), anyString());
    }

    @Test
    void aPropertyThatResolvesToNoValueIsResetOnUpdate() {
        StackResource r = resource("AWS::SQS::Queue", "Jobs");
        r.setAttributes(new HashMap<>(Map.of("QueueName", "jobs")));
        ObjectNode props = mapper.createObjectNode().put("QueueName", "jobs");
        props.putObject("MessageRetentionPeriod").put("Ref", "AWS::NoValue");

        provisioner.provision(r, props, updateCtx("http://localhost:4566/000000000000/jobs"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(sqs).setQueueAttributes(anyString(), captor.capture(), eq("us-east-1"));
        assertEquals("345600", captor.getValue().get("MessageRetentionPeriod"));
    }

    @Test
    void anUpdateResetsThePropertiesTheTemplateDropped() {
        // CloudFormation applies the whole template as the desired state, so a property dropped from
        // it goes back to its default. An empty value removes the stored attribute, which SqsService
        // then reports at its default; MessageRetentionPeriod cannot be empty and is written out.
        StackResource r = resource("AWS::SQS::Queue", "Jobs");
        r.setAttributes(new HashMap<>(Map.of("QueueName", "jobs")));
        ObjectNode props = mapper.createObjectNode().put("QueueName", "jobs").put("VisibilityTimeout", 45);

        provisioner.provision(r, props, updateCtx("http://localhost:4566/000000000000/jobs"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(sqs).setQueueAttributes(eq("http://localhost:4566/000000000000/jobs"), captor.capture(),
                eq("us-east-1"));
        assertEquals(Map.of(
                "VisibilityTimeout", "45",
                "DelaySeconds", "",
                "MessageRetentionPeriod", "345600",
                "MaximumMessageSize", "",
                "ReceiveMessageWaitTimeSeconds", "",
                "KmsMasterKeyId", "",
                "KmsDataKeyReusePeriodSeconds", "",
                "RedrivePolicy", "",
                "RedriveAllowPolicy", ""), captor.getValue(),
                "a standard queue gets no FIFO-only attribute and SqsManagedSseEnabled is not reset");
    }

    @Test
    void aFifoUpdateResetsContentBasedDeduplicationAndKeepsTheThroughputSettings() {
        // As AWS records: ContentBasedDeduplication returns to false, while DeduplicationScope and
        // FifoThroughputLimit keep their stored values when the template drops them.
        StackResource r = resource("AWS::SQS::Queue", "Orders");
        r.setAttributes(new HashMap<>(Map.of("QueueName", "orders.fifo")));
        ObjectNode props = mapper.createObjectNode().put("QueueName", "orders.fifo").put("FifoQueue", true);

        provisioner.provision(r, props, updateCtx("http://localhost:4566/000000000000/orders.fifo"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(sqs).setQueueAttributes(anyString(), captor.capture(), eq("us-east-1"));
        assertEquals("false", captor.getValue().get("ContentBasedDeduplication"));
        assertFalse(captor.getValue().containsKey("DeduplicationScope"));
        assertFalse(captor.getValue().containsKey("FifoThroughputLimit"));
    }

    @Test
    void flippingFifoQueueIsAReplacingUpdate() {
        // FifoQueue is createOnly too: a prior plain name cannot serve a queue that is now FIFO, so
        // the update derives a fresh .fifo name and creates, as a replacing update should.
        when(sqs.createQueue(anyString(), any(), any(), eq("us-east-1")))
                .thenAnswer(inv -> new Queue(inv.getArgument(0), "http://q/" + inv.getArgument(0)));
        StackResource r = resource("AWS::SQS::Queue", "MyQueue");
        r.setAttributes(new HashMap<>(Map.of("QueueName", "my-stack-MyQueue-0123456789ab")));
        ObjectNode props = mapper.createObjectNode().put("FifoQueue", true);

        provisioner.provision(r, props, updateCtx("http://q/my-stack-MyQueue-0123456789ab"));

        String queueName = r.getAttributes().get("QueueName");
        assertTrue(queueName.endsWith(".fifo"), "expected a fresh FIFO name but was: " + queueName);
        verify(sqs).createQueue(eq(queueName), any(), any(), eq("us-east-1"));
        verify(sqs, never()).setQueueAttributes(anyString(), any(), anyString());
    }

    @Test
    void flippingFifoQueueOnANamedQueueIsRefused() {
        // FifoQueue is createOnly and encoded in the name. An explicitly named queue keeps its name,
        // so a changed FifoQueue would need a replacement under the same name, which CloudFormation
        // refuses for a custom-named resource. The update must fail rather than reconcile every
        // other attribute and report success with the queue still in its old mode.
        StackResource r = resource("AWS::SQS::Queue", "Orders");
        r.setAttributes(new HashMap<>(Map.of("QueueName", "orders")));
        ObjectNode props = mapper.createObjectNode().put("QueueName", "orders").put("FifoQueue", true);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props, updateCtx("http://q/orders")));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(sqs, never()).createQueue(anyString(), any(), any(), anyString());
        verify(sqs, never()).setQueueAttributes(anyString(), any(), anyString());
    }

    private ObjectNode queuePolicyProps(List<String> queueUrls, String version) {
        ObjectNode props = mapper.createObjectNode();
        queueUrls.forEach(props.putArray("Queues")::add);
        props.putObject("PolicyDocument").put("Version", version);
        return props;
    }

    @Test
    void aQueuePolicyRefusesQueuesGivenAsOneUrlBeforeWritingAnyPolicy() {
        ObjectNode props = queuePolicyProps(List.of(), "2012-10-17");
        props.put("Queues", "http://localhost:4566/000000000000/queue-a");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::SQS::QueuePolicy", "MyPolicy"), props, templateCtx()));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("Property [Queues] expected type: JSONArray, found: String", failure.getMessage());
        verifyNoInteractions(sqs);
    }

    @Test
    void aQueuePolicyRefusesQueuesGivenAsCommaSeparatedUrlsBeforeWritingAnyPolicy() {
        ObjectNode props = queuePolicyProps(List.of(), "2012-10-17");
        props.put("Queues", "http://localhost:4566/000000000000/queue-a,http://localhost:4566/000000000000/queue-b");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::SQS::QueuePolicy", "MyPolicy"), props, templateCtx()));

        assertEquals("Property [Queues] expected type: JSONArray, found: String", failure.getMessage());
        verifyNoInteractions(sqs);
    }

    @Test
    void aQueuePolicyTakesQueuesFromAnIntrinsicThatYieldsAList() {
        String queueA = "http://localhost:4566/000000000000/queue-a";
        String queueB = "http://localhost:4566/000000000000/queue-b";
        ObjectNode props = queuePolicyProps(List.of(), "2012-10-17");
        props.putObject("Queues").putArray("Fn::Split").add(",").add(queueA + "," + queueB);

        provisioner.provision(resource("AWS::SQS::QueuePolicy", "MyPolicy"), props, templateCtx());

        verify(sqs).setQueueAttributes(queueA, Map.of("Policy", "{\"Version\":\"2012-10-17\"}"), "us-east-1");
        verify(sqs).setQueueAttributes(queueB, Map.of("Policy", "{\"Version\":\"2012-10-17\"}"), "us-east-1");
    }

    @Test
    void aQueuePolicyKeepsItsIdAcrossUpdatesAndClearsDroppedQueues() {
        String queueA = "http://localhost:4566/000000000000/queue-a";
        String queueB = "http://localhost:4566/000000000000/queue-b";
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        provisioner.provision(r, queuePolicyProps(List.of(queueA), "2012-10-17"), ctx());
        String priorId = r.getPhysicalId();

        provisioner.provision(r, queuePolicyProps(List.of(queueB), "2012-10-17"), updateCtx(priorId));

        assertEquals(priorId, r.getPhysicalId());
        assertEquals(priorId, r.getAttributes().get("Id"));
        verify(sqs).setQueueAttributes(queueA, Map.of("Policy", "{\"Version\":\"2012-10-17\"}"), "us-east-1");
        verify(sqs).setQueueAttributes(queueB, Map.of("Policy", "{\"Version\":\"2012-10-17\"}"), "us-east-1");
        verify(sqs).setQueueAttributes(queueA, Map.of("Policy", ""), "us-east-1");
    }

    @Test
    void aQueuePolicyUpdateKeepsAQueueListedUnderAnotherUrlForm() {
        String first = "http://localhost:4566/000000000000/first";
        String second = "http://localhost:4566/000000000000/second";
        String firstAwsForm = "https://sqs.us-east-1.amazonaws.com/000000000000/first";
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        provisioner.provision(r, queuePolicyProps(List.of(first, second), "2012-10-17"), ctx());

        provisioner.provision(r, queuePolicyProps(List.of(firstAwsForm), "2012-10-17"), updateCtx(r.getPhysicalId()));

        verify(sqs).setQueueAttributes(firstAwsForm, Map.of("Policy", "{\"Version\":\"2012-10-17\"}"), "us-east-1");
        verify(sqs).setQueueAttributes(second, Map.of("Policy", ""), "us-east-1");
        verify(sqs, never()).setQueueAttributes(first, Map.of("Policy", ""), "us-east-1");
    }

    @Test
    void rollingBackAQueuePolicyUpdateRestoresThePoliciesAndTheQueueList() {
        String queueA = "http://localhost:4566/000000000000/queue-a";
        String queueB = "http://localhost:4566/000000000000/queue-b";
        String oldPolicy = "{\"Version\":\"2008-10-17\"}";
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        provisioner.provision(r, queuePolicyProps(List.of(queueA), "2008-10-17"), ctx());
        String priorQueues = r.getAttributes().get("__FlociQueuePolicyQueues");
        when(sqs.getQueueAttributes(queueA, List.of("Policy"), "us-east-1")).thenReturn(Map.of("Policy", oldPolicy));
        when(sqs.getQueueAttributes(queueB, List.of("Policy"), "us-east-1")).thenReturn(Map.of());
        provisioner.provision(r, queuePolicyProps(List.of(queueB), "2012-10-17"), updateCtx(r.getPhysicalId()));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(sqs, times(2)).setQueueAttributes(queueA, Map.of("Policy", oldPolicy), "us-east-1");
        verify(sqs).setQueueAttributes(queueB, Map.of("Policy", ""), "us-east-1");
        assertEquals(priorQueues, r.getAttributes().get("__FlociQueuePolicyQueues"));
        assertFalse(provisioner.rollbackUpdate(r));
    }

    @Test
    void aQueuePolicyUpdateSnapshotLeavesOutAQueueThatIsGone() {
        String goneQueue = "http://localhost:4566/000000000000/gone";
        String liveQueue = "http://localhost:4566/000000000000/live";
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        provisioner.provision(r, queuePolicyProps(List.of(goneQueue), "2008-10-17"), ctx());
        when(sqs.getQueueAttributes(goneQueue, List.of("Policy"), "us-east-1"))
                .thenThrow(new AwsException("AWS.SimpleQueueService.NonExistentQueue", "gone", 400));
        doThrow(new AwsException("AWS.SimpleQueueService.NonExistentQueue", "gone", 400))
                .when(sqs).setQueueAttributes(goneQueue, Map.of("Policy", ""), "us-east-1");
        provisioner.provision(r, queuePolicyProps(List.of(liveQueue), "2012-10-17"), updateCtx(r.getPhysicalId()));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(sqs).setQueueAttributes(liveQueue, Map.of("Policy", ""), "us-east-1");
        verify(sqs, times(1)).setQueueAttributes(goneQueue, Map.of("Policy", "{\"Version\":\"2008-10-17\"}"), "us-east-1");
    }

    @Test
    void aQueuePolicyUpdateThatFailsPartwayRestoresOnlyTheQueuesItReached() {
        String queueA = "http://localhost:4566/000000000000/queue-a";
        String goneQueue = "http://localhost:4566/000000000000/gone";
        String queueC = "http://localhost:4566/000000000000/queue-c";
        String oldPolicy = "{\"Version\":\"2008-10-17\"}";
        String newPolicy = "{\"Version\":\"2012-10-17\"}";
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        provisioner.provision(r, queuePolicyProps(List.of(queueA), "2008-10-17"), ctx());
        when(sqs.getQueueAttributes(queueA, List.of("Policy"), "us-east-1")).thenReturn(Map.of("Policy", oldPolicy));
        when(sqs.getQueueAttributes(goneQueue, List.of("Policy"), "us-east-1"))
                .thenThrow(new AwsException("AWS.SimpleQueueService.NonExistentQueue", "gone", 400));
        doThrow(new AwsException("AWS.SimpleQueueService.NonExistentQueue", "gone", 400))
                .when(sqs).setQueueAttributes(goneQueue, Map.of("Policy", newPolicy), "us-east-1");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(
                r, queuePolicyProps(List.of(queueA, goneQueue, queueC), "2012-10-17"), updateCtx(r.getPhysicalId())));

        assertEquals("AWS.SimpleQueueService.NonExistentQueue", failure.getErrorCode());
        verify(sqs).setQueueAttributes(queueA, Map.of("Policy", newPolicy), "us-east-1");
        verify(sqs, times(2)).setQueueAttributes(queueA, Map.of("Policy", oldPolicy), "us-east-1");
        verify(sqs, never()).setQueueAttributes(eq(queueC), any(), anyString());
        assertFalse(r.getAttributes().containsKey(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aQueuePolicyRestoreThatFailsStillRestoresTheOtherQueuesAndCanBeRetried() {
        String queueA = "http://localhost:4566/000000000000/queue-a";
        String queueB = "http://localhost:4566/000000000000/queue-b";
        String goneQueue = "http://localhost:4566/000000000000/gone";
        String oldPolicy = "{\"Version\":\"2008-10-17\"}";
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        provisioner.provision(r, queuePolicyProps(List.of(queueA, queueB), "2008-10-17"), ctx());
        when(sqs.getQueueAttributes(queueA, List.of("Policy"), "us-east-1")).thenReturn(Map.of("Policy", oldPolicy));
        when(sqs.getQueueAttributes(queueB, List.of("Policy"), "us-east-1")).thenReturn(Map.of("Policy", oldPolicy));
        doThrow(new AwsException("AWS.SimpleQueueService.NonExistentQueue", "gone", 400))
                .when(sqs).setQueueAttributes(goneQueue, Map.of("Policy", "{\"Version\":\"2012-10-17\"}"), "us-east-1");
        doThrow(new AwsException("InternalFailure", "restore refused", 500))
                .when(sqs).setQueueAttributes(queueA, Map.of("Policy", oldPolicy), "us-east-1");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r,
                queuePolicyProps(List.of(queueA, queueB, goneQueue), "2012-10-17"), updateCtx(r.getPhysicalId())));

        assertEquals("AWS.SimpleQueueService.NonExistentQueue", failure.getErrorCode());
        assertEquals(1, failure.getSuppressed().length);
        String rollbackFailure = r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR);
        assertTrue(rollbackFailure.contains("restore refused"), rollbackFailure);
        verify(sqs, times(2)).setQueueAttributes(queueB, Map.of("Policy", oldPolicy), "us-east-1");
        JsonNode owed = mapper.readTree(r.getAttributes().get(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR))
                .path("policies");
        assertTrue(owed.has(queueA), owed.toString());
        assertFalse(owed.has(queueB), owed.toString());

        StackResource previous = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        provisioner.mergeFailedUpdateResourceTracking(previous, r);
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(previous));
        assertTrue(previous.getAttributes().containsKey(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR));

        doNothing().when(sqs).setQueueAttributes(queueA, Map.of("Policy", oldPolicy), "us-east-1");
        assertTrue(provisioner.rollbackUpdate(previous));

        assertFalse(previous.getAttributes().containsKey(CfnRollback.SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR));
        verify(sqs, times(2)).setQueueAttributes(queueB, Map.of("Policy", oldPolicy), "us-east-1");
    }

    @Test
    void queuePolicySetsPolicyOnEveryListedQueueAndGetsAPhysicalId() {
        String queueA = "http://localhost:4566/000000000000/queue-a";
        String queueB = "http://localhost:4566/000000000000/queue-b";
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");

        provisioner.provision(r, queuePolicyProps(List.of(queueA, queueB), "2012-10-17"), ctx());

        assertNotNull(r.getPhysicalId());
        assertTrue(r.getPhysicalId().startsWith("queue-policy-"));
        assertEquals(r.getPhysicalId(), r.getAttributes().get("Id"));
        verify(sqs).setQueueAttributes(queueA, Map.of("Policy", "{\"Version\":\"2012-10-17\"}"), "us-east-1");
        verify(sqs).setQueueAttributes(queueB, Map.of("Policy", "{\"Version\":\"2012-10-17\"}"), "us-east-1");
    }

    @Test
    void failedQueuePolicyCreateClearsOnlyTheQueueItUpdated() {
        String queueA = "http://localhost:4566/000000000000/queue-a";
        String queueB = "http://localhost:4566/000000000000/queue-b";
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        String policy = "{\"Version\":\"2012-10-17\"}";
        doThrow(new AwsException("InternalFailure", "injected failure", 500))
                .when(sqs).setQueueAttributes(queueB, Map.of("Policy", policy), "us-east-1");

        assertThrows(AwsException.class,
                () -> provisioner.provision(r, queuePolicyProps(List.of(queueA, queueB), "2012-10-17"), ctx()));

        // The engine's create rollback only calls delete when the failed resource has an id and
        // carries the ownership marker. Both must be set before the first policy write.
        assertNotNull(r.getPhysicalId());
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        provisioner.delete(r, "us-east-1");

        verify(sqs).setQueueAttributes(queueA, Map.of("Policy", ""), "us-east-1");
        verify(sqs, never()).setQueueAttributes(queueB, Map.of("Policy", ""), "us-east-1");
    }

    @Test
    void queuePolicyRejectsAnUnresolvedDocumentIdBeforeWriting() {
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        ObjectNode props = mapper.createObjectNode();
        props.putArray("Queues").add("http://localhost:4566/000000000000/queue-a");
        ObjectNode document = props.putObject("PolicyDocument");
        document.putObject("Id").put("Ref", "MissingResource");
        document.putArray("Statement");
        ProvisionContext ctx = ctx();
        doThrow(new AwsException("ValidationError",
                "Policy document contains unresolved CloudFormation intrinsics: Ref MissingResource.", 400))
                .when(ctx.engine()).resolveJsonAttributeStrict(document);

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("ValidationError", error.getErrorCode());
        verifyNoInteractions(sqs);
    }

    @Test
    void queuePolicyWritesADocumentWithAResolvedId() {
        String queue = "http://localhost:4566/000000000000/queue-a";
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        ObjectNode props = mapper.createObjectNode();
        props.putArray("Queues").add(queue);
        ObjectNode document = props.putObject("PolicyDocument");
        document.putObject("Id").put("Ref", "PolicyId");
        document.putArray("Statement");
        ProvisionContext ctx = ctx();
        doReturn("{\"Id\":\"my-policy\",\"Statement\":[]}").when(ctx.engine()).resolveJsonAttributeStrict(document);

        provisioner.provision(r, props, ctx);

        verify(ctx.engine(), never()).resolveJsonAttribute(document);
        verify(sqs).setQueueAttributes(queue, Map.of("Policy", "{\"Id\":\"my-policy\",\"Statement\":[]}"), "us-east-1");
    }

    @Test
    void queuePolicyRequiresQueuesAndPolicyDocument() {
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        ObjectNode noQueues = mapper.createObjectNode();
        noQueues.putObject("PolicyDocument").put("Version", "2012-10-17");

        AwsException emptyQueuesError = assertThrows(AwsException.class,
                () -> provisioner.provision(r, noQueues, ctx()));
        assertEquals("ValidationError", emptyQueuesError.getErrorCode());

        ObjectNode blankQueues = mapper.createObjectNode();
        blankQueues.putArray("Queues").add(" ");
        blankQueues.putObject("PolicyDocument").put("Version", "2012-10-17");

        AwsException blankQueuesError = assertThrows(AwsException.class,
                () -> provisioner.provision(r, blankQueues, ctx()));
        assertEquals("ValidationError", blankQueuesError.getErrorCode());

        ObjectNode noPolicy = mapper.createObjectNode();
        noPolicy.putArray("Queues").add("http://localhost:4566/000000000000/queue-a");

        AwsException missingPolicyError = assertThrows(AwsException.class,
                () -> provisioner.provision(r, noPolicy, ctx()));
        assertEquals("ValidationError", missingPolicyError.getErrorCode());
        verifyNoInteractions(sqs);
    }

    @Test
    void deleteQueueDelegatesToService() {
        provisioner.delete("AWS::SQS::Queue", "http://q/url", "us-east-1");
        verify(sqs).deleteQueue("http://q/url", "us-east-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS.SimpleQueueService.NonExistentQueue", "QueueDoesNotExist"})
    void deletingAMissingQueueCompletes(String errorCode) {
        doThrow(new AwsException(errorCode, "Queue missing", 400))
                .when(sqs).deleteQueue("http://q/url", "us-east-1");

        provisioner.delete("AWS::SQS::Queue", "http://q/url", "us-east-1");

        verify(sqs).deleteQueue("http://q/url", "us-east-1");
    }

    @Test
    void deletingAQueuePropagatesOtherSqsErrors() {
        AwsException throttled = new AwsException("RequestThrottled", "Too many requests", 400);
        doThrow(throttled).when(sqs).deleteQueue("http://q/url", "us-east-1");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::SQS::Queue", "http://q/url", "us-east-1"));

        assertSame(throttled, failure);
    }

    @Test
    void deleteQueuePolicyClearsPoliciesAndSkipsMissingQueues() {
        String goneQueue = "http://localhost:4566/000000000000/gone";
        String liveQueue = "http://localhost:4566/000000000000/live";
        StackResource r = resource("AWS::SQS::QueuePolicy", "MyPolicy");
        provisioner.provision(r, queuePolicyProps(List.of(goneQueue, liveQueue), "2012-10-17"), ctx());
        doThrow(new AwsException("AWS.SimpleQueueService.NonExistentQueue", "gone", 400))
                .when(sqs).setQueueAttributes(goneQueue, Map.of("Policy", ""), "us-east-1");

        provisioner.delete(r, "us-east-1");

        verify(sqs).setQueueAttributes(goneQueue, Map.of("Policy", ""), "us-east-1");
        verify(sqs).setQueueAttributes(liveQueue, Map.of("Policy", ""), "us-east-1");
    }

    @Test
    void queueTagsFromTheTemplateReachTheQueue() {
        // The registry schema declares Tags on AWS::SQS::Queue, but the provisioner never read the
        // property, so a tagged template produced an untagged queue and nothing reported it.
        when(sqs.createQueue(eq("the-queue"), any(), any(), eq("us-east-1")))
                .thenReturn(new Queue("the-queue", "http://q/the-queue"));
        when(sqs.listQueueTags("http://q/the-queue", "us-east-1")).thenReturn(Map.of());
        StackResource r = resource("AWS::SQS::Queue", "MyQueue");
        ObjectNode props = mapper.createObjectNode().put("QueueName", "the-queue");
        props.putArray("Tags")
                .add(mapper.createObjectNode().put("Key", "env").put("Value", "prod"))
                .add(mapper.createObjectNode().put("Key", "team").put("Value", "platform"));

        provisioner.provision(r, props, ctx());

        verify(sqs).tagQueue("http://q/the-queue", Map.of("env", "prod", "team", "platform"),
                "us-east-1");
        verify(sqs, never()).untagQueue(anyString(), any(), anyString());
    }

    @Test
    void updateUntagsOnlyTheKeyTheTemplateDropped() {
        // CloudFormation drives tags to the template's desired state, so a dropped key is untagged.
        // Calling tagQueue alone would leave "owner" on the queue forever: SQS has no replace-tags
        // call, which is why this goes through staleTagKeys the way AcmCfnProvisioner does.
        when(sqs.listQueueTags("http://q/orders", "us-east-1"))
                .thenReturn(new HashMap<>(Map.of("env", "prod", "owner", "alice")));
        StackResource r = resource("AWS::SQS::Queue", "Orders");
        r.setAttributes(new HashMap<>(Map.of("QueueName", "orders")));
        ObjectNode props = mapper.createObjectNode().put("QueueName", "orders");
        props.putArray("Tags")
                .add(mapper.createObjectNode().put("Key", "env").put("Value", "staging"));

        provisioner.provision(r, props, updateCtx("http://q/orders"));

        verify(sqs).untagQueue("http://q/orders", List.of("owner"), "us-east-1");
        verify(sqs).tagQueue("http://q/orders", Map.of("env", "staging"), "us-east-1");
    }

    @Test
    void updateWithTheTagsPropertyGoneUntagsTheQueueCompletely() {
        // Dropping Tags altogether is the edge the reconcile docstring promises but nothing pinned.
        // It holds only because resolveTags answers an empty map rather than null: were that to
        // change, every key would silently survive an update that asked for none.
        when(sqs.listQueueTags("http://q/orders", "us-east-1"))
                .thenReturn(new HashMap<>(Map.of("env", "prod", "owner", "alice")));
        StackResource r = resource("AWS::SQS::Queue", "Orders");
        r.setAttributes(new HashMap<>(Map.of("QueueName", "orders")));
        ObjectNode props = mapper.createObjectNode().put("QueueName", "orders");

        provisioner.provision(r, props, updateCtx("http://q/orders"));

        // Order is not part of the contract: staleTagKeys walks a HashMap's key set.
        verify(sqs).untagQueue(eq("http://q/orders"),
                argThat(keys -> keys.size() == 2 && keys.containsAll(List.of("env", "owner"))),
                eq("us-east-1"));
        verify(sqs, never()).tagQueue(anyString(), any(), anyString());
    }
}
