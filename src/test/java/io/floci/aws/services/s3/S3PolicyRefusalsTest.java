package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ResourcePolicyScope;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The size S3 limits a bucket policy to, and its answer to one past it, as the S3 user guide and AWS's evaluation
 * suite give them.
 */
class S3PolicyRefusalsTest {

    private static final String BUCKET = "sized-policies";
    private static final String GRANT = """
            {"Sid":"Padded","Effect":"Allow","Principal":{"AWS":"arn:aws:iam::111122223333:root"},\
            "Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/%s"}""";

    @TempDir
    Path tempDir;

    /** The limit the suite's checks give PutBucketPolicy is the guide's "Bucket policies are limited to 20 KB". */
    @Test
    void putBucketPolicyRefusesAPolicyPastTheSizeTheGuideGivesBucketPolicies() throws IOException {
        JsonNode table;
        try (InputStream in = S3PolicyRefusals.class.getClassLoader().getResourceAsStream(S3PolicyRefusals.RESOURCE)) {
            table = JacksonConfig.jsonMapper().readTree(in);
        }
        int bucketKilobytes = 0;
        for (JsonNode limit : table.path("limits")) {
            if ("bucket".equals(limit.path("kind").asString())) {
                bucketKilobytes = limit.path("kilobytes").asInt();
            }
        }
        S3PolicyRefusals.Refusal refusal = S3PolicyRefusals.refusal("PutBucketPolicy").orElseThrow();

        assertEquals(bucketKilobytes * 1024, refusal.limit());
        assertEquals("MalformedPolicy", refusal.code());
        assertEquals("Normalized policy document exceeds the maximum allowed size of 20480 bytes", refusal.worded());
        assertTrue(S3PolicyRefusals.refusal("PutAccessPointPolicy").isEmpty());
    }

    @Test
    void aDocumentIsMeasuredWithoutTheWhitespaceBetweenItsTokens() {
        assertEquals(11, S3PolicyRefusals.normalizedSize("{ \"a\" :\t[ 1 ,\r\n2 ] }"));
        assertEquals(16, S3PolicyRefusals.normalizedSize("{\"a b\":\"c \\\" d\"}"));
        assertEquals(12, S3PolicyRefusals.normalizedSize("{\"é\": \"€\"}"));
    }

    /**
     * An indented policy of over 25 KB whose JSON without its whitespace is 20000 bytes is stored, and one of 21504
     * bytes is refused, the stored policy left as it was, as the suite's check
     * bucket-policy-size-limit-ignores-whitespace-and-rejects-an-oversized-document records.
     */
    @Test
    void aBucketPolicyIsJudgedByItsNormalizedSize() {
        S3Service s3Service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("s3"),
                false);
        s3Service.createBucket(BUCKET, "us-east-1");
        String fitting = policyOf(20000);
        String indented = fitting.replace(",", ",\n        ").replace("{", "{\n    ");
        assertTrue(indented.length() > 25 * 1024);
        assertEquals(20000, S3PolicyRefusals.normalizedSize(indented));

        s3Service.putBucketPolicy("s3:PutBucketPolicy", BUCKET, indented);
        AwsException refused = assertThrows(AwsException.class,
                () -> s3Service.putBucketPolicy("s3:PutBucketPolicy", BUCKET, policyOf(21 * 1024)));

        assertEquals("MalformedPolicy", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("Normalized policy document exceeds the maximum allowed size of 20480 bytes",
                refused.getMessage());
        assertEquals(indented, s3Service.getBucketPolicy(BUCKET));
    }

    /**
     * S3 locates a statement refused for an action acting on none of its resources by the action and the statement's
     * Sid, as AWS's emulator records AWS sending it; a statement naming no Sid is refused without the detail, S3 naming
     * it by a stand-in the recordings give for one statement only.
     */
    @Test
    void aStatementRefusedForAnActionIsLocatedByTheActionAndItsSid() {
        assertEquals("Action \"{action}\" in Statement \"{sid}\"", S3PolicyRefusals.detail("s3", "PutBucketPolicy",
                "MalformedPolicy", "Action does not apply to any resource(s) in statement").orElseThrow().template());
        assertTrue(S3PolicyRefusals.detail("s3", "PutBucketPolicy", "MalformedPolicy",
                "Statement is missing required element").isEmpty());
        S3Service s3Service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("s3"),
                false);
        s3Service.createBucket(BUCKET, "us-east-1");
        String statement = """
                {"Version":"2012-10-17","Statement":[{%s"Effect":"Allow",\
                "Principal":{"AWS":"arn:aws:iam::111122223333:root"},"Action":"s3:GetObject",\
                "Resource":"arn:aws:s3:::%s"}]}""";

        AwsException named = assertThrows(AwsException.class,
                () -> s3Service.putBucketPolicy("s3:PutBucketPolicy", BUCKET,
                        statement.formatted("\"Sid\":\"AllowTheRead\",", BUCKET)));
        AwsException unnamed = assertThrows(AwsException.class,
                () -> s3Service.putBucketPolicy("s3:PutBucketPolicy", BUCKET, statement.formatted("", BUCKET)));

