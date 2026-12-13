package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.IamRoleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamUserCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class IamAttachmentRollbackTest {
    private static final String LINKED = "arn:aws:iam::aws:policy/aws-service-role/AWSSupportServiceRolePolicy";
    private static final String OTHER = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    private final RegionResolver resolver = spy(new RegionResolver("us-east-1", "000000000000"));
    private final IamService iam = spy(new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), resolver, false));

    @ParameterizedTest
    @CsvSource({"User", "Role"})
    void failedUpdateRestoresLegacyAttachmentWithoutAllowingManualAttach(String kind) throws Exception {
        String id = create(kind);
        attachments(kind).addAll(List.of(LINKED, OTHER));
        StackResource resource = new StackResource();
        resource.setLogicalId("Principal");
        resource.setResourceType("AWS::IAM::" + kind);
        resource.setPhysicalId("principal");
        resource.setAttributes(new HashMap<>());
        resource.getAttributes().put("User".equals(kind) ? "__FlociUserId" : "RoleId", id);
        resource.getAttributes().put("__FlociManagedPolicyArns", LINKED + "\n" + OTHER);
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(call -> ((JsonNode) call.getArgument(0)).asString());
        when(engine.resolveStringList(any())).thenCallRealMethod();
        when(engine.resolveNode(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(call -> call.getArgument(0).toString());
        ProvisionContext context = new ProvisionContext(engine, "us-east-1", "000000000000", "stack", "principal");
        JsonNode props = JacksonConfig.jsonMapper().readTree("{\"" + kind + "Name\":\"principal\"}");
        AwsException failure = new AwsException("AccessDenied", "second detach failed", 403);
        if ("User".equals(kind)) {
            doThrow(failure).when(iam).detachUserPolicy("principal", OTHER);
        } else {
            doThrow(failure).when(iam).detachRolePolicy("principal", OTHER);
        }

        AwsException actual = assertThrows(AwsException.class, () -> {
            if ("User".equals(kind)) {
                new IamUserCfnProvisioner(iam).provision(resource, props, context);
            } else {
                new IamRoleCfnProvisioner(iam).provision(resource, props, context);
            }
        });

        assertEquals(failure, actual);
        assertEquals(List.of(OTHER, LINKED), attachments(kind));
        assertEquals(0, actual.getSuppressed().length);
        assertNull(resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        attach(kind, LINKED);
        assertEquals(List.of(OTHER, LINKED), attachments(kind));
        detach(kind, LINKED);
        assertEquals("PolicyNotAttachable", assertThrows(AwsException.class, () -> attach(kind, LINKED)).getErrorCode());
        assertEquals(List.of(OTHER), attachments(kind));
    }

    @ParameterizedTest
    @CsvSource({"User", "Role"})
    void capturedDetachRestoresOnlyTheSamePrincipalAndIsIdempotent(String kind) {
        create(kind);
        attachments(kind).add(LINKED);
        Runnable restore = detach(kind, LINKED);
        restore.run();
        restore.run();
        assertEquals(List.of(LINKED), attachments(kind));
        detach(kind, LINKED);
        if ("User".equals(kind)) {
            iam.deleteUser("principal");
        } else {
            iam.deleteRole("principal");
        }
        create(kind);
        assertEquals("ConcurrentModification", assertThrows(AwsException.class, restore::run).getErrorCode());
        assertEquals(List.of(), attachments(kind));
    }

    @ParameterizedTest
    @CsvSource({"User", "Role"})
    void missingAttachmentCannotCreateARestoreCapability(String kind) {
        create(kind);
        assertEquals("NoSuchEntity", assertThrows(AwsException.class, () -> detach(kind, LINKED)).getErrorCode());
        assertEquals(List.of(), attachments(kind));
        assertEquals("PolicyNotAttachable", assertThrows(AwsException.class, () -> attach(kind, LINKED)).getErrorCode());
    }

    @ParameterizedTest
    @CsvSource({"User", "Role"})
    void capturedDetachCannotRestoreUnderAnotherAccount(String kind) {
        create(kind);
        attachments(kind).add(LINKED);
        Runnable restore = detach(kind, LINKED);
        when(resolver.getAccountId()).thenReturn("111111111111");
        assertEquals("ConcurrentModification", assertThrows(AwsException.class, restore::run).getErrorCode());
        assertEquals(List.of(), attachments(kind));
    }

    @ParameterizedTest
    @CsvSource({"User", "Role"})
    void ordinaryPolicyCompensationPreservesCountsAndRejectsReplacementPolicy(String kind) {
        create(kind);
        String arn = iam.createPolicy("customer", "/", null, EMPTY_POLICY_DOCUMENT, new HashMap<>()).getArn();
        attach(kind, arn);
        assertEquals(1, iam.getPolicy(arn).getAttachmentCount());
        Runnable restore = detach(kind, arn);
        assertEquals(0, iam.getPolicy(arn).getAttachmentCount());
        restore.run();
        restore.run();
        assertEquals(1, iam.getPolicy(arn).getAttachmentCount());
        Runnable secondRestore = detach(kind, arn);
        iam.deletePolicy(arn);
        iam.createPolicy("customer", "/", null, EMPTY_POLICY_DOCUMENT, new HashMap<>());
        assertEquals("ConcurrentModification", assertThrows(AwsException.class, secondRestore::run).getErrorCode());
        assertEquals(List.of(), attachments(kind));
        assertEquals(0, iam.getPolicy(arn).getAttachmentCount());
    }

    @ParameterizedTest
    @CsvSource({"User", "Role"})
    void unresolvedLegacyAttachmentCanBeRemovedAndRestoredButNotRetargeted(String kind) {
        create(kind);
        String arn = "arn:aws:iam::000000000000:policy/legacy";
        attachments(kind).add(arn);
        Runnable restore = detach(kind, arn);
        assertEquals(List.of(), attachments(kind));
        restore.run();
        assertEquals(List.of(arn), attachments(kind));
        Runnable nextRestore = detach(kind, arn);
        assertEquals(arn, iam.createPolicy("legacy", "/", null, EMPTY_POLICY_DOCUMENT, new HashMap<>()).getArn());
        assertEquals("ConcurrentModification", assertThrows(AwsException.class, nextRestore::run).getErrorCode());
        assertEquals(List.of(), attachments(kind));
    }

    @ParameterizedTest
    @CsvSource({"User", "Role"})
    void provisionerCannotDetachFromPrincipalReplacedAfterAdoption(String kind) throws Exception {
        String id = create(kind);
        String arn = iam.createPolicy("customer", "/", null, EMPTY_POLICY_DOCUMENT, new HashMap<>()).getArn();
        attach(kind, arn);
        StackResource resource = new StackResource();
        resource.setLogicalId("Principal");
        resource.setResourceType("AWS::IAM::" + kind);
        resource.setPhysicalId("principal");
        resource.setAttributes(new HashMap<>());
        resource.getAttributes().put("User".equals(kind) ? "__FlociUserId" : "RoleId", id);
        resource.getAttributes().put("__FlociManagedPolicyArns", arn);
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(call -> ((JsonNode) call.getArgument(0)).asString());
        when(engine.resolveStringList(any())).thenCallRealMethod();
        when(engine.resolveNode(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(call -> call.getArgument(0).toString());
        ProvisionContext context = new ProvisionContext(engine, "us-east-1", "000000000000", "stack", "principal");
        JsonNode props = JacksonConfig.jsonMapper().readTree("{\"" + kind + "Name\":\"principal\"}");
        if ("User".equals(kind)) {
            doAnswer(call -> {
                iam.detachUserPolicy("principal", arn);
                iam.deleteUser("principal");
                create(kind);
                attach(kind, arn);
                return call.callRealMethod();
            }).when(iam).detachUserPolicyWithRollback("principal", arn, id);
        } else {
            doAnswer(call -> {
                iam.detachRolePolicy("principal", arn);
                iam.deleteRole("principal");
                create(kind);
                attach(kind, arn);
                return call.callRealMethod();
            }).when(iam).detachRolePolicyWithRollback("principal", arn, id);
        }

        AwsException failure = assertThrows(AwsException.class, () -> {
            if ("User".equals(kind)) {
                new IamUserCfnProvisioner(iam).provision(resource, props, context);
            } else {
                new IamRoleCfnProvisioner(iam).provision(resource, props, context);
            }
        });

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals(List.of(arn), attachments(kind));
        assertEquals(1, iam.getPolicy(arn).getAttachmentCount());
    }

    @ParameterizedTest
    @CsvSource({"User, true", "Role, true", "User, false", "Role, false"})
    void unresolvedReferenceMustNotGrantLaterCreatedPolicy(String kind, boolean compensate) {
        create(kind);
        String arn = "arn:aws:iam::000000000000:policy/legacy";
        attachments(kind).add(arn);
        String accessKey;
        if ("User".equals(kind)) {
            accessKey = iam.createAccessKey("principal").getAccessKeyId();
        } else {
            accessKey = "ASIALEGACYREFERENCE";
            iam.registerSession(accessKey, iam.getRole("principal").getArn(),
                    Instant.now().plusSeconds(3600));
        }
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        assertEquals(IamPolicyEvaluator.Decision.DENY,
                evaluator.evaluate(iam.resolveCallerContext(accessKey), null, "s3:GetObject", "*", null));
        if (compensate) {
            Runnable restore = detach(kind, arn);
            restore.run();
        }
        assertEquals(List.of(arn), attachments(kind));
        assertEquals(IamPolicyEvaluator.Decision.DENY,
                evaluator.evaluate(iam.resolveCallerContext(accessKey), null, "s3:GetObject", "*", null));
        String document = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";
        assertEquals(arn, iam.createPolicy("legacy", "/", null, document, new HashMap<>()).getArn());
        assertEquals(IamPolicyEvaluator.Decision.DENY,
                evaluator.evaluate(iam.resolveCallerContext(accessKey), null, "s3:GetObject", "*", null),
                "A later policy must not gain a grant through an unresolved legacy reference; compensation="
                        + compensate);
        assertEquals(0, iam.getPolicy(arn).getAttachmentCount());
        assertEquals(List.of(), iam.listPolicies("Local", null, true));
        assertEquals(0, iam.listEntitiesForPolicy(arn).users().size());
        assertEquals(0, iam.listEntitiesForPolicy(arn).roles().size());
        assertEquals(List.of(), "User".equals(kind) ? iam.listAttachedUserPolicies("principal", null)
                : iam.listAttachedRolePolicies("principal", null));
        attach(kind, arn);
        attach(kind, arn);
        assertEquals(List.of(arn), attachments(kind));
        assertEquals(1, iam.getPolicy(arn).getAttachmentCount());
        assertEquals(IamPolicyEvaluator.Decision.ALLOW,
                evaluator.evaluate(iam.resolveCallerContext(accessKey), null, "s3:GetObject", "*", null));
    }

    private String create(String kind) {
        return "User".equals(kind) ? iam.createUser("principal", "/", null).getUserId()
                : iam.createRole("principal", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null).getRoleId();
    }

    private List<String> attachments(String kind) {
        return "User".equals(kind) ? iam.getUser("principal").getAttachedPolicyArns()
                : iam.getRole("principal").getAttachedPolicyArns();
    }

    private Runnable detach(String kind, String arn) {
        return "User".equals(kind) ? iam.detachUserPolicyWithRollback("principal", arn, iam.getUser("principal").getUserId())
                : iam.detachRolePolicyWithRollback("principal", arn, iam.getRole("principal").getRoleId());
    }

    private void attach(String kind, String arn) {
        if ("User".equals(kind)) {
            iam.attachUserPolicy("principal", arn);
        } else {
            iam.attachRolePolicy("principal", arn);
        }
    }
}
