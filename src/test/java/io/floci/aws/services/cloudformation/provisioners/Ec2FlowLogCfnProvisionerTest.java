package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.FlowLogService;
import io.floci.aws.services.ec2.model.FlowLog;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The EC2 flow-log CFN provisioner in isolation, with FlowLogService and Ec2Service mocked. */
class Ec2FlowLogCfnProvisionerTest {

    private final FlowLogService flowLogs = mock(FlowLogService.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2FlowLogCfnProvisioner provisioner = new Ec2FlowLogCfnProvisioner(flowLogs, ec2);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    /** {@code {"Ref": "TagKey"}}: a tag key the template takes from its TagKey parameter. */
    private final ObjectNode tagKeyRef = mapper.createObjectNode().put("Ref", "TagKey");

    private ProvisionContext ctx() {
        return updateCtx(null, null, ProvisionContexts.passthroughEngine(), null);
    }

    /** An update of the stack resource at {@code priorId} whose previous template declared {@code priorTagKeys}. */
    private ProvisionContext updateCtx(String priorId, String... priorTagKeys) {
        ObjectNode priorProps = mapper.createObjectNode().put("ResourceId", "vpc-123");
        for (String key : priorTagKeys) {
            priorProps.withArray("Tags").addObject().put("Key", key).put("Value", "prior");
        }
        return updateCtx(priorId, priorProps, ProvisionContexts.passthroughEngine(), null);
    }

    /**
     * An update of the stack resource at {@code priorId}, or a create when it is null, whose previous template,
     * {@code priorProps}, {@code priorEngine} resolves as that deployment did, where this one resolves with
     * {@code engine}.
     */
    private ProvisionContext updateCtx(String priorId, JsonNode priorProps, CloudFormationTemplateEngine engine,
                                       CloudFormationTemplateEngine priorEngine) {
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack", priorId, event -> { },
                priorProps, null, null, priorEngine);
    }

    /** The engine of a deployment whose TagKey parameter, which {@link #tagKeyRef} reads, is {@code tagKey}. */
    private CloudFormationTemplateEngine engine(String tagKey) {
        CloudFormationTemplateEngine engine = ProvisionContexts.passthroughEngine();
        when(engine.resolve(tagKeyRef)).thenReturn(tagKey);
        return engine;
    }

    /** Tag has no equals, so a tag list is matched on its one key and value. */
    private static List<Tag> tags(String key, String value) {
        return argThat(tags -> tags.size() == 1 && key.equals(tags.get(0).getKey())
                && value.equals(tags.get(0).getValue()));
    }

