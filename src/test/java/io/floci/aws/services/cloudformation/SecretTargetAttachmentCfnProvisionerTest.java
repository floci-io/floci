package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbCluster;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SecretTargetAttachmentCfnProvisionerTest {

    private static final String REGION = "eu-west-1";
    private static final String SECRET_ID = "database-secret";
    private static final String SECRET_ARN =
            "arn:aws:secretsmanager:eu-west-1:000000000000:secret:database-secret-a1b2c3";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private SecretsManagerService secretsManagerService;
    private RdsService rdsService;
    private DocDbService docDbService;
    private CfnResourceDispatcher provisioner;

    @BeforeEach
    void setUp() {
        secretsManagerService = mock(SecretsManagerService.class);
        rdsService = mock(RdsService.class);
        docDbService = mock(DocDbService.class);
        when(secretsManagerService.claimTargetAttachment(any(), any(), any())).thenReturn(true);
        when(secretsManagerService.canManageTargetAttachment(any(), any(), any())).thenReturn(true);
        // Where clients connect, which is the endpoint's own port unless it advertises the requested Port.
        when(rdsService.connectablePort(any(DbInstance.class)))
                .thenAnswer(invocation -> invocation.<DbInstance>getArgument(0).getEndpoint().port());
        when(rdsService.connectablePort(any(DbCluster.class)))
                .thenAnswer(invocation -> invocation.<DbCluster>getArgument(0).getEndpoint().port());
        provisioner = CfnProvisionerFixture.builder()
                .secretsManager(secretsManagerService)
                .objectMapper(mapper)
                .rds(rdsService)
                .docDb(docDbService)
                .build();
    }

    @Test
    void dbInstanceAttachmentAddsAndThenRemovesOnlyConnectionFields() throws Exception {
        stubSecretValues(
                "{\"username\":\"admin\",\"password\":\"secret\",\"custom\":\"keep\","
                        + "\"dbClusterIdentifier\":\"old-cluster\"}",
                "{\"username\":\"admin\",\"password\":\"secret\",\"custom\":\"keep\","
                        + "\"engine\":\"postgres\",\"host\":\"db.local\",\"port\":5432,"
                        + "\"dbname\":\"app\",\"dbInstanceIdentifier\":\"database\"}");
        when(rdsService.getDbInstance("database", REGION)).thenReturn(dbInstance());

        StackResource resource = provision(instanceProperties());
        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals(SECRET_ARN, resource.getPhysicalId());
        assertFalse(resource.getAttributes().containsKey("Arn"));
        assertEquals(SECRET_ARN, resource.getAttributes().get("Id"));
        assertEquals("stack/Attachment",
                resource.getAttributes().get("__FlociSecretTargetOwner"));

        provisioner.delete(resource, REGION);

        ArgumentCaptor<String> values = ArgumentCaptor.forClass(String.class);
        verify(secretsManagerService, Mockito.times(2)).putSecretValue(
                eq(SECRET_ARN), values.capture(), isNull(), isNull(), eq(REGION), isNull());

        JsonNode attached = mapper.readTree(values.getAllValues().get(0));
        assertEquals("admin", attached.path("username").asString());
        assertEquals("secret", attached.path("password").asString());
        assertEquals("keep", attached.path("custom").asString());
        assertEquals("postgres", attached.path("engine").asString());
        assertEquals("db.local", attached.path("host").asString());
        assertEquals(5432, attached.path("port").asInt());
        assertEquals("app", attached.path("dbname").asString());
        assertEquals("database", attached.path("dbInstanceIdentifier").asString());
        assertFalse(attached.has("dbClusterIdentifier"));

        JsonNode detached = mapper.readTree(values.getAllValues().get(1));
        assertEquals("admin", detached.path("username").asString());
        assertEquals("secret", detached.path("password").asString());
        assertEquals("keep", detached.path("custom").asString());
        assertFalse(detached.has("engine"));
        assertFalse(detached.has("host"));
        assertFalse(detached.has("port"));
        assertFalse(detached.has("dbname"));
        assertFalse(detached.has("dbInstanceIdentifier"));
        verify(secretsManagerService).releaseTargetAttachment(
                SECRET_ARN, "stack/Attachment", REGION);
    }

    @Test
    void anAttachedSecretCarriesThePortClientsConnectToRatherThanTheAdvertisedOne() throws Exception {
        stubSecretValues("{\"username\":\"admin\",\"password\":\"secret\"}");
        DbInstance instance = dbInstance();
        DbCluster cluster = new DbCluster();
        cluster.setDbClusterIdentifier("cluster");
        cluster.setEngine(DatabaseEngine.MYSQL);
        cluster.setEndpoint(new DbEndpoint("cluster.local", 3306));
        when(rdsService.getDbInstance("database", REGION)).thenReturn(instance);
        when(rdsService.getDbCluster("cluster", REGION)).thenReturn(cluster);
        // The endpoints advertise the requested 5432 and 3306; the proxies listen on 7001 and 7002.
        when(rdsService.connectablePort(instance)).thenReturn(7001);
        when(rdsService.connectablePort(cluster)).thenReturn(7002);

        provision(instanceProperties());
        provision(properties("AWS::RDS::DBCluster", "cluster"));

        ArgumentCaptor<String> values = ArgumentCaptor.forClass(String.class);
        verify(secretsManagerService, Mockito.times(2)).putSecretValue(
                eq(SECRET_ARN), values.capture(), isNull(), isNull(), eq(REGION), isNull());
        assertEquals(7001, mapper.readTree(values.getAllValues().get(0)).path("port").asInt());
        assertEquals(7002, mapper.readTree(values.getAllValues().get(1)).path("port").asInt());
    }

    @Test
    void dbClusterAttachmentUsesClusterConnectionFields() throws Exception {
        stubSecretValues("{\"username\":\"admin\",\"password\":\"secret\"}");
        DbCluster cluster = new DbCluster();
        cluster.setDbClusterIdentifier("cluster");
        cluster.setEngine(DatabaseEngine.MYSQL);
        cluster.setEndpoint(new DbEndpoint("cluster.local", 3306));
        cluster.setDatabaseName("orders");
        when(rdsService.getDbCluster("cluster", REGION)).thenReturn(cluster);

        StackResource resource = provision(properties("AWS::RDS::DBCluster", "cluster"));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        ArgumentCaptor<String> value = ArgumentCaptor.forClass(String.class);
        verify(secretsManagerService).putSecretValue(
                eq(SECRET_ARN), value.capture(), isNull(), isNull(), eq(REGION), isNull());
        JsonNode attached = mapper.readTree(value.getValue());
        assertEquals("mysql", attached.path("engine").asString());
        assertEquals("cluster.local", attached.path("host").asString());
        assertEquals(3306, attached.path("port").asInt());
        assertEquals("orders", attached.path("dbname").asString());
        assertEquals("cluster", attached.path("dbClusterIdentifier").asString());
        assertFalse(attached.has("dbInstanceIdentifier"));
    }

    @Test
    void docDbInstanceAttachmentUsesMongoConnectionFields() throws Exception {
        stubSecretValues("{\"username\":\"admin\",\"password\":\"secret\",\"ssl\":true}");
        DocDbInstance instance = new DocDbInstance();
        instance.setDbInstanceIdentifier("document-instance");
        instance.setEndpoint("document.local");
        instance.setPort(27017);
        when(docDbService.getDbInstance("document-instance", REGION)).thenReturn(instance);

        StackResource resource = provision(
                properties("AWS::DocDB::DBInstance", "document-instance"));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        ArgumentCaptor<String> value = ArgumentCaptor.forClass(String.class);
        verify(secretsManagerService).putSecretValue(
                eq(SECRET_ARN), value.capture(), isNull(), isNull(), eq(REGION), isNull());
        JsonNode attached = mapper.readTree(value.getValue());
        assertEquals("mongo", attached.path("engine").asString());
        assertEquals("document.local", attached.path("host").asString());
        assertEquals(27017, attached.path("port").asInt());
        assertEquals("document-instance", attached.path("dbInstanceIdentifier").asString());
        assertTrue(attached.path("ssl").asBoolean());
        assertFalse(attached.has("dbClusterIdentifier"));
    }

    @Test
    void docDbClusterAttachmentUsesMongoConnectionFields() throws Exception {
        stubSecretValues("{\"username\":\"admin\",\"password\":\"secret\",\"ssl\":true}");
        DocDbCluster cluster = new DocDbCluster();
        cluster.setDbClusterIdentifier("document-cluster");
        cluster.setEndpoint("document-cluster.local");
        cluster.setPort(27017);
        when(docDbService.getDbCluster("document-cluster", REGION)).thenReturn(cluster);

        StackResource resource = provision(
                properties("AWS::DocDB::DBCluster", "document-cluster"));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        ArgumentCaptor<String> value = ArgumentCaptor.forClass(String.class);
        verify(secretsManagerService).putSecretValue(
                eq(SECRET_ARN), value.capture(), isNull(), isNull(), eq(REGION), isNull());
        JsonNode attached = mapper.readTree(value.getValue());
        assertEquals("mongo", attached.path("engine").asString());
        assertEquals("document-cluster.local", attached.path("host").asString());
        assertEquals(27017, attached.path("port").asInt());
        assertEquals("document-cluster", attached.path("dbClusterIdentifier").asString());
        assertTrue(attached.path("ssl").asBoolean());
        assertFalse(attached.has("dbInstanceIdentifier"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SecretId", "TargetId", "TargetType"})
    void allRequiredPropertiesAreValidated(String missingProperty) {
        ObjectNode properties = instanceProperties();
        properties.remove(missingProperty);

        StackResource resource = provision(properties);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("requires " + missingProperty));
        assertNull(resource.getPhysicalId());
        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void missingSecretFailsInsteadOfUsingTheUnresolvedId() {
        when(rdsService.getDbInstance("database", REGION)).thenReturn(dbInstance());
        when(secretsManagerService.describeSecret(SECRET_ID, REGION))
                .thenThrow(new AwsException("ResourceNotFoundException", "missing", 400));

        StackResource resource = provision(instanceProperties());

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("missing"));
        assertNull(resource.getPhysicalId());
        verify(secretsManagerService).describeSecret(SECRET_ID, REGION);
        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void unchangedAttachmentDoesNotCreateAnotherSecretVersion() {
        stubSecretValues("{\"username\":\"admin\",\"password\":\"secret\","
                + "\"engine\":\"postgres\",\"host\":\"db.local\",\"port\":5432,"
                + "\"dbname\":\"app\",\"dbInstanceIdentifier\":\"database\"}");
        when(rdsService.getDbInstance("database", REGION)).thenReturn(dbInstance());

        StackResource resource = provision(instanceProperties());

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals(SECRET_ARN, resource.getPhysicalId());
        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void changingTargetOnTheSameSecretUpdatesInPlace() throws Exception {
        stubSecretValues("{\"username\":\"admin\",\"password\":\"secret\","
                + "\"engine\":\"postgres\",\"host\":\"db.local\",\"port\":5432,"
                + "\"dbname\":\"app\",\"dbInstanceIdentifier\":\"database\"}");
        DbCluster cluster = new DbCluster();
        cluster.setDbClusterIdentifier("replacement-cluster");
        cluster.setEngine(DatabaseEngine.POSTGRES);
        cluster.setEndpoint(new DbEndpoint("replacement.local", 6432));
        cluster.setDatabaseName("replacement");
        when(rdsService.getDbCluster("replacement-cluster", REGION)).thenReturn(cluster);

        StackResource resource = provision(
                properties("AWS::RDS::DBCluster", "replacement-cluster"),
                SECRET_ARN,
                Map.of(
                        "__FlociSecretTargetManagedKeys",
                        "engine,host,port,dbname,dbInstanceIdentifier",
                        "__FlociSecretTargetOwner",
                        "stack/Attachment"));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals(SECRET_ARN, resource.getPhysicalId());
        ArgumentCaptor<String> value = ArgumentCaptor.forClass(String.class);
        verify(secretsManagerService).putSecretValue(
                eq(SECRET_ARN), value.capture(), isNull(), isNull(), eq(REGION), isNull());
        JsonNode updated = mapper.readTree(value.getValue());
        assertEquals("replacement.local", updated.path("host").asString());
        assertEquals(6432, updated.path("port").asInt());
        assertEquals("replacement", updated.path("dbname").asString());
        assertEquals("replacement-cluster",
                updated.path("dbClusterIdentifier").asString());
        assertFalse(updated.has("dbInstanceIdentifier"));
        verify(secretsManagerService, never()).releaseTargetAttachment(
                any(), any(), any());
    }

    @Test
    void legacyNamePhysicalIdResolvingToTheSameSecretIsNotDetached() {
        stubSecretValues("{\"username\":\"admin\",\"password\":\"secret\","
                + "\"engine\":\"postgres\",\"host\":\"db.local\",\"port\":5432,"
                + "\"dbname\":\"app\",\"dbInstanceIdentifier\":\"database\"}");
        when(rdsService.getDbInstance("database", REGION)).thenReturn(dbInstance());

        StackResource resource = provision(instanceProperties(), SECRET_ID,
                Map.of("__FlociSecretTargetManagedKeys",
                        "engine,host,port,dbname,dbInstanceIdentifier"));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals(SECRET_ARN, resource.getPhysicalId());
        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void failedLegacyUpdateReleasesTheClaimCreatedByThatAttempt() {
        stubSecretValues("not-json");
        when(rdsService.getDbInstance("database", REGION)).thenReturn(dbInstance());

        StackResource resource = provision(
                instanceProperties(),
                SECRET_ARN,
                Map.of("__FlociSecretTargetManagedKeys",
                        "engine,host,port,dbname,dbInstanceIdentifier"));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("must be a JSON object"));
        verify(secretsManagerService).releaseTargetAttachment(
                SECRET_ARN, "stack/Attachment", REGION);
    }

    @Test
    void missingTargetFailsBeforeReadingTheSecret() {
        when(rdsService.getDbInstance("database", REGION))
                .thenThrow(new AwsException("DBInstanceNotFound", "database is missing", 404));

        StackResource resource = provision(instanceProperties());

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("database is missing"));
        verifyNoInteractions(secretsManagerService);
    }

    @Test
    void incompleteTargetFailsBeforeReadingTheSecret() {
        DbInstance instance = dbInstance();
        instance.setEndpoint(null);
        when(rdsService.getDbInstance("database", REGION)).thenReturn(instance);

        StackResource resource = provision(instanceProperties());

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("incomplete connection information"));
        verifyNoInteractions(secretsManagerService);
    }

    @Test
    void replacingTheSecretAttachesTheNewSecretBeforeDetachingTheOldSecret() throws Exception {
        String oldArn = "arn:aws:secretsmanager:eu-west-1:000000000000:secret:old-a1b2c3";
        String newArn = "arn:aws:secretsmanager:eu-west-1:000000000000:secret:new-d4e5f6";
        ObjectNode properties = instanceProperties();
        properties.put("SecretId", "new-secret");
        when(rdsService.getDbInstance("database", REGION)).thenReturn(dbInstance());
        when(secretsManagerService.describeSecret("new-secret", REGION)).thenReturn(secret(newArn));
        when(secretsManagerService.describeSecret(oldArn, REGION)).thenReturn(secret(oldArn));
        when(secretsManagerService.getSecretValue(newArn, null, null, REGION))
                .thenReturn(secretVersion("{\"username\":\"new-user\",\"password\":\"new-password\"}"));
        when(secretsManagerService.getSecretValue(oldArn, null, null, REGION))
                .thenReturn(secretVersion("{\"username\":\"old-user\",\"password\":\"old-password\","
                        + "\"engine\":\"mysql\",\"host\":\"old.local\",\"port\":3306,"
                        + "\"dbInstanceIdentifier\":\"old-database\"}"));

        StackResource resource = provision(properties, oldArn,
                Map.of("__FlociSecretTargetManagedKeys",
                        "engine,host,port,dbInstanceIdentifier"));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals(newArn, resource.getPhysicalId());
        ArgumentCaptor<String> ids = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> values = ArgumentCaptor.forClass(String.class);
        verify(secretsManagerService, times(2)).putSecretValue(
                ids.capture(), values.capture(), isNull(), isNull(), eq(REGION), isNull());
        assertEquals(List.of(newArn, oldArn), ids.getAllValues());

        JsonNode attached = mapper.readTree(values.getAllValues().get(0));
        assertEquals("new-user", attached.path("username").asString());
        assertEquals("postgres", attached.path("engine").asString());
        assertEquals("database", attached.path("dbInstanceIdentifier").asString());

        JsonNode detached = mapper.readTree(values.getAllValues().get(1));
        assertEquals("old-user", detached.path("username").asString());
        assertEquals("old-password", detached.path("password").asString());
        assertFalse(detached.has("engine"));
        assertFalse(detached.has("host"));
        assertFalse(detached.has("port"));
        assertFalse(detached.has("dbInstanceIdentifier"));
    }

    @Test
    void invalidOldSecretIsTreatedAsDetachedDuringReplacement() {
        String oldArn = "arn:aws:secretsmanager:eu-west-1:000000000000:secret:old-a1b2c3";
        String newArn = "arn:aws:secretsmanager:eu-west-1:000000000000:secret:new-d4e5f6";
        ObjectNode properties = instanceProperties();
        properties.put("SecretId", "new-secret");
        when(rdsService.getDbInstance("database", REGION)).thenReturn(dbInstance());
        when(secretsManagerService.describeSecret("new-secret", REGION)).thenReturn(secret(newArn));
        when(secretsManagerService.describeSecret(oldArn, REGION)).thenReturn(secret(oldArn));
        when(secretsManagerService.getSecretValue(newArn, null, null, REGION))
                .thenReturn(secretVersion("{\"username\":\"new-user\",\"password\":\"new-password\"}"));
        when(secretsManagerService.getSecretValue(oldArn, null, null, REGION))
                .thenReturn(secretVersion("not-json"));

        StackResource resource = provision(properties, oldArn,
                Map.of("__FlociSecretTargetManagedKeys", "engine,host,port"));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals(newArn, resource.getPhysicalId());
        verify(secretsManagerService).putSecretValue(
                eq(newArn), any(), isNull(), isNull(), eq(REGION), isNull());
        verify(secretsManagerService, never()).putSecretValue(
                eq(oldArn), any(), any(), any(), any(), any());
    }

    @Test
    void failedPreviousDetachRestoresTheNewSecretAndReleasesItsClaim() throws Exception {
        String oldArn = "arn:aws:secretsmanager:eu-west-1:000000000000:secret:old-a1b2c3";
        String newArn = "arn:aws:secretsmanager:eu-west-1:000000000000:secret:new-d4e5f6";
        String newOriginal = "{\"username\":\"new-user\",\"password\":\"new-password\"}";
        ObjectNode properties = instanceProperties();
        properties.put("SecretId", "new-secret");
        when(rdsService.getDbInstance("database", REGION)).thenReturn(dbInstance());
        when(secretsManagerService.describeSecret("new-secret", REGION)).thenReturn(secret(newArn));
        when(secretsManagerService.describeSecret(oldArn, REGION)).thenReturn(secret(oldArn));
        when(secretsManagerService.getSecretValue(newArn, null, null, REGION))
                .thenReturn(secretVersion(newOriginal));
        when(secretsManagerService.getSecretValue(oldArn, null, null, REGION))
                .thenReturn(secretVersion("{\"username\":\"old-user\",\"password\":\"old-password\","
                        + "\"engine\":\"mysql\",\"host\":\"old.local\",\"port\":3306,"
                        + "\"dbInstanceIdentifier\":\"old-database\"}"));
        AwsException denied = new AwsException("AccessDeniedException", "detach denied", 403);
        when(secretsManagerService.putSecretValue(
                eq(oldArn), any(), isNull(), isNull(), eq(REGION), isNull()))
                .thenThrow(denied);

        StackResource resource = provision(properties, oldArn,
                Map.of(
                        "__FlociSecretTargetManagedKeys",
                        "engine,host,port,dbInstanceIdentifier",
                        "__FlociSecretTargetOwner",
                        "stack/Attachment"));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("detach denied", resource.getStatusReason());
        assertEquals(oldArn, resource.getPhysicalId());
        ArgumentCaptor<String> newValues = ArgumentCaptor.forClass(String.class);
        verify(secretsManagerService, times(2)).putSecretValue(
                eq(newArn), newValues.capture(), isNull(), isNull(), eq(REGION), isNull());
        assertEquals("postgres",
                mapper.readTree(newValues.getAllValues().getFirst()).path("engine").asString());
        assertEquals(mapper.readTree(newOriginal),
                mapper.readTree(newValues.getAllValues().get(1)));
        verify(secretsManagerService).releaseTargetAttachment(
                newArn, "stack/Attachment", REGION);
        verify(secretsManagerService, never()).releaseTargetAttachment(
                oldArn, "stack/Attachment", REGION);
    }

    @Test
    void detachDoesNotCreateAnotherVersionWhenManagedFieldsAreAlreadyAbsent() {
        when(secretsManagerService.getSecretValue(SECRET_ARN, null, null, REGION))
                .thenReturn(secretVersion("{\"username\":\"admin\",\"custom\":\"keep\"}"));

        provisioner.delete(attachmentResource(), REGION);

        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void detachTreatsAnAlreadyDeletedSecretAsComplete() {
        when(secretsManagerService.getSecretValue(SECRET_ARN, null, null, REGION))
                .thenThrow(new AwsException("ResourceNotFoundException", "missing", 400));

        assertDoesNotThrow(() -> provisioner.delete(attachmentResource(), REGION));
        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-json", "\"plain-text\"", "[]"})
    void detachTreatsMalformedOrNonObjectSecretAsAlreadyDetached(String secretString) {
        when(secretsManagerService.getSecretValue(SECRET_ARN, null, null, REGION))
                .thenReturn(secretVersion(secretString));

        assertDoesNotThrow(() -> provisioner.delete(attachmentResource(), REGION));

        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void detachTreatsBinarySecretAsAlreadyDetached() {
        SecretVersion binary = new SecretVersion();
        binary.setSecretBinary("AQID");
        when(secretsManagerService.getSecretValue(SECRET_ARN, null, null, REGION))
                .thenReturn(binary);

        assertDoesNotThrow(() -> provisioner.delete(attachmentResource(), REGION));

        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void detachStillPropagatesSecretReadFailures() {
        AwsException denied = new AwsException("AccessDeniedException", "denied", 403);
        when(secretsManagerService.getSecretValue(SECRET_ARN, null, null, REGION))
                .thenThrow(denied);

        AwsException thrown = assertThrows(
                AwsException.class, () -> provisioner.delete(attachmentResource(), REGION));

        assertSame(denied, thrown);
        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void detachSkipsASecretClaimedByAnotherAttachment() {
        StackResource resource = attachmentResource();
        when(secretsManagerService.canManageTargetAttachment(
                SECRET_ARN, "stack/Attachment", REGION)).thenReturn(false);

        assertDoesNotThrow(() -> provisioner.delete(resource, REGION));

        verify(secretsManagerService, never()).getSecretValue(
                any(), any(), any(), any());
        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
        verify(secretsManagerService, never()).releaseTargetAttachment(
                any(), any(), any());
    }

    @Test
    void physicalIdOnlyDeleteRefusesToGuessWhichSecretFieldsWereManaged() {
        AwsException exception = assertThrows(AwsException.class, () -> provisioner.delete(
                "AWS::SecretsManager::SecretTargetAttachment", SECRET_ARN, REGION));

        assertEquals("ValidationError", exception.getErrorCode());
        assertTrue(exception.getMessage().contains("StackResource metadata"));
        verifyNoInteractions(secretsManagerService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-json", "\"plain-text\"", "[]"})
    void secretValueMustBeAJsonObject(String secretString) {
        stubSecretValues(secretString);
        when(rdsService.getDbInstance("database", REGION)).thenReturn(dbInstance());

        StackResource resource = provision(instanceProperties());

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("must be a JSON object"));
        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void binarySecretStillFailsProvisioning() {
        SecretVersion binary = new SecretVersion();
        binary.setSecretBinary("AQID");
        when(rdsService.getDbInstance("database", REGION)).thenReturn(dbInstance());
        when(secretsManagerService.describeSecret(SECRET_ID, REGION)).thenReturn(secret(SECRET_ARN));
        when(secretsManagerService.getSecretValue(SECRET_ARN, null, null, REGION))
                .thenReturn(binary);

        StackResource resource = provision(instanceProperties());

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("must be a JSON object"));
        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "AWS::Redshift::Cluster",
            "AWS::RedshiftServerless::Namespace",
            "AWS::DocDBElastic::Cluster"
    })
    void targetTypesWithoutBackingServicesFailExplicitly(String targetType) {
        stubSecretValues("{\"username\":\"admin\",\"password\":\"secret\"}");

        StackResource resource = provision(properties(targetType, "database"));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("not supported by Floci"));
        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void aSecondAttachmentToTheSameSecretFailsBeforeReadingOrWritingItsValue() {
        when(rdsService.getDbInstance("database", REGION)).thenReturn(dbInstance());
        when(secretsManagerService.describeSecret(SECRET_ID, REGION)).thenReturn(secret(SECRET_ARN));
        when(secretsManagerService.claimTargetAttachment(
                SECRET_ARN, "stack/Attachment", REGION))
                .thenThrow(new AwsException(
                        "ResourceExistsException",
                        "A target is already attached to secret " + SECRET_ARN + ".",
                        400));

        StackResource resource = provision(instanceProperties());

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("already attached"));
        verify(secretsManagerService, never()).getSecretValue(
                any(), any(), any(), any());
        verify(secretsManagerService, never()).putSecretValue(
                any(), any(), any(), any(), any(), any());
    }

    private StackResource provision(JsonNode properties) {
        return provision(properties, null, Map.of());
    }

    private StackResource provision(JsonNode properties, String existingPhysicalId,
                                    Map<String, String> existingAttributes) {
        return provisioner.provision(
                "Attachment", "AWS::SecretsManager::SecretTargetAttachment", properties,
                engine(), REGION, "000000000000", "stack",
                existingPhysicalId, existingAttributes);
    }

    private ObjectNode instanceProperties() {
        return properties("AWS::RDS::DBInstance", "database");
    }

    private ObjectNode properties(String targetType, String targetId) {
        ObjectNode properties = mapper.createObjectNode();
        properties.put("SecretId", SECRET_ID);
        properties.put("TargetId", targetId);
        properties.put("TargetType", targetType);
        return properties;
    }

    private DbInstance dbInstance() {
        DbInstance instance = new DbInstance();
        instance.setDbInstanceIdentifier("database");
        instance.setEngine(DatabaseEngine.POSTGRES);
        instance.setEndpoint(new DbEndpoint("db.local", 5432));
        instance.setDbName("app");
        return instance;
    }

    private void stubSecretValues(String... values) {
        when(secretsManagerService.describeSecret(SECRET_ID, REGION)).thenReturn(secret(SECRET_ARN));
        SecretVersion[] versions = Arrays.stream(values)
                .map(this::secretVersion)
                .toArray(SecretVersion[]::new);
        when(secretsManagerService.getSecretValue(SECRET_ARN, null, null, REGION))
                .thenReturn(versions[0], Arrays.copyOfRange(versions, 1, versions.length));
    }

    private Secret secret(String arn) {
        Secret secret = new Secret();
        secret.setArn(arn);
        return secret;
    }

    private SecretVersion secretVersion(String value) {
        SecretVersion version = new SecretVersion();
        version.setSecretString(value);
        return version;
    }

    private StackResource attachmentResource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Attachment");
        resource.setResourceType("AWS::SecretsManager::SecretTargetAttachment");
        resource.setPhysicalId(SECRET_ARN);
        resource.setAttributes(new HashMap<>(Map.of(
                "__FlociSecretTargetManagedKeys",
                "engine,host,port,dbname,dbInstanceIdentifier",
                "__FlociSecretTargetOwner",
                "stack/Attachment")));
        return resource;
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine(
                "000000000000", REGION, "stack", "stack/id",
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), mapper,
                (Function<String, String>) name -> null);
    }
}
