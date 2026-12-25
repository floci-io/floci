package io.floci.aws.services.iam;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResourcePolicyScopeTest {

    private static final String BUCKET = "arn:aws:s3:::floci-bucket";
    private static final String OBJECTS = BUCKET + "/*";

    private final ResourcePolicyScope scope = ResourcePolicyScope.of("s3:PutBucketPolicy", BUCKET);

    @Test
    void anActionOfTheNamespaceIsOneTheServiceReferenceLists() {
        assertTrue(scope.namesAction("s3:GetObject"));
        assertTrue(scope.namesAction("S3:getobject"));
        assertTrue(scope.namesAction("s3:Get*"));
        assertTrue(scope.namesAction("s3:*"));
        assertTrue(scope.namesAction("*"));
        assertFalse(scope.namesAction("s3:FlociUndefinedAction"));
        assertFalse(scope.namesAction("s3:Floci*"));
        assertFalse(scope.namesAction("GetObject"));
    }

    @Test
    void anActionOfAnotherNamespaceIsRefusedUnlessThePatternCoversNamespaces() {
        assertFalse(scope.namesAction("sqs:SendMessage"));
        assertTrue(scope.namesAction("*:GetObject"));
    }

    @Test
    void aConditionKeyOfTheNamespaceIsOneTheServiceReferenceLists() {
        assertTrue(scope.namesConditionKey("s3:prefix"));
        assertTrue(scope.namesConditionKey("S3:Prefix"));
        assertTrue(scope.namesConditionKey("s3:ExistingObjectTag/env"));
        assertFalse(scope.namesConditionKey("s3:ExistingObjectTag/"));
        assertFalse(scope.namesConditionKey("s3:FlociUndefinedKey"));
        assertTrue(scope.namesConditionKey("aws:SourceIp"));
        assertTrue(scope.namesConditionKey("sqs:FlociUndefinedKey"));
    }

    @Test
    void aResourceIsTheBucketOrItsObjectsOrNoBucketOrObjectAtAll() {
        assertTrue(scope.namesResource("*"));
        assertTrue(scope.namesResource(BUCKET));
        assertTrue(scope.namesResource(OBJECTS));
        assertTrue(scope.namesResource("arn:aws:s3:::*"));
        assertTrue(scope.namesResource("arn:aws:s3:::floci-*/logs/*"));
        assertTrue(scope.namesResource("arn:aws:s3:us-east-1:111122223333:accesspoint/reports/object/*"));
        assertFalse(scope.namesResource("arn:aws:s3:::other-bucket"));
        assertFalse(scope.namesResource("arn:aws:s3:::other-bucket/*"));
        assertFalse(scope.namesResource("arn:aws-cn:s3:::floci-bucket"));
        assertFalse(scope.namesResource("arn:aws:sqs:us-east-1:111122223333:queue"));
        assertTrue(scope.namesResource("arn:aws:*:us-east-1:111122223333:queue"));
        assertFalse(scope.namesResource("floci-bucket"));
    }

    @Test
    void aStatementNamingAnActionOnNoneOfItsResourcesIsInapplicable() {
        assertTrue(scope.namesInapplicableAction(List.of("s3:GetObject"), List.of(BUCKET), false));
        assertTrue(scope.namesInapplicableAction(List.of("s3:ListBucket"), List.of(OBJECTS), false));
        assertTrue(scope.namesInapplicableAction(List.of("s3:ListBucket", "s3:GetObject"), List.of(OBJECTS), false));
        assertTrue(scope.namesInapplicableAction(List.of("s3:ListAllMyBuckets"), List.of(BUCKET), false));
        assertFalse(scope.namesInapplicableAction(List.of("s3:GetObject"), List.of(OBJECTS), false));
        assertFalse(scope.namesInapplicableAction(List.of("s3:ListBucket", "s3:GetObject"), List.of(BUCKET, OBJECTS),
                false));
        assertFalse(scope.namesInapplicableAction(List.of("s3:Get*"), List.of(BUCKET), false));
        assertFalse(scope.namesInapplicableAction(List.of("s3:GetObject"), List.of("arn:aws:s3:::*"), false));
    }

    @Test
    void aStatementNamingEveryResourceOrOneItsBucketDoesNotHoldIsNotJudged() {
        assertFalse(scope.namesInapplicableAction(List.of("s3:GetObject"), List.of("*"), false));
        assertFalse(scope.namesInapplicableAction(List.of("s3:GetObject"),
                List.of("arn:aws:s3:us-east-1:111122223333:accesspoint/reports"), false));
        assertFalse(scope.namesInapplicableAction(List.of("sqs:SendMessage"), List.of(BUCKET), false));
        assertFalse(scope.namesInapplicableAction(List.of("s3:FlociUndefinedAction"), List.of(BUCKET), false));
    }

    @Test
    void notResourceLeavesTheTypesItDoesNotCoverEveryResourceOf() {
        assertTrue(scope.namesInapplicableAction(List.of("s3:GetObject"), List.of(OBJECTS), true));
        assertFalse(scope.namesInapplicableAction(List.of("s3:ListBucket"), List.of(OBJECTS), true));
        assertFalse(scope.namesInapplicableAction(List.of("s3:GetObject"), List.of(BUCKET + "/private/*"), true));
        assertFalse(scope.namesInapplicableAction(List.of("s3:ListAllMyBuckets"), List.of(OBJECTS), true));
        assertTrue(scope.namesInapplicableAction(List.of("s3:GetObject"), List.of("arn:aws:s3:::*"), true));
        assertTrue(scope.namesInapplicableAction(List.of("s3:GetObject"), List.of(BUCKET + "/*?"), true));
    }

    @Test
    void aPatternIntersectsAFormatWhereSomeArnMatchesBoth() {
        String objects = "arn:aws:s3:::floci-bucket/${ObjectName}";
        assertTrue(ResourcePolicyScope.intersects("arn:aws:s3:::floci-bucket/*", objects));
        assertTrue(ResourcePolicyScope.intersects("arn:aws:s3:::floci-bucket/a?c", objects));
        assertTrue(ResourcePolicyScope.intersects("arn:aws:s3:::floci-*/x", objects));
        assertFalse(ResourcePolicyScope.intersects("arn:aws:s3:::floci-bucket/", objects));
        assertFalse(ResourcePolicyScope.intersects("arn:aws:s3:::floci-bucket", objects));
        assertFalse(ResourcePolicyScope.intersects("arn:aws:s3:us-east-1:111122223333:accesspoint/a",
                "arn:${Partition}:s3:::${BucketName}"));
        assertTrue(ResourcePolicyScope.intersects("arn:aws:s3:::a:b", "arn:${Partition}:s3:::${BucketName}"));
    }

    @Test
    void aPatternCoversAFormatWhenItMatchesEveryArnOfIt() {
        String objects = "arn:aws:s3:::floci-bucket/${ObjectName}";
        assertTrue(ResourcePolicyScope.covers("arn:aws:s3:::floci-bucket/*", objects));
        assertTrue(ResourcePolicyScope.covers("arn:aws:s3:::*", objects));
        assertFalse(ResourcePolicyScope.covers("arn:aws:s3:::floci-bucket/private/*", objects));
        assertFalse(ResourcePolicyScope.covers("arn:aws:s3:::floci-bucket/?", objects));
        assertTrue(ResourcePolicyScope.covers("arn:aws:s3:::floci-bucket", "arn:aws:s3:::floci-bucket"));
    }

    /** {@code *?} matches what {@code ?*} does, every key of at least one character, as every object's key is. */
    @Test
    void aRunOfWildcardsCoversAFormatWhicheverOrderItIsWrittenIn() {
        String objects = "arn:aws:s3:::floci-bucket/${ObjectName}";
        assertTrue(ResourcePolicyScope.covers("arn:aws:s3:::floci-bucket/*?", objects));
        assertTrue(ResourcePolicyScope.covers("arn:aws:s3:::floci-bucket/?*", objects));
        assertTrue(ResourcePolicyScope.covers("arn:aws:s3:::floci-bucket/**?*", objects));
        assertFalse(ResourcePolicyScope.covers("arn:aws:s3:::floci-bucket/*??", objects));
        assertFalse(ResourcePolicyScope.covers("arn:aws:s3:::floci-bucket/*?a", objects));
    }

    /** A resource a policy writes is matched a character at a time, so a long one is matched like a short one. */
    @Test
    void aLongResourceIsMatchedAgainstAFormat() {
        String objects = "arn:aws:s3:::floci-bucket/${ObjectName}";
        String key = "k".repeat(1_000_000);
        assertTrue(ResourcePolicyScope.intersects("arn:aws:s3:::floci-bucket/" + key, objects));
        assertFalse(ResourcePolicyScope.intersects("arn:aws:s3:::other-bucket/" + key, objects));
        assertFalse(ResourcePolicyScope.covers("arn:aws:s3:::floci-bucket/" + key, objects));
        assertTrue(ResourcePolicyScope.covers("arn:aws:s3:::floci-bucket/" + "*".repeat(1_000_000), objects));
    }

    @Test
    void anOperationActingOnNoOneResourceTypeHasNoScope() {
        assertThrows(IllegalStateException.class, () -> ResourcePolicyScope.of("s3:ListAllMyBuckets", BUCKET));
        assertThrows(IllegalStateException.class,
                () -> ResourcePolicyScope.of("s3:PutBucketPolicy", "arn:aws:sqs:us-east-1:111122223333:queue"));
    }
}
