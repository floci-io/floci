package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class S3RequestsTest {

    @Test
    void aRequestOnAnObjectIsTheOperationItsMethodRoutesTo() {
        assertEquals("GetObject", S3Requests.objectRead("b", "a/key.csv"));
        assertEquals("HeadObject", S3Requests.objectRequest("HEAD", "b", "a/key.csv"));
        assertEquals("GetObject", S3Requests.objectRequest("GET", "b", "a/key.csv"));
        assertEquals("PutObject", S3Requests.objectWrite("b", "a/key.csv"));
        assertEquals("DeleteObject", S3Requests.objectDelete("b", "a/key.csv"));
        assertEquals("AbortMultipartUpload", S3Requests.uploadAbort("b", "a/key.csv", "upload"));
    }

    @Test
    void aListingOfABucketIsTheOperationAGetOfTheBucketRoutesTo() {
        assertEquals("ListObjects", S3Requests.listing("b", "logs/"));
        assertEquals("ListObjects", S3Requests.listing("b", null));
    }

    @Test
    void eachOperationIsAuthorizedAsTheActionTheTableGivesIt() {
        assertEquals("s3:GetObject", S3Requests.action(S3Requests.objectRead("b", "k")));
        assertEquals("s3:PutObject", S3Requests.action(S3Requests.objectWrite("b", "k")));
        assertEquals("s3:DeleteObject", S3Requests.action(S3Requests.objectDelete("b", "k")));
        assertEquals("s3:ListBucket", S3Requests.action(S3Requests.listing("b", "p/")));
        assertEquals("s3:ListObjects", S3Requests.entry("ListObjects"));
    }
}