        assertEquals("Action does not apply to any resource(s) in statement", named.getMessage());
        assertEquals(Map.of("Detail", "Action \"s3:GetObject\" in Statement \"AllowTheRead\""),
                named.getExtendedData());
        assertEquals("Action does not apply to any resource(s) in statement", unnamed.getMessage());
        assertNull(unnamed.getExtendedData());
    }

    /**
     * S3 Control locates an access point policy refused for its action, its resource or its principal by the value it
     * refused, as AWS's evaluation suite recorded it answering; the principal's type is recorded for {@code AWS}
     * principals only, so its case is not told.
     */
    @Test
    void anAccessPointPolicyRefusalIsLocatedByTheValueRefused() {
        assertEquals("{action}", S3PolicyRefusals.detail("s3control", "PutAccessPointPolicy", "MalformedPolicy",
                "Policy has invalid action").orElseThrow().template());
        assertEquals("{resource}", S3PolicyRefusals.detail("s3control", "PutAccessPointPolicy", "MalformedPolicy",
                "Policy has invalid resource").orElseThrow().template());
        assertEquals("\"{principal_type}\" : \"{principal}\"", S3PolicyRefusals.detail("s3control",
                "PutAccessPointPolicy", "MalformedPolicy", "Invalid principal in policy").orElseThrow().template());
        assertEquals(Set.of("principal_type"), S3PolicyRefusals.detail("s3control", "PutAccessPointPolicy",
                "MalformedPolicy", "Invalid principal in policy").orElseThrow().uncased());
        assertEquals(Set.of(), S3PolicyRefusals.detail("s3", "PutBucketPolicy", "MalformedPolicy",
                "Invalid principal in policy").orElseThrow().uncased());
        assertTrue(S3PolicyRefusals.detail("s3", "PutAccessPointPolicy", "MalformedPolicy",
                "Policy has invalid action").isEmpty());
    }

    /**
     * S3 locates a bucket policy refused for its action, its resource or its principal by the value it refused, as
     * AWS's evaluation suite recorded it answering, the principal's type in capitals
     * ({@code "SERVICE" : "cloudfront"}); a group is refused as no principal a policy can name.
     */
    @Test
    void aBucketPolicyRefusalIsLocatedByTheValueRefusedThePrincipalTypeInCapitals() {
        assertEquals("{action}", S3PolicyRefusals.detail("s3", "PutBucketPolicy", "MalformedPolicy",
                "Policy has invalid action").orElseThrow().template());
        assertEquals("{resource}", S3PolicyRefusals.detail("s3", "PutBucketPolicy", "MalformedPolicy",
                "Policy has invalid resource").orElseThrow().template());
        assertEquals("\"{PRINCIPAL_TYPE}\" : \"{principal}\"", S3PolicyRefusals.detail("s3", "PutBucketPolicy",
                "MalformedPolicy", "Invalid principal in policy").orElseThrow().template());
        S3Service s3Service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("s3"),
                false);
        s3Service.createBucket(BUCKET, "us-east-1");
        String statement = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},\
                "Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*"}]}""";

        AwsException role = assertThrows(AwsException.class, () -> s3Service.putBucketPolicy("s3:PutBucketPolicy",
                BUCKET, statement.formatted("arn:aws:iam::111122223333:role/missing", BUCKET)));
        AwsException group = assertThrows(AwsException.class, () -> s3Service.putBucketPolicy("s3:PutBucketPolicy",
                BUCKET, statement.formatted("arn:aws:iam::111122223333:group/readers", BUCKET)));

        assertEquals(Map.of("Detail", "\"AWS\" : \"arn:aws:iam::111122223333:role/missing\""),
                role.getExtendedData());
        assertEquals("Invalid principal in policy", group.getMessage());
        assertEquals(Map.of("Detail", "\"AWS\" : \"arn:aws:iam::111122223333:group/readers\""),
                group.getExtendedData());
    }

    /**
     * A bucket policy naming a CloudFront origin access identity is resolved by asking whether it exists, which
     * S3Service answers from CloudFront, and one that does not is refused ("S3 resolves an origin-access-identity
     * principal against CloudFront: an unknown one is MalformedPolicy", as a check of AWS's evaluation suite asserts).
     */
    @Test
    void aBucketPolicyNamingAnOriginAccessIdentityCloudFrontDoesNotHoldIsRefused() {
        String statement = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
                "Principal":{"AWS":"arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity %s"},\
                "Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*"}]}""";
        ResourcePolicyScope scope = ResourcePolicyScope.of(S3ObjectActions.forOperation("PutBucketPolicy"),
                S3ResourceArns.bucket("aws", BUCKET));
        Predicate<String> cloudFrontHolds =
                "arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity E2EXAMPLE"::equals;

        assertDoesNotThrow(() -> S3BucketPolicyValidator.validate(statement.formatted("E2EXAMPLE", BUCKET), scope,
                cloudFrontHolds));
        AwsException unknown = assertThrows(AwsException.class, () -> S3BucketPolicyValidator.validate(
                statement.formatted("EUNKNOWN", BUCKET), scope, cloudFrontHolds));

        assertEquals("MalformedPolicy", unknown.getErrorCode());
        assertEquals("Invalid principal in policy", unknown.getMessage());
        assertEquals(Map.of("Detail",
                "\"AWS\" : \"arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity EUNKNOWN\""),
                unknown.getExtendedData());
    }

    @Test
    void aTableGivingADetailTwiceOrWithoutItsMessageIsABuildDefect() {
        String detail = "{\"service\":\"s3\",\"operation\":\"PutBucketPolicy\",\"code\":\"MalformedPolicy\","
                + "\"message\":%s,\"detail\":\"d {action}\"}";
        assertEquals(Map.of(List.of("s3", "PutBucketPolicy", "MalformedPolicy", "m"),
                        new S3PolicyRefusals.Detail("d {action}", Set.of())),
                S3PolicyRefusals.details(JacksonConfig.jsonMapper().readTree(
                        "{\"details\":[" + detail.formatted("\"m\"") + "]}")));
        assertThrows(IllegalStateException.class,
                () -> S3PolicyRefusals.details(JacksonConfig.jsonMapper().readTree("{\"details\":[]}")));
        assertThrows(IllegalStateException.class, () -> S3PolicyRefusals.details(JacksonConfig.jsonMapper()
                .readTree("{\"details\":[{\"code\":\"MalformedPolicy\",\"message\":\"m\",\"detail\":\"d\"}]}")));
        assertThrows(IllegalStateException.class, () -> S3PolicyRefusals.details(JacksonConfig.jsonMapper()
                .readTree("{\"details\":[" + detail.replace("\"service\":\"s3\",", "").formatted("\"m\"") + "]}")));
        assertThrows(IllegalStateException.class, () -> S3PolicyRefusals.details(JacksonConfig.jsonMapper()
                .readTree("{\"details\":[" + detail.formatted("1") + "]}")));
        assertThrows(IllegalStateException.class, () -> S3PolicyRefusals.details(JacksonConfig.jsonMapper()
                .readTree("{\"details\":[" + detail.formatted("\"m\"") + "," + detail.formatted("\"m\"") + "]}")));
        String uncased = detail.formatted("\"m\"").replace("}\"}", "}\",\"uncased\":[%s]}");
        assertEquals(Set.of("action"), S3PolicyRefusals.details(JacksonConfig.jsonMapper()
                .readTree("{\"details\":[" + uncased.formatted("\"action\"") + "]}")).values().iterator().next()
                .uncased());
        assertThrows(IllegalStateException.class, () -> S3PolicyRefusals.details(JacksonConfig.jsonMapper()
                .readTree("{\"details\":[" + uncased.formatted("\"sid\"") + "]}")));
    }

    @Test
    void aTableGivingARefusalWithoutItsLimitOrAnOperationTwiceIsABuildDefect() throws IOException {
        String refusal = "{\"operation\":\"PutBucketPolicy\",\"code\":\"MalformedPolicy\",\"message\":\"m {limit}\","
                + "\"limit\":%s}";
        assertEquals(Map.of("PutBucketPolicy", new S3PolicyRefusals.Refusal("MalformedPolicy", "m {limit}", 5)),
                S3PolicyRefusals.refusals(table("[" + refusal.formatted("5") + "]")));
        assertThrows(IllegalStateException.class, () -> S3PolicyRefusals.refusals(table("[]")));
        assertThrows(IllegalStateException.class,
                () -> S3PolicyRefusals.refusals(table("[" + refusal.formatted("\"5\"") + "]")));
        assertThrows(IllegalStateException.class, () -> S3PolicyRefusals.refusals(
                table("[" + refusal.formatted("5") + "," + refusal.formatted("6") + "]")));
        assertFalse(new S3PolicyRefusals.Refusal("c", "m", 7).refuses("{ \"a\" : 1 }"));
        assertTrue(new S3PolicyRefusals.Refusal("c", "m", 6).refuses("{ \"a\" : 1 }"));
    }

    private static JsonNode table(String refusals) {
        return JacksonConfig.jsonMapper().readTree("{\"refusals\":" + refusals + "}");
    }

    /** A bucket policy granting this account's root GetObject on padding prefixes, exactly {@code bytes} compact. */
    private static String policyOf(int bytes) {
        String head = "{\"Version\":\"2012-10-17\",\"Statement\":[";
        StringBuilder statements = new StringBuilder();
        int count = 0;
        while (head.length() + statements.length() + GRANT.length() + 64 < bytes - 128) {
            statements.append(count == 0 ? "" : ",").append(GRANT.formatted(BUCKET, "pad" + count + "/*"));
            count++;
        }
        int padding = bytes - (head.length() + statements.length() + 2 + GRANT.formatted(BUCKET, "").length() + 1);
        statements.append(",").append(GRANT.formatted(BUCKET, "q".repeat(padding)));
        return head + statements + "]}";
    }
}
