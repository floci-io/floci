package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FailedBatchBucketAccessTest {

    @Test
    void nothingIsCheckedWithIamEnforcementOff() {
        EmulatorConfig config = mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        S3Service s3Service = mock(S3Service.class);

        Optional<String> refusal = new FailedBatchBucketAccess(config, roleAccess, s3Service).writeRefusal(
                "arn:aws:iam::000000000000:role/unknown", "arn:aws:s3:::failures", "aws/lambda/esm-1/record", "us-east-1");

        assertEquals(Optional.empty(), refusal);
        verifyNoInteractions(roleAccess, s3Service);
    }
}
