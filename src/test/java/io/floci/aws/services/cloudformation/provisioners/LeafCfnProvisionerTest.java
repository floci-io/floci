package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.ssm.SsmService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The single-service CloudFormation provisioners extracted from the former CloudFormation
 * monolith together, since each is a handful of lines with one service call.
 *
 * <p>Every case asserts the exact physical id and the exact {@code Fn::GetAtt} attribute keys.
 * Asserting status alone would prove nothing: an unmapped type still reports CREATE_COMPLETE via
 * the dispatcher's stub arm, with a synthetic id and a fake {@code Arn}.
 */
class LeafCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";

    private CloudFormationTemplateEngine engine;
    private ProvisionContext ctx;

    @BeforeEach
    void setUp() {
        engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(i -> i.getArgument(0));
        when(engine.resolveJsonAttribute(any())).thenCallRealMethod();
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(i -> i.getArgument(0));
        ctx = new ProvisionContext(engine, REGION, "000000000000", "my-stack");
    }

    private static JsonNode props(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static StackResource resource(String logicalId, String type) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        return r;
    }

    @Nested
    class Kms {

        private final KmsService kms = mock(KmsService.class);
        private final KmsCfnProvisioner provisioner = new KmsCfnProvisioner(kms);

        @Test
        void keyRefIsTheKeyIdAndGetAttExposesArnAndKeyId() {
            KmsKey key = new KmsKey();
            key.setKeyId("k-123");
            key.setArn("arn:aws:kms:us-east-1:000000000000:key/k-123");
            when(kms.createKey(eq("a key"), eq(null), eq(null),
                    eq(null), any(), eq(REGION))).thenReturn(key);

            StackResource r = resource("Key", "AWS::KMS::Key");
            provisioner.provision(r, props("""
                    {"Description": "a key", "Tags": [{"Key": "env", "Value": "dev"}]}
                    """), ctx);

            assertEquals("k-123", r.getPhysicalId(), "Ref is the key id (schema primaryIdentifier)");
            // aws-kms-key.json readOnlyProperties
            assertEquals(Map.of("Arn", "arn:aws:kms:us-east-1:000000000000:key/k-123", "KeyId", "k-123",
                    KmsCfnProvisioner.TAG_KEYS_ATTR, "[\"env\"]"), r.getAttributes());
        }

        @Test
        void keyTagsReachTheService() {
            KmsKey key = new KmsKey();
            key.setKeyId("k-1");
            ArgumentCaptor<Map<String, String>> tags = ArgumentCaptor.forClass(Map.class);
            when(kms.createKey(any(), eq(null), eq(null), any(), tags.capture(), anyString())).thenReturn(key);

            provisioner.provision(resource("Key", "AWS::KMS::Key"), props("""
                    {"Tags": [{"Key": "team", "Value": "core"}]}
                    """), ctx);

            assertEquals(Map.of("team", "core"), tags.getValue());
        }

        @Test
        void stubbedKeyCanBecomeARealKeyOnUpdate() {
            KmsKey key = new KmsKey();
            key.setKeyId("k-real");
            key.setArn("arn:aws:kms:us-east-1:000000000000:key/k-real");
            when(kms.createKey(eq(null), eq("SIGN_VERIFY"), eq("ECC_NIST_P256"),
                    eq(null), any(), eq(REGION))).thenReturn(key);

            StackResource r = resource("Key", "AWS::KMS::Key");
            r.setPhysicalId("Key-1a2b3c4d");
            r.getAttributes().put("Arn", CfnResourceDispatcher.stubArn("us-east-1", "Key"));
            ProvisionContext update = new ProvisionContext(engine, REGION, "000000000000",
                    "my-stack", "Key-1a2b3c4d");

            provisioner.provision(r, props("""
                    {"KeySpec": "ECC_NIST_P256", "KeyUsage": "SIGN_VERIFY"}
                    """), update);

            verify(kms, never()).describeKey(anyString(), anyString());
            assertEquals("k-real", r.getPhysicalId());
            assertEquals(Map.of("Arn", key.getArn(), "KeyId", "k-real", KmsCfnProvisioner.TAG_KEYS_ATTR, "[]"),
                    r.getAttributes());
        }

        @Test
        void theRotationPeriodReachesTheService() {
            KmsKey key = new KmsKey();
            key.setKeyId("k-1");
            when(kms.createKey(eq(null), eq(null), eq(null), eq(null), any(), eq(REGION))).thenReturn(key);

            provisioner.provision(resource("Key", "AWS::KMS::Key"),
                    props("{\"EnableKeyRotation\": true, \"RotationPeriodInDays\": 180}"), ctx);

            verify(kms).enableKeyRotation("k-1", 180, REGION);
        }

        @ParameterizedTest
        @ValueSource(ints = {89, 2561})
        void aRotationPeriodOutsideTheRangeIsRefusedEvenWithRotationOff(int period) {
            JsonNode props = props("{\"RotationPeriodInDays\": %d}".formatted(period));

            AwsException refused = assertThrows(AwsException.class,
                    () -> provisioner.provision(resource("Key", "AWS::KMS::Key"), props, ctx));

            assertEquals("ValidationException", refused.getErrorCode());
            verifyNoInteractions(kms);
        }

        @Test
        void explicitBlankKeySpecReachesTheService() {
            KmsKey key = new KmsKey();
            key.setKeyId("k-blank-spec");
            when(kms.createKey(eq(null), eq(null), eq(""), eq(null), any(), eq(REGION)))
                    .thenReturn(key);

            provisioner.provision(resource("Key", "AWS::KMS::Key"),
                    props("{\"KeySpec\":\"\"}"), ctx);

            verify(kms).createKey(eq(null), eq(null), eq(""), eq(null), any(), eq(REGION));
        }

        @Test
        void explicitBlankKeyUsageReachesTheService() {
            KmsKey key = new KmsKey();
            key.setKeyId("k-blank-usage");
            when(kms.createKey(eq(null), eq(""), eq(null), eq(null), any(), eq(REGION)))
                    .thenReturn(key);

            provisioner.provision(resource("Key", "AWS::KMS::Key"),
                    props("{\"KeyUsage\":\"\"}"), ctx);

            verify(kms).createKey(eq(null), eq(""), eq(null), eq(null), any(), eq(REGION));
        }

        @Test
        void aliasRefIsTheAliasName() {
            StackResource r = resource("Alias", "AWS::KMS::Alias");
            provisioner.provision(r, props("""
                    {"AliasName": "alias/app", "TargetKeyId": "k-123"}
                    """), ctx);

            verify(kms).createAlias("alias/app", "k-123", REGION);
            assertEquals("alias/app", r.getPhysicalId());
        }

        @Test
        void updatingAnAliasRetargetsItInPlaceInsteadOfCreatingItAgain() {
            StackResource r = resource("Alias", "AWS::KMS::Alias");
            ProvisionContext update = new ProvisionContext(engine, REGION, "000000000000", "my-stack",
                    "alias/app");

            provisioner.provision(r, props("""
                    {"AliasName": "alias/app", "TargetKeyId": "k-456"}
                    """), update);

            verify(kms).updateAlias("alias/app", "k-456", REGION);
            verify(kms, never()).createAlias(anyString(), anyString(), anyString());
            assertEquals("alias/app", r.getPhysicalId());
        }

        @Test
        void updatingAnAliasToANewNameCreatesTheNewAlias() {
            StackResource r = resource("Alias", "AWS::KMS::Alias");
            ProvisionContext update = new ProvisionContext(engine, REGION, "000000000000", "my-stack",
                    "alias/old");

            provisioner.provision(r, props("""
                    {"AliasName": "alias/new", "TargetKeyId": "k-456"}
                    """), update);

            verify(kms).createAlias("alias/new", "k-456", REGION);
            verify(kms, never()).updateAlias(anyString(), anyString(), anyString());
        }

        /**
         * The target of an alias, created or pointed elsewhere, takes no alias, as KMS's CreateAlias and UpdateAlias
         * take none: the stack's request is refused before it reaches KMS.
         */
        @ParameterizedTest
        @ValueSource(strings = {"alias/other", "arn:aws:kms:us-east-1:000000000000:alias/other"})
        void anAliasAsTheTargetIsRefusedOnCreateAndUpdate(String target) {
            String shown = target.startsWith("arn:") ? "alias/other" : "'alias/other'";
            String body = "{\"AliasName\": \"alias/app\", \"TargetKeyId\": \"" + target + "\"}";

            AwsException created = assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("Alias", "AWS::KMS::Alias"), props(body), ctx));
            AwsException updated = assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("Alias", "AWS::KMS::Alias"), props(body),
                    new ProvisionContext(engine, REGION, "000000000000", "my-stack", "alias/app")));

            for (AwsException refused : List.of(created, updated)) {
                assertEquals("NotFoundException", refused.getErrorCode());
                assertEquals("Invalid keyId " + shown, refused.getMessage());
            }
            verify(kms, never()).createAlias(anyString(), anyString(), anyString());
            verify(kms, never()).updateAlias(anyString(), anyString(), anyString());
        }

        @Test
        void aliasWithoutATargetIsNotCreatedButStillGetsAPhysicalId() {
            StackResource r = resource("Alias", "AWS::KMS::Alias");
            provisioner.provision(r, props("""
                    {"AliasName": "alias/app"}
                    """), ctx);

            verify(kms, never()).createAlias(anyString(), anyString(), anyString());
            assertEquals("alias/app", r.getPhysicalId());
        }

        @Test
        void deletingAKeyAlreadyPendingDeletionIsTolerated() {
            doThrow(new AwsException("KMSInvalidStateException", "k-123 is pending deletion.", 400))
                    .when(kms).scheduleKeyDeletion("k-123", 30, REGION);

            assertDoesNotThrow(() -> provisioner.delete("AWS::KMS::Key", "k-123", REGION));

            verify(kms).scheduleKeyDeletion("k-123", 30, REGION);
        }

        @ParameterizedTest
        @ValueSource(ints = {6, 31})
        void aPendingWindowOutsideTheRangeIsRefusedBeforeTheKeyIsCreated(int days) {
            JsonNode props = props("{\"PendingWindowInDays\": %d}".formatted(days));

            AwsException refused = assertThrows(AwsException.class,
                    () -> provisioner.provision(resource("Key", "AWS::KMS::Key"), props, ctx));

            assertEquals("PendingWindowInDays must be between 7 and 30", refused.getMessage());
            verifyNoInteractions(kms);
        }

        @Test
        void deletingAnAliasReachesTheService() {
            provisioner.delete("AWS::KMS::Alias", "alias/app", REGION);
            verify(kms).deleteAlias("alias/app", REGION);
        }
    }

    @Nested
    class Ssm {

        private final SsmService ssm = mock(SsmService.class);
        private final SsmCfnProvisioner provisioner = new SsmCfnProvisioner(ssm);

        @Test
        void refIsTheParameterNameAndAttributesEchoTheStoredValue() {
            StackResource r = resource("Param", "AWS::SSM::Parameter");
            provisioner.provision(r, props("""
                    {"Name": "/app/db", "Value": "secret", "Type": "String"}
                    """), ctx);

            // A create never overwrites: a parameter already under that name is not the stack's.
            verify(ssm).putParameter("/app/db", "secret", "String", null, false, Map.of(), null, null, null, null, null,
                    null, REGION);
            assertEquals("/app/db", r.getPhysicalId());
            assertEquals(Map.of("Name", "/app/db", "Type", "String", "Value", "secret",
                    "Arn", "arn:aws:ssm:us-east-1:000000000000:parameter/app/db"), r.getAttributes());
        }

        @Test
        void arnOfANameWithoutALeadingSlashStillHasTheParameterPrefix() {
            // AWS ARNs are always arn:...:parameter/<name>; a name without a leading slash gets the
            // slash inserted, a name with one is not doubled.
            StackResource r = resource("Param", "AWS::SSM::Parameter");
            provisioner.provision(r, props("""
                    {"Name": "db-host", "Value": "localhost"}
                    """), ctx);

            assertEquals("arn:aws:ssm:us-east-1:000000000000:parameter/db-host", r.getAttributes().get("Arn"));
        }

        @Test
        void anUnnamedParameterGetsAGeneratedStackScopedName() {
            StackResource r = resource("Param", "AWS::SSM::Parameter");
            provisioner.provision(r, props("{}"), ctx);

            assertTrue(r.getPhysicalId().startsWith("my-stack-Param-"),
                    "generated names stay stack-scoped: " + r.getPhysicalId());
            // Absent Value and Type fall back rather than reaching the service as null.
            verify(ssm).putParameter(anyString(), eq(""), eq("String"), eq(null), eq(false), eq(Map.of()), eq(null),
                    eq(null), eq(null), eq(null), eq(null), eq(null), eq(REGION));
        }

        @Test
        void deleteReachesTheService() {
            provisioner.delete("AWS::SSM::Parameter", "/app/db", REGION);
            verify(ssm).deleteParameter("/app/db", REGION);
        }
    }

    @Nested
    class Ecr {

        private final EcrService ecr = mock(EcrService.class);
        private final EcrCfnProvisioner provisioner = new EcrCfnProvisioner(ecr);

        private static Map<String, String> getAttAttributes(StackResource r) {
            return r.getAttributes().entrySet().stream()
                    .filter(entry -> !entry.getKey().startsWith("__Floci"))
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        }

        private Repository repo(String arn, String uri) {
            Repository repository = new Repository();
            repository.setRepositoryArn(arn);
            repository.setRepositoryUri(uri);
            return repository;
        }

        @BeforeEach
        void priorRepository() {
            when(ecr.describeRepositories(any(), any(), anyString())).thenReturn(List.of(repo("arn", "uri")));
        }

        @Test
        void servesNothingWhileTheEcrServiceIsDisabled() {
            assertFalse(provisioner.serviceDisabled());

            when(ecr.isDisabled()).thenReturn(true);

            assertTrue(provisioner.serviceDisabled());
            assertEquals("floci.services.ecr.enabled", provisioner.serviceEnabledFlag());
        }

        @Test
        void refIsTheRepositoryNameAndGetAttExposesArnAndUri() {
            when(ecr.createRepository(eq("app"), any(), any(), eq(List.of()), any(), any(), any(), any(), eq(REGION)))
                    .thenReturn(repo("arn:aws:ecr:us-east-1:000000000000:repository/app", "localhost/app"));

            StackResource r = resource("Repo", "AWS::ECR::Repository");
            provisioner.provision(r, props("""
                    {"RepositoryName": "app"}
                    """), ctx);

            assertEquals("app", r.getPhysicalId());
            // aws-ecr-repository.json readOnlyProperties
            assertEquals(Map.of("Arn", "arn:aws:ecr:us-east-1:000000000000:repository/app",
                    "RepositoryUri", "localhost/app"), getAttAttributes(r));
        }

        @Test
        void repositoryNamesAreLowerCasedForCdkBootstrap() {
            when(ecr.createRepository(anyString(), any(), any(), eq(List.of()), any(), any(), any(), any(), anyString()))
                    .thenReturn(repo("arn", "uri"));

            StackResource r = resource("Repo", "AWS::ECR::Repository");
            provisioner.provision(r, props("""
                    {"RepositoryName": "MyApp"}
                    """), ctx);

            assertEquals("myapp", r.getPhysicalId());
        }

        @Test
        void aCollidingRepositoryNameFailsTheCreate() {
            when(ecr.createRepository(anyString(), any(), any(), eq(List.of()), any(), any(), any(), any(), anyString()))
                    .thenThrow(new AwsException("RepositoryAlreadyExistsException", "exists", 400));

            // A first create has no prior physical id, so the existing repository is not this
            // stack's: CloudFormation fails the create rather than adopting it.
            StackResource r = resource("Repo", "AWS::ECR::Repository");
            AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                    {"RepositoryName": "app"}
                    """), ctx));

            assertEquals("RepositoryAlreadyExistsException", failure.getErrorCode());
            verify(ecr, never()).describeRepositories(any(), any(), anyString());
        }

        @Test
        void theStacksOwnRepositoryIsReconciledOnUpdateRatherThanRecreated() {
            when(ecr.putImageTagMutability("app", null, "MUTABLE", List.of(), REGION))
                    .thenReturn(repo("arn:existing", "uri:existing"));

            // The prior physical id is the same name, which is what a CDK bootstrap re-run of the
            // CDKToolkit stack looks like: reconcile in place, no create.
            StackResource r = resource("Repo", "AWS::ECR::Repository");
            provisioner.provision(r, props("""
                    {"RepositoryName": "app"}
                    """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", "app"));

            assertEquals("arn:existing", r.getAttributes().get("Arn"));
            verify(ecr, never()).createRepository(anyString(), any(), any(), any(), any(), any(), any(), any(), anyString());
        }

        @Test
        void inlinePoliciesAreApplied() {
            when(ecr.createRepository(anyString(), any(), any(), eq(List.of()), any(), any(), any(), any(), anyString()))
                    .thenReturn(repo("arn", "uri"));

            String lifecyclePolicy = """
                    {"rules":[{"rulePriority":1,"selection":{"tagStatus":"any",
                    "countType":"imageCountMoreThan","countNumber":2},"action":{"type":"expire"}}]}
                    """;
            JsonNode properties = props("""
                    {"RepositoryName":"app","RepositoryPolicyText":"{\\"Version\\":\\"2012-10-17\\"}"}
                    """);
            ((ObjectNode) properties).putObject("LifecyclePolicy")
                    .put("LifecyclePolicyText", lifecyclePolicy);
            provisioner.provision(resource("Repo", "AWS::ECR::Repository"), properties, ctx);

            verify(ecr).putLifecyclePolicy("app", null, lifecyclePolicy, REGION);
            verify(ecr).setRepositoryPolicy("app", null, "{\"Version\":\"2012-10-17\"}", REGION);
        }

        @ParameterizedTest
        @ValueSource(strings = {"", " ", "{\"rules\":[]}"})
        void invalidLifecyclePolicyDoesNotCreateOrReconcileARepository(String policy) {
            ObjectNode invalid = (ObjectNode) props("{\"RepositoryName\":\"app\"}");
            invalid.putObject("LifecyclePolicy").put("LifecyclePolicyText", policy);
            assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("Repo", "AWS::ECR::Repository"), invalid, ctx));
            assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("Repo", "AWS::ECR::Repository"), invalid,
                    new ProvisionContext(engine, REGION, "000000000000", "my-stack", "app")));
            verify(ecr, never()).createRepository(anyString(), any(), any(), any(), any(), any(), any(), any(), anyString());
            verify(ecr, never()).putImageTagMutability(anyString(), any(), any(), any(), anyString());
            verify(ecr, never()).putLifecyclePolicy(anyString(), any(), any(), anyString());
            verify(ecr, never()).deleteLifecyclePolicy(anyString(), any(), anyString());
        }

        @Test
        void imageScanningConfigurationReachesCreateRepository() {
            when(ecr.createRepository(eq("app"), eq(null), eq(null), eq(List.of()), eq(Boolean.TRUE),
                    eq(null), eq(null), any(), eq(REGION)))
                    .thenReturn(repo("arn:app", "uri:app"));

            provisioner.provision(resource("Repo", "AWS::ECR::Repository"), props("""
                    {"RepositoryName": "app", "ImageScanningConfiguration": {"ScanOnPush": true}}
                    """), ctx);

            verify(ecr).createRepository(eq("app"), eq(null), eq(null), eq(List.of()), eq(Boolean.TRUE),
                    eq(null), eq(null), any(), eq(REGION));
        }

        @Test
        void imageScanningConfigurationStringTrueFromRefReachesCreateRepository() {
            when(ecr.createRepository(eq("app"), eq(null), eq(null), eq(List.of()), eq(Boolean.TRUE),
                    eq(null), eq(null), any(), eq(REGION)))
                    .thenReturn(repo("arn:app", "uri:app"));

            provisioner.provision(resource("Repo", "AWS::ECR::Repository"), props("""
                    {"RepositoryName": "app", "ImageScanningConfiguration": {"ScanOnPush": "true"}}
                    """), ctx);

            verify(ecr).createRepository(eq("app"), eq(null), eq(null), eq(List.of()), eq(Boolean.TRUE),
                    eq(null), eq(null), any(), eq(REGION));
        }

        @Test
        void omittedImageScanningConfigurationPassesNullToCreateRepository() {
            when(ecr.createRepository(eq("app"), eq(null), eq(null), eq(List.of()), eq(null),
                    eq(null), eq(null), any(), eq(REGION)))
                    .thenReturn(repo("arn:app", "uri:app"));

            provisioner.provision(resource("Repo", "AWS::ECR::Repository"), props("""
                    {"RepositoryName": "app"}
                    """), ctx);

            verify(ecr).createRepository(eq("app"), eq(null), eq(null), eq(List.of()), eq(null),
                    eq(null), eq(null), any(), eq(REGION));
        }

        @Test
        void updatingImageScanningConfigurationCallsPutImageScanningConfiguration() {
            Repository updated = repo("arn:updated", "uri:updated");
            when(ecr.putImageTagMutability("app", null, "MUTABLE", List.of(), REGION))
                    .thenReturn(repo("arn:existing", "uri:existing"));
            when(ecr.putImageScanningConfiguration("app", null, true, REGION))
                    .thenReturn(updated);

            StackResource r = resource("Repo", "AWS::ECR::Repository");
            provisioner.provision(r, props("""
                    {"RepositoryName": "app", "ImageScanningConfiguration": {"ScanOnPush": true}}
                    """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", "app"));

            verify(ecr).putImageScanningConfiguration("app", null, true, REGION);
            assertEquals("arn:updated", r.getAttributes().get("Arn"));
        }

        @Test
        void droppingImageScanningConfigurationOnUpdateLeavesItUnchanged() {
            when(ecr.putImageTagMutability("app", null, "MUTABLE", List.of(), REGION))
                    .thenReturn(repo("arn:existing", "uri:existing"));

            provisioner.provision(resource("Repo", "AWS::ECR::Repository"), props("""
                    {"RepositoryName": "app"}
                    """), new ProvisionContext(engine, REGION, "000000000000", "my-stack", "app"));

            verify(ecr, never()).putImageScanningConfiguration(anyString(), any(), anyBoolean(), anyString());
        }

        @Test
        void deleteRefusesANonEmptyRepositoryUnlessEmptyOnDeleteWasSet() {
            StackResource declared = resource("Repo", "AWS::ECR::Repository");
            declared.setPhysicalId("app");
            declared.getAttributes().put(CfnRollback.ECR_EMPTY_ON_DELETE_ATTR, "true");
            StackResource undeclared = resource("Plain", "AWS::ECR::Repository");
            undeclared.setPhysicalId("plain");

            provisioner.delete(declared, REGION);
            provisioner.delete(undeclared, REGION);

            verify(ecr).deleteRepository("app", null, true, REGION);
            verify(ecr).deleteRepository("plain", null, false, REGION);
        }

        @Test
        void provisionKeepsEmptyOnDeleteForTheStackDelete() {
            when(ecr.createRepository(eq("app"), any(), any(), eq(List.of()), any(), any(), any(), any(), eq(REGION)))
                    .thenReturn(repo("arn", "uri"));
            StackResource r = resource("Repo", "AWS::ECR::Repository");

            provisioner.provision(r, props("""
                    {"RepositoryName": "app", "EmptyOnDelete": true}
                    """), ctx);

            provisioner.delete(r, REGION);
            verify(ecr).deleteRepository("app", null, true, REGION);
        }
    }

    @Nested
    class Firehose {

        private final FirehoseService firehose = mock(FirehoseService.class);
        private final FirehoseCfnProvisioner provisioner = new FirehoseCfnProvisioner(firehose);

        @Test
        void refIsTheStreamNameAndGetAttExposesArn() {
            when(firehose.createDeliveryStream(eq("s"), any(), any())).thenReturn("arn:stream");

            StackResource r = resource("Stream", "AWS::KinesisFirehose::DeliveryStream");
            provisioner.provision(r, props("""
                    {"DeliveryStreamName": "s"}
                    """), ctx);

            assertEquals("s", r.getPhysicalId());
            assertEquals(Map.of("Arn", "arn:stream"), r.getAttributes());
        }

        @Test
        void bufferingHintsFallBackToTheAwsDefaults() {
            ArgumentCaptor<DeliveryStreamDescription.S3Destination> s3 =
                    ArgumentCaptor.forClass(DeliveryStreamDescription.S3Destination.class);
            when(firehose.createDeliveryStream(anyString(), s3.capture(), any())).thenReturn("arn");

            provisioner.provision(resource("Stream", "AWS::KinesisFirehose::DeliveryStream"), props("""
                    {
                      "DeliveryStreamName": "s",
                      "S3DestinationConfiguration": {
                        "BucketARN": "arn:bucket",
                        "BufferingHints": {"SizeInMBs": "7"}
                      }
                    }
                    """), ctx);

            assertEquals(7, s3.getValue().getBufferingHints().getSizeInMBs());
            assertEquals(300, s3.getValue().getBufferingHints().getIntervalInSeconds(),
                    "an omitted interval falls back to the AWS default, not zero");
        }

        @Test
        void blankDestinationFieldsBecomeNullRatherThanEmptyStrings() {
            ArgumentCaptor<DeliveryStreamDescription.S3Destination> s3 =
                    ArgumentCaptor.forClass(DeliveryStreamDescription.S3Destination.class);
            when(firehose.createDeliveryStream(anyString(), s3.capture(), any())).thenReturn("arn");

            provisioner.provision(resource("Stream", "AWS::KinesisFirehose::DeliveryStream"), props("""
                    {"DeliveryStreamName": "s", "S3DestinationConfiguration": {"Prefix": ""}}
                    """), ctx);

            assertNull(s3.getValue().getPrefix());
        }

        @Test
        void processingLoggingRoleAndErrorPrefixReachTheStream() {
            ArgumentCaptor<DeliveryStreamDescription.S3Destination> s3 =
                    ArgumentCaptor.forClass(DeliveryStreamDescription.S3Destination.class);
            when(firehose.createDeliveryStream(anyString(), s3.capture(), any())).thenReturn("arn");

            provisioner.provision(resource("Stream", "AWS::KinesisFirehose::DeliveryStream"), props("""
                    {
                      "DeliveryStreamName": "s",
                      "ExtendedS3DestinationConfiguration": {
                        "BucketARN": "arn:bucket",
                        "RoleARN": "arn:aws:iam::000000000000:role/delivery",
                        "ErrorOutputPrefix": "errors/!{firehose:error-output-type}/",
                        "CloudWatchLoggingOptions": {"Enabled": true, "LogGroupName": "g", "LogStreamName": "st"},
                        "ProcessingConfiguration": {
                          "Enabled": true,
                          "Processors": [{"Type": "Lambda", "Parameters": [
                            {"ParameterName": "LambdaArn", "ParameterValue": "arn:aws:lambda:us-east-1:000000000000:function:f"}
                          ]}]
                        }
                      }
                    }
                    """), ctx);

            DeliveryStreamDescription.S3Destination destination = s3.getValue();
            assertEquals("arn:aws:iam::000000000000:role/delivery", destination.getRoleArn());
            assertEquals("errors/!{firehose:error-output-type}/", destination.getErrorOutputPrefix());
            assertEquals(Boolean.TRUE, destination.getCloudWatchLoggingOptions().getEnabled());
            assertEquals("g", destination.getCloudWatchLoggingOptions().getLogGroupName());
            assertEquals("st", destination.getCloudWatchLoggingOptions().getLogStreamName());
            assertEquals(Boolean.TRUE, destination.getProcessingConfiguration().getEnabled());
            assertEquals("arn:aws:lambda:us-east-1:000000000000:function:f", destination.getProcessingConfiguration()
                    .getProcessors().get(0).getParameters().get(0).getParameterValue());
        }

        @Test
        void theLegacyDestinationCarriesLoggingButNoProcessor() {
            ArgumentCaptor<DeliveryStreamDescription.S3Destination> s3 =
                    ArgumentCaptor.forClass(DeliveryStreamDescription.S3Destination.class);
            when(firehose.createDeliveryStream(anyString(), s3.capture(), any())).thenReturn("arn");

            provisioner.provision(resource("Stream", "AWS::KinesisFirehose::DeliveryStream"), props("""
                    {
                      "DeliveryStreamName": "s",
                      "S3DestinationConfiguration": {
                        "BucketARN": "arn:bucket",
                        "CloudWatchLoggingOptions": {"LogGroupName": "g"},
                        "ProcessingConfiguration": {"Enabled": true, "Processors": []}
                      }
                    }
                    """), ctx);

            assertEquals("g", s3.getValue().getCloudWatchLoggingOptions().getLogGroupName());
            assertNull(s3.getValue().getProcessingConfiguration(),
                    "S3DestinationConfiguration models no processor, as on the API path");
        }

        @Test
        void anUnreadableLoggingBlockFailsTheResource() {
            AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("Stream", "AWS::KinesisFirehose::DeliveryStream"), props("""
                    {
                      "DeliveryStreamName": "s",
                      "ExtendedS3DestinationConfiguration": {
                        "BucketARN": "arn:bucket",
                        "CloudWatchLoggingOptions": {"Enabled": {"not": "a boolean"}}
                      }
                    }
                    """), ctx));
            assertEquals("ValidationError", error.getErrorCode());
        }

        @Test
        void aBlockThatIsNotAnObjectFailsTheResource() {
            AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("Stream", "AWS::KinesisFirehose::DeliveryStream"), props("""
                    {
                      "DeliveryStreamName": "s",
                      "ExtendedS3DestinationConfiguration": {
                        "BucketARN": "arn:bucket",
                        "ProcessingConfiguration": []
                      }
                    }
                    """), ctx));
            assertEquals("ValidationError", error.getErrorCode());
        }

        @Test
        void anUnknownProcessorTypeFailsTheResource() {
            AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("Stream", "AWS::KinesisFirehose::DeliveryStream"), props("""
                    {
                      "DeliveryStreamName": "s",
                      "ExtendedS3DestinationConfiguration": {
                        "BucketARN": "arn:bucket",
                        "ProcessingConfiguration": {
                          "Enabled": true,
                          "Processors": [{"Type": "Lambd", "Parameters": [
                            {"ParameterName": "LambdaArn", "ParameterValue": "arn:aws:lambda:us-east-1:000000000000:function:f"}
                          ]}]
                        }
                      }
                    }
                    """), ctx));
            assertEquals("ValidationException", error.getErrorCode());
            verify(firehose, never()).createDeliveryStream(anyString(), any(), any());
        }

        @Test
        void deleteReachesTheService() {
            provisioner.delete("AWS::KinesisFirehose::DeliveryStream", "s", REGION);
            verify(firehose).deleteDeliveryStream("s");
        }
    }

    @Nested
    class CdkMetadata {

        private final CdkMetadataCfnProvisioner provisioner = new CdkMetadataCfnProvisioner();

        @Test
        void getsAPhysicalIdAndNoAttributes() {
            StackResource r = resource("CDKMetadata", "AWS::CDK::Metadata");
            provisioner.provision(r, props("{}"), ctx);

            assertTrue(r.getPhysicalId().startsWith("cdk-metadata-"), r.getPhysicalId());
            // The stub arm would have added a fake Arn here; the real type has no attributes.
            assertTrue(r.getAttributes().isEmpty(), "CDK::Metadata exposes no Fn::GetAtt attributes");
        }
    }
}