    private StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Flow");
        r.setResourceType("AWS::EC2::FlowLog");
        r.setAttributes(new HashMap<>());
        return r;
    }

    /** Shaped like something createFlowLog stored, which defaults these three when omitted. */
    private FlowLog flowLog(String id) {
        FlowLog fl = new FlowLog();
        fl.setFlowLogId(id);
        fl.setResourceType("VPC");
        fl.setTrafficType("ALL");
        fl.setLogDestinationType("s3");
        return fl;
    }

    @Test
    void flowLogSetsPhysicalIdAndIdAttribute() {
        when(flowLogs.createFlowLog(eq("us-east-1"), eq("vpc-123"), eq("VPC"), eq("ALL"),
                eq("cloud-watch-logs"), eq("arn:aws:logs:us-east-1:000000000000:log-group:flows"), isNull(),
                eq("arn:aws:iam::000000000000:role/flow-logs-role"), eq("${srcaddr}"), eq(60), isNull(), isNull(), isNull()))
                .thenReturn(flowLog("fl-0abc"));
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode()
                .put("ResourceId", "vpc-123")
                .put("ResourceType", "VPC")
                .put("TrafficType", "ALL")
                .put("LogDestinationType", "cloud-watch-logs")
                .put("LogDestination", "arn:aws:logs:us-east-1:000000000000:log-group:flows")
                .put("DeliverLogsPermissionArn", "arn:aws:iam::000000000000:role/flow-logs-role")
                .put("LogFormat", "${srcaddr}")
                .put("MaxAggregationInterval", 60);

        provisioner.provision(r, props, ctx());

        assertEquals("fl-0abc", r.getPhysicalId());
        assertEquals("fl-0abc", r.getAttributes().get("Id"));
    }

    @Test
    void omittedAggregationIntervalDefaultsToTenMinutes() {
        when(flowLogs.createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(flowLog("fl-0def"));

        provisioner.provision(resource(), mapper.createObjectNode().put("ResourceId", "vpc-9"), ctx());

        verify(flowLogs).createFlowLog("us-east-1", "vpc-9", null, null, null, null, null, null, null, 600, null, null, null);
    }

    @Test
    void updateReusesTheFlowLogThisStackAlreadyCreated() {
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        // Stamped with what a create from this template would have stored, so the re-apply is a
        // genuine no-op rather than reading as an added ResourceId.
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc")))
                .thenReturn(List.of(existing));

        provisioner.provision(r, mapper.createObjectNode().put("ResourceId", "vpc-123"), ctx());

        // A second flow log here outlives the stack: delete only knows the id recorded last.
        verify(flowLogs, never()).createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any());
        assertEquals("fl-0abc", r.getPhysicalId());
        assertEquals("fl-0abc", r.getAttributes().get("Id"));
    }

    @Test
    void changingACreateOnlyPropertyReportsAnUnsupportedReplacement() {
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        existing.setTrafficType("ALL");
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));

        // Reusing regardless would report the stack complete while DescribeFlowLogs kept
        // serving ALL for a template that now asks for REJECT.
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                mapper.createObjectNode().put("ResourceId", "vpc-123").put("TrafficType", "REJECT"), ctx()));
        assertEquals("ValidationError", e.getErrorCode());
        verify(flowLogs, never()).createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any());
    }

    @Test
    void anAggregationIntervalGivenAsAParameterReachesTheFlowLog() {
        when(flowLogs.createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(flowLog("fl-0def"));
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-9");
        ObjectNode intervalRef = props.putObject("MaxAggregationInterval").put("Ref", "Interval");
        CloudFormationTemplateEngine engine = ProvisionContexts.passthroughEngine();
        when(engine.resolve(intervalRef)).thenReturn("60");

        provisioner.provision(resource(), props, updateCtx(null, null, engine, null));

        verify(flowLogs).createFlowLog("us-east-1", "vpc-9", null, null, null, null, null, null, null, 60, null, null, null);
    }

    @Test
    void anAggregationIntervalGivenAsAParameterIsComparedByItsValue() {
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        existing.setMaxAggregationInterval(60);

        updateWithIntervalParameter(existing, "60");

        AwsException e = assertThrows(AwsException.class, () -> updateWithIntervalParameter(existing, "600"));
        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("Updating MaxAggregationInterval requires resource replacement, which is not supported.",
                e.getMessage());
    }

    @Test
    void aLogStoredWithoutItsAggregationIntervalIsStillReused() {
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        existing.setMaxAggregationInterval(0);

        assertEquals("fl-0abc", updateWithIntervalParameter(existing, "60").getPhysicalId());
    }

    /** Updates the stack's {@code existing} log from a template whose interval parameter is {@code interval}. */
    private StackResource updateWithIntervalParameter(FlowLog existing, String interval) {
        when(flowLogs.describeFlowLogs("us-east-1", List.of(existing.getFlowLogId()))).thenReturn(List.of(existing));
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        ObjectNode intervalRef = props.putObject("MaxAggregationInterval").put("Ref", "Interval");
        CloudFormationTemplateEngine engine = ProvisionContexts.passthroughEngine();
        when(engine.resolve(intervalRef)).thenReturn(interval);
        StackResource r = resource();
        r.setPhysicalId(existing.getFlowLogId());
        provisioner.provision(r, props, updateCtx(existing.getFlowLogId(), props, engine, null));
        return r;
    }

    private FlowLog parquetLog() {
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        existing.setDestinationFileFormat("parquet");
        existing.setHiveCompatiblePartitions(false);
        existing.setPerHourPartition(false);
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));
        return existing;
    }

    private ObjectNode withOptions(String fileFormat, Boolean hive, Boolean perHour) {
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        ObjectNode options = props.putObject("DestinationOptions");
        options.put("FileFormat", fileFormat);
        options.put("HiveCompatiblePartitions", hive);
        options.put("PerHourPartition", perHour);
        return props;
    }

    @ParameterizedTest
    @ValueSource(strings = {"FileFormat", "HiveCompatiblePartitions", "PerHourPartition"})
    void changingDestinationOptionsReportsAnUnsupportedReplacement(String changed) {
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        parquetLog();
        ObjectNode props = withOptions("parquet", false, false);
        ObjectNode options = (ObjectNode) props.get("DestinationOptions");
        if ("FileFormat".equals(changed)) {
            options.put(changed, "plain-text");
        } else {
            options.put(changed, true);
        }

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("Updating DestinationOptions requires resource replacement, which is not supported.",
                e.getMessage());
    }

    /** A block an intrinsic selects whole has to be resolved before its members are read. */
    @ParameterizedTest
    @ValueSource(strings = {
        "{\"Fn::Select\": [0, [{\"FileFormat\": \"parquet\", \"PerHourPartition\": true}]]}",
        "{\"Fn::If\": [\"Unset\", {\"Ref\": \"AWS::NoValue\"}, {\"FileFormat\": \"parquet\", \"PerHourPartition\": true}]}"
    })
    void destinationOptionsSelectedWholeByAnIntrinsicAreRead(String options) {
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.set("DestinationOptions", ProvisionContexts.json(options));
        when(flowLogs.createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any())).thenReturn(flowLog("fl-0abc"));
        provisioner.provision(resource(), props, ProvisionContexts.standalone(null, null));
        verify(flowLogs).createFlowLog(eq("us-east-1"), eq("vpc-123"), isNull(), isNull(), isNull(), isNull(),
                isNull(), isNull(), isNull(), eq(600), eq("parquet"), isNull(), eq(true));

        StackResource reused = resource();
        reused.setPhysicalId("fl-0abc");
        FlowLog existing = parquetLog();
        existing.setPerHourPartition(true);
        provisioner.provision(reused, props, ProvisionContexts.standalone("fl-0abc", props));
        assertEquals("fl-0abc", reused.getPhysicalId());
    }

    @Test
    void destinationOptionsAnIntrinsicOmitsTakeTheDefaults() {
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.set("DestinationOptions", ProvisionContexts.json(
                "{\"Fn::If\": [\"Unset\", {\"FileFormat\": \"parquet\"}, {\"Ref\": \"AWS::NoValue\"}]}"));
        when(flowLogs.createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any())).thenReturn(flowLog("fl-0abc"));
        provisioner.provision(resource(), props, ProvisionContexts.standalone(null, null));
        verify(flowLogs).createFlowLog(eq("us-east-1"), eq("vpc-123"), isNull(), isNull(), isNull(), isNull(),
                isNull(), isNull(), isNull(), eq(600), isNull(), isNull(), isNull());
    }

    @Test
    void aDestinationOptionsIntrinsicThatYieldsAStringIsRefused() {
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.set("DestinationOptions", ProvisionContexts.json("{\"Ref\": \"AWS::Region\"}"));

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props, ProvisionContexts.standalone(null, null)));

        assertEquals("ValidationError", e.getErrorCode());
        verifyNoInteractions(flowLogs);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HiveCompatiblePartitions", "PerHourPartition"})
    void aDestinationOptionThatIsNotABooleanIsRefused(String name) {
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putObject("DestinationOptions").put(name, "yes");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, ctx()));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("Value of property " + name + " must be a boolean.", e.getMessage());
        verifyNoInteractions(flowLogs);
    }

    @Test
    void aDestinationOptionsBlockThatIsNotAnObjectIsRefused() {
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123").put("DestinationOptions", "parquet");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, ctx()));

        assertEquals("ValidationError", e.getErrorCode());
        verifyNoInteractions(flowLogs);
    }

    @Test
    void droppingDestinationOptionsFromAParquetLogReportsAnUnsupportedReplacement() {
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        parquetLog();

        assertThrows(AwsException.class, () -> provisioner.provision(r,
                mapper.createObjectNode().put("ResourceId", "vpc-123"), ctx()));
    }

    @Test
    void omittedOrDefaultDestinationOptionsOnALogCreatedWithoutThemIsANoOp() {
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        existing.setDestinationFileFormat("plain-text");
        existing.setHiveCompatiblePartitions(false);
        existing.setPerHourPartition(false);
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));

        provisioner.provision(r, mapper.createObjectNode().put("ResourceId", "vpc-123"), ctx());
        provisioner.provision(r, withOptions("plain-text", false, false), ctx());

        assertEquals("fl-0abc", r.getPhysicalId());
        verify(flowLogs, never()).createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any());
    }

    @Test
    void aLogStoredBeforeItsOptionsWereKeptReusesUnderAnyDestinationOptions() {
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));

        provisioner.provision(r, withOptions("parquet", true, true), ctx());

        assertEquals("fl-0abc", r.getPhysicalId());
        verify(flowLogs, never()).createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any());
    }

    @Test
    void addingDestinationOptionsToANonS3LogStoredWithoutThemReportsAnUnsupportedReplacement() {
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        existing.setLogDestinationType("cloud-watch-logs");
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                withOptions("parquet", null, null).put("LogDestinationType", "cloud-watch-logs"), ctx()));
        assertEquals("Updating DestinationOptions requires resource replacement, which is not supported.",
                e.getMessage());
        provisioner.provision(r, mapper.createObjectNode().put("ResourceId", "vpc-123")
                .put("LogDestinationType", "cloud-watch-logs"), ctx());
        assertEquals("fl-0abc", r.getPhysicalId());
    }

    @Test
    void changingTheDeliverLogsPermissionArnReportsAnUnsupportedReplacement() {
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        existing.setDeliverLogsPermissionArn("arn:aws:iam::000000000000:role/old-role");
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                mapper.createObjectNode().put("ResourceId", "vpc-123")
                        .put("DeliverLogsPermissionArn", "arn:aws:iam::000000000000:role/new-role"), ctx()));
        assertEquals("ValidationError", e.getErrorCode());
        verify(flowLogs, never()).createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any());
    }

    @Test
    void reusesAStoredLogWhoseGroupNameIsOnlyInItsDestinationArn() {
        String destination = "arn:aws:logs:us-east-1:000000000000:log-group:flows";
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        existing.setLogDestinationType("cloud-watch-logs");
        existing.setLogDestination(destination);
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123").put("LogDestination", destination);

        provisioner.provision(r, props, ctx());

        assertEquals("fl-0abc", r.getAttributes().get("Id"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"changed-group", ""})
    void changingOrDroppingTheLogGroupRequiresReplacement(String requested) {
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        existing.setLogDestinationType("cloud-watch-logs");
        existing.setLogGroupName("original-group");
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123")
                .put("LogDestinationType", "cloud-watch-logs");
        if (!requested.isEmpty()) {
            props.put("LogGroupName", requested);
        }

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("LogGroupName"));
        assertEquals("original-group", existing.getLogGroupName());
        verifyNoInteractions(ec2);
    }

    @Test
    void droppingACreateOnlyPropertyReportsAnUnsupportedReplacement() {
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        existing.setLogFormat("${srcaddr}");
        existing.setMaxAggregationInterval(60);
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));

        // Removing a property the template used to declare is as much a change as altering it.
        // Skipping the blank request left the stack complete while the log kept the old format.
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                mapper.createObjectNode().put("ResourceId", "vpc-123"), ctx()));
        assertEquals("ValidationError", e.getErrorCode());
        verify(flowLogs, never()).createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any());
    }

    @Test
    void reapplyingATemplateThatOmitsDefaultedPropertiesIsANoOp() {
        // createFlowLog stores VPC, ALL and s3 when the template omits them, so a re-apply reads
        // null against those defaults. Comparing raw values made an unchanged stack update fail.
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        existing.setResourceType("VPC");
        existing.setTrafficType("ALL");
        existing.setLogDestinationType("s3");
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));

        provisioner.provision(r, mapper.createObjectNode().put("ResourceId", "vpc-123"), ctx());

        assertEquals("fl-0abc", r.getPhysicalId());
        verify(flowLogs, never()).createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any());
    }

    @Test
    void addingAPropertyTheLogNeverHadReportsAnUnsupportedReplacement() {
        // The stored null used to short-circuit the comparison, so the new value was ignored and
        // the stack reported complete while the log kept no format at all.
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                mapper.createObjectNode().put("ResourceId", "vpc-123").put("LogFormat", "${srcaddr}"), ctx()));
        assertEquals("ValidationError", e.getErrorCode());
    }

    @Test
    void reapplyingACloudWatchTemplateThatOmitsTheDestinationTypeIsANoOp() {
        // A real FlowLogService, so the update is compared against what create actually stored:
        // a CloudWatch Logs ARN with no LogDestinationType is stored as cloud-watch-logs, and the
        // compare must default the template the same way or an unchanged update is rejected.
        FlowLogService real = new FlowLogService(mock(Ec2Service.class), mock(S3Service.class),
                new InMemoryStorageFactory("000000000000"));
        Ec2FlowLogCfnProvisioner p = new Ec2FlowLogCfnProvisioner(real, ec2);
        ObjectNode props = mapper.createObjectNode()
                .put("ResourceId", "vpc-123")
                .put("LogDestination", "arn:aws:logs:us-east-1:000000000000:log-group:flows")
                .put("DeliverLogsPermissionArn", "arn:aws:iam::000000000000:role/flow-logs-role");
        StackResource r = resource();

        p.provision(r, props, ctx());
        String created = r.getPhysicalId();
        p.provision(r, props, ctx());

        assertEquals(created, r.getPhysicalId());
        List<FlowLog> logs = real.describeFlowLogs("us-east-1", List.of());
        assertEquals(1, logs.size());
        assertEquals("cloud-watch-logs", logs.get(0).getLogDestinationType());
    }

    @Test
    void updateRecreatesAFlowLogRemovedOutOfBand() {
        StackResource r = resource();
        r.setPhysicalId("fl-gone");
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-gone"))).thenReturn(List.of());
        when(flowLogs.createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(flowLog("fl-new"));

        provisioner.provision(r, mapper.createObjectNode().put("ResourceId", "vpc-123"), ctx());

        assertEquals("fl-new", r.getPhysicalId());
        assertEquals("fl-new", r.getAttributes().get("Id"));
    }

    @Test
    void createTagsTheNewFlowLog() {
        when(flowLogs.createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(flowLog("fl-0abc"));
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "core");

        provisioner.provision(resource(), props, ctx());

        verify(ec2).createTags(eq("us-east-1"), eq(List.of("fl-0abc")), tags("team", "core"));
    }

    @Test
    void updateReplacesTheTemplatesKeysAndKeepsATagAddedOutsideTheStack() {
        StackResource r = reusedFlowLogWithTags(Map.of("old", "gone", "external", "preserve"));
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "core");

        provisioner.provision(r, props, updateCtx("fl-0abc", "old"));

        // Tags are the one property an update changes in place, so the log is kept, not replaced.
        verify(flowLogs, never()).createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any());
        // Only the key the previous template owned goes; AWS keeps one added through EC2.
        verify(ec2).deleteTags(eq("us-east-1"), eq(List.of("fl-0abc")), tags("old", "gone"));
        verify(ec2).createTags(eq("us-east-1"), eq(List.of("fl-0abc")), tags("team", "core"));
    }

    @ParameterizedTest
    @CsvSource({"true, owner", "false, team"})
    void aTagKeyFromAChangedParameterRemovesTheKeyTheLastDeploymentWrote(boolean recorded,
                                                                         String previousTemplateKey) {
        // Key: {Ref: TagKey} with TagKey changed from team to owner. The recorded key says team is the
        // stack's even when the previous template now reads owner, as a value from outside the stack
        // can; a log provisioned before records were kept reads team from that template, resolved
        // with the parameter it was deployed with.
        StackResource r = reusedFlowLogWithTags(Map.of("team", "core", "external", "preserve"));
        if (recorded) {
            r.getAttributes().put(Ec2FlowLogCfnProvisioner.TAG_KEYS_ATTR, "[\"team\"]");
        }
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Value", "core").set("Key", tagKeyRef);

        provisioner.provision(r, props, updateCtx("fl-0abc", props, engine("owner"), engine(previousTemplateKey)));

        verify(ec2).deleteTags(eq("us-east-1"), eq(List.of("fl-0abc")), tags("team", "core"));
        verify(ec2).createTags(eq("us-east-1"), eq(List.of("fl-0abc")), tags("owner", "core"));
        assertEquals("[\"owner\"]", r.getAttributes().get(Ec2FlowLogCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void rollbackPutsBackTheTagOwnershipRecord() {
        StackResource r = reusedFlowLogWithTags(Map.of("team", "core"));
        r.getAttributes().put(Ec2FlowLogCfnProvisioner.TAG_KEYS_ATTR, "[\"team\"]");
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "owner").put("Value", "core");
        provisioner.provision(r, props, updateCtx("fl-0abc", "owner"));
        assertEquals("[\"owner\"]", r.getAttributes().get(Ec2FlowLogCfnProvisioner.TAG_KEYS_ATTR));

        provisioner.rollbackUpdate(r);

        // The walker keeps the attempted resource, so the record has to be put back here, or a
        // later update that drops Tags would remove owner and leave team behind.
        assertEquals("[\"team\"]", r.getAttributes().get(Ec2FlowLogCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void takingOverAKeyWithoutChangingItsValueIsRolledBack() {
        // owner=core was added outside the stack; declaring it changes no live tag, only ownership.
        StackResource r = reusedFlowLogWithTags(Map.of("team", "core", "owner", "core"));
        r.getAttributes().put(Ec2FlowLogCfnProvisioner.TAG_KEYS_ATTR, "[\"team\"]");
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "core");
        props.withArray("Tags").addObject().put("Key", "owner").put("Value", "core");
        provisioner.provision(r, props, updateCtx("fl-0abc", "team", "owner"));
        assertTrue(r.getAttributes().containsKey(CfnRollback.FLOW_LOG_UPDATE_SNAPSHOT_ATTR));

        provisioner.rollbackUpdate(r);

        assertEquals("[\"team\"]", r.getAttributes().get(Ec2FlowLogCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void rollingBackALogFromBeforeTheRecordLeavesNoRecord() {
        StackResource r = reusedFlowLogWithTags(Map.of("team", "core"));
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "owner").put("Value", "core");
        provisioner.provision(r, props, updateCtx("fl-0abc", "team"));

        provisioner.rollbackUpdate(r);

        // Without a record the next update falls back to the previous template, as before.
        assertFalse(r.getAttributes().containsKey(Ec2FlowLogCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void createRecordsTheTagKeysItWrote() {
        when(flowLogs.createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(flowLog("fl-0abc"));
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "core");

        provisioner.provision(r, props, ctx());

        assertEquals("[\"team\"]", r.getAttributes().get(Ec2FlowLogCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void droppingTheTemplatesTagsKeepsATagAddedOutsideTheStack() {
        StackResource r = reusedFlowLogWithTags(Map.of("team", "core", "external", "preserve"));

        provisioner.provision(r, mapper.createObjectNode().put("ResourceId", "vpc-123"), updateCtx("fl-0abc", "team"));

        verify(ec2).deleteTags(eq("us-east-1"), eq(List.of("fl-0abc")), tags("team", "core"));
        verify(ec2, never()).createTags(anyString(), any(), any());
    }

    @Test
    void aReservedTagKeyCreatesNoFlowLog() {
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "aws:reserved").put("Value", "x");

        assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, ctx()));

        verify(flowLogs, never()).createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any());
    }

    @Test
    void aTagValueTooLongCreatesNoFlowLog() {
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "v".repeat(257));

        assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, ctx()));

        verify(flowLogs, never()).createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), any(), any(), any());
    }

    @Test
    void aFailedTagWriteDeletesTheNewFlowLog() {
        when(flowLogs.createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(flowLog("fl-0abc"));
        doThrow(new AwsException("InternalError", "tag store down", 500))
                .when(ec2).createTags(anyString(), any(), any());
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "core");

        assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, ctx()));

        // Otherwise the log outlives the failed stack, which recorded no id to delete.
        verify(flowLogs).deleteFlowLogs("us-east-1", List.of("fl-0abc"));
    }

    @Test
    void rollbackPutsBackTheTagsAnUpdateChanged() {
        StackResource r = reusedFlowLogWithTags(Map.of("old", "gone", "external", "preserve"));
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "core");
        provisioner.provision(r, props, updateCtx("fl-0abc", "old"));
        assertTrue(r.getAttributes().containsKey(CfnRollback.FLOW_LOG_UPDATE_SNAPSHOT_ATTR));

        // A later resource failed the update, so the stack rolls this one back.
        assertTrue(provisioner.rollbackUpdate(r));

        // The touched keys go back; the external tag was never touched, so it is not rewritten.
        verify(ec2).createTags(eq("us-east-1"), eq(List.of("fl-0abc")), tags("old", "gone"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.FLOW_LOG_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void anUnchangedReuseLeavesNoTagSnapshot() {
        StackResource r = reusedFlowLogWithTags(Map.of("team", "core", "external", "preserve"));
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "core");

        provisioner.provision(r, props, updateCtx("fl-0abc", "team"));

        assertFalse(r.getAttributes().containsKey(CfnRollback.FLOW_LOG_UPDATE_SNAPSHOT_ATTR));
        assertTrue(provisioner.rollbackUpdate(r));
    }

    @Test
    void aCommittedUpdateDropsTheTagSnapshot() {
        StackResource r = reusedFlowLogWithTags(Map.of("old", "gone", "external", "preserve"));
        ObjectNode props = mapper.createObjectNode().put("ResourceId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "core");
        provisioner.provision(r, props, updateCtx("fl-0abc", "old"));

        provisioner.completeUpdate(r);

        assertFalse(r.getAttributes().containsKey(CfnRollback.FLOW_LOG_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void rollbackDeletesAFlowLogTheUpdateRecreated() {
        StackResource r = resource();
        r.setPhysicalId("fl-gone");
        r.getAttributes().put(Ec2FlowLogCfnProvisioner.TAG_KEYS_ATTR, "[\"team\"]");
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-gone"))).thenReturn(List.of());
        when(flowLogs.createFlowLog(anyString(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(flowLog("fl-new"));
        provisioner.provision(r, mapper.createObjectNode().put("ResourceId", "vpc-123"), updateCtx("fl-gone"));
        assertEquals("fl-new", r.getPhysicalId());

        assertTrue(provisioner.rollbackUpdate(r));

        // Otherwise the rolled-back stack keeps the failed update's log.
        verify(flowLogs).deleteFlowLogs("us-east-1", List.of("fl-new"));
        assertEquals("fl-gone", r.getPhysicalId());
        assertEquals("[\"team\"]", r.getAttributes().get(Ec2FlowLogCfnProvisioner.TAG_KEYS_ATTR));
        assertEquals("fl-gone", r.getAttributes().get("Id"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.FLOW_LOG_UPDATE_SNAPSHOT_ATTR));
    }

    /** A stack resource pointing at a stored flow log that EC2 reports {@code tags} on. */
    private StackResource reusedFlowLogWithTags(Map<String, String> tags) {
        StackResource r = resource();
        r.setPhysicalId("fl-0abc");
        FlowLog existing = flowLog("fl-0abc");
        existing.setResourceId("vpc-123");
        when(flowLogs.describeFlowLogs("us-east-1", List.of("fl-0abc"))).thenReturn(List.of(existing));
        when(ec2.describeTags("us-east-1", Map.of("resource-id", List.of("fl-0abc"))))
                .thenReturn(new TreeMap<>(tags).entrySet().stream()
                        .map(tag -> Map.of("key", tag.getKey(), "value", tag.getValue())).toList());
        return r;
    }

    @Test
    void deleteRemovesTheFlowLog() {
        provisioner.delete("AWS::EC2::FlowLog", "fl-0abc", "us-east-1");
        verify(flowLogs).deleteFlowLogs("us-east-1", List.of("fl-0abc"));
    }

    @Test
    void deleteWithoutPhysicalIdIsSkipped() {
        provisioner.delete("AWS::EC2::FlowLog", null, "us-east-1");
        provisioner.delete("AWS::EC2::FlowLog", "  ", "us-east-1");
        verifyNoInteractions(flowLogs);
    }
}
