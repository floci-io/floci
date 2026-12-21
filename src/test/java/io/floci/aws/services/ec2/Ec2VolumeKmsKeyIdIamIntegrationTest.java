package io.floci.aws.services.ec2;

import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;

import java.net.URI;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * An encrypted volume's key is resolved to its ARN through KMS only for a volume being made. A launch's authorization
 * builds the volumes it would make, to check {@code ec2:Encrypted} on each, and a dry run stops there: KMS is not read,
 * so the dry run doesn't make the Region's AWS-managed keys.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2VolumeKmsKeyIdIamIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @InjectSpy
    KmsService kms;

    @Test
    void aDryRunLaunchOfAnEncryptedVolumeLeavesKmsAlone() throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "volkey-", "volkey", allow("\"ec2:*\"", "*"));
                Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            Ec2Exception dryRun = assertThrows(Ec2Exception.class,
                    () -> ec2.runInstances(r -> r.dryRun(true).imageId("ami-12345678").instanceType("t3.micro")
                            .minCount(1).maxCount(1).blockDeviceMappings(b -> b.deviceName("/dev/sdf")
                                    .ebs(e -> e.volumeSize(1).encrypted(true)))));
            assertEquals("DryRunOperation", dryRun.awsErrorDetails().errorCode());
            verify(kms, never()).findKeyArn(any(), any());

            // A volume being made reads it, so the check above is not passing for want of a call at all.
            String volumeId = ec2.createVolume(r -> r.availabilityZone("us-east-1a").size(1).encrypted(true))
                    .volumeId();
            try {
                verify(kms).findKeyArn(anyString(), anyString());
            } finally {
                ec2.deleteVolume(r -> r.volumeId(volumeId));
            }
        }
    }
}
