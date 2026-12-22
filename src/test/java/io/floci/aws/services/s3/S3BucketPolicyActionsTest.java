package io.floci.aws.services.s3;

import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.testing.LocaleTestSupport.withTurkishLocale;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3BucketPolicyActionsTest {

    @ParameterizedTest
    @ValueSource(strings = {"s3:GetObject", "s3:ListBucket", "s3:TagResource", "s3:getobject", "S3:GETOBJECT",
        "s3:*", "s3:Get*", "s3:*Object", "s3:G?tObject", "*:GetObject", "*:*"})
    void namesAnActionOnABucketOrAnObject(String action) {
        assertTrue(S3BucketPolicyActions.matchesAny(action));
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3:ListAllMyBuckets", "s3:CreateJob", "s3:CreateAccessPoint", "s3:DescribeJob",
        "s3:GetStorageLensConfiguration", "s3:HeadObject", "s3:FlociUndefinedAction", "s3:Floci*",
        "sqs:SendMessage", "sqs:*", "s3express:CreateSession", "s3-object-lambda:GetObject"})
    void refusesEveryOtherAction(String action) {
        assertFalse(S3BucketPolicyActions.matchesAny(action));
    }

    @ParameterizedTest
    @ValueSource(strings = {"S3:LISTBUCKET", "s3:putinventoryconfiguration"})
    @ResourceLock(Resources.GLOBAL)
    void letterCaseDoesNotDependOnTheDefaultLocale(String action) {
        withTurkishLocale(() -> assertTrue(S3BucketPolicyActions.matchesAny(action)));
    }
}
