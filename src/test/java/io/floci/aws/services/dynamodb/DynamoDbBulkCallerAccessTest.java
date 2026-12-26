package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A bulk put items operation asks, for each request it makes to Amazon S3, each action the generated table gives the
 * member naming what it is on, on that resource alone: the bulk put items page's s3:ListBucket "on the bucket" and
 * s3:GetObject "on the input prefix" for the input, and s3:PutObject and s3:AbortMultipartUpload "on the output prefix"
 * for the output. For those it asks the requests S3 makes to AWS KMS as its caller, on the KMS key the object is read
 * or written under: kms:Decrypt for a GetObject, kms:GenerateDataKey for a PutObject.
 */
class DynamoDbBulkCallerAccessTest {

    private static final String BUCKET = "arn:aws:s3:::input";
    private static final String OBJECT = "arn:aws:s3:::input/in/part-1.json";
    private static final S3Service.NamedKmsKey KEY = new S3Service.NamedKmsKey("alias/data", "111122223333",
            "us-east-1", "input", "in/part-1.json", false, Map.of());
    private static final JsonNode KEY_REQUEST = JsonNodeFactory.instance.objectNode().put("KeyId", "alias/data");

    private final List<String> asked = new ArrayList<>();
    private int keysLooked;

    @Test
    void listingTheInputBucketAsksListBucketOnTheBucket() {
        allowingAll().requireAllowed(DynamoDbBulkCallerAccess.INPUT, BUCKET);

        assertEquals(List.of("s3:ListBucket on " + BUCKET), asked);
    }

    @Test
    void readingAnInputObjectAsksGetObjectOnTheObjectAndDecryptOnItsKey() {
        DynamoDbBulkCallerAccess.Caller caller = allowingAll();

        caller.requireAllowed(DynamoDbBulkCallerAccess.INPUT, OBJECT);
        caller.requireKeyAllowed(DynamoDbBulkCallerAccess.INPUT, OBJECT, looking(KEY));

        assertEquals(List.of("s3:GetObject on " + OBJECT,
                "kms:Decrypt on alias/data in 111122223333 us-east-1 sending " + KEY_REQUEST), asked);
    }

    @Test
    void writingAnOutputObjectAsksPutObjectAndAbortMultipartUploadOnTheObjectAndGenerateDataKeyOnItsKey() {
        DynamoDbBulkCallerAccess.Caller caller = allowingAll();

        caller.requireAllowed(DynamoDbBulkCallerAccess.OUTPUT, OBJECT);
        caller.requireKeyAllowed(DynamoDbBulkCallerAccess.OUTPUT, OBJECT, looking(KEY));

        assertEquals(List.of("s3:PutObject on " + OBJECT, "s3:AbortMultipartUpload on " + OBJECT,
                "kms:GenerateDataKey on alias/data in 111122223333 us-east-1 sending " + KEY_REQUEST), asked);
        assertEquals(1, keysLooked);
    }

    /** An object under no KMS key has S3 ask KMS nothing; a bucket's request has no key looked up at all. */
    @Test
    void anObjectUnderNoKeyAsksNothingOfKmsAndABucketNoKey() {
        allowingAll().requireKeyAllowed(DynamoDbBulkCallerAccess.INPUT, OBJECT, looking(null));
        allowingAll().requireKeyAllowed(DynamoDbBulkCallerAccess.INPUT, BUCKET, looking(KEY));

        assertEquals(List.of(), asked);
        assertEquals(1, keysLooked);
    }

    @Test
    void aRefusalIsS3sAccessDeniedWithTheRefusalAsItsMessage() {
        DynamoDbBulkCallerAccess.Caller refusing = new DynamoDbBulkCallerAccess.Caller((action, resource) -> {
            asked.add(action + " on " + resource);
            return Optional.of("User: arn:aws:iam::000000000000:user/u is not authorized to perform: " + action);
        }, IamEnforcementFilter.ForwardedRequestCheck.UNCHECKED, (context, key) -> null);

        AwsException refused = assertThrows(AwsException.class,
                () -> refusing.requireAllowed(DynamoDbBulkCallerAccess.OUTPUT, OBJECT));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals("User: arn:aws:iam::000000000000:user/u is not authorized to perform: s3:PutObject",
                refused.getMessage());
        assertEquals(List.of("s3:PutObject on " + OBJECT), asked);
    }

    /** A key use KMS refuses is S3's AccessDenied too. */
    @Test
    void aRefusedKeyUseIsS3sAccessDeniedWithTheRefusalAsItsMessage() {
        DynamoDbBulkCallerAccess.Caller refusing = new DynamoDbBulkCallerAccess.Caller((action, resource) -> {
            asked.add(action + " on " + resource);
            return Optional.empty();
        }, (use, name, account, region, request) -> Optional.of("not authorized to perform: " + use.action()),
                (context, key) -> KEY_REQUEST);

        AwsException refused = assertThrows(AwsException.class,
                () -> refusing.requireKeyAllowed(DynamoDbBulkCallerAccess.OUTPUT, OBJECT, looking(KEY)));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals("not authorized to perform: kms:GenerateDataKey", refused.getMessage());
    }

    /** With nothing to decide, as with IAM enforcement off, no key is looked up for a read or a write. */
    @Test
    void anUncheckedCallerIsAllowedEveryRequestAndLooksNoKeyUp() {
        DynamoDbBulkCallerAccess.Caller.UNCHECKED.requireAllowed(DynamoDbBulkCallerAccess.OUTPUT, OBJECT);
        DynamoDbBulkCallerAccess.Caller.UNCHECKED.requireKeyAllowed(DynamoDbBulkCallerAccess.INPUT, OBJECT,
                looking(KEY));
        DynamoDbBulkCallerAccess.Caller.UNCHECKED.requireKeyAllowed(DynamoDbBulkCallerAccess.OUTPUT, OBJECT,
                looking(KEY));

        assertEquals(0, keysLooked);
    }

    private DynamoDbBulkCallerAccess.Caller allowingAll() {
        return new DynamoDbBulkCallerAccess.Caller((action, resource) -> {
            asked.add(action + " on " + resource);
            return Optional.empty();
        }, (use, name, account, region, request) -> {
            asked.add(use.action() + " on " + name + " in " + account + " " + region + " sending " + request);
            return Optional.empty();
        }, (context, key) -> KEY_REQUEST);
    }

    /** {@code key}, counting each time it is looked up. */
    private Supplier<S3Service.NamedKmsKey> looking(S3Service.NamedKmsKey key) {
        return () -> {
            keysLooked++;
            return key;
        };
    }
}
