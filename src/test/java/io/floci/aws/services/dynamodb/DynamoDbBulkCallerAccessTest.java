package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A bulk put items operation asks, for each request it makes to Amazon S3, each action the generated table gives the
 * member naming what it is on, on that resource alone: the bulk put items page's s3:ListBucket "on the bucket" and
 * s3:GetObject "on the input prefix" for the input, and s3:PutObject and s3:AbortMultipartUpload "on the output prefix"
 * for the output.
 */
class DynamoDbBulkCallerAccessTest {

    private static final String BUCKET = "arn:aws:s3:::input";
    private static final String OBJECT = "arn:aws:s3:::input/in/part-1.json";

    private final List<String> asked = new ArrayList<>();

    @Test
    void listingTheInputBucketAsksListBucketOnTheBucket() {
        allowingAll().requireAllowed(DynamoDbBulkCallerAccess.INPUT, BUCKET);

        assertEquals(List.of("s3:ListBucket on " + BUCKET), asked);
    }

    @Test
    void readingAnInputObjectAsksGetObjectOnTheObject() {
        allowingAll().requireAllowed(DynamoDbBulkCallerAccess.INPUT, OBJECT);

        assertEquals(List.of("s3:GetObject on " + OBJECT), asked);
    }

    @Test
    void writingAnOutputObjectAsksPutObjectAndAbortMultipartUploadOnTheObject() {
        allowingAll().requireAllowed(DynamoDbBulkCallerAccess.OUTPUT, OBJECT);

        assertEquals(List.of("s3:PutObject on " + OBJECT, "s3:AbortMultipartUpload on " + OBJECT), asked);
    }

    @Test
    void aRefusalIsS3sAccessDeniedWithTheRefusalAsItsMessage() {
        DynamoDbBulkCallerAccess.Caller refusing = new DynamoDbBulkCallerAccess.Caller((action, resource) -> {
            asked.add(action + " on " + resource);
            return Optional.of("User: arn:aws:iam::000000000000:user/u is not authorized to perform: " + action);
        });

        AwsException refused = assertThrows(AwsException.class,
                () -> refusing.requireAllowed(DynamoDbBulkCallerAccess.OUTPUT, OBJECT));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals("User: arn:aws:iam::000000000000:user/u is not authorized to perform: s3:PutObject",
                refused.getMessage());
        assertEquals(List.of("s3:PutObject on " + OBJECT), asked);
    }

    @Test
    void anUncheckedCallerIsAllowedEveryRequest() {
        DynamoDbBulkCallerAccess.Caller.UNCHECKED.requireAllowed(DynamoDbBulkCallerAccess.OUTPUT, OBJECT);
    }

    private DynamoDbBulkCallerAccess.Caller allowingAll() {
        return new DynamoDbBulkCallerAccess.Caller((action, resource) -> {
            asked.add(action + " on " + resource);
            return Optional.empty();
        });
    }
}
