package io.floci.aws.services.translate;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Custom terminologies over HTTP: their life cycle, their tags and the translations that use them. */
@QuarkusTest
class TerminologyIntegrationTest {

    private static final String CSV = "en,fr\nHello,Bonjour\nGoodbye,Au revoir\n";

    private final List<String> imported = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteTerminologies() {
        imported.forEach(name -> call("DeleteTerminology", Map.of("Name", name)));
    }

    @Test
    void aTerminologyIsImportedReadReplacedAndDeleted() {
        String name = name();
        String arn = "arn:aws:translate:us-east-1:000000000000:terminology/" + name + "/LATEST";
        importFile(name, CSV, Map.of("Description", "greetings")).statusCode(200)
                .body("TerminologyProperties.Arn", equalTo(arn))
                .body("TerminologyProperties.SizeBytes", equalTo(CSV.length()))
                .body("TerminologyProperties.TermCount", equalTo(2))
                .body("TerminologyProperties.SourceLanguageCode", equalTo("en"))
                .body("TerminologyProperties.TargetLanguageCodes", equalTo(List.of("fr")))
                .body("TerminologyProperties", not(hasKey("Directionality")))
                .body("TerminologyProperties", not(hasKey("SkippedTermCount")));

        String location = call("GetTerminology", Map.of("Name", name)).statusCode(200)
                .body("TerminologyProperties.Description", equalTo("greetings"))
                .body("TerminologyDataLocation.RepositoryType", equalTo("S3"))
                .extract().path("TerminologyDataLocation.Location");
        assertEquals(CSV, download(location));
        String tabs = call("GetTerminology", Map.of("Name", name, "TerminologyDataFormat", "TSV")).statusCode(200)
                .extract().path("TerminologyDataLocation.Location");
        assertEquals(CSV.replace(',', '\t'), download(tabs));

        importFile(name, "en,es\nHello,Hola\n", Map.of()).statusCode(200)
                .body("TerminologyProperties.TermCount", equalTo(1))
                .body("TerminologyProperties", not(hasKey("Description")));
        call("ListTerminologies", Map.of("MaxResults", 500)).statusCode(200)
                .body("TerminologyPropertiesList.Name", hasItem(name));

        call("DeleteTerminology", Map.of("Name", name)).statusCode(200);
        imported.remove(name);
        call("GetTerminology", Map.of("Name", name)).statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("The Terminology for 000000000000 " + name + " was not found"));
        call("DeleteTerminology", Map.of("Name", name)).statusCode(400)
                .body("message", equalTo("The TerminologyMetadata for 000000000000 " + name + " was not found"));
        call("ListTagsForResource", Map.of("ResourceArn", arn)).statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void aTranslationUsesTheTerminologyItNames() {
        String name = name();
        importFile(name, CSV, Map.of()).statusCode(200);

        translate("HELLO and hello, Goodbye", "en", "fr", name).statusCode(200)
                .body("TranslatedText", equalTo("BONJOUR and Bonjour, Au Revoir"))
                .body("AppliedTerminologies[0].Name", equalTo(name))
                .body("AppliedTerminologies[0].Terms", equalTo(List.of(
                        Map.of("SourceText", "Hello", "TargetText", "Bonjour"),
                        Map.of("SourceText", "Goodbye", "TargetText", "Au revoir"))));
        translate("Hello", "en", "de", name).statusCode(200)
                .body("TranslatedText", equalTo("Hello")).body("$", not(hasKey("AppliedTerminologies")));
        translate("Hello", "en", "fr", name, name).statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", equalTo("INVALID_REQUEST: The provided input has multiple Custom "
                        + "Terminologies. Only 1 Custom Terminology can be used in a job."));
        translate("Hello", "en", "fr", "absent-" + name).statusCode(400)
                .body("message", equalTo("The Terminology for 000000000000 absent-" + name + " was not found"));

        assertEquals("<p>Bonjour</p>", translated("<p>Hello</p>", "text/html", name));
        assertEquals("Bonjour!", translated("Hello!", "text/plain", name));
        assertEquals("Hello!", translated("Hello!",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", name));
    }

    @Test
    void aTerminologyThatWorksBothWaysKeepsItsFormat() {
        String name = name();
        importFile(name, CSV, Map.of(), "MULTI").statusCode(200)
                .body("TerminologyProperties.Directionality", equalTo("MULTI"));

        translate("Bonjour", "fr", "en", name).statusCode(200).body("TranslatedText", equalTo("Hello"));
        call("GetTerminology", Map.of("Name", name, "TerminologyDataFormat", "TMX")).statusCode(400)
                .body("__type", equalTo("InvalidParameterValueException"));
    }

    @Test
    void tagsAreKeptWithinTheirLimit() {
        String name = name();
        String arn = importFile(name, CSV, Map.of("Tags", tags("env", "probe"))).statusCode(200)
                .extract().path("TerminologyProperties.Arn");
        call("TagResource", Map.of("ResourceArn", arn, "Tags", tags("team", "mt"))).statusCode(200);
        call("UntagResource", Map.of("ResourceArn", arn, "TagKeys", List.of("env"))).statusCode(200);

        List<Map<String, String>> tooMany = IntStream.range(0, 60)
                .mapToObj(index -> Map.of("Key", "k" + index, "Value", "v")).toList();
        call("TagResource", Map.of("ResourceArn", arn, "Tags", tooMany)).statusCode(400)
                .body("__type", equalTo("TooManyTagsException"))
                .body("message", equalTo("Allowable tag limit for resource exceeded"));
        call("TagResource", Map.of("ResourceArn", arn, "Tags", tags("aws:x", "y"))).statusCode(400)
                .body("__type", equalTo("InvalidParameterValueException"));
        importFile(name, CSV, Map.of()).statusCode(200);

        call("ListTagsForResource", Map.of("ResourceArn", arn)).statusCode(200)
                .body("Tags", equalTo(tags("team", "mt")));
    }

    @Test
    void aRefusedImportLeavesTheTerminologyAsItWas() {
        String name = name();
        importFile(name, CSV, Map.of()).statusCode(200);

        importFile(name, "en\nHello\n", Map.of()).statusCode(400)
                .body("__type", equalTo("InvalidParameterValueException"));
        call("ImportTerminology", Map.of("Name", name, "MergeStrategy", "MERGE", "TerminologyData",
                Map.of("Format", "CSV", "File", base64(CSV)))).statusCode(400)
                .body("__type", equalTo("ValidationException")).body("message", equalTo(
                        "1 validation error detected: Value 'MERGE' at 'mergeStrategy' failed to satisfy constraint: "
                                + "Member must satisfy enum value set: [OVERWRITE]"));
        call("ImportTerminology", Map.of("Name", name, "MergeStrategy", "OVERWRITE", "TerminologyData",
                Map.of("Format", "CSV"))).statusCode(400)
                .body("__type", equalTo("ValidationException")).body("message", equalTo(
                        "1 validation error detected: Value null at 'terminologyData.file' failed to satisfy "
                                + "constraint: Member must not be null"));

        call("GetTerminology", Map.of("Name", name)).statusCode(200)
                .body("TerminologyProperties.TermCount", equalTo(2));
    }

    @Test
    void theListIsPagedAndItsTokenBelongsToIt() {
        importFile(name(), CSV, Map.of()).statusCode(200);
        importFile(name(), CSV, Map.of()).statusCode(200);

        List<String> listed = new ArrayList<>();
        String token = null;
        do {
            Map<String, Object> request = new HashMap<>(Map.of("MaxResults", 1));
            if (token != null) {
                request.put("NextToken", token);
            }
            ValidatableResponse page = call("ListTerminologies", request).statusCode(200);
            listed.addAll(page.extract().path("TerminologyPropertiesList.Name"));
            token = page.extract().path("NextToken");
        } while (token != null);

        assertEquals(listed.stream().sorted().distinct().toList(), listed);
        assertEquals(2, listed.stream().filter(imported::contains).count());
        call("ListTerminologies", Map.of("NextToken", "bogus")).statusCode(400)
                .body("message", startsWith("Pagination token exception"));
        call("ListTerminologies", Map.of("MaxResults", 0)).statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    private String translated(String document, String contentType, String name) {
        String content = call("TranslateDocument", Map.of("Document",
                Map.of("Content", base64(document), "ContentType", contentType), "TerminologyNames", List.of(name),
                "SourceLanguageCode", "en", "TargetLanguageCode", "fr")).statusCode(200)
                .extract().path("TranslatedDocument.Content");
        return new String(Base64.getDecoder().decode(content), StandardCharsets.UTF_8);
    }

    private static ValidatableResponse translate(String text, String source, String target, String... names) {
        return call("TranslateText", Map.of("Text", text, "SourceLanguageCode", source, "TargetLanguageCode", target,
                "TerminologyNames", List.of(names)));
    }

    private String name() {
        String name = "terms-" + UUID.randomUUID();
        imported.add(name);
        return name;
    }

    private static ValidatableResponse importFile(String name, String file, Map<String, ?> members) {
        return importFile(name, file, members, null);
    }

    private static ValidatableResponse importFile(String name, String file, Map<String, ?> members,
                                                  String directionality) {
        Map<String, Object> data = new HashMap<>(Map.of("Format", "CSV", "File", base64(file)));
        if (directionality != null) {
            data.put("Directionality", directionality);
        }
        Map<String, Object> request = new HashMap<>(members);
        request.putAll(Map.of("Name", name, "MergeStrategy", "OVERWRITE", "TerminologyData", data));
        return call("ImportTerminology", request);
    }

    private static String download(String location) {
        URI uri = URI.create(location);
        return given().urlEncodingEnabled(false).header("Host", uri.getRawAuthority())
                .when().get(uri.getRawPath() + "?" + uri.getRawQuery())
                .then().statusCode(200).extract().asString();
    }

    private static List<Map<String, String>> tags(String key, String value) {
        return List.of(Map.of("Key", key, "Value", value));
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static ValidatableResponse call(String action, Map<String, ?> request) {
        return RestAssuredJsonUtils.awsAction("AWSShineFrontendService_20170701", action,
                JacksonConfig.jsonMapper().writeValueAsString(request)).then();
    }
}
