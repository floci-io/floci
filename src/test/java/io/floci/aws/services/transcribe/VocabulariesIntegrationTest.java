package io.floci.aws.services.transcribe;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Custom vocabularies, medical vocabularies and vocabulary filters over HTTP, their files and their tags included. */
@QuarkusTest
class VocabulariesIntegrationTest {

    private static final String TABLE = "Phrase\tSoundsLike\tIPA\tDisplayAs\nLos-Angeles\t\t\tLos Angeles\n";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** An account of its own, so that lists and counts hold only what the test made. */
    private final String account = TestAccounts.randomId();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aVocabularyIsPendingWhenAnsweredAndReadyWhenRead() {
        String name = name();
        create("Vocabulary", name, Map.of("Phrases", List.of("Los-Angeles", "Eva-Maria"))).statusCode(200)
                .body("VocabularyName", equalTo(name))
                .body("VocabularyState", equalTo("PENDING"))
                .body("$", not(hasKey("LastModifiedTime")));
        String link = call("GetVocabulary", Map.of("VocabularyName", name)).statusCode(200)
                .body("VocabularyState", equalTo("READY"))
                .body("LanguageCode", equalTo("en-US"))
                .body("LastModifiedTime", notNullValue())
                .extract().path("DownloadUri");
        assertEquals("Phrase\tSoundsLike\tIPA\tDisplayAs\nLos-Angeles\t\t\t\nEva-Maria\t\t\t\n", download(link));

        call("UpdateVocabulary", Map.of("VocabularyName", name, "LanguageCode", "en-GB", "Phrases",
                List.of("London"))).statusCode(200)
                .body("VocabularyState", equalTo("PENDING"))
                .body("LastModifiedTime", notNullValue());
        call("GetVocabulary", Map.of("VocabularyName", name)).statusCode(200)
                .body("LanguageCode", equalTo("en-GB"));
    }

    @Test
    void aMedicalVocabularyIsReadFromItsFile() {
        String bucket = bucket("us-east-1", TABLE);
        String name = name();
        create("MedicalVocabulary", name, Map.of("VocabularyFileUri",
                "https://s3.us-east-1.amazonaws.com/" + bucket + "/terms.txt")).statusCode(200)
                .body("VocabularyState", equalTo("PENDING"));
        String link = call("GetMedicalVocabulary", Map.of("VocabularyName", name)).statusCode(200)
                .body("VocabularyState", equalTo("READY"))
                .extract().path("DownloadUri");
        assertEquals(TABLE, download(link));

        call("UpdateMedicalVocabulary", Map.of("VocabularyName", name, "LanguageCode", "en-US",
                "VocabularyFileUri", "s3://" + bucket + "/terms.txt")).statusCode(200);
        call("ListMedicalVocabularies", Map.of("StateEquals", "READY")).statusCode(200)
                .body("Status", equalTo("READY"))
                .body("Vocabularies.VocabularyName", equalTo(List.of(name)));
        refused(create("MedicalVocabulary", name(), Map.of("LanguageCode", "en-GB", "VocabularyFileUri",
                "s3://" + bucket + "/terms.txt")), "A medical vocabulary can only be in en-US, not in en-GB.");
        call("DeleteMedicalVocabulary", Map.of("VocabularyName", name)).statusCode(200);
        refused(call("GetMedicalVocabulary", Map.of("VocabularyName", name)), "The requested vocabulary couldn't be"
                + " found. Check the vocabulary name and try your request again.");
    }

    @Test
    void aVocabularyFilterIsCreatedReplacedListedAndDeleted() {
        String name = name();
        create("VocabularyFilter", name, Map.of("Words", List.of("bad", "worse"))).statusCode(200)
                .body("VocabularyFilterName", equalTo(name))
                .body("$", not(hasKey("VocabularyState")))
                .body("$", not(hasKey("LastModifiedTime")));
        call("UpdateVocabularyFilter", Map.of("VocabularyFilterName", name, "VocabularyFilterFileUri",
                "s3://" + bucket("us-east-1", "worst\n") + "/terms.txt")).statusCode(200)
                .body("LanguageCode", equalTo("en-US"))
                .body("LastModifiedTime", notNullValue());
        String link = call("GetVocabularyFilter", Map.of("VocabularyFilterName", name)).statusCode(200)
                .extract().path("DownloadUri");
        assertEquals("worst\n", download(link));
        call("ListVocabularyFilters", Map.of("NameContains", name.toUpperCase(Locale.ROOT))).statusCode(200)
                .body("VocabularyFilters.VocabularyFilterName", equalTo(List.of(name)))
                .body("$", not(hasKey("NextToken")));
        call("DeleteVocabularyFilter", Map.of("VocabularyFilterName", name)).statusCode(200);
        call("DeleteVocabularyFilter", Map.of("VocabularyFilterName", name)).statusCode(200);
        refused(call("GetVocabularyFilter", Map.of("VocabularyFilterName", name)), "The requested vocabulary filter"
                + " couldn't be found. Check the vocabulary filter name and try your request again.");
    }

