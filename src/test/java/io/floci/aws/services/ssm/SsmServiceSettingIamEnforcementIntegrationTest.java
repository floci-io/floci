package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmServiceSettingIamEnforcementIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aPolicyOnTheSettingArnAllowsTheBareSettingId() {
        String account = "000000000000";
        String settingId = "/ssm/parameter-store/high-throughput-enabled";
        String arn = "arn:aws:ssm:us-east-1:" + account + ":servicesetting" + settingId;
        String userName = "ssm-setting-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(account, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), userName, "one-setting", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":["ssm:GetServiceSetting","ssm:UpdateServiceSetting","ssm:ResetServiceSetting"],
                  "Resource":"%s"}]}""".formatted(arn));

        cleanup.register(() -> {
            try (SsmClient admin = AwsTestClients.create(SsmClient.builder(), account, Region.US_EAST_1)) {
                admin.resetServiceSetting(request -> request.settingId(settingId));
            }
        });

        try (SsmClient user = AwsTestClients.create(SsmClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1)) {
            assertDoesNotThrow(() -> user.updateServiceSetting(request -> request
                    .settingId(settingId).settingValue("true")));
            assertEquals("true", user.getServiceSetting(request -> request.settingId(settingId))
                    .serviceSetting().settingValue());
            assertDoesNotThrow(() -> user.resetServiceSetting(request -> request.settingId(settingId)));

            SsmException error = assertThrows(SsmException.class, () -> user.getServiceSetting(request -> request
                    .settingId("/ssm/parameter-store/default-parameter-tier")));
            assertEquals("AccessDeniedException", error.awsErrorDetails().errorCode());
        }
    }
}
