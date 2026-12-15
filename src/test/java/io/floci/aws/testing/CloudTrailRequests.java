package io.floci.aws.testing;

import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

import static io.restassured.RestAssured.given;

/** CloudTrail's JSON 1.1 calls, as the integration tests send them: the action in {@code X-Amz-Target}. */
public final class CloudTrailRequests {

    private CloudTrailRequests() {
    }

    public static Response invokeCloudTrail(String action, String body) {
        return invokeCloudTrail(null, action, body);
    }

    /** As {@link #invokeCloudTrail(String, String)}, signed with {@code authorization} when it is not null. */
    public static Response invokeCloudTrail(String authorization, String action, String body) {
        RequestSpecification request = given()
                .header("X-Amz-Target", "CloudTrail_20131101." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body);
        if (authorization != null) {
            request = request.header("Authorization", authorization);
        }
        return request.when().post("/");
    }

    /**
     * Creates {@code trail}, delivering to {@code logBucket}, recording every management event and
     * the data events of {@code dataBucket}'s objects, starts it, and registers its deletion with
     * {@code cleanup}. A trail records every management event of its account: on the shared
     * emulator it would record later classes' calls unless deleted, which then runs before the
     * buckets registered earlier are emptied. Each call is signed with {@code authorization} when it
     * is not null.
     */
    public static void startS3Trail(PartitionCleanup cleanup, String authorization, String trail, String logBucket,
                                    String dataBucket) {
        succeed(authorization, "CreateTrail", "{\"Name\":\"" + trail + "\",\"S3BucketName\":\"" + logBucket + "\"}");
        cleanup.register(() -> succeed(authorization, "DeleteTrail", "{\"Name\":\"" + trail + "\"}"));
        selectS3Data(authorization, trail, dataBucket);
        succeed(authorization, "StartLogging", "{\"Name\":\"" + trail + "\"}");
    }

    /** Has {@code trail} record every management event and the data events of {@code dataBucket}'s objects. */
    public static void selectS3Data(String authorization, String trail, String dataBucket) {
        succeed(authorization, "PutEventSelectors", "{\"TrailName\":\"" + trail + "\",\"EventSelectors\":[{"
                + "\"ReadWriteType\":\"All\",\"IncludeManagementEvents\":true,\"DataResources\":[{\"Type\":"
                + "\"AWS::S3::Object\",\"Values\":[\"arn:aws:s3:::" + dataBucket + "/\"]}]}]}");
    }

    private static void succeed(String authorization, String action, String body) {
        invokeCloudTrail(authorization, action, body).then().statusCode(200);
    }
}