    @ParameterizedTest
    @CsvSource({"Vocabulary, vocabulary", "VocabularyFilter, vocabulary filter"})
    void aNameIsUsedOnceAndAnUnknownOneCannotBeUpdated(String type, String wording) {
        String terms = "Vocabulary".equals(type) ? "Phrases" : "Words";
        String name = name();
        create(type, name, Map.of(terms, List.of("first"))).statusCode(200);
        create(type, name, Map.of(terms, List.of("second"))).statusCode(400)
                .body("__type", equalTo("ConflictException"))
                .body("message", equalTo("The requested " + wording + " name already exists. Use a different " + wording
                        + " name."));
        String link = call("Get" + type, Map.of(type + "Name", name)).extract().path("DownloadUri");
        assertEquals("Vocabulary".equals(type) ? "Phrase\tSoundsLike\tIPA\tDisplayAs\nfirst\t\t\t\n" : "first\n",
                download(link));
        refused(call("Update" + type, Map.of(type + "Name", name(), "LanguageCode", "en-US", terms, List.of("a"))),
                "The requested " + wording + " couldn't be found. Check the " + wording
                        + " name and try your request again.");
    }

    @Test
    void aFileThatCannotBeReadIsRefusedAndOneThatIsInvalidFailsTheVocabulary() {
        String name = name();
        refused(create("Vocabulary", name, Map.of("VocabularyFileUri", "s3://" + bucket("us-east-1", TABLE)
                + "/missing.txt")), "The URI that you provided doesn't point to an S3 object. Make sure that the object"
                + " exists and try your request again.");
        create("Vocabulary", name, Map.of("VocabularyFileUri", "s3://" + bucket("eu-west-1", TABLE) + "/terms.txt"))
                .statusCode(400).body("__type", equalTo("BadRequestException"));
        refused(create("Vocabulary", name, Map.of()),
                "Either Phrases or VocabularyFileUri field should be provided.");
        call("GetVocabulary", Map.of("VocabularyName", name)).statusCode(400);

        create("Vocabulary", name, Map.of("VocabularyFileUri", "s3://" + bucket("us-east-1", "Los Angeles\n")
                + "/terms.txt")).statusCode(200).body("VocabularyState", equalTo("PENDING"));
        call("GetVocabulary", Map.of("VocabularyName", name)).statusCode(200)
                .body("VocabularyState", equalTo("FAILED"))
                .body("FailureReason", equalTo("The entry 'Los Angeles' contains a space."))
                .body("$", not(hasKey("DownloadUri")));
    }

    @Test
    void aRequestIsCheckedAgainstTheModel() {
        call("CreateVocabularyFilter", Map.of("VocabularyFilterName", "not a name", "LanguageCode", "en-US", "Words",
                List.of("a"))).statusCode(400).body("__type", equalTo("BadRequestException"));
        call("CreateVocabulary", Map.of("VocabularyName", name(), "Phrases", List.of("a"))).statusCode(400)
                .body("__type", equalTo("BadRequestException"));
        call("ListVocabularyFilters", Map.of("MaxResults", 101)).statusCode(400)
                .body("__type", equalTo("BadRequestException"));
        call("ListVocabularyFilters", Map.of("NextToken", "junk")).statusCode(400)
                .body("__type", equalTo("BadRequestException"));
    }

