package io.floci.aws.services.s3vectors;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/** The encryption configuration a request creating a vector bucket or index gives is checked before it is kept. */
@QuarkusTest
class S3VectorsEncryptionConfigurationIntegrationTest {

    private static final String KEY_ARN = "arn:aws:kms:us-east-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String KEY_ARN_PATTERN = "(arn:aws[-a-z0-9]*:kms:[-a-z0-9]*:[0-9]{12}:key/.+)";

    private static ValidatableResponse post(String operation, Map<String, Object> body) {
        return given().contentType("application/json").body(body).when().post("/" + operation).then();
    }

    private static void refused(ValidatableResponse response, String path, String violation) {
        response.statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected. " + violation))
                .body("fieldList", hasSize(1))
                .body("fieldList[0].path", equalTo(path))
                .body("fieldList[0].message", equalTo(violation));
    }

    @Test
    void aKeyGivenOtherThanByTheArnOfAKeyIsRefusedAndNoBucketIsMade() {
        String bucket = "enc-" + UUID.randomUUID();
        String path = "/encryptionConfiguration/kmsKeyArn";
        String pattern = "Value at '" + path + "' failed to satisfy constraint: Member must satisfy regular "
                + "expression pattern: " + KEY_ARN_PATTERN;
        for (String key : new String[] {"1234abcd-12ab-34cd-56ef-1234567890ab", "alias/mine",
                "arn:aws:kms:us-east-1:123456789012:alias/mine"}) {
            refused(post("CreateVectorBucket", Map.of("vectorBucketName", bucket,
                    "encryptionConfiguration", Map.of("sseType", "aws:kms", "kmsKeyArn", key))), path, pattern);
        }
        refused(post("CreateVectorBucket", Map.of("vectorBucketName", bucket,
                        "encryptionConfiguration", Map.of("sseType", "aws:kms", "kmsKeyArn", ""))), path,
                "Value with length 0 at '" + path + "' failed to satisfy constraint: Member must have length "
                        + "between 1 and 2048, inclusive");
        refused(post("CreateVectorBucket", Map.of("vectorBucketName", bucket,
                        "encryptionConfiguration", Map.of("sseType", "AES128"))), "/encryptionConfiguration/sseType",
                "Value at '/encryptionConfiguration/sseType' failed to satisfy constraint: Member must satisfy enum "
                        + "value set: [AES256, aws:kms]");
        post("CreateVectorBucket", Map.of("vectorBucketName", bucket, "encryptionConfiguration", "aws:kms"))
                .statusCode(400)
                .body("__type", equalTo("SerializationException"));

        post("GetVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(404);
    }

    @Test
    void aBucketKeyGoesWithKmsEncryptionAndOnlyWithIt() {
        String bucket = "enc-" + UUID.randomUUID();
        for (Map<String, Object> encryption : List.<Map<String, Object>>of(
                Map.of("sseType", "AES256", "kmsKeyArn", KEY_ARN), Map.of("kmsKeyArn", KEY_ARN),
                Map.of("sseType", "aws:kms"))) {
            post("CreateVectorBucket", Map.of("vectorBucketName", bucket, "encryptionConfiguration", encryption))
                    .statusCode(400)
                    .body("__type", equalTo("ValidationException"));
        }
        post("GetVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(404);

        post("CreateVectorBucket", Map.of("vectorBucketName", bucket,
                "encryptionConfiguration", Map.of("sseType", "aws:kms", "kmsKeyArn", KEY_ARN))).statusCode(200);
        try {
            post("GetVectorBucket", Map.of("vectorBucketName", bucket))
                    .statusCode(200)
                    .body("vectorBucket.encryptionConfiguration.kmsKeyArn", equalTo(KEY_ARN));
        } finally {
            post("DeleteVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(200);
        }
    }

    @Test
    void anIndexKeyIsCheckedBeforeItsBucketIsLookedFor() {
        String bucket = "enc-" + UUID.randomUUID();
        String path = "/encryptionConfiguration/kmsKeyArn";
        Map<String, Object> index = Map.of("vectorBucketName", bucket, "indexName", "idx", "dataType", "float32",
                "dimension", 2, "distanceMetric", "cosine",
                "encryptionConfiguration", Map.of("sseType", "aws:kms", "kmsKeyArn", "alias/mine"));
        // No bucket of that name exists, so the 400 shows the key is checked first, as the model's check is.
        refused(post("CreateIndex", index), path, "Value at '" + path + "' failed to satisfy constraint: Member "
                + "must satisfy regular expression pattern: " + KEY_ARN_PATTERN);
        post("CreateIndex", Map.of("vectorBucketName", bucket, "indexName", "idx", "dataType", "float32",
                "dimension", 2, "distanceMetric", "cosine",
                "encryptionConfiguration", Map.of("sseType", "AES256", "kmsKeyArn", KEY_ARN)))
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));

        post("CreateVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(200);
        try {
            // An index may leave its key to the bucket: no reference requires one with aws:kms there.
            post("CreateIndex", Map.of("vectorBucketName", bucket, "indexName", "keyless", "dataType", "float32",
                    "dimension", 2, "distanceMetric", "cosine",
                    "encryptionConfiguration", Map.of("sseType", "aws:kms"))).statusCode(200);
            post("DeleteIndex", Map.of("vectorBucketName", bucket, "indexName", "keyless")).statusCode(200);
            post("CreateIndex", Map.of("vectorBucketName", bucket, "indexName", "idx", "dataType", "float32",
                    "dimension", 2, "distanceMetric", "cosine",
                    "encryptionConfiguration", Map.of("sseType", "aws:kms", "kmsKeyArn", KEY_ARN))).statusCode(200);
            try {
                post("GetIndex", Map.of("vectorBucketName", bucket, "indexName", "idx"))
                        .statusCode(200)
                        .body("index.encryptionConfiguration.kmsKeyArn", equalTo(KEY_ARN));
            } finally {
                post("DeleteIndex", Map.of("vectorBucketName", bucket, "indexName", "idx")).statusCode(200);
            }
        } finally {
            post("DeleteVectorBucket", Map.of("vectorBucketName", bucket)).statusCode(200);
        }
    }
}
