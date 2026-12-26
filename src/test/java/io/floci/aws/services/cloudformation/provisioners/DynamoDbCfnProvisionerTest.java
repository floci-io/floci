package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.ProvisionedThroughput;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.DynamoDbCreateCalls.onDemandCreate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The DynamoDB CFN provisioner in isolation: the exact {@code Fn::GetAtt} keys the registry
 * schema declares, the delete contract for each of its three types, the template rules a
 * {@code AWS::DynamoDB::GlobalTable} is held to, the
 * {@code TimeToLiveSpecification} reconcile, and the snapshot a failed table update rolls back
 * from. The stream and replica
 * behaviour keeps its own coverage in {@code DynamoDbStreamSpecificationCfnProvisionerTest} and
 * {@code DynamoDbReplicaCfnProvisionerTest}, which reach this class through the fixture, and
 * {@code KinesisStreamSpecification} in {@code DynamoDbKinesisStreamSpecificationCfnProvisionerTest}.
 */
class DynamoDbCfnProvisionerTest {

    private static final String TABLE_NAME = "orders";
    private static final String TABLE_ARN = "arn:aws:dynamodb:us-east-1:000000000000:table/" + TABLE_NAME;
    private static final String TABLE_ID = "2d4c5c3a-1b6e-4a1d-9f0a-7b1c2d3e4f50";
    private static final String STREAM_ARN = TABLE_ARN + "/stream/2026-01-01T00:00:00.000";
    private static final String TTL_PROPS = "{\"TableName\":\"orders\","
            + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":"
            + "{\"AttributeName\":\"expiresAt\",\"Enabled\":true}}";
    /** More than one replica needs a stream, as the reference requires, so these templates declare one. */
    private static final String STREAM = "\"StreamSpecification\":{\"StreamViewType\":\"NEW_AND_OLD_IMAGES\"}";

