package io.floci.aws.services.transcribe;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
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
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/** A condition on {@code aws:ResourceTag} reads the tags Transcribe keeps on a vocabulary filter. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class VocabularyResourceTagIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aVocabularyFilterIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "transcribe");
        String blue = filter(admin, "blue");
        String red = filter(admin, "red");
        String name = "tags-" + UUID.randomUUID();
        String iam = auth(ACCOUNT, REGION, "iam");
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "blue", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"transcribe:GetVocabularyFilter",
                "Resource":"arn:aws:transcribe:*:*:vocabulary-filter/*",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}""");
        String signed = auth(caller.accessKeyId(), REGION, "transcribe");

        transcribe("GetVocabularyFilter", "{\"VocabularyFilterName\":\"" + red + "\"}", signed).statusCode(400)
                .body(containsString("AccessDenied"))
                .body(containsString("not authorized to perform: transcribe:GetVocabularyFilter"));
        transcribe("GetVocabularyFilter", "{\"VocabularyFilterName\":\"" + blue + "\"}", signed).statusCode(200);
    }

    private String filter(String authorization, String team) {
        String name = team + "-" + UUID.randomUUID();
        transcribe("CreateVocabularyFilter", """
                {"VocabularyFilterName":"%s","LanguageCode":"en-US","Words":["a"],
                 "Tags":[{"Key":"team","Value":"%s"}]}""".formatted(name, team), authorization).statusCode(200);
        cleanup.register(() -> transcribe("DeleteVocabularyFilter",
                "{\"VocabularyFilterName\":\"" + name + "\"}", authorization));
        return name;
    }

    private ValidatableResponse transcribe(String action, String body, String authorization) {
        return given().port(endpoint.getPort()).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "Transcribe." + action)
                .header("Authorization", authorization)
                .body(body).when().post("/").then();
    }
}
