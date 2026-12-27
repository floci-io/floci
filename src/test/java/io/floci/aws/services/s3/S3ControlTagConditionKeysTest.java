package io.floci.aws.services.s3;

import io.floci.aws.core.common.RequestSigning;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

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

    /**
     * The pages' "REST-QUERY-STRING is the s3:authType value for query strings, and POST is the s3:authType value for
     * POST", "\"AWS4-HMAC-SHA256\" identifies Signature Version 4", and of a request signed in its Authorization header
     * "you can use either AWS Signature Version 4 or AWS Signature Version 4A".
     */
    @Test
    void theSigningKeysComeFromTheTable() {
        Map<String, S3ControlTagConditionKeys.SigningKey> signing = S3ControlTagConditionKeys.signingKeys();
        assertEquals(Map.of(RequestSigning.AUTHORIZATION_HEADER, "REST-HEADER", RequestSigning.QUERY_STRING,
                "REST-QUERY-STRING", RequestSigning.POST_FORM, "POST"), signing.get("s3:authType").values());
        assertEquals(TimeUnit.MILLISECONDS, signing.get("s3:signatureAge").unit());
        assertEquals("x-amz-content-sha256", signing.get("s3:x-amz-content-sha256").header());
        assertEquals(Set.of("x-amz-content-sha256"), S3ControlTagConditionKeys.signingHeaders());
        assertEquals(Map.of("4", "AWS4-HMAC-SHA256", "4A", "AWS4-ECDSA-P256-SHA256"),
                signing.get("s3:x-amz-content-sha256").signatureVersions());
        assertEquals(Map.of("2", "AWS", "4", "AWS4-HMAC-SHA256"), signing.get("s3:signatureversion").values());
        assertTrue(S3ControlTagConditionKeys.takes("s3:GetObject", "s3:authType"));
        assertFalse(S3ControlTagConditionKeys.takes("s3:GetBucketObjectLockConfiguration", "s3:x-amz-content-sha256"));
    }

    /**
     * The guide's note on the existing-object-tag key: "you cannot create a policy to grant or deny a user permissions
     * to delete or overwrite an object based on its existing tags".
     */
    @Test
    void theExistingObjectTagKeyComesFromTheTableUnreadByAnOverwriteOrADeletion() {
        assertEquals("s3:ExistingObjectTag/<key>", S3ControlTagConditionKeys.EXISTING_OBJECT_TAG);
        assertEquals("s3:ExistingObjectTag/", S3ControlTagConditionKeys.EXISTING_OBJECT_TAG_PREFIX);
        assertFalse(S3ControlTagConditionKeys.EXISTING_OBJECT_TAG_ON_OVERWRITE_OR_DELETE);
    }

    @Test
    void noActionTakesARequestTagKeyFromThisTable() {
        assertFalse(S3ControlTagConditionKeys.takes("s3:TagResource", "aws:RequestTag/${TagKey}"));
        assertFalse(S3ControlTagConditionKeys.takes("s3:UntagResource", "aws:TagKeys"));
    }
}
