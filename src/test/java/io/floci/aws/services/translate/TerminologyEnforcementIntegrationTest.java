package io.floci.aws.services.translate;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.createUser;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.putUserPolicy;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** A policy that names a terminology by its ARN or its tags decides the requests that name it by its name. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class TerminologyEnforcementIntegrationTest {

    private static final String ACCOUNT = "434343434354";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aTerminologysArnAndTagsDecide() {
        String owned = importTerminology("dev");
        String locked = importTerminology("prod");
        String user = uniqueName("translator");
        String iam = auth(ACCOUNT, "iam");
        String key = createUser(cleanup, endpoint.getPort(), iam, user).accessKeyId();

        putUserPolicy(endpoint.getPort(), iam, user, "scoped", policyOf(statement("Allow", "translate:*",
                "arn:aws:translate:us-east-1:" + ACCOUNT + ":terminology/" + owned + "/LATEST")));
        call(key, "GetTerminology", Map.of("Name", owned)).statusCode(200);
        translateWith(key, owned).statusCode(200);
        refused(call(key, "GetTerminology", Map.of("Name", locked)));

        putUserPolicy(endpoint.getPort(), iam, user, "scoped", policyOf(statement("Allow", "translate:*", "*") + """
                ,{"Effect":"Deny","Action":"translate:*","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/stage":"prod"}}}"""));
        call(key, "GetTerminology", Map.of("Name", owned)).statusCode(200);
        refused(call(key, "GetTerminology", Map.of("Name", locked)));
        refused(call(key, "DeleteTerminology", Map.of("Name", locked)));
        refused(translateWith(key, locked));
        call(ACCOUNT, "GetTerminology", Map.of("Name", locked)).statusCode(200);
    }

    private static void refused(ValidatableResponse response) {
        response.statusCode(400).body("__type", equalTo("AccessDeniedException"));
    }

    private String importTerminology(String stage) {
        String name = uniqueName("terms");
        String file = Base64.getEncoder().encodeToString("en,fr\nHello,Bonjour\n".getBytes(StandardCharsets.UTF_8));
        cleanup.register(() -> call(ACCOUNT, "DeleteTerminology", Map.of("Name", name)));
        call(ACCOUNT, "ImportTerminology", Map.of("Name", name, "MergeStrategy", "OVERWRITE",
                "TerminologyData", Map.of("Format", "CSV", "File", file),
                "Tags", List.of(Map.of("Key", "stage", "Value", stage)))).statusCode(200);
        return name;
    }

    private ValidatableResponse translateWith(String accessKeyId, String terminology) {
        return call(accessKeyId, "TranslateText", Map.of("Text", "Hello", "SourceLanguageCode", "en",
                "TargetLanguageCode", "fr", "TerminologyNames", List.of(terminology)));
    }

    private ValidatableResponse call(String accessKeyId, String action, Map<String, ?> request) {
        return given().port(endpoint.getPort()).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSShineFrontendService_20170701." + action)
                .header("Authorization", auth(accessKeyId, "translate"))
                .body(JacksonConfig.jsonMapper().writeValueAsString(request)).when().post("/").then();
    }
}
