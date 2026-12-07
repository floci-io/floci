package io.floci.aws.services.ssm;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParametersByPathResponse;
import software.amazon.awssdk.services.ssm.model.GetParametersResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;
import software.amazon.awssdk.services.ssm.model.ParameterType;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmPublicParameterIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String AL2023_ARM64 =
            "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64";
    private static final String AL2023_ARM64_ARN =
            "arn:aws:ssm:us-east-1::parameter" + AL2023_ARM64;

    @Inject
    StorageFactory storageFactory;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void scopedAccountLessGrantAllowsPublicGetParameterByNameAndArn() {
        EnforcementFixtures.UserCredentials credentials = user("us-east-1",
                allowPolicy("ssm:GetParameter", AL2023_ARM64_ARN));
        try (SsmClient user = AwsTestClients.create(SsmClient.builder(), credentials.accessKeyId(),
                Region.US_EAST_1)) {
            Parameter byName = user.getParameter(request -> request.name(AL2023_ARM64)).parameter();
            assertEquals("ami-amazonlinux2023-arm64", byName.value());
            assertEquals(AL2023_ARM64_ARN, byName.arn());

            Parameter byArn = user.getParameter(request -> request.name(AL2023_ARM64_ARN)).parameter();
            assertEquals(byName, byArn);

            SsmException other = assertThrows(SsmException.class, () -> user.getParameter(request -> request
                    .name("/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64")));
            assertEquals("AccessDeniedException", other.awsErrorDetails().errorCode());
        }
    }

    @Test
    void scopedAccountLessPathGrantAllowsGetParametersByPathUnderAwsService() {
        EnforcementFixtures.UserCredentials credentials = user("us-east-1", allowPolicy("ssm:GetParametersByPath",
                "arn:aws:ssm:us-east-1::parameter/aws/service",
                "arn:aws:ssm:us-east-1::parameter/aws/service/ami-amazon-linux-latest"));
        try (SsmClient user = AwsTestClients.create(SsmClient.builder(), credentials.accessKeyId(),
                Region.US_EAST_1)) {
            GetParametersByPathResponse amiFamily = user.getParametersByPath(request -> request
                    .path("/aws/service/ami-amazon-linux-latest"));
            assertFalse(amiFamily.parameters().isEmpty());
            assertTrue(amiFamily.parameters().stream().allMatch(p -> p.arn().startsWith("arn:aws:ssm:us-east-1::")));

            GetParametersByPathResponse allPublic = user.getParametersByPath(request -> request
                    .path("/aws/service").recursive(true));
            assertFalse(allPublic.parameters().isEmpty());

            SsmException otherPath = assertThrows(SsmException.class, () -> user.getParametersByPath(request -> request
                    .path("/aws/service/ecs/optimized-ami")));
            assertEquals("AccessDeniedException", otherPath.awsErrorDetails().errorCode());
        }
    }

    @Test
    void explicitDenyOnAccountLessArnRefusesPublicReadsAcrossSingleBatchAndPath() {
        EnforcementFixtures.UserCredentials credentials = user("us-east-1", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["ssm:GetParameter","ssm:GetParameters","ssm:GetParametersByPath"],
                   "Resource":"*"},
                  {"Effect":"Deny","Action":["ssm:GetParameter","ssm:GetParameters"],
                   "Resource":"%s"},
                  {"Effect":"Deny","Action":"ssm:GetParametersByPath",
                   "Resource":"arn:aws:ssm:us-east-1::parameter/aws/service/ami-amazon-linux-latest"}
                ]}""".formatted(AL2023_ARM64_ARN));
        try (SsmClient user = AwsTestClients.create(SsmClient.builder(), credentials.accessKeyId(),
                Region.US_EAST_1)) {
            SsmException byName = assertThrows(SsmException.class,
                    () -> user.getParameter(request -> request.name(AL2023_ARM64)));
            assertEquals("AccessDeniedException", byName.awsErrorDetails().errorCode());

            SsmException byArn = assertThrows(SsmException.class,
                    () -> user.getParameter(request -> request.name(AL2023_ARM64_ARN)));
            assertEquals("AccessDeniedException", byArn.awsErrorDetails().errorCode());

            SsmException batch = assertThrows(SsmException.class,
                    () -> user.getParameters(request -> request.names(AL2023_ARM64)));
            assertEquals("AccessDeniedException", batch.awsErrorDetails().errorCode());

            SsmException byPath = assertThrows(SsmException.class, () -> user.getParametersByPath(request -> request
                    .path("/aws/service/ami-amazon-linux-latest")));
            assertEquals("AccessDeniedException", byPath.awsErrorDetails().errorCode());
        }
    }

    @Test
    void callerAccountGrantDeniesPublicNameAndCallerAccountArnDoesNotAliasPublicParameter() {
        String callerAccountPublicArn = "arn:aws:ssm:us-east-1:" + ACCOUNT + ":parameter" + AL2023_ARM64;
        EnforcementFixtures.UserCredentials credentials = user("us-east-1",
                allowPolicy("ssm:GetParameter", callerAccountPublicArn));
        try (SsmClient user = AwsTestClients.create(SsmClient.builder(), credentials.accessKeyId(),
                Region.US_EAST_1)) {
            SsmException deniedByName = assertThrows(SsmException.class,
                    () -> user.getParameter(request -> request.name(AL2023_ARM64)));
            assertEquals("AccessDeniedException", deniedByName.awsErrorDetails().errorCode());

            SsmException notFoundByCallerArn = assertThrows(SsmException.class,
                    () -> user.getParameter(request -> request.name(callerAccountPublicArn)));
            assertEquals("ParameterNotFound", notFoundByCallerArn.awsErrorDetails().errorCode());
        }
    }

    @Test
    void mixedPublicAndPrivateGetParametersRequiresBothScopedGrants() {
        String privateName = "/mixed-public-private-" + UUID.randomUUID();
        String privateArn = "arn:aws:ssm:us-east-1:" + ACCOUNT + ":parameter" + privateName;
        try (SsmClient root = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            try {
                root.putParameter(request -> request.name(privateName).type(ParameterType.STRING).value("priv-val"));

                EnforcementFixtures.UserCredentials publicOnly = user("us-east-1",
                        allowPolicy("ssm:GetParameters", AL2023_ARM64_ARN));
                try (SsmClient user = AwsTestClients.create(SsmClient.builder(), publicOnly.accessKeyId(),
                        Region.US_EAST_1)) {
                    SsmException denied = assertThrows(SsmException.class,
                            () -> user.getParameters(request -> request.names(AL2023_ARM64, privateName)));
                    assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
                }

                EnforcementFixtures.UserCredentials privateOnly = user("us-east-1",
                        allowPolicy("ssm:GetParameters", privateArn));
                try (SsmClient user = AwsTestClients.create(SsmClient.builder(), privateOnly.accessKeyId(),
                        Region.US_EAST_1)) {
                    SsmException denied = assertThrows(SsmException.class,
                            () -> user.getParameters(request -> request.names(AL2023_ARM64, privateName)));
                    assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
                }

                EnforcementFixtures.UserCredentials both = user("us-east-1",
                        allowPolicy("ssm:GetParameters", AL2023_ARM64_ARN, privateArn));
                try (SsmClient user = AwsTestClients.create(SsmClient.builder(), both.accessKeyId(),
                        Region.US_EAST_1)) {
                    GetParametersResponse response = user.getParameters(request -> request
                            .names(AL2023_ARM64, privateName));
                    assertEquals(List.of(), response.invalidParameters());
                    assertEquals(2, response.parameters().size());
                }
            } finally {
                root.deleteParameter(request -> request.name(privateName));
            }
        }
    }

    @Test
    void emptyAccountArnDoesNotReadPrivateParameterEvenWhenAllowedInPolicy() {
        String privateName = "/private-owned-" + UUID.randomUUID();
        String emptyAccountPrivateArn = "arn:aws:ssm:us-east-1::parameter" + privateName;
        try (SsmClient root = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            try {
                root.putParameter(request -> request.name(privateName).type(ParameterType.STRING).value("secret"));
                EnforcementFixtures.UserCredentials credentials = user("us-east-1",
                        allowPolicy("ssm:GetParameter", emptyAccountPrivateArn));
                try (SsmClient user = AwsTestClients.create(SsmClient.builder(), credentials.accessKeyId(),
                        Region.US_EAST_1)) {
                    SsmException notFound = assertThrows(SsmException.class,
                            () -> user.getParameter(request -> request.name(emptyAccountPrivateArn)));
                    assertEquals("ParameterNotFound", notFound.awsErrorDetails().errorCode());

                    SsmException deniedByName = assertThrows(SsmException.class,
                            () -> user.getParameter(request -> request.name(privateName)));
                    assertEquals("AccessDeniedException", deniedByName.awsErrorDetails().errorCode());
                }
            } finally {
                root.deleteParameter(request -> request.name(privateName));
            }
        }
    }

    @Test
    void govCloudPublicParameterAuthorizationUsesAwsUsGovPartitionAccountLessArn() {
        String govArn = "arn:aws-us-gov:ssm:us-gov-west-1::parameter" + AL2023_ARM64;
        EnforcementFixtures.UserCredentials credentials = user("us-gov-west-1",
                allowPolicy("ssm:GetParameter", govArn));
        try (SsmClient user = AwsTestClients.create(SsmClient.builder(), credentials.accessKeyId(),
                Region.US_GOV_WEST_1)) {
            Parameter byName = user.getParameter(request -> request.name(AL2023_ARM64)).parameter();
            assertEquals(govArn, byName.arn());
            assertEquals("ami-amazonlinux2023-arm64", byName.value());
            assertEquals(byName, user.getParameter(request -> request.name(govArn)).parameter());
        }
    }

    @Test
    void retainedParameterUnderAwsServiceUsesAccountOwnedAuthorizationAndNeverLeaksToPublicGrants() {
        String retainedName = "/aws/service/retained-" + UUID.randomUUID();
        String accountLessRetainedArn = "arn:aws:ssm:us-east-1::parameter" + retainedName;
        List<String> actions = List.of("ssm:GetParameter", "ssm:GetParameters", "ssm:GetParametersByPath");

        try (SsmLegacyParameterFixture retained = new SsmLegacyParameterFixture(
                storageFactory, ACCOUNT, "us-east-1", retainedName)) {
            EnforcementFixtures.UserCredentials publicOnly = user("us-east-1", allowPolicy(actions, List.of(
                    "arn:aws:ssm:us-east-1::parameter/aws/service",
                    "arn:aws:ssm:us-east-1::parameter/aws/service/*")));
            try (SsmClient user = AwsTestClients.create(SsmClient.builder(), publicOnly.accessKeyId(),
                    Region.US_EAST_1)) {
                SsmException deniedSingle = assertThrows(SsmException.class,
                        () -> user.getParameter(request -> request.name(retainedName)));
                assertEquals("AccessDeniedException", deniedSingle.awsErrorDetails().errorCode());

                SsmException deniedVersion = assertThrows(SsmException.class,
                        () -> user.getParameter(request -> request.name(retainedName + ":1")));
                assertEquals("AccessDeniedException", deniedVersion.awsErrorDetails().errorCode());

                SsmException notFoundAccountLess = assertThrows(SsmException.class,
                        () -> user.getParameter(request -> request.name(accountLessRetainedArn)));
                assertEquals("ParameterNotFound", notFoundAccountLess.awsErrorDetails().errorCode());

                SsmException deniedBatch = assertThrows(SsmException.class,
                        () -> user.getParameters(request -> request.names(retainedName)));
                assertEquals("AccessDeniedException", deniedBatch.awsErrorDetails().errorCode());

                GetParametersResponse batchAccountLess = user.getParameters(request -> request
                        .names(accountLessRetainedArn));
                assertEquals(List.of(), batchAccountLess.parameters());
                assertEquals(List.of(accountLessRetainedArn), batchAccountLess.invalidParameters());

                SsmException deniedRootPath = assertThrows(SsmException.class,
                        () -> user.getParametersByPath(request -> request.path("/aws/service").recursive(true)));
                assertEquals("AccessDeniedException", deniedRootPath.awsErrorDetails().errorCode());

                assertFalse(user.getParametersByPath(request -> request
                        .path("/aws/service/ami-amazon-linux-latest")).parameters().isEmpty());
                assertEquals("ami-amazonlinux2023-arm64", user.getParameter(request -> request
                        .name(AL2023_ARM64)).parameter().value());
            }

            EnforcementFixtures.UserCredentials accountScoped = user("us-east-1", allowPolicy(actions, List.of(
                    "arn:aws:ssm:us-east-1:" + ACCOUNT + ":parameter/aws/service",
                    "arn:aws:ssm:us-east-1:" + ACCOUNT + ":parameter/aws/service/*")));
            try (SsmClient user = AwsTestClients.create(SsmClient.builder(), accountScoped.accessKeyId(),
                    Region.US_EAST_1)) {
                assertEquals("v2", user.getParameter(request -> request.name(retainedName)).parameter().value());
                assertEquals("v1", user.getParameter(request -> request.name(retainedName + ":1")).parameter().value());
                assertEquals("v2", user.getParameter(request -> request.name(retained.arn())).parameter().value());

                GetParametersByPathResponse rootPath = user.getParametersByPath(request -> request
                        .path("/aws/service").recursive(true));
                assertTrue(rootPath.parameters().stream().anyMatch(p -> retainedName.equals(p.name())));

                SsmException deniedCatalog = assertThrows(SsmException.class,
                        () -> user.getParameter(request -> request.name(AL2023_ARM64)));
                assertEquals("AccessDeniedException", deniedCatalog.awsErrorDetails().errorCode());
            }
        }
    }

    private static String allowPolicy(String action, String... resources) {
        return allowPolicy(List.of(action), List.of(resources));
    }

    private static String allowPolicy(List<String> actions, List<String> resources) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":"
                + jsonArray(actions) + ",\"Resource\":" + jsonArray(resources) + "}]}";
    }

    private static String jsonArray(List<String> values) {
        return values.stream().map(v -> "\"" + v + "\"").collect(Collectors.joining(",", "[", "]"));
    }

    private EnforcementFixtures.UserCredentials user(String region, String policy) {
        String userName = "ssm-pub-" + UUID.randomUUID();
        String iamAuth = auth(ACCOUNT, region, "iam");
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, iamAuth, userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, iamAuth, userName, "p", policy);
        return credentials;
    }
}
