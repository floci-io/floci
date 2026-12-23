package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3tables.model.Namespace;
import io.floci.aws.services.s3tables.model.TableBucket;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class S3TablesCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String BUCKET_ARN = "arn:aws:s3tables:us-east-1:000000000000:bucket/analytics";
    private static final String KMS_KEY_ARN =
            "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String NAMESPACE_ID = BUCKET_ARN + "|raw";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final S3TablesService service = mock(S3TablesService.class);
    private final S3TablesCfnProvisioner provisioner = new S3TablesCfnProvisioner(service);

    private static ProvisionContext context(String prior) {
        return new ProvisionContext(engine(), REGION, "000000000000", "MyStack", prior);
    }

    private static ProvisionContext update(String priorProperties) throws Exception {
        return new ProvisionContext(engine(), REGION, "000000000000", "MyStack", BUCKET_ARN, event -> {},
                props(priorProperties));
    }

    private static CloudFormationTemplateEngine engine() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(invocation -> {
            JsonNode node = invocation.getArgument(0);
            return node == null || node.isNull() || node.isMissingNode() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(invocation -> invocation.getArgument(0));
        return engine;
    }

    private static StackResource resource(String type) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Resource");
        resource.setResourceType("AWS::S3Tables::" + type);
        return resource;
    }

    private static JsonNode props(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    private static TableBucket bucket(String name, Object encryption, Map<String, String> tags) {
        return new TableBucket(name, "arn:aws:s3tables:us-east-1:000000000000:bucket/" + name,
                "2026-01-01T00:00:00Z", "000000000000", encryption, null, tags);
    }

    @Test
    void bucketCreateMapsNameEncryptionAndTagsAndExposesTheArn() throws Exception {
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION)))
                .thenReturn(bucket("analytics", null, Map.of()));
        StackResource resource = resource("TableBucket");

        provisioner.provision(resource, props("""
                {"TableBucketName":"analytics",
                 "EncryptionConfiguration":{"SSEAlgorithm":"aws:kms","KMSKeyArn":"%s"},
                 "Tags":[{"Key":"team","Value":"data"}]}
                """.formatted(KMS_KEY_ARN)), context(null));

        verify(service).createTableBucket("analytics",
                Map.of("sseAlgorithm", "aws:kms", "kmsKeyArn", KMS_KEY_ARN), null, Map.of("team", "data"), REGION);
        assertEquals(BUCKET_ARN, resource.getPhysicalId());
        assertEquals(Map.of("TableBucketARN", BUCKET_ARN), resource.getAttributes());
    }

    @Test
    void bucketWithoutAnEncryptionConfigurationPassesNone() throws Exception {
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION)))
                .thenReturn(bucket("analytics", null, Map.of()));

        provisioner.provision(resource("TableBucket"), props("{\"TableBucketName\":\"analytics\"}"), context(null));

        verify(service).createTableBucket("analytics", null, null, Map.of(), REGION);
    }

    @Test
    void bucketWithoutNameFailsBeforeCreatingAnything() throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("TableBucket"), props("{\"Tags\":[]}"), context(null)));

        assertEquals("ValidationError", error.getErrorCode());
        verifyNoInteractions(service);
    }

    @Test
    void bucketUpdateDrivesTagsAndEncryptionToTheTemplateInPlace() throws Exception {
        Map<String, String> current = new LinkedHashMap<>();
        current.put("keep", "1");
        current.put("drop", "2");
        TableBucket existing = bucket("analytics", null, current);
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(existing);
        StackResource resource = resource("TableBucket");

        provisioner.provision(resource, props("""
                {"TableBucketName":"analytics",
                 "EncryptionConfiguration":{"SSEAlgorithm":"aws:kms","KMSKeyArn":"%s"},
                 "Tags":[{"Key":"keep","Value":"1"},{"Key":"new","Value":"3"}]}
                """.formatted(KMS_KEY_ARN)), context(BUCKET_ARN));

        verify(service).untagResource(BUCKET_ARN, List.of("drop"), REGION);
        verify(service).tagResource(BUCKET_ARN, Map.of("keep", "1", "new", "3"), REGION);
        verify(service).putTableBucketEncryption(BUCKET_ARN,
                Map.of("sseAlgorithm", "aws:kms", "kmsKeyArn", KMS_KEY_ARN), REGION);
        verify(service, never()).createTableBucket(anyString(), any(), any(), anyMap(), anyString());
        assertEquals(BUCKET_ARN, resource.getPhysicalId());
    }

    @Test
    void bucketUpdateThatDropsTheEncryptionConfigurationRestoresTheDefault() throws Exception {
        TableBucket existing = bucket("analytics", Map.of("sseAlgorithm", "aws:kms", "kmsKeyArn", KMS_KEY_ARN),
                Map.of());
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(existing);

        provisioner.provision(resource("TableBucket"), props("{\"TableBucketName\":\"analytics\"}"),
                update("""
                        {"TableBucketName":"analytics","EncryptionConfiguration":{"SSEAlgorithm":"aws:kms"}}
                        """));

        verify(service).deleteTableBucketEncryption(BUCKET_ARN, REGION);
    }

    @Test
    void bucketUpdateLeavesSettingsTheStackNeverDeclared() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(bucket("analytics",
                Map.of("sseAlgorithm", "aws:kms", "kmsKeyArn", KMS_KEY_ARN), Map.of("owner", "ops")));

        provisioner.provision(resource("TableBucket"), props("{\"TableBucketName\":\"analytics\"}"),
                update("{\"TableBucketName\":\"analytics\"}"));

        verify(service, never()).deleteTableBucketEncryption(anyString(), anyString());
        verify(service, never()).untagResource(anyString(), anyList(), anyString());
    }

    @Test
    void bucketRollbackRestoresTheTagsAndEncryptionTheUpdateStartedFrom() throws Exception {
        Map<String, String> tags = new LinkedHashMap<>(Map.of("stack", "v1"));
        TableBucket existing = bucket("analytics", null, tags);
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(existing);
        StackResource resource = resource("TableBucket");
        provisioner.provision(resource, props("""
                {"TableBucketName":"analytics","Tags":[{"Key":"stack","Value":"v2"}]}
                """), context(BUCKET_ARN));
        tags.put("stack", "v2");
        existing.setEncryptionConfiguration(Map.of("sseAlgorithm", "AES256"));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(service).deleteTableBucketEncryption(BUCKET_ARN, REGION);
        verify(service).tagResource(BUCKET_ARN, Map.of("stack", "v1"), REGION);
        assertFalse(resource.getAttributes().containsKey(S3TablesCfnProvisioner.SNAPSHOT_ATTR));
    }

    @Test
    void bucketUpdateThatChangesTheNameIsRefusedAsAReplacement() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION)).thenReturn(bucket("analytics", null, Map.of()));

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("TableBucket"), props("{\"TableBucketName\":\"renamed\"}"), context(BUCKET_ARN)));

        assertEquals("ValidationError", error.getErrorCode());
        verify(service, never()).createTableBucket(anyString(), any(), any(), anyMap(), anyString());
    }

    @Test
    void bucketUpdateFailsForABucketThatIsGone() throws Exception {
        when(service.getTableBucket(BUCKET_ARN, REGION))
                .thenThrow(new AwsException("NotFoundException", "The table bucket does not exist.", 404));

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("TableBucket"), props("{\"TableBucketName\":\"analytics\"}"), context(BUCKET_ARN)));

        assertEquals("NotFoundException", error.getErrorCode());
        verify(service, never()).createTableBucket(anyString(), any(), any(), anyMap(), anyString());
    }

    @Test
    void namespaceCreateUsesTheBucketArnAndTheNameAndRefIsTheCompositeId() throws Exception {
        when(service.createNamespace(anyString(), anyList(), eq(REGION))).thenReturn(new Namespace("raw", "now"));
        StackResource resource = resource("Namespace");

        provisioner.provision(resource, props("{\"TableBucketARN\":\"" + BUCKET_ARN + "\",\"Namespace\":\"raw\"}"),
                context(null));

        verify(service).createNamespace(BUCKET_ARN, List.of("raw"), REGION);
        assertEquals(NAMESPACE_ID, resource.getPhysicalId());
        assertEquals(Set.of(), resource.getAttributes().keySet());
    }

    @Test
    void namespaceUpdateOfAnExistingNamespaceCreatesNothing() throws Exception {
        when(service.getNamespace(BUCKET_ARN, "raw", REGION)).thenReturn(new Namespace("raw", "now"));
        StackResource resource = resource("Namespace");

        provisioner.provision(resource, props("{\"TableBucketARN\":\"" + BUCKET_ARN + "\",\"Namespace\":\"raw\"}"),
                context(NAMESPACE_ID));

        verify(service, never()).createNamespace(anyString(), anyList(), anyString());
        assertEquals(NAMESPACE_ID, resource.getPhysicalId());
    }

    @Test
    void namespaceUpdateThatChangesTheNameIsRefusedAsAReplacement() throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("Namespace"),
                props("{\"TableBucketARN\":\"" + BUCKET_ARN + "\",\"Namespace\":\"curated\"}"),
                context(NAMESPACE_ID)));

        assertEquals("ValidationError", error.getErrorCode());
        verifyNoInteractions(service);
    }

    @Test
    void namespaceWithoutABucketArnFailsBeforeCreatingAnything() throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("Namespace"), props("{\"Namespace\":\"raw\"}"), context(null)));

        assertEquals("ValidationError", error.getErrorCode());
        verifyNoInteractions(service);
    }

    @Test
    void deleteRemovesTheBucketByArnAndToleratesOneThatIsGone() {
        provisioner.delete("AWS::S3Tables::TableBucket", BUCKET_ARN, REGION);
        verify(service).deleteTableBucket(BUCKET_ARN, REGION);

        doThrow(new AwsException("NotFoundException", "gone", 404)).when(service)
                .deleteTableBucket(BUCKET_ARN, REGION);
        provisioner.delete("AWS::S3Tables::TableBucket", BUCKET_ARN, REGION);
    }

    @Test
    void deleteSplitsTheCompositeIdToRemoveTheNamespace() {
        provisioner.delete("AWS::S3Tables::Namespace", NAMESPACE_ID, REGION);

        verify(service).deleteNamespace(BUCKET_ARN, "raw", REGION);
    }

    @Test
    void rollbackDeletesABucketThatAnUpdateCreatedFromAStub() throws Exception {
        when(service.createTableBucket(anyString(), any(), any(), anyMap(), eq(REGION)))
                .thenReturn(bucket("analytics", null, Map.of()));
        String stubId = "Resource-0123abcd";
        StackResource resource = resource("TableBucket");
        resource.setPhysicalId(stubId);
        resource.getAttributes().put("Arn", "arn:aws:stub:::Resource");
        provisioner.provision(resource, props("{\"TableBucketName\":\"analytics\"}"), context(stubId));
        resource.getAttributes().remove("Arn");

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(service).deleteTableBucket(BUCKET_ARN, REGION);
        assertEquals(stubId, resource.getPhysicalId());
        assertEquals(Map.of("Arn", "arn:aws:stub:::Resource"), resource.getAttributes());
    }

    @Test
    void deleteKeepsAPipeInTheNamespaceName() {
        provisioner.delete("AWS::S3Tables::Namespace", BUCKET_ARN + "|raw|archive", REGION);

        verify(service).deleteNamespace(BUCKET_ARN, "raw|archive", REGION);
    }

    @Test
    void deleteLeavesABucketThatIsNotEmptyToFailTheStack() {
        doThrow(new AwsException("ConflictException", "The table bucket is not empty.", 409)).when(service)
                .deleteTableBucket(BUCKET_ARN, REGION);

        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::S3Tables::TableBucket", BUCKET_ARN, REGION));

        assertEquals("ConflictException", error.getErrorCode());
        verify(service, never()).deleteNamespace(anyString(), anyString(), anyString());
    }
}