    private final DynamoDbService dynamoDb = mock(DynamoDbService.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final NativeDynamoDbBackend backend = new NativeDynamoDbBackend(null, null, null, dynamoDb, null, null, mapper);
    private final DynamoDbCfnProvisioner provisioner = new DynamoDbCfnProvisioner(
            new DynamoDbFacade(backend, backend, new RegionResolver("us-east-1", "000000000000")));

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : node.toString();
        });
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolvePropertyShape(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    /** The update path: the same engine plus the physical id the previous provision assigned. */
    private ProvisionContext updateCtx(String priorPhysicalId) {
        ProvisionContext create = ctx();
        return new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), priorPhysicalId);
    }

    /** The update path, with the properties the previous template declared. */
    private ProvisionContext updateCtx(String priorPhysicalId, String priorProperties) throws Exception {
        ProvisionContext create = ctx();
        return new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), priorPhysicalId, event -> { }, props(priorProperties));
    }

    private StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private TableDefinition table(boolean streamed) {
        TableDefinition table = new TableDefinition();
        table.setTableName(TABLE_NAME);
        table.setTableArn(TABLE_ARN);
        table.setTableId(TABLE_ID);
        if (streamed) {
            table.setStreamEnabled(true);
            table.setStreamArn(STREAM_ARN);
            table.setStreamViewType("NEW_AND_OLD_IMAGES");
        }
        return table;
    }

    private TableDefinition keyedTable(boolean streamed) {
        TableDefinition table = table(streamed);
        table.setKeySchema(List.of(new KeySchemaElement("pk", "HASH")));
        table.setAttributeDefinitions(List.of(new AttributeDefinition("pk", "S")));
        return table;
    }

    /** A {@code Replicas} entry for {@code region}, as the template writes it. */
    private static String replica(String region) {
        return "{\"Region\":\"" + region + "\"}";
    }

    /** A global table named {@value #TABLE_NAME} with the stream more than one Region needs. */
    private String globalTable(String... replicas) {
        return "{\"TableName\":\"" + TABLE_NAME + "\"," + STREAM + ",\"Replicas\":["
                + String.join(",", replicas) + "]}";
    }

    /**
     * The DynamoDB side of a global table update: {@value #TABLE_NAME} exists and tracks these replicas,
     * and a create answers with the plain table while turning its stream on answers with the streamed one.
     */
    private void stubGlobalTable(String... trackedReplicas) {
        when(dynamoDb.createTable(anyString(), anyList(), anyList(), any(), any(), anyList(), anyList(), anyString()))
                .thenReturn(table(false));
        TableDefinition existing = table(false);
        existing.setReplicaRegions(new ArrayList<>(List.of(trackedReplicas)));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(existing);
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));
    }

    /** The resource of an update that keeps the table it was provisioned with. */
    private StackResource keptGlobalTable() {
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        r.setPhysicalId(TABLE_NAME);
        return r;
    }

    private JsonNode props(String json) throws Exception {
        return mapper.readTree(json);
    }

    @Test
    void ownsExactlyTheThreeDynamoDbTypes() {
        assertEquals(Set.of("AWS::DynamoDB::Table", "AWS::DynamoDB::GlobalTable", "Custom::DynamoDBReplica"),
                provisioner.resourceTypes());
    }

    /** The registry schema declares only Arn and StreamArn read-only on a plain table; TableId belongs to the global table. */
    @Test
    void tablePublishesOnlyArnWithoutAStream() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"), ctx());

        assertEquals(TABLE_NAME, r.getPhysicalId());
        assertEquals(Set.of("Arn"), r.getAttributes().keySet());
        assertEquals(TABLE_ARN, r.getAttributes().get("Arn"));
    }

    @Test
    void globalTableIsProvisionedAsATableAndPublishesTableId() throws Exception {
        stubGlobalTable();
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"Replicas\":[" + replica("us-east-1") + "]}"), ctx());

        verify(dynamoDb).createTable(eq(TABLE_NAME), anyList(), anyList(), any(), any(), anyList(), anyList(),
                eq("us-east-1"));
        assertEquals(TABLE_NAME, r.getPhysicalId());
        assertEquals(Set.of("Arn", "TableId"), r.getAttributes().keySet());
        assertEquals(TABLE_ID, r.getAttributes().get("TableId"));
        // The single replica is the stack Region, which the table serves itself, so there is nothing
        // to reconcile.
        verify(dynamoDb, never()).applyReplicaUpdates(anyString(), anyList(), anyList(), anyString());
    }

    @Test
    void globalTableCreateAddsDeclaredReplicaRegionsFilteringTheDeploymentRegion() throws Exception {
        stubGlobalTable();
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");

        provisioner.provision(r, props(globalTable(replica("us-east-1"), replica("us-west-2"),
                replica("eu-west-1"))), ctx());

        // us-east-1 is the deployment region served by the table itself, so it is filtered out. A create
        // may declare them all at once, which an update may not.
        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of("us-west-2", "eu-west-1"), List.of(), "us-east-1");
    }

    @Test
    void globalTableUpdateAddsItsOneNewReplica() throws Exception {
        stubGlobalTable("us-west-2");

        provisioner.provision(keptGlobalTable(),
                props(globalTable(replica("us-east-1"), replica("us-west-2"), replica("ap-south-1"))),
                updateCtx(TABLE_NAME, globalTable(replica("us-east-1"), replica("us-west-2"))));

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of("ap-south-1"), List.of(), "us-east-1");
    }

    @Test
    void globalTableUpdateRemovesItsOneDroppedReplica() throws Exception {
        stubGlobalTable("us-west-2", "eu-west-1");

        provisioner.provision(keptGlobalTable(),
                props(globalTable(replica("us-east-1"), replica("us-west-2"))),
                updateCtx(TABLE_NAME, globalTable(replica("us-east-1"), replica("us-west-2"),
                        replica("eu-west-1"))));

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("eu-west-1"), "us-east-1");
    }

    @Test
    void globalTableWithUnchangedReplicasSkipsTheReplicaUpdate() throws Exception {
        stubGlobalTable("us-west-2");
        String declared = globalTable(replica("us-east-1"), replica("us-west-2"));

        provisioner.provision(keptGlobalTable(), props(declared), updateCtx(TABLE_NAME, declared));

        verify(dynamoDb, never()).applyReplicaUpdates(anyString(), anyList(), anyList(), anyString());
    }

    @Test
    void globalTableWithoutTheStackRegionIsRefused() throws Exception {
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                r, props(globalTable(replica("us-west-2"))), ctx()));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("AWS::DynamoDB::GlobalTable Replicas must include the stack Region us-east-1",
                e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void globalTableOfSeveralReplicasWithoutAStreamIsRefused() throws Exception {
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                props("{\"TableName\":\"orders\",\"Replicas\":[" + replica("us-east-1") + ","
                        + replica("us-west-2") + "]}"), ctx()));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("AWS::DynamoDB::GlobalTable requires StreamSpecification for a table of more than one replica",
                e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    /**
     * A strong-consistency table needs no stream and may change one whenever it likes, so neither stream rule
     * weighs its template. Floci applies no such mode, which the gap warning says.
     */
    @Test
    void globalTableOfStrongConsistencyNeedsNoStream() throws Exception {
        stubGlobalTable();
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"MultiRegionConsistency\":\"STRONG\","
                + "\"Replicas\":[" + replica("us-east-1") + "," + replica("us-west-2") + "]}"), ctx());

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of("us-west-2"), List.of(), "us-east-1");
        verify(dynamoDb, never()).enableStream(anyString(), anyString(), anyString());
    }

    /** The reference converts a strong table from one Region to a global table of three in one update. */
    @Test
    void globalTableStrongUpdateConvertsOneRegionIntoThree() throws Exception {
        stubGlobalTable();

        provisioner.provision(keptGlobalTable(),
                props("{\"TableName\":\"orders\",\"MultiRegionConsistency\":\"STRONG\",\"Replicas\":["
                        + replica("us-east-1") + "," + replica("us-west-2") + "," + replica("eu-west-1") + "]}"),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"Replicas\":[" + replica("us-east-1") + "]}"));

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of("us-west-2", "eu-west-1"), List.of(), "us-east-1");
    }

    /** The same conversion in the other direction, which the reference also allows in one update. */
    @Test
    void globalTableStrongUpdateConvertsThreeRegionsIntoOne() throws Exception {
        stubGlobalTable("us-west-2", "eu-west-1");

        provisioner.provision(keptGlobalTable(),
                props("{\"TableName\":\"orders\",\"MultiRegionConsistency\":\"STRONG\",\"Replicas\":["
                        + replica("us-east-1") + "]}"),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"MultiRegionConsistency\":\"STRONG\",\"Replicas\":["
                        + replica("us-east-1") + "," + replica("us-west-2") + "," + replica("eu-west-1") + "]}"));

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("us-west-2", "eu-west-1"), "us-east-1");
    }

    /** The conversion is weighed against the consistency either template names, which this one drops. */
    @Test
    void globalTableUpdateBackToOneRegionWeighsThePriorConsistency() throws Exception {
        stubGlobalTable("us-west-2", "eu-west-1");

        provisioner.provision(keptGlobalTable(),
                props("{\"TableName\":\"orders\",\"Replicas\":[" + replica("us-east-1") + "]}"),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"MultiRegionConsistency\":\"STRONG\",\"Replicas\":["
                        + replica("us-east-1") + "," + replica("us-west-2") + "," + replica("eu-west-1") + "]}"));

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("us-west-2", "eu-west-1"), "us-east-1");
    }

    /**
     * The same conversion, dropping the stream with the consistency. The table is still the strong one it was
     * created as, and the reference lets it change its stream at any time. CDK's {@code TableV2} emits exactly
     * this, since it renders its default stream only while replicas are left to need one.
     */
    @Test
    void globalTableUpdateBackToOneRegionThatDropsItsStreamIsAllowed() throws Exception {
        stubGlobalTable("us-west-2", "eu-west-1");

        provisioner.provision(keptGlobalTable(),
                props("{\"TableName\":\"orders\",\"Replicas\":[" + replica("us-east-1") + "]}"),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"MultiRegionConsistency\":\"STRONG\"," + STREAM
                        + ",\"Replicas\":[" + replica("us-east-1") + "," + replica("us-west-2") + ","
                        + replica("eu-west-1") + "]}"));

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("us-west-2", "eu-west-1"), "us-east-1");
        verify(dynamoDb, never()).enableStream(anyString(), anyString(), anyString());
    }

    /** The other stream rule weighs the same mode, so a strong table that needs no stream is not asked for one. */
    @Test
    void globalTableUpdateToSeveralReplicasWithoutAStreamWeighsThePriorConsistency() throws Exception {
        stubGlobalTable();

        provisioner.provision(keptGlobalTable(),
                props("{\"TableName\":\"orders\",\"Replicas\":[" + replica("us-east-1") + ","
                        + replica("us-west-2") + "]}"),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"MultiRegionConsistency\":\"STRONG\",\"Replicas\":["
                        + replica("us-east-1") + "]}"));

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of("us-west-2"), List.of(), "us-east-1");
        verify(dynamoDb, never()).enableStream(anyString(), anyString(), anyString());
    }

    /** The exemption is that conversion, not the mode, so a strong table of several replicas moves one. */
    @Test
    void globalTableStrongUpdateOfTwoReplicasAtOnceIsRefused() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(keptGlobalTable(),
                props("{\"TableName\":\"orders\",\"MultiRegionConsistency\":\"STRONG\",\"Replicas\":["
                        + replica("us-east-1") + "," + replica("us-west-2") + "," + replica("eu-west-1") + ","
                        + replica("ap-south-1") + "]}"),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"MultiRegionConsistency\":\"STRONG\","
                        + "\"Replicas\":[" + replica("us-east-1") + "," + replica("us-west-2") + "]}")));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("AWS::DynamoDB::GlobalTable can add or remove one replica in each update", e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void globalTableUpdateOfTwoReplicasAtOnceIsRefused() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(keptGlobalTable(),
                props(globalTable(replica("us-east-1"), replica("us-west-2"), replica("ap-south-1"),
                        replica("eu-west-1"))),
                updateCtx(TABLE_NAME, globalTable(replica("us-east-1"), replica("us-west-2")))));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("AWS::DynamoDB::GlobalTable can add or remove one replica in each update", e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    /** The disassociation update keeps one replica by dropping every other, which the limit exempts. */
    @Test
    void globalTableRegionalUpdateRemovesEveryOtherReplica() throws Exception {
        stubGlobalTable("us-west-2", "eu-west-1", "ap-south-1");

        provisioner.provision(keptGlobalTable(),
                props("{\"TableName\":\"orders\"," + STREAM + ",\"TableType\":\"Regional\",\"Replicas\":["
                        + replica("us-east-1") + "]}"),
                updateCtx(TABLE_NAME, globalTable(replica("us-east-1"), replica("us-west-2"), replica("eu-west-1"),
                        replica("ap-south-1"))));

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(),
                List.of("us-west-2", "eu-west-1", "ap-south-1"), "us-east-1");
        // Only the limit is exempt here: the resource is still marked a global table, as Floci models
        // no disassociation beyond it.
        verify(dynamoDb).ensureGlobalTable(TABLE_NAME, "us-east-1");
    }

    /**
     * A {@code Regional} template that keeps a second replica describes a global table, which the reference
     * rejects, so it carries no exemption from the limit the disassociation update is given.
     */
    @Test
    void globalTableRegionalUpdateOfSeveralReplicasIsRefused() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(keptGlobalTable(),
                props("{\"TableName\":\"orders\"," + STREAM + ",\"TableType\":\"Regional\",\"Replicas\":["
                        + replica("us-east-1") + "," + replica("us-west-2") + "]}"),
                updateCtx(TABLE_NAME, globalTable(replica("us-east-1"), replica("us-west-2"),
                        replica("eu-west-1"), replica("ap-south-1")))));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("AWS::DynamoDB::GlobalTable can add or remove one replica in each update", e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    /** The stream-change rule still weighs a disassociation, which the reference keeps unrelated settings out of. */
    @Test
    void globalTableRegionalUpdateStillCarriesTheStreamRule() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(keptGlobalTable(),
                props("{\"TableName\":\"orders\",\"StreamSpecification\":{\"StreamViewType\":\"KEYS_ONLY\"},"
                        + "\"TableType\":\"Regional\",\"Replicas\":[" + replica("us-east-1") + "]}"),
                updateCtx(TABLE_NAME, globalTable(replica("us-east-1"), replica("us-west-2"), replica("eu-west-1"),
                        replica("ap-south-1")))));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("AWS::DynamoDB::GlobalTable can change StreamSpecification only while it has one replica",
                e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    /** A changed {@code TableName} is another table, which this arm creates, so nothing was moved. */
    @Test
    void globalTableUpdateUnderAnotherNameSkipsTheUpdateLimits() throws Exception {
        stubGlobalTable("us-west-2");
        when(dynamoDb.describeTable("orders-new", "us-east-1")).thenReturn(table(false));
        when(dynamoDb.enableStream("orders-new", "KEYS_ONLY", "us-east-1")).thenReturn(table(true));

        provisioner.provision(keptGlobalTable(),
                props("{\"TableName\":\"orders-new\",\"StreamSpecification\":{\"StreamViewType\":\"KEYS_ONLY\"},"
                        + "\"Replicas\":[" + replica("us-east-1") + "," + replica("us-west-2") + ","
                        + replica("eu-west-1") + "," + replica("ap-south-1") + "]}"),
                updateCtx(TABLE_NAME, globalTable(replica("us-east-1"), replica("us-west-2"))));

        verify(dynamoDb).createTable(eq("orders-new"), anyList(), anyList(), any(), any(), anyList(), anyList(),
                eq("us-east-1"));
        verify(dynamoDb).applyReplicaUpdates("orders-new", List.of("us-west-2", "eu-west-1", "ap-south-1"),
                List.of(), "us-east-1");
    }

    /**
     * The stream rule weighs the table the update starts from, so an update that adds the first replica
     * together with the stream that replica needs, which is what CDK's {@code TableV2} emits, passes.
     */
    @Test
    void globalTableFirstReplicaWithItsStreamIsAllowed() throws Exception {
        stubGlobalTable();

        provisioner.provision(keptGlobalTable(),
                props(globalTable(replica("us-east-1"), replica("us-west-2"))),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"Replicas\":[" + replica("us-east-1") + "]}"));

        verify(dynamoDb).enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1");
        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of("us-west-2"), List.of(), "us-east-1");
    }

    @Test
    void globalTableStreamChangeWithSeveralReplicasIsRefused() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(keptGlobalTable(),
                props("{\"TableName\":\"orders\",\"StreamSpecification\":{\"StreamViewType\":\"KEYS_ONLY\"},"
                        + "\"Replicas\":[" + replica("us-east-1") + "," + replica("us-west-2") + "]}"),
                updateCtx(TABLE_NAME, globalTable(replica("us-east-1"), replica("us-west-2")))));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("AWS::DynamoDB::GlobalTable can change StreamSpecification only while it has one replica",
                e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void streamedTablePublishesStreamArn() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"StreamSpecification\":"
                + "{\"StreamViewType\":\"NEW_AND_OLD_IMAGES\"}}"), ctx());

        assertEquals(Set.of("Arn", "StreamArn"), r.getAttributes().keySet());
        assertEquals(STREAM_ARN, r.getAttributes().get("StreamArn"));
    }

    @Test
    void tableDeleteTreatsResourceNotFoundAsAlreadyGone() {
        doThrow(new AwsException("ResourceNotFoundException", "Requested resource not found", 400))
                .when(dynamoDb).deleteTable("missing", "us-east-1");

        provisioner.delete("AWS::DynamoDB::Table", "missing", "us-east-1");

        verify(dynamoDb).deleteTable("missing", "us-east-1");
    }

    @Test
    void tableDeletePropagatesAnyOtherError() {
        doThrow(new AwsException("InternalServerError", "boom", 500))
                .when(dynamoDb).deleteTable(TABLE_NAME, "us-east-1");

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::DynamoDB::Table", TABLE_NAME, "us-east-1"));

        assertEquals("InternalServerError", e.getErrorCode());
    }

    @Test
    void globalTableDeleteRemovesTheTable() {
        provisioner.delete("AWS::DynamoDB::GlobalTable", TABLE_NAME, "us-east-1");

        verify(dynamoDb).deleteTable(TABLE_NAME, "us-east-1");
    }

    @Test
    void replicaDeleteWithCreateTimeAttributesRemovesTheReplicaRegion() {
        StackResource r = resource("Custom::DynamoDBReplica", "Replica");
        r.setPhysicalId("orders-us-west-2");
        r.getAttributes().put("TableName", TABLE_NAME);
        r.getAttributes().put("__FlociDynamoDbReplicaRegion", "us-west-2");
        r.getAttributes().put("__FlociDynamoDbReplicaSkipDeletion", "false");

        provisioner.delete(r, "us-east-1");

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("us-west-2"), "us-east-1");
    }

    @Test
    void replicaDeleteWithoutAttributesFallsBackToTheCdkPhysicalId() {
        StackResource r = resource("Custom::DynamoDBReplica", "Replica");
        r.setPhysicalId("orders-us-west-2");
        r.getAttributes().put("TableName", TABLE_NAME);

        provisioner.delete(r, "us-east-1");

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("us-west-2"), "us-east-1");
    }

    /** Only a table that is already gone is "already deleted"; any other failure must reach the stack as DELETE_FAILED. */
    @Test
    void replicaDeletePropagatesAnythingButANotFoundTable() {
        StackResource r = resource("Custom::DynamoDBReplica", "Replica");
        r.setPhysicalId("orders-us-west-2");
        r.getAttributes().put("TableName", TABLE_NAME);
        r.getAttributes().put("__FlociDynamoDbReplicaRegion", "us-west-2");
        doThrow(new AwsException("ValidationException", "Replica RegionName must not be empty", 400))
                .when(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("us-west-2"), "us-east-1");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.delete(r, "us-east-1"));
        assertEquals("ValidationException", e.getErrorCode());

        doThrow(new AwsException("ResourceNotFoundException", "Requested resource not found", 400))
                .when(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("us-west-2"), "us-east-1");

        provisioner.delete(r, "us-east-1");
    }

    @Test
    void replicaDeleteByIdAloneLeavesTheReplicaInPlace() {
        provisioner.delete("Custom::DynamoDBReplica", "orders-us-west-2", "us-east-1");

        verifyNoInteractions(dynamoDb);
    }

    @Test
    void tableDeleteThroughTheResourceOverloadUsesTheIdPath() {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.delete(r, "us-east-1");

        verify(dynamoDb).deleteTable(TABLE_NAME, "us-east-1");
        verify(dynamoDb, never()).applyReplicaUpdates(anyString(), anyList(), anyList(), anyString());
    }

    @Test
    void unsupportedTypeIsRejectedOnProvisionAndDelete() throws Exception {
        StackResource r = resource("AWS::SQS::Queue", "Queue");
        JsonNode props = props("{}");
        ProvisionContext ctx = ctx();

        assertThrows(IllegalStateException.class, () -> provisioner.provision(r, props, ctx));
        assertThrows(IllegalStateException.class, () -> provisioner.delete("AWS::SQS::Queue", "q", "us-east-1"));
        verifyNoInteractions(dynamoDb);
    }

    /**
     * A table without an explicit TableName keeps the name generated on create: regenerating one
     * on every UpdateStack created a second table and re-pointed Ref at it.
     */
    @Test
    void updateWithoutExplicitNameReusesTheGeneratedName() throws Exception {
        String priorName = "my-stack-Orders-0123456789ab";
        TableDefinition existing = table(false);
        existing.setTableName(priorName);
        when(onDemandCreate(dynamoDb, priorName, "us-east-1"))
                .thenThrow(new AwsException("ResourceInUseException", "Table already exists", 400));
        when(dynamoDb.describeTable(priorName, "us-east-1")).thenReturn(existing);
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(priorName);

        provisioner.provision(r, props("{\"BillingMode\":\"PAY_PER_REQUEST\"}"), updateCtx(priorName));

        assertEquals(priorName, r.getPhysicalId());
        onDemandCreate(verify(dynamoDb), priorName, "us-east-1");
        verify(dynamoDb, atLeastOnce()).describeTable(priorName, "us-east-1");
    }

    @Test
    void tagsAreAppliedAndStaleOnesRemoved() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("old", "1", "env", "dev"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}]}"),
                ctx());

        verify(dynamoDb).untagResource(TABLE_ARN, List.of("old"), "us-east-1");
        verify(dynamoDb).tagResource(TABLE_ARN, Map.of("env", "prod"), "us-east-1");
    }

    private TableDefinition withTimeToLive(TableDefinition table, String attributeName) {
        table.setTtlEnabled(true);
        table.setTtlAttributeName(attributeName);
        return table;
    }

    /** The update path: the table already exists and reports {@code current}. */
    private void existingTable(TableDefinition current) {
        when(onDemandCreate(dynamoDb))
                .thenThrow(new AwsException("ResourceInUseException", "Table already exists", 400));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(current);
    }

    @Test
    void createWithTimeToLiveEnablesItOnce() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":"
                + "{\"AttributeName\":\"expiresAt\",\"Enabled\":true}}"), ctx());

        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", true, "us-east-1");
    }

    @Test
    void enabledGivenAsAStringIsResolvedThroughTheEngine() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        ProvisionContext ctx = ctx();
        when(ctx.engine().resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            if (node != null && node.has("Ref")) {
                return "true";
            }
            return node == null ? null : node.asString();
        });
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":"
                + "{\"AttributeName\":\"expiresAt\",\"Enabled\":{\"Ref\":\"TtlOn\"}}}"), ctx);

        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", true, "us-east-1");
    }

    @Test
    void updateWithTheSameTimeToLiveMakesNoTimeToLiveCall() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":"
                + "{\"AttributeName\":\"expiresAt\",\"Enabled\":true}}"), updateCtx(TABLE_NAME));

        verify(dynamoDb, never()).updateTimeToLive(anyString(), any(), anyBoolean(), anyString());
    }

    @Test
    void updateWithEnabledFalseDisablesTheCurrentAttribute() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":{\"Enabled\":false}}"),
                updateCtx(TABLE_NAME));

        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", false, "us-east-1");
    }

    @Test
    void updateThatRemovesTheTimeToLiveBlockDisablesIt() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\"}"), updateCtx(TABLE_NAME, TTL_PROPS));

        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", false, "us-east-1");
    }

    /** As measured on AWS: TTL enabled outside a stack that never declared it survives a tag-only update. */
    @Test
    void updateOfAStackThatNeverDeclaredTimeToLiveLeavesItAlone() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}]}"),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"));

        verify(dynamoDb, never()).updateTimeToLive(anyString(), any(), anyBoolean(), anyString());
    }

    private static final String POLICY_PROPS = "{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\","
            + "\"ResourcePolicy\":{\"PolicyDocument\":{\"Version\":\"2012-10-17\"}}}";

    private static final String DOCUMENT = "{\"Version\":\"2012-10-17\"}";

    @Test
    void createWithAResourcePolicyAttachesItsDocument() throws Exception {
        when(onDemandCreate(dynamoDb)).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props(POLICY_PROPS), ctx());

        verify(dynamoDb).putResourcePolicy(TABLE_NAME, "{\"Version\":\"2012-10-17\"}", "us-east-1");
    }

    @Test
    void updateThatRemovesTheResourcePolicyBlockDetachesIt() throws Exception {
        existingTable(table(false));
        when(dynamoDb.resourcePolicyOf(TABLE_NAME, "us-east-1")).thenReturn(Optional.of("{}"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"),
                updateCtx(TABLE_NAME, POLICY_PROPS));

        verify(dynamoDb).deleteResourcePolicy(TABLE_NAME, null, "us-east-1");
    }

    @Test
    void updateOfAStackThatNeverDeclaredAResourcePolicyLeavesItAlone() throws Exception {
        existingTable(table(false));
        when(dynamoDb.resourcePolicyOf(TABLE_NAME, "us-east-1")).thenReturn(Optional.of("{}"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}]}"),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"));

        verify(dynamoDb, never()).putResourcePolicy(anyString(), anyString(), anyString());
        verify(dynamoDb, never()).deleteResourcePolicy(anyString(), any(), anyString());
    }

    @Test
    void updateThatLeavesTheResourcePolicyBlockAsItWasDoesNotWriteIt() throws Exception {
        existingTable(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR, DOCUMENT);

        provisioner.provision(r, props(POLICY_PROPS), updateCtx(TABLE_NAME, POLICY_PROPS));

        verify(dynamoDb, never()).putResourcePolicy(anyString(), anyString(), anyString());
        verify(dynamoDb, never()).deleteResourcePolicy(anyString(), any(), anyString());
    }

    /** A document whose template text is unchanged still changes when a reference in it resolves to a new value. */
    @Test
    void updateWhoseUnchangedBlockResolvesToANewDocumentWritesIt() throws Exception {
        existingTable(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR, "{\"Version\":\"old-role\"}");

        provisioner.provision(r, props(POLICY_PROPS), updateCtx(TABLE_NAME, POLICY_PROPS));

        verify(dynamoDb).putResourcePolicy(TABLE_NAME, DOCUMENT, "us-east-1");
        assertEquals(DOCUMENT, r.getAttributes().get(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR));
    }

    @Test
    void aResourcePolicyWithAnUnresolvedReferenceFailsBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"ResourcePolicy\":{\"PolicyDocument\":{\"Version\":\"2012-10-17\"}}}");
        ProvisionContext ctx = ctx();
        when(ctx.engine().resolveJsonAttributeStrict(any())).thenThrow(
                new AwsException("ValidationError", "Policy document contains unresolved CloudFormation intrinsics", 400));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("ValidationError", e.getErrorCode());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void aResourcePolicyWithoutADocumentFailsModelValidationBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"ResourcePolicy\":{}}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Model validation failed (#/ResourcePolicy: required key [PolicyDocument] not found)",
                e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void timeToLiveWithoutEnabledFailsModelValidationBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":{\"AttributeName\":\"exp\"}}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Model validation failed (#/TimeToLiveSpecification: required key [Enabled] not found)",
                e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void timeToLiveWithANonBooleanEnabledFailsModelValidationBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":"
                + "{\"AttributeName\":\"exp\",\"Enabled\":\"tru\"}}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Model validation failed (#/TimeToLiveSpecification/Enabled: expected type: Boolean,"
                + " found: String)", e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void aBooleanTimeToLiveFailsTemplateValidationBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":false}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("Property [TimeToLiveSpecification] expected type: JSONObject, found: String", e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void aListTimeToLiveFailsTemplateValidationBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":[]}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("Property [TimeToLiveSpecification] expected type: JSONObject, found: JSONArray",
                e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void anUpdateWithANonObjectTimeToLiveLeavesTheDeclaredOneEnabled() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":\"off\"}");
        ProvisionContext ctx = updateCtx(TABLE_NAME, TTL_PROPS);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        verify(dynamoDb, never()).updateTimeToLive(anyString(), any(), anyBoolean(), anyString());
    }

    /** CloudFormation renames a TTL attribute by disabling it in one update and enabling the new one in a later one. */
    @Test
    void updateThatRenamesAnEnabledTimeToLiveAttributeFailsBeforeChangingAnything() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        // Left by an earlier successful update; it must not make the engine skip its own restore.
        r.getAttributes().put(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR, "{}");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}],"
                + "\"TimeToLiveSpecification\":{\"AttributeName\":\"deleteAfter\",\"Enabled\":true}}");
        ProvisionContext ctx = updateCtx(TABLE_NAME);

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Invalid request provided: Cannot change time-to-live attribute name. To update this property,"
                + " you must first disable TTL then enable TTL with the new attribute name.", e.getMessage());
        assertEquals(400, e.getHttpStatus());
        verify(dynamoDb, never()).updateTimeToLive(anyString(), any(), anyBoolean(), anyString());
        verify(dynamoDb, never()).tagResource(anyString(), any(), anyString());
        assertFalse(provisioner.retainsFailedUpdateState(r));
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());
    }

    /**
     * The table's own update fails after it changed the tags and the stream. The engine must keep
     * this attempt, snapshot included, and hand it to rollbackUpdate rather than put the previous
     * resource back and report a rollback that never happened.
     */
    @Test
    void inPlaceUpdateThatFailsAfterItsSnapshotIsRetainedAndRolledBack() throws Exception {
        existingTable(table(true));
        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("env", "dev"));
        when(dynamoDb.disableStream(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        doThrow(new AwsException("InternalServerError", "boom", 500))
                .when(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", true, "us-east-1");
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put("Arn", TABLE_ARN);
        r.getAttributes().put("StreamArn", STREAM_ARN);
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}],"
                + "\"TimeToLiveSpecification\":{\"AttributeName\":\"expiresAt\",\"Enabled\":true}}");
        ProvisionContext ctx = updateCtx(TABLE_NAME);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertTrue(provisioner.retainsFailedUpdateState(r));
        assertEquals(TABLE_NAME, r.getPhysicalId());
        assertEquals(TABLE_ARN, r.getAttributes().get("Arn"));
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());

        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("env", "prod"));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        when(dynamoDb.restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));

        assertTrue(provisioner.rollbackUpdate(r));
        verify(dynamoDb).tagResource(TABLE_ARN, Map.of("env", "dev"), "us-east-1");
        verify(dynamoDb).restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1");
        verify(dynamoDb, never()).updateTimeToLive(TABLE_NAME, "expiresAt", false, "us-east-1");
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    private void createdTableWhoseTimeToLiveCallFails() {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        doThrow(new AwsException("LimitExceededException", "boom", 400))
                .when(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", true, "us-east-1");
    }

    @Test
    void createThatFailsAfterCreatingTheTableDeletesIt() throws Exception {
        createdTableWhoseTimeToLiveCallFails();
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props(TTL_PROPS);
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("LimitExceededException", e.getErrorCode());
        verify(dynamoDb).deleteTable(TABLE_NAME, "us-east-1");
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void replacingUpdateThatFailsDeletesTheNewTableAndLeavesTheOldOne() throws Exception {
        createdTableWhoseTimeToLiveCallFails();
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId("orders-v1");
        JsonNode props = props(TTL_PROPS);
        ProvisionContext ctx = updateCtx("orders-v1");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        verify(dynamoDb).deleteTable(TABLE_NAME, "us-east-1");
        verify(dynamoDb, never()).deleteTable("orders-v1", "us-east-1");
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    /** A table this attempt did not create, the update target or one adopted on create, is never deleted. */
    @Test
    void failureOnATableThisAttemptDidNotCreateDeletesNothing() throws Exception {
        existingTable(table(false));
        doThrow(new AwsException("LimitExceededException", "boom", 400))
                .when(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", true, "us-east-1");
        JsonNode props = props(TTL_PROPS);

        for (ProvisionContext ctx : List.of(updateCtx(TABLE_NAME), ctx())) {
            StackResource r = resource("AWS::DynamoDB::Table", "Orders");
            r.setPhysicalId(ctx.priorPhysicalId());

            assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

            assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
        }
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());
    }

    /** A cleanup that fails leaves the table to the engine's create rollback, which retries the delete. */
    @Test
    void createWhoseCleanupFailsLeavesTheTableOwnedForTheStackRollback() throws Exception {
        createdTableWhoseTimeToLiveCallFails();
        doThrow(new AwsException("InternalServerError", "delete failed", 500))
                .when(dynamoDb).deleteTable(TABLE_NAME, "us-east-1");
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props(TTL_PROPS);
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("LimitExceededException", e.getErrorCode());
        assertEquals(TABLE_NAME, r.getPhysicalId());
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    /**
     * The engine puts the previous resource back after a failed update and never learns the new
     * table, so a cleanup that fails there is reported as a rollback failure naming it.
     */
    @Test
    void replacingUpdateWhoseCleanupFailsReportsTheTableAsARollbackFailure() throws Exception {
        createdTableWhoseTimeToLiveCallFails();
        doThrow(new AwsException("InternalServerError", "delete failed", 500))
                .when(dynamoDb).deleteTable(TABLE_NAME, "us-east-1");
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId("orders-v1");
        JsonNode props = props(TTL_PROPS);
        ProvisionContext ctx = updateCtx("orders-v1");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("LimitExceededException", e.getErrorCode());
        assertEquals(1, e.getSuppressed().length);
        String reason = r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR);
        assertTrue(reason != null && reason.contains(TABLE_NAME) && reason.contains("delete failed"), reason);
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    /**
     * The update target was deleted outside the stack, so this attempt created it again. That table
     * is this attempt's to delete, and there is no prior state to snapshot for a rollback.
     */
    @Test
    void updateThatRecreatesAMissingTableAndFailsDeletesItAndKeepsNoSnapshot() throws Exception {
        createdTableWhoseTimeToLiveCallFails();
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        JsonNode props = props(TTL_PROPS);
        ProvisionContext ctx = updateCtx(TABLE_NAME);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        verify(dynamoDb).deleteTable(TABLE_NAME, "us-east-1");
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    @Test
    void successfulCreateLeavesNoOwnershipMarker() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props(TTL_PROPS), ctx());

        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());
    }

    @Test
    void enabledTimeToLiveWithoutAnAttributeNameFailsBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":{\"Enabled\":true}}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Invalid request provided: AttributeName property of TimeToLiveSpecification is required"
                + " when TTL status is enabled or when enabling TTL.", e.getMessage());
        assertEquals(400, e.getHttpStatus());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void rollbackUpdateRestoresTagsStreamAndTimeToLive() throws Exception {
        existingTable(table(true));
        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("env", "dev"));
        when(dynamoDb.disableStream(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put("StreamArn", STREAM_ARN);
        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}],"
                + "\"TimeToLiveSpecification\":{\"AttributeName\":\"expiresAt\",\"Enabled\":true}}"),
                updateCtx(TABLE_NAME));
        // The table as the update left it: retagged, streamless and expiring.
        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("env", "prod"));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(withTimeToLive(table(false), "expiresAt"));
        when(dynamoDb.restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));

        boolean rolledBack = provisioner.rollbackUpdate(r);

        assertTrue(rolledBack);
        verify(dynamoDb).tagResource(TABLE_ARN, Map.of("env", "dev"), "us-east-1");
        verify(dynamoDb).restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1");
        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", false, "us-east-1");
        assertEquals(STREAM_ARN, r.getAttributes().get("StreamArn"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void rollbackUpdateThatFailsKeepsTheSnapshotForTheNextAttempt() throws Exception {
        existingTable(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}]}"),
                updateCtx(TABLE_NAME));
        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("env", "prod"));
        doThrow(new AwsException("InternalServerError", "boom", 500))
                .when(dynamoDb).untagResource(TABLE_ARN, List.of("env"), "us-east-1");

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(r.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR));
    }

    /**
     * A snapshot describes the update in flight. One left by an earlier update is dropped, so a
     * replacing update, which takes none, cannot roll the new table back to the old one's state.
     */
    @Test
    void replacingUpdateDropsAStaleSnapshotAndReportsNoRollback() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId("orders-v1");
        r.getAttributes().put(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR, "{}");

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\"}"), updateCtx("orders-v1"));

        assertFalse(r.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR));
        assertFalse(provisioner.rollbackUpdate(r));
    }

    @Test
    void globalTableSingleReplicaRollbackRestoresOriginalStreamAndSkipsReplicaUpdates() throws Exception {
        TableDefinition prior = keyedTable(true);
        existingTable(prior);
        TableDefinition updatedStream = keyedTable(true);
        updatedStream.setStreamArn(TABLE_ARN + "/stream/2026-02-01T00:00:00.000");
        updatedStream.setStreamViewType("KEYS_ONLY");
        when(dynamoDb.enableStream(TABLE_NAME, "KEYS_ONLY", "us-east-1")).thenReturn(updatedStream);
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put("StreamArn", STREAM_ARN);

        provisioner.provision(r, props("""
                {
                  "TableName": "orders",
                  "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                  "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                  "BillingMode": "PAY_PER_REQUEST",
                  "StreamSpecification": {"StreamViewType": "KEYS_ONLY"},
                  "Replicas": [{"Region": "us-east-1"}]
                }
                """), updateCtx(TABLE_NAME));

        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(updatedStream);
        when(dynamoDb.restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(prior);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(dynamoDb).restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1");
        verify(dynamoDb, never()).applyReplicaUpdates(anyString(), anyList(), anyList(), anyString());
        assertEquals(STREAM_ARN, r.getAttributes().get("StreamArn"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void globalTableUpdateThatFailsDuringReplicaUpdateIsRetainedAndRolledBack() throws Exception {
        TableDefinition prior = keyedTable(true);
        existingTable(prior);
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(prior);
        doThrow(new AwsException("InternalServerError", "replica add failed", 500))
                .when(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of("us-west-2"), List.of(), "us-east-1");
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        r.setPhysicalId(TABLE_NAME);
        JsonNode props = props("""
                {
                  "TableName": "orders",
                  "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                  "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                  "BillingMode": "PAY_PER_REQUEST",
                  "StreamSpecification": {"StreamViewType": "NEW_AND_OLD_IMAGES"},
                  "TimeToLiveSpecification": {"AttributeName": "expiresAt", "Enabled": true},
                  "Replicas": [{"Region": "us-east-1"}, {"Region": "us-west-2"}]
                }
                """);
        ProvisionContext ctx = updateCtx(TABLE_NAME);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertTrue(provisioner.retainsFailedUpdateState(r));
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());

        TableDefinition afterFailure = withTimeToLive(table(true), "expiresAt");
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(afterFailure);
        when(dynamoDb.restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1"))
                .thenReturn(afterFailure);

        assertTrue(provisioner.rollbackUpdate(r));
        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", false, "us-east-1");
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    @Test
    void provisionedGlobalTableWithGsiDoesNotSnapshotOrRestoreCapacity() throws Exception {
        TableDefinition prior = keyedTable(false);
        prior.setAttributeDefinitions(List.of(
                new AttributeDefinition("pk", "S"),
                new AttributeDefinition("status", "S")));
        prior.setBillingMode("PROVISIONED");
        prior.setProvisionedThroughput(new ProvisionedThroughput(5L, 5L));
        prior.setDeletionProtectionEnabled(true);
        prior.setGlobalSecondaryIndexes(List.of(new GlobalSecondaryIndex("by-status",
                List.of(new KeySchemaElement("status", "HASH")), null, "ALL", List.of())));
        when(dynamoDb.createTable(anyString(), anyList(), anyList(), any(), any(), anyList(), anyList(), anyString()))
                .thenThrow(new AwsException("ResourceInUseException", "Table already exists", 400));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(prior);
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("""
                {
                  "TableName": "orders",
                  "BillingMode": "PROVISIONED",
                  "AttributeDefinitions": [
                    {"AttributeName": "pk", "AttributeType": "S"},
                    {"AttributeName": "status", "AttributeType": "S"}
                  ],
                  "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                  "WriteProvisionedThroughputSettings": {
                    "WriteCapacityAutoScalingSettings": {
                      "MinCapacity": 5,
                      "MaxCapacity": 100,
                      "TargetTrackingScalingPolicyConfiguration": {"TargetValue": 70.0}
                    }
                  },
                  "GlobalSecondaryIndexes": [
                    {
                      "IndexName": "by-status",
                      "KeySchema": [{"AttributeName": "status", "KeyType": "HASH"}],
                      "Projection": {"ProjectionType": "ALL"},
                      "WriteProvisionedThroughputSettings": {
                        "WriteCapacityAutoScalingSettings": {
                          "MinCapacity": 5,
                          "MaxCapacity": 100,
                          "TargetTrackingScalingPolicyConfiguration": {"TargetValue": 70.0}
                        }
                      }
                    }
                  ],
                  "Replicas": [
                    {
                      "Region": "us-east-1",
                      "ReadProvisionedThroughputSettings": {"ReadCapacityUnits": 5},
                      "GlobalSecondaryIndexes": [
                        {
                          "IndexName": "by-status",
                          "ReadProvisionedThroughputSettings": {"ReadCapacityUnits": 5}
                        }
                      ]
                    }
                  ]
                }
                """), updateCtx(TABLE_NAME));

        TableDefinition afterUpdate = keyedTable(false);
        afterUpdate.setAttributeDefinitions(prior.getAttributeDefinitions());
        afterUpdate.setBillingMode("PROVISIONED");
        afterUpdate.setProvisionedThroughput(new ProvisionedThroughput(10L, 10L));
        afterUpdate.setDeletionProtectionEnabled(false);
        afterUpdate.setGlobalSecondaryIndexes(prior.getGlobalSecondaryIndexes());
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(afterUpdate);

        assertTrue(provisioner.rollbackUpdate(r));
        verify(dynamoDb, never()).updateTable(anyString(), any(), any(), any());
        assertFalse(r.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR));
    }
}
