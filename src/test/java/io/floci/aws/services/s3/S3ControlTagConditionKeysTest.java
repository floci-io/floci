package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3ControlTagConditionKeysTest {

    @Test
    void resourceAccountCoverageComesFromTheActionTable() {
        assertTrue(S3ControlTagConditionKeys.takes("s3:GetObject", "s3:ResourceAccount"));
        assertTrue(S3ControlTagConditionKeys.takes("s3:PutObject", "s3:ResourceAccount"));
        assertTrue(S3ControlTagConditionKeys.takes("s3:ListBucket", "s3:ResourceAccount"));
        assertFalse(S3ControlTagConditionKeys.takes("s3:PutAccessPointPublicAccessBlock", "s3:ResourceAccount"));
        assertFalse(S3ControlTagConditionKeys.takes("s3:AllowVendedLogDeliveryForResource", "s3:ResourceAccount"));
        assertFalse(S3ControlTagConditionKeys.takes(null, "s3:ResourceAccount"));
    }

    @Test
    void noActionTakesARequestTagKeyFromThisTable() {
        assertFalse(S3ControlTagConditionKeys.takes("s3:TagResource", "aws:RequestTag/${TagKey}"));
        assertFalse(S3ControlTagConditionKeys.takes("s3:UntagResource", "aws:TagKeys"));
    }
}
