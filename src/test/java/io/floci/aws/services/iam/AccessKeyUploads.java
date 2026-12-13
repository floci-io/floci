package io.floci.aws.services.iam;

import io.restassured.RestAssured;
import io.restassured.response.Response;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static io.restassured.RestAssured.given;

/**
 * The S3 uploads a browser makes with an access key, in us-east-1: a PUT through a presigned URL and the CORS preflight
 * that goes before it.
 */
final class AccessKeyUploads {

    private AccessKeyUploads() {
    }

    /** A path-style URL presigned with the key for a PUT of {@code objectKey}, valid ten minutes. */
    static URI presignedPut(String accessKeyId, String secret, String bucket, String objectKey) {
        try (S3Presigner presigner = S3Presigner.builder()
                .region(Region.US_EAST_1)
                .endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKeyId, secret)))
                .build()) {
            return URI.create(presigner.presignPutObject(r -> r
                    .signatureDuration(Duration.ofMinutes(10))
                    .putObjectRequest(o -> o.bucket(bucket).key(objectKey))).url().toString());
        }
    }

    /** The preflight a browser sends to {@code url} before a cross-origin {@code method}. */
    static Response preflight(URI url, String method) {
        return given().urlEncodingEnabled(false)
                .header("Origin", "http://www.example.com")
                .header("Access-Control-Request-Method", method)
                .options(url);
    }

    static Response put(URI url) {
        return given().urlEncodingEnabled(false)
                .body("uploaded through a presigned URL".getBytes(StandardCharsets.UTF_8))
                .put(url);
    }
}