    @Test
    void aListIsReadInPages() {
        for (String suffix : List.of("a", "b", "c")) {
            create("VocabularyFilter", "paged-" + suffix, Map.of("Words", List.of("a"))).statusCode(200);
        }
        String token = call("ListVocabularyFilters", Map.of("MaxResults", 2)).statusCode(200)
                .body("VocabularyFilters.VocabularyFilterName", equalTo(List.of("paged-a", "paged-b")))
                .extract().path("NextToken");
        call("DeleteVocabularyFilter", Map.of("VocabularyFilterName", "paged-b")).statusCode(200);
        call("ListVocabularyFilters", Map.of("MaxResults", 2, "NextToken", token)).statusCode(200)
                .body("VocabularyFilters.VocabularyFilterName", equalTo(List.of("paged-c")))
                .body("$", not(hasKey("NextToken")));
    }

    @ParameterizedTest
    @CsvSource({"VocabularyFilter, vocabulary-filter, Words", "Vocabulary, vocabulary, Phrases"})
    void tagsAreGivenOnCreateAndChanged(String type, String resource, String terms) {
        String name = name();
        create(type, name, Map.of(terms, List.of("a"), "Tags", List.of(Map.of("Key", "team", "Value", "red"))))
                .statusCode(200);
        String arn = "arn:aws:transcribe:us-east-1:" + account + ":" + resource + "/" + name;
        call("TagResource", Map.of("ResourceArn", arn, "Tags", List.of(Map.of("Key", "env", "Value", "dev"))))
                .statusCode(200);
        call("UntagResource", Map.of("ResourceArn", arn, "TagKeys", List.of("team"))).statusCode(200);
        call("ListTagsForResource", Map.of("ResourceArn", arn)).statusCode(200)
                .body("Tags", hasSize(1))
                .body("Tags[0].Key", equalTo("env"));
        call("Delete" + type, Map.of(type + "Name", name)).statusCode(200);
        call("ListTagsForResource", Map.of("ResourceArn", arn)).statusCode(400)
                .body("__type", equalTo("BadRequestException"));
    }

    private ValidatableResponse create(String type, String name, Map<String, Object> members) {
        Map<String, Object> request = new HashMap<>(Map.of(type + "Name", name, "LanguageCode", "en-US"));
        if ("MedicalVocabulary".equals(type)) {
            request.remove(type + "Name");
            request.put("VocabularyName", name);
        }
        request.putAll(members);
        cleanup.register(() -> call("Delete" + type,
                Map.of("VocabularyFilter".equals(type) ? "VocabularyFilterName" : "VocabularyName", name)));
        return call("Create" + type, request);
    }

    private String bucket(String region, String text) {
        String bucket = "terms-" + UUID.randomUUID();
        String authorization = auth(account, region, "s3");
        String body = "us-east-1".equals(region) ? "" : "<CreateBucketConfiguration><LocationConstraint>" + region
                + "</LocationConstraint></CreateBucketConfiguration>";
        given().header("Authorization", authorization).body(body).when().put("/" + bucket).then().statusCode(200);
        given().header("Authorization", authorization).contentType("text/plain")
                .body(text.getBytes(StandardCharsets.UTF_8)).when().put("/" + bucket + "/terms.txt")
                .then().statusCode(200);
        cleanup.register(() -> given().port(endpoint.getPort()).header("Authorization", authorization)
                .when().delete("/" + bucket));
        cleanup.register(() -> given().port(endpoint.getPort()).header("Authorization", authorization)
                .when().delete("/" + bucket + "/terms.txt"));
        return bucket;
    }

    private static void refused(ValidatableResponse response, String message) {
        response.statusCode(400).body("__type", equalTo("BadRequestException")).body("message", equalTo(message));
    }

    private ValidatableResponse call(String action, Map<String, ?> request) {
        return given().port(endpoint.getPort())
                .header("X-Amz-Target", "Transcribe." + action)
                .header("Authorization", auth(account, "us-east-1", "transcribe"))
                .contentType("application/x-amz-json-1.1")
                .body(JacksonConfig.jsonMapper().writeValueAsString(request))
                .when().post("/").then();
    }

    private static String download(String link) {
        URI uri = URI.create(link);
        return given().urlEncodingEnabled(false).header("Host", uri.getRawAuthority())
                .when().get(uri.getRawPath() + "?" + uri.getRawQuery())
                .then().statusCode(200).extract().asString();
    }

    private static String name() {
        return "terms-" + UUID.randomUUID();
    }
}
