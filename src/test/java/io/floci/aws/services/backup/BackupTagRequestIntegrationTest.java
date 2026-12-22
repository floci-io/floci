package io.floci.aws.services.backup;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;

/**
 * TagResource and UntagResource refuse a malformed body as AWS refused each of these on a vault, a backup plan,
 * a framework and a report plan alike (probed), and store nothing.
 */
@QuarkusTest
class BackupTagRequestIntegrationTest {

    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=test/20261221/us-east-1/backup/aws4_request";
    private static final String SER = "SerializationException";
    private static final String INVALID = "InvalidParameterValueException";
    private static final String MISSING = "MissingParameterValueException";

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private final List<String> cleanUps = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void cleanUp() {
        for (String path : cleanUps.reversed()) {
            request().delete(path);
        }
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("malformedTagging")
    void aMalformedTaggingRequestIsRefusedAndStoresNothing(String kind, String operation, String body,
                                                          String type, String code, String message) {
        String arn = create(kind);

        ValidatableResponse refused = request().body(body).post("/" + operation + "/" + arn)
                .then().statusCode(400)
                .header("X-Amzn-Errortype", type);
        if (SER.equals(type)) {
            refused.body("message", equalTo(message));
        } else {
            refused.body("Message", equalTo(message)).body("Code", equalTo(code))
                    .body("Context", equalTo(null)).body("Type", equalTo(null));
        }
        request().get("/tags/" + arn + "/").then().statusCode(200)
                .body("Tags", equalTo(Map.of("team", "a")));
    }

    static Stream<Arguments> malformedTagging() {
        List<Object[]> rows = List.of(
                new Object[] {"tags", "{\"Tags\":{\"team\":123}}", SER, null, "NUMBER_VALUE can not be converted to a String"},
                new Object[] {"tags", "{\"Tags\":{\"team\":true}}", SER, null, "TRUE_VALUE can not be converted to a String"},
                new Object[] {"tags", "{\"Tags\":{\"team\":{\"a\":\"b\"}}}", SER, null, "Start of structure or map found where not expected."},
                new Object[] {"tags", "{\"Tags\":{\"team\":[\"b\"]}}", SER, null, "Start of list found where not expected"},
                new Object[] {"tags", "{\"Tags\":\"x\"}", SER, null, "Expected map or null"},
                new Object[] {"tags", "{\"Tags\":[\"x\"]}", SER, null, "Start of list found where not expected"},
                new Object[] {"tags", "{\"Tags\":{\"team\":null}}", INVALID, "ERROR_3028", "Invalid tag value, tag values must be non-null"},
                new Object[] {"tags", "{\"Tags\":{\"other\":\"b\",\"team\":null}}", INVALID, "ERROR_3028",
                        "Invalid tag value, tag values must be non-null"},
                new Object[] {"tags", "{\"Tags\":{}}", INVALID, "ERROR_3903", "At least one tag must be specified"},
                new Object[] {"tags", "{\"Tags\":null}", MISSING, "ERROR_4903", "Tags is null"},
                new Object[] {"tags", "{}", MISSING, "ERROR_4903", "Tags is null"},
                new Object[] {"untag", "{\"TagKeyList\":[5]}", SER, null, "NUMBER_VALUE can not be converted to a String"},
                new Object[] {"untag", "{\"TagKeyList\":\"team\"}", SER, null, "Expected list or null"},
                new Object[] {"untag", "{\"TagKeyList\":{\"a\":\"b\"}}", SER, null, "Start of structure or map found where not expected."},
                new Object[] {"untag", "{\"TagKeyList\":[null]}", INVALID, "ERROR_3027", "Invalid tag key, tag keys must be non-null"},
                new Object[] {"untag", "{\"TagKeyList\":[\"team\",null]}", INVALID, "ERROR_3027",
                        "Invalid tag key, tag keys must be non-null"},
                new Object[] {"untag", "{\"TagKeyList\":[]}", INVALID, "ERROR_3908", "At least one tag must be specified"},
                new Object[] {"untag", "{\"TagKeyList\":null}", MISSING, "ERROR_4905", "Tags is null"},
                new Object[] {"untag", "{}", MISSING, "ERROR_4905", "Tags is null"});
        return Stream.of("vault", "plan", "framework", "reportPlan").flatMap(kind -> rows.stream()
                .map(row -> Arguments.of(kind, row[0], row[1], row[2], row[3], row[4])));
    }

    /**
     * A well-formed request is still accepted on each kind, so the checks above refuse only what AWS refuses, and
     * answers 200 with an empty body, as AWS answered both on each kind (probed).
     */
    @ParameterizedTest
    @MethodSource("kinds")
    void aWellFormedTaggingRequestIsStillAccepted(String kind) {
        String arn = create(kind);
        request().body("{\"Tags\":{\"env\":\"dev\"}}").post("/tags/" + arn).then()
                .statusCode(200).header("Content-Length", "0").body(emptyString());
        request().body("{\"TagKeyList\":[\"team\"]}").post("/untag/" + arn).then()
                .statusCode(200).header("Content-Length", "0").body(emptyString());
        request().get("/tags/" + arn + "/").then().statusCode(200).body("Tags", equalTo(Map.of("env", "dev")));
    }

    static Stream<String> kinds() {
        return Stream.of("vault", "plan", "framework", "reportPlan");
    }

    /** The body is checked before the ARN is looked up (inferred: AWS was probed on resources that exist). */
    @Test
    void aMalformedRequestOnAnArnThatNamesNothingIsRefusedForItsBody() {
        String arn = "arn:aws:backup:us-east-1:000000000000:backup-vault:no-such-vault-" + suffix;
        request().body("{\"Tags\":{}}").post("/tags/" + arn).then().statusCode(400)
                .header("X-Amzn-Errortype", INVALID).body("Code", equalTo("ERROR_3903"));
        request().body("{\"TagKeyList\":[]}").post("/untag/" + arn).then().statusCode(400)
                .header("X-Amzn-Errortype", INVALID).body("Code", equalTo("ERROR_3908"));
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** Creates a resource of {@code kind} tagged {@code team=a} and answers its ARN. */
    private String create(String kind) {
        String name = "tagcheck_" + kind + "_" + suffix;
        return switch (kind) {
            case "vault" -> {
                String vault = name.replace('_', '-');
                String arn = request().body("{\"BackupVaultTags\":{\"team\":\"a\"}}").put("/backup-vaults/" + vault)
                        .then().statusCode(200).extract().path("BackupVaultArn");
                cleanUps.add("/backup-vaults/" + vault);
                yield arn;
            }
            case "plan" -> {
                String vault = (name + "_target").replace('_', '-');
                request().body("{}").put("/backup-vaults/" + vault).then().statusCode(200);
                cleanUps.add("/backup-vaults/" + vault);
                ValidatableResponse created = request().body("{\"BackupPlan\":{\"BackupPlanName\":\"" + name
                                + "\",\"Rules\":[{\"RuleName\":\"r\",\"TargetBackupVaultName\":\"" + vault + "\"}]},"
                                + "\"BackupPlanTags\":{\"team\":\"a\"}}")
                        .put("/backup/plans/").then().statusCode(200);
                cleanUps.add("/backup/plans/" + created.extract().path("BackupPlanId"));
                yield created.extract().path("BackupPlanArn");
            }
            case "framework" -> {
                cleanUps.add("/audit/frameworks/" + name);
                yield request().body("{\"FrameworkName\":\"" + name + "\",\"FrameworkControls\":[{\"ControlName\":"
                                + "\"BACKUP_RECOVERY_POINT_ENCRYPTED\",\"ControlScope\":{\"Tags\":{\"test\":\"" + name
                                + "\"}}}],\"FrameworkTags\":{\"team\":\"a\"}}")
                        .post("/audit/frameworks").then().statusCode(200).extract().path("FrameworkArn");
            }
            case "reportPlan" -> {
                cleanUps.add("/audit/report-plans/" + name);
                yield request().body("{\"ReportPlanName\":\"" + name + "\",\"ReportDeliveryChannel\":{\"S3BucketName\":"
                                + "\"audit-reports\"},\"ReportSetting\":{\"ReportTemplate\":\"BACKUP_JOB_REPORT\"},"
                                + "\"ReportPlanTags\":{\"team\":\"a\"}}")
                        .post("/audit/report-plans").then().statusCode(200).extract().path("ReportPlanArn");
            }
            default -> throw new IllegalArgumentException(kind);
        };
    }

    private RequestSpecification request() {
        return given().header("Authorization", AUTH).contentType("application/json");
    }
}
