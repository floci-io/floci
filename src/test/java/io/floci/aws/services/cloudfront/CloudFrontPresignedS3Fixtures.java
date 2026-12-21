package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.s3.S3Service;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.specification.RequestSpecification;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static io.restassured.RestAssured.given;

/**
 * A distribution in front of an S3 bucket, and requests presigned for the bucket's own host
 * ({@code <bucket>.s3.us-east-2.amazonaws.com}) sent to the distribution instead, the way an app hands
 * out upload URLs on its own domain.
 */
public final class CloudFrontPresignedS3Fixtures {

    public static final String REGION = "us-east-2";
    public static final String CACHING_DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad";
    public static final String CACHING_OPTIMIZED = "658327ea-f89d-4fab-a63d-7e88639e58f6";
    public static final String ALL_VIEWER = "216adef6-5c7f-47e4-b989-5492eafa07d3";
    public static final String ALL_VIEWER_EXCEPT_HOST_HEADER = "b689b0a8-53d0-40ab-baf2-68738e2966ac";
    public static final List<String> ALL_METHODS = List.of("GET", "HEAD", "OPTIONS", "PUT", "PATCH", "POST", "DELETE");
    public static final String CONTENT_TYPE = "image/png";
    private static final String CORS = """
            <CORSConfiguration><CORSRule>
              <AllowedOrigin>*</AllowedOrigin><AllowedMethod>PUT</AllowedMethod><AllowedHeader>*</AllowedHeader>
            </CORSRule></CORSConfiguration>
            """;

    private CloudFrontPresignedS3Fixtures() {
    }

    /** The kbdb upload distribution: every method, no caching, every viewer header but Host forwarded. */
    public static Distribution uploadDistribution(CloudFrontService cloudFront, S3Service s3, String bucket) {
        return distribution(cloudFront, s3, bucket, CACHING_DISABLED, ALL_VIEWER_EXCEPT_HOST_HEADER, null);
    }

    /** A bucket name unique to this run, so tests sharing one Floci never meet each other's objects. */
    public static String bucket(String purpose) {
        return "cf-presigned-" + purpose + "-" + Long.toString(System.nanoTime(), 36);
    }

    public static Distribution distribution(CloudFrontService cloudFront, S3Service s3, String bucket,
                                     String cachePolicyId, String originRequestPolicyId, String originPath) {
        return distribution(cloudFront, s3, bucket, bucket + ".s3." + REGION + ".amazonaws.com",
                cachePolicyId, originRequestPolicyId, originPath);
    }

    /** As above, with the origin's {@code DomainName} given instead of the bucket's REST endpoint. */
    public static Distribution distribution(CloudFrontService cloudFront, S3Service s3, String bucket,
                                     String originDomainName, String cachePolicyId, String originRequestPolicyId,
                                     String originPath) {
        s3.createBucket(bucket, REGION);
        s3.putBucketCors(bucket, CORS);
        Origin origin = new Origin();
        origin.setId("uploads");
        origin.setDomainName(originDomainName);
        origin.setOriginPath(originPath);
        origin.setS3OriginConfig(new LinkedHashMap<>(Map.of("OriginAccessIdentity", "")));
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId(origin.getId());
        behavior.setViewerProtocolPolicy("allow-all");
        behavior.setAllowedMethods(ALL_METHODS);
        behavior.setCachedMethods(List.of("GET", "HEAD"));
        behavior.setCachePolicyId(cachePolicyId);
        behavior.setOriginRequestPolicyId(originRequestPolicyId);
        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setOrigins(List.of(origin));
        config.setDefaultCacheBehavior(behavior);
        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        return cloudFront.createDistribution(distribution, Map.of());
    }

    public static <T extends PresignedRequest> T presign(Function<S3Presigner, T> request) {
        return presign(null, request);
    }

    /** As above, signed against {@code endpointOverride} when it is not null. */
    public static <T extends PresignedRequest> T presign(URI endpointOverride, Function<S3Presigner, T> request) {
        S3Presigner.Builder builder = S3Presigner.builder()
                .region(Region.of(REGION))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")));
        if (endpointOverride != null) {
            builder.endpointOverride(endpointOverride);
        }
        try (S3Presigner presigner = builder.build()) {
            return request.apply(presigner);
        }
    }

    /** Floci's own endpoint, as a client of Floci is configured with it: its requests are signed for Floci's host. */
    public static URI flociEndpoint() {
        return URI.create("http://localhost.floci.io:" + RestAssured.port);
    }

    /** A PUT presigned with a Content-Type, a Content-Length and {@code If-None-Match: *}, as kbdb signs it. */
    public static PresignedRequest presignPut(String bucket, String key, long contentLength) {
        return presignPut(null, bucket, key, contentLength);
    }

    /** As above, signed against {@code endpointOverride} when it is not null. */
    public static PresignedRequest presignPut(URI endpointOverride, String bucket, String key, long contentLength) {
        return presign(endpointOverride, presigner -> presigner.presignPutObject(request -> request
                .signatureDuration(Duration.ofMinutes(15))
                .putObjectRequest(PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .contentType(CONTENT_TYPE)
                        .contentLength(contentLength)
                        .ifNoneMatch("*")
                        .build())));
    }

    /**
     * A request to the distribution carrying the presigned request's signed headers but Host,
     * Content-Type and Content-Length, which the caller and the body set. No charset is appended to the
     * Content-Type, which would no longer match the signed one.
     */
    public static RequestSpecification toDistribution(Distribution distribution, PresignedRequest presigned,
                                               String... omittedHeaders) {
        return toHost(distribution.getDomainName(), presigned, omittedHeaders);
    }

    /** As above, sent to Floci under {@code host} rather than a distribution's. */
    public static RequestSpecification toHost(String host, PresignedRequest presigned, String... omittedHeaders) {
        RequestSpecification request = given()
                .config(RestAssuredConfig.config().encoderConfig(
                        EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
                .urlEncodingEnabled(false)
                .header("Host", host);
        presigned.signedHeaders().forEach((name, values) -> {
            boolean omitted = Arrays.stream(omittedHeaders).anyMatch(name::equalsIgnoreCase);
            if (!omitted && !name.equalsIgnoreCase("host") && !name.equalsIgnoreCase("content-type")
                    && !name.equalsIgnoreCase("content-length")) {
                request.header(name, values.getFirst());
            }
        });
        return request;
    }

    public static String pathAndQuery(PresignedRequest presigned) {
        URI url = URI.create(presigned.url().toString());
        return url.getRawPath() + "?" + url.getRawQuery();
    }

    /** The presigned request with the last character of its signature changed. */
    public static String withTamperedSignature(PresignedRequest presigned) {
        String target = pathAndQuery(presigned);
        int at = target.indexOf("X-Amz-Signature=") + "X-Amz-Signature=".length();
        int end = target.indexOf('&', at) < 0 ? target.length() : target.indexOf('&', at);
        char last = target.charAt(end - 1);
        return target.substring(0, end - 1) + (last == '0' ? '1' : '0') + target.substring(end);
    }
}
