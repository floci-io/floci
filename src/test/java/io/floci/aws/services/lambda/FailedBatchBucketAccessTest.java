package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    /** An object's ARN fits the format of a bucket's, whose name takes any value, and is the object's alone. */
    @Test
    void eachActionIsCheckedOnTheArnOfItsOwnResourceInWhicheverOrderTheyAreGiven() {
        String bucket = "arn:aws:s3:::failures";
        for (String object : List.of(bucket + "/record", bucket + "/aws/lambda/esm-1/shard/2026/12/23/record")) {
            for (List<String> written : List.of(List.of(bucket, object), List.of(object, bucket))) {
                Map<String, String> checked = IamAuthorizedActions.onFailureDestinationRoleActions("s3").stream()
                        .collect(Collectors.toMap(IamAuthorizedActions.DestinationAction::action,
                                needed -> FailedBatchBucketAccess.checkedOn(needed, written)));

                assertEquals(Map.of("s3:PutObject", object, "s3:ListBucket", bucket), checked);
            }
        }
    }

    @Test
    void anActionOnNoneOrSeveralOfTheArnsIsNotChecked() {
        IamAuthorizedActions.DestinationAction list =
                IamAuthorizedActions.onFailureDestinationRoleActions("s3").getLast();

        assertThrows(IllegalStateException.class,
                () -> FailedBatchBucketAccess.checkedOn(list, List.of("arn:aws:s3:::failures/record")));
        assertThrows(IllegalStateException.class,
                () -> FailedBatchBucketAccess.checkedOn(list, List.of("arn:aws:s3:::a", "arn:aws:s3:::b")));
    }
}
