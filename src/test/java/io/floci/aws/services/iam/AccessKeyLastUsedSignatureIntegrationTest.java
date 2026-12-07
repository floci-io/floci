package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.AccessKeyLastUsed;
import software.amazon.awssdk.services.sts.StsClient;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With signatures verified, only a request whose signature verifies is a use of the key it names: the credential
 * report documents the column as the date the key "was most recently used to sign an AWS API request".
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AccessKeyLastUsedSignatureIntegrationTest {

    @Test
    void aRequestWhoseSignatureDoesNotVerifyIsNoUse() {
        try (IamClient admin = AwsTestClients.create(IamClient.builder(), "test", "test", Region.US_EAST_1)) {
            String user = "last-used-signed-" + UUID.randomUUID().toString().substring(0, 8);
            admin.createUser(r -> r.userName(user));
            AccessKey key = admin.createAccessKey(r -> r.userName(user)).accessKey();

            try (StsClient forged = AwsTestClients.create(StsClient.builder(), key.accessKeyId(),
                    "not-the-secret-of-this-key-000000000000", Region.EU_WEST_1)) {
                AwsServiceException refused = assertThrows(AwsServiceException.class, forged::getCallerIdentity);
                assertEquals("SignatureDoesNotMatch", refused.awsErrorDetails().errorCode());
            }
            AccessKeyLastUsed unused = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.accessKeyId()))
                    .accessKeyLastUsed();
            assertNull(unused.lastUsedDate());
            assertEquals("N/A", unused.serviceName());
            assertEquals("N/A", unused.region());

            try (StsClient genuine = AwsTestClients.create(StsClient.builder(), key.accessKeyId(),
                    key.secretAccessKey(), Region.EU_WEST_1)) {
                genuine.getCallerIdentity();
            }
            AccessKeyLastUsed used = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.accessKeyId()))
                    .accessKeyLastUsed();
            assertNotNull(used.lastUsedDate());
            assertEquals("sts", used.serviceName());
            assertEquals("eu-west-1", used.region());
        }
    }
}
