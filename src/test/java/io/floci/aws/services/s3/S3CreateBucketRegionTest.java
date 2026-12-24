package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code EU} is the older name of {@code eu-west-1} and S3 still accepts it as a CreateBucket
 * location constraint: "Configurations using the value EU will create a bucket in eu-west-1"
 * (CreateBucketConfiguration in the S3 API reference). The AWS SDK for .NET always sends it for
 * {@code eu-west-1}.
 */
class S3CreateBucketRegionTest {

    @Test
    void theEuConstraintCreatesTheBucketInEuWest1FromTheEuWest1Endpoint() {
        assertEquals("eu-west-1", S3Controller.bucketRegionForCreate("EU", "eu-west-1"));
        assertEquals("eu-west-1", S3Controller.bucketRegionForCreate("eu", "eu-west-1"));
    }

    @Test
    void theEuConstraintCreatesTheBucketInEuWest1FromTheGlobalEndpoint() {
        assertEquals("eu-west-1", S3Controller.bucketRegionForCreate("EU", "us-east-1"));
    }

    @Test
    void theEuConstraintIsStillRejectedByAnotherRegionalEndpoint() {
        AwsException e = assertThrows(AwsException.class,
                () -> S3Controller.bucketRegionForCreate("EU", "eu-central-1"));
        assertEquals("IllegalLocationConstraintException", e.getErrorCode());
    }

    @Test
    void aRegionConstraintStillHasToNameTheEndpointRegion() {
        assertEquals("eu-west-1", S3Controller.bucketRegionForCreate("eu-west-1", "eu-west-1"));
        AwsException e = assertThrows(AwsException.class,
                () -> S3Controller.bucketRegionForCreate("eu-west-2", "eu-west-1"));
        assertEquals("IllegalLocationConstraintException", e.getErrorCode());
    }
}
