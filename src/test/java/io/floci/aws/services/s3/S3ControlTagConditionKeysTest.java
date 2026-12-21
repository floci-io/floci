package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    /** The S3 user guide's "You can use either the aws:ResourceAccount or s3:ResourceAccount condition key". */
    @Test
    void theKeysTheGuideEquatesWithAGlobalKeyComeFromTheTable() {
        assertEquals(Map.of("s3:ResourceAccount", "aws:ResourceAccount"), S3ControlTagConditionKeys.equatedKeys());
    }

    @Test
    void noActionTakesARequestTagKeyFromThisTable() {
        assertFalse(S3ControlTagConditionKeys.takes("s3:TagResource", "aws:RequestTag/${TagKey}"));
        assertFalse(S3ControlTagConditionKeys.takes("s3:UntagResource", "aws:TagKeys"));
    }
}
