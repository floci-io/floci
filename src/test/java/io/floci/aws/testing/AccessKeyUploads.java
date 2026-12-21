package io.floci.aws.testing;

import io.floci.aws.core.common.auth.SigV4RequestValidator;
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
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;

import static io.restassured.RestAssured.given;

/**
 * The S3 uploads a browser makes with an access key, in us-east-1: a PUT through a presigned URL, the CORS preflight
 * that goes before it, and a POST form whose policy the key signs.
 */
public final class AccessKeyUploads {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private AccessKeyUploads() {
    }

    /** A path-style URL presigned with the key for a PUT of {@code objectKey}, valid ten minutes. */
    public static URI presignedPut(String accessKeyId, String secret, String bucket, String objectKey) {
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
    public static Response preflight(URI url, String method) {
        return given().urlEncodingEnabled(false)
                .header("Origin", "http://www.example.com")
                .header("Access-Control-Request-Method", method)
                .options(url);
    }

    public static Response put(URI url) {
        return given().urlEncodingEnabled(false)
                .body("uploaded through a presigned URL".getBytes(StandardCharsets.UTF_8))
                .put(url);
    }

    /** A browser POST upload of {@code objectKey}, its policy signed with {@code secret}. */
    public static Response postUpload(String bucket, String objectKey, String accessKeyId, String secret) {
        Instant now = Instant.now();
        String date = DATE.format(now);
        String policy = Base64.getEncoder().encodeToString("""
                {"expiration":"%s","conditions":[{"bucket":"%s"},{"key":"%s"}]}
                """.formatted(now.plus(Duration.ofHours(1)), bucket, objectKey).getBytes(StandardCharsets.UTF_8));
        String signature;
        try {
            signature = HexFormat.of().formatHex(SigV4RequestValidator.hmacSha256(
                    SigV4RequestValidator.deriveSigningKey(secret, date, "us-east-1", "s3"), policy));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return given()
                .multiPart("key", objectKey)
                .multiPart("policy", policy)
                .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
                .multiPart("x-amz-credential", accessKeyId + "/" + date + "/us-east-1/s3/aws4_request")
                .multiPart("x-amz-date", AMZ_DATE.format(now))
                .multiPart("x-amz-signature", signature)
                .multiPart("file", objectKey, "uploaded through a POST form".getBytes(StandardCharsets.UTF_8),
                        "text/plain")
                .post("/" + bucket);
    }
}
