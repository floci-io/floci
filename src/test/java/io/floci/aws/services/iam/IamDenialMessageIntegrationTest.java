package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * #7887: a request a policy refuses is answered with the caller, the action, the resource and the policy type that
 * refused it, as the decision record names it, in the format the IAM User Guide gives most access denied messages
 * ("User: user is not authorized to perform: action on resource: resource because context"), over each protocol.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamDenialMessageIntegrationTest {

    private static final String ACCOUNT = "111111111111";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aMissingIdentityAllowIsNamedOverQuery() {
        String name = "denial-query-" + suffix();
        UserCredentials keys = user(name, policy("Allow", "sts:GetCallerIdentity", "*"));
        try (IamClient caller = AwsTestClients.create(IamClient.builder(), keys.accessKeyId(), keys.secretAccessKey(),
                Region.US_EAST_1)) {
            AwsServiceException denied = assertThrows(AwsServiceException.class,
                    () -> caller.getUser(r -> r.userName("absent")));

            assertEquals(403, denied.statusCode());
            assertEquals("AccessDenied", denied.awsErrorDetails().errorCode());
            assertEquals("User: arn:aws:iam::" + ACCOUNT + ":user/" + name + " is not authorized to perform: "
                    + "iam:GetUser on resource: arn:aws:iam::" + ACCOUNT + ":user/absent because no identity-based "
                    + "policy allows the iam:GetUser action", denied.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void anExplicitDenyInAManagedPolicyIsNamedWithItsArnOverJson() {
        String name = "denial-json-" + suffix();
        // The policy first, so the cleanup, last in first out, removes the user it is attached to before it.
        String denying = managedPolicy(name, policy("Deny", "dynamodb:DescribeTable", "*"));
        UserCredentials keys = user(name, policy("Allow", "dynamodb:*", "*"));
        try (IamClient admin = admin();
             DynamoDbClient caller = AwsTestClients.create(DynamoDbClient.builder(), keys.accessKeyId(),
                     keys.secretAccessKey(), Region.US_EAST_1)) {
            admin.attachUserPolicy(r -> r.userName(name).policyArn(denying));

            AwsServiceException denied = assertThrows(AwsServiceException.class,
                    () -> caller.describeTable(r -> r.tableName("orders")));

            assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
            assertEquals("User: arn:aws:iam::" + ACCOUNT + ":user/" + name + " is not authorized to perform: "
                    + "dynamodb:DescribeTable on resource: arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":table/orders "
                    + "with an explicit deny in an identity-based policy: " + denying,
                    denied.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void anExplicitDenyInThePermissionsBoundaryIsNamedWithItsArnOverRestJson() {
        String name = "denial-rest-" + suffix();
        String boundary = managedPolicy(name, """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"*","Resource":"*"},
                {"Effect":"Deny","Action":"lambda:GetFunction","Resource":"*"}]}""");
        UserCredentials keys = user(name, policy("Allow", "lambda:*", "*"));
        try (IamClient admin = admin();
             LambdaClient caller = AwsTestClients.create(LambdaClient.builder(), keys.accessKeyId(),
                     keys.secretAccessKey(), Region.US_EAST_1)) {
            admin.putUserPermissionsBoundary(r -> r.userName(name).permissionsBoundary(boundary));

            AwsServiceException denied = assertThrows(AwsServiceException.class,
                    () -> caller.getFunction(r -> r.functionName("worker")));

            assertEquals(403, denied.statusCode());
            assertEquals("User: arn:aws:iam::" + ACCOUNT + ":user/" + name + " is not authorized to perform: "
                    + "lambda:GetFunction on resource: arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:worker "
                    + "with an explicit deny in a permissions boundary: " + boundary,
                    denied.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void aSessionPolicyThatAllowsLessIsNamedForTheAssumedRolesSession() {
        String roleName = "denial-session-" + suffix();
        try (IamClient admin = admin();
             StsClient sts = AwsTestClients.create(StsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String roleArn = admin.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument("""
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                    "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sts:AssumeRole"}]}""".formatted(ACCOUNT)))
                    .role().arn();
            cleanup.register(() -> EnforcementFixtures.removeRole(baseUri.getPort(), auth(ACCOUNT, "iam"), roleName));
            admin.putRolePolicy(r -> r.roleName(roleName).policyName("all")
                    .policyDocument(policy("Allow", "dynamodb:*", "*")));
            Credentials session = sts.assumeRole(r -> r.roleArn(roleArn).roleSessionName("s1")
                    .policy(policy("Allow", "dynamodb:ListTables", "*"))).credentials();

            try (DynamoDbClient caller = AwsTestClients.create(DynamoDbClient.builder(),
                    AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(),
                            session.sessionToken()), Region.US_EAST_1, baseUri)) {
                AwsServiceException denied = assertThrows(AwsServiceException.class,
                        () -> caller.describeTable(r -> r.tableName("orders")));

                assertEquals("User: arn:aws:sts::" + ACCOUNT + ":assumed-role/" + roleName + "/s1 is not authorized "
                        + "to perform: dynamodb:DescribeTable on resource: arn:aws:dynamodb:us-east-1:" + ACCOUNT
                        + ":table/orders because no session policy allows the dynamodb:DescribeTable action",
                        denied.awsErrorDetails().errorMessage());
            }
        }
    }

    private UserCredentials user(String name, String policy) {
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), name, "grant", policy);
        return keys;
    }

    private String managedPolicy(String name, String document) {
        try (IamClient admin = admin()) {
            String arn = admin.createPolicy(r -> r.policyName(name).policyDocument(document)).policy().arn();
            cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), arn));
            return arn;
        }
    }

    private static IamClient admin() {
        return AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    private static String policy(String effect, String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + EnforcementFixtures.statement(effect, action, resource)
                + "]}";
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
