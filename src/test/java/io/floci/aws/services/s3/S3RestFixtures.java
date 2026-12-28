package io.floci.aws.services.s3;

import java.util.UUID;

import static io.restassured.RestAssured.given;

/** Buckets and objects made through unsigned S3 requests, for tests of what is done with them. */
final class S3RestFixtures {

    private S3RestFixtures() {
    }

    /** Creates a bucket whose name starts with {@code prefix} and returns the name. */
    static String createBucket(String prefix) {
        String bucket = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        given().when().put("/" + bucket).then().statusCode(200);
        return bucket;
    }

    /** Stores {@code body} as an object and returns its ETag. */
    static String putObject(String bucket, String key, String body) {
        return given().body(body).when().put("/" + bucket + "/" + key)
                .then().statusCode(200).extract().header("ETag");
    }
}
