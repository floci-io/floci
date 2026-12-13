package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class IamUnresolvedPolicySignedIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String DOCUMENT = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Action":"dynamodb:ListTables","Resource":"*"}]}
            """;

    @TestHTTPResource
    URI endpoint;
    @Inject
    IamService service;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    enum Kind { USER, GROUP, ROLE }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void latePolicyCreationRequiresExplicitAttachmentBeforeSignedAccess(Kind kind) throws Exception {
        String name = "inert-" + UUID.randomUUID();
        String arn = "arn:aws:iam::" + ACCOUNT + ":policy/" + name;
        IamClient admin = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1, endpoint);
        cleanup.register(admin::close);
        SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "inert-caller-");
        cleanup.register(() -> assertDoesNotThrow(user::close));
        AwsCredentials caller = AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey());
        String principalName = kind == Kind.USER ? user.name() : name;
        switch (kind) {
            case USER -> service.getUser(user.name()).getAttachedPolicyArns().add(arn);
            case GROUP -> {
                admin.createGroup(b -> b.groupName(name));
                cleanup.register(() -> admin.deleteGroup(b -> b.groupName(name)));
                admin.addUserToGroup(b -> b.groupName(name).userName(user.name()));
                cleanup.register(() -> admin.removeUserFromGroup(b -> b.groupName(name).userName(user.name())));
                service.getGroup(name).getAttachedPolicyArns().add(arn);
            }
            case ROLE -> {
                String roleArn = admin.createRole(b -> b.roleName(name).path("/teams/inert/")
                        .assumeRolePolicyDocument("{\"Statement\":{\"Effect\":\"Allow\","
                                + "\"Principal\":{\"AWS\":\"" + ACCOUNT + "\"},"
                                + "\"Action\":\"sts:AssumeRole\"}}")).role().arn();
                cleanup.register(() -> admin.deleteRole(b -> b.roleName(name)));
                service.getRole(name).getAttachedPolicyArns().add(arn);
                try (StsClient sts = AwsTestClients.create(StsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
                    Credentials session = sts.assumeRole(b -> b.roleArn(roleArn)
                            .roleSessionName("inert-reference")).credentials();
                    cleanup.register(() -> {
                        service.unregisterSession(ACCOUNT, session.accessKeyId());
                        assertTrue(service.resolveCallerArns(session.accessKeyId()).isEmpty());
                    });
                    caller = AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(),
                            session.sessionToken());
                }
            }
        }
        // Seed only the legacy state that a public Attach operation cannot create.
        cleanup.register(() -> cleanupAttachment(admin, kind, principalName, arn));
        try (DynamoDbClient client = AwsTestClients.create(DynamoDbClient.builder(), caller,
                Region.US_EAST_1, endpoint)) {
            assertDenied(client);
            assertEquals(arn, admin.createPolicy(b -> b.policyName(name).policyDocument(DOCUMENT)).policy().arn());
            cleanup.register(() -> admin.deletePolicy(b -> b.policyArn(arn)));
            cleanup.register(() -> cleanupAttachment(admin, kind, principalName, arn));
            assertDenied(client);
            assertEquals(0, admin.getPolicy(b -> b.policyArn(arn)).policy().attachmentCount());
            assertTrue(admin.listPolicies(b -> b.scope("Local").onlyAttached(true)).policies().stream()
                    .noneMatch(policy -> arn.equals(policy.arn())));
            assertEquals(List.of(), attached(admin, kind, principalName));

            attach(admin, kind, principalName, arn);
            attach(admin, kind, principalName, arn);
            assertEquals(200, client.listTables().sdkHttpResponse().statusCode());
            assertEquals(1, admin.getPolicy(b -> b.policyArn(arn)).policy().attachmentCount());
            assertEquals(List.of(arn), attached(admin, kind, principalName));
            detach(admin, kind, principalName, arn);
            assertDenied(client);
            assertEquals(0, admin.getPolicy(b -> b.policyArn(arn)).policy().attachmentCount());
        }
    }

    private static void assertDenied(DynamoDbClient client) {
        DynamoDbException failure = assertThrows(DynamoDbException.class, client::listTables);
        assertEquals("AccessDeniedException", failure.awsErrorDetails().errorCode());
    }

    private static void cleanupAttachment(IamClient iam, Kind kind, String name, String arn) {
        try {
            detach(iam, kind, name, arn);
        } catch (NoSuchEntityException expected) {
            // The test explicitly removes the attachment before cleanup on its successful path.
            assertEquals(404, expected.statusCode());
        }
    }

    private static void attach(IamClient iam, Kind kind, String name, String arn) {
        switch (kind) {
            case USER -> iam.attachUserPolicy(b -> b.userName(name).policyArn(arn));
            case GROUP -> iam.attachGroupPolicy(b -> b.groupName(name).policyArn(arn));
            case ROLE -> iam.attachRolePolicy(b -> b.roleName(name).policyArn(arn));
        }
    }

    private static void detach(IamClient iam, Kind kind, String name, String arn) {
        switch (kind) {
            case USER -> iam.detachUserPolicy(b -> b.userName(name).policyArn(arn));
            case GROUP -> iam.detachGroupPolicy(b -> b.groupName(name).policyArn(arn));
            case ROLE -> iam.detachRolePolicy(b -> b.roleName(name).policyArn(arn));
        }
    }

    private static List<String> attached(IamClient iam, Kind kind, String name) {
        return switch (kind) {
            case USER -> iam.listAttachedUserPolicies(b -> b.userName(name)).attachedPolicies().stream()
                    .map(policy -> policy.policyArn()).toList();
            case GROUP -> iam.listAttachedGroupPolicies(b -> b.groupName(name)).attachedPolicies().stream()
                    .map(policy -> policy.policyArn()).toList();
            case ROLE -> iam.listAttachedRolePolicies(b -> b.roleName(name)).attachedPolicies().stream()
                    .map(policy -> policy.policyArn()).toList();
        };
    }
}
