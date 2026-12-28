package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unless a test says otherwise, what it expects was recorded from Image Builder in us-east-1. */
class ImageBuilderComponentServiceTest {

    private static final String REGION = "us-east-1";
    private static final String NAME_ARN = "arn:aws:imagebuilder:us-east-1:000000000000:component/my-tool";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, byte[]> objects = new HashMap<>();
    private ImageBuilderComponentService service;
    private int token;

    @BeforeEach
    void setUp() {
        service = new ImageBuilderComponentService(
                AccountAwareStorageBackend.inMemory("000000000000"),
                AccountAwareStorageBackend.inMemory("000000000000"),
                uri -> {
                    byte[] content = objects.get(uri.bucket() + "/" + uri.key());
                    if (content == null) {
                        throw new AwsException("NoSuchKey", "The specified key does not exist.", 404);
                    }
                    return content;
                },
                new RegionResolver(REGION, "000000000000"),
                Clock.fixed(Instant.parse("2026-12-28T03:06:39Z"), ZoneOffset.UTC));
    }

    private static String document(String command) {
        return ComponentDocumentTest.document(ComponentDocumentTest.phase("build", "Hello", "ExecuteBash", command));
    }

    private ObjectNode request(String version) {
        return MAPPER.createObjectNode().put("name", "my-tool").put("semanticVersion", version)
                .put("platform", "Linux").put("clientToken", "token-" + token++).put("data", document("one"));
    }

    private String create(String version, Consumer<ObjectNode> change) {
        ObjectNode request = request(version);
        change.accept(request);
        return create(request);
    }

    private String create(ObjectNode request) {
        return service.createComponent(request, REGION).get("componentBuildVersionArn").stringValue();
    }

    private JsonNode get(String arn) {
        return service.getComponent(arn, REGION).get("component");
    }

    private static AwsException refused(String code, Runnable call) {
        AwsException e = assertThrows(AwsException.class, call::run);
        assertEquals(code, e.getErrorCode(), e.getMessage());
        return e;
    }

    private static List<String> arns(ObjectNode response, String list) {
        List<String> arns = new ArrayList<>();
        response.get(list).forEach(entry -> arns.add(entry.get("arn").stringValue().replace(NAME_ARN, "")));
        return arns;
    }

    private List<String> list(ObjectNode request) {
        return arns(service.listComponents(request, REGION), "componentVersionList");
    }

    private static ObjectNode filter(String name, String... values) {
        ObjectNode request = MAPPER.createObjectNode();
        ObjectNode filter = request.putArray("filters").addObject().put("name", name);
        filter.putArray("values").addAll(List.of(values).stream().map(MAPPER::<JsonNode>valueToTree).toList());
        return request;
    }

    @Test
    void aCreatedComponentReadsBackAsSent() {
        ObjectNode request = request("1.0.0").put("description", "first").put("changeDescription", "change");
        request.putArray("supportedOsVersions").add("Amazon Linux 2");
        request.putObject("tags").put("team", "a");
        ObjectNode created = service.createComponent(request, REGION);
        assertEquals(NAME_ARN + "/1.0.0/1", created.get("componentBuildVersionArn").stringValue());
        assertEquals("token-0", created.get("clientToken").stringValue());
        JsonNode latest = created.get("latestVersionReferences");
        assertEquals(NAME_ARN + "/x.x.x", latest.get("latestVersionArn").stringValue());
        assertEquals(NAME_ARN + "/1.x.x", latest.get("latestMajorVersionArn").stringValue());
        assertEquals(NAME_ARN + "/1.0.x", latest.get("latestMinorVersionArn").stringValue());
        assertEquals(NAME_ARN + "/1.0.0", latest.get("latestPatchVersionArn").stringValue());

        JsonNode component = get(NAME_ARN + "/1.0.0/1");
        assertEquals(document("one"), component.get("data").stringValue());
        assertEquals("first", component.get("description").stringValue());
        assertEquals("change", component.get("changeDescription").stringValue());
        assertEquals("Amazon Linux 2", component.get("supportedOsVersions").get(0).stringValue());
        assertEquals("BUILD", component.get("type").stringValue());
        assertEquals("ACTIVE", component.path("state").get("status").stringValue());
        assertEquals("000000000000", component.get("owner").stringValue());
        assertEquals("2026-12-28T03:06:39.000Z", component.get("dateCreated").stringValue());
        assertEquals("a", component.path("tags").get("team").stringValue());
        assertTrue(component.get("encrypted").booleanValue());
        assertFalse(component.has("kmsKeyId"));
    }

    @Test
    void aCreateThatRepeatsTheLatestBuildIsRefused() {
        create("1.0.0", request -> { });
        AwsException e = refused("ResourceAlreadyExistsException", () -> create("1.0.0", request -> { }));
        assertEquals("The following resource 'Component' already exists: '" + NAME_ARN + "/1.0.0/1'.", e.getMessage());
        refused("ResourceAlreadyExistsException",
                () -> create("1.0.0", request -> request.putObject("tags").put("team", "b")));
        assertEquals(NAME_ARN + "/1.0.0/2", create("1.0.0", request -> request.put("data", document("two"))));
        assertEquals(NAME_ARN + "/1.0.0/3", create("1.0.0", request -> { }));
    }

    @ParameterizedTest
    @CsvSource({"name,My_Tool", "description,x", "changeDescription,x", "platform,macOS"})
    void anyOtherChangeMakesABuild(String field, String value) {
        create("1.0.0", request -> { });
        assertEquals(NAME_ARN + "/1.0.0/2", create("1.0.0", request -> request.put(field, value)));
        assertEquals(value, get(NAME_ARN + "/1.0.0").get(field).stringValue());
    }

    @Test
    void otherOsVersionsAndAnExtraNewlineMakeABuild() {
        create("1.0.0", request -> { });
        create("1.0.0", request -> request.putArray("supportedOsVersions").add("Ubuntu 22"));
        assertEquals(NAME_ARN + "/1.0.0/3", create("1.0.0", request -> request.put("data", document("one") + "\n")));
    }

    @Test
    void theNumberOfADeletedLatestBuildIsUsedAgain() {
        create("1.0.0", request -> { });
        create("1.0.0", request -> request.put("data", document("two")));
        service.deleteComponent(NAME_ARN + "/1.0.0/2", REGION);
        assertEquals(NAME_ARN + "/1.0.0/2", create("1.0.0", request -> request.put("data", document("three"))));
        service.deleteComponent(NAME_ARN + "/1.0.0/1", REGION);
        assertEquals(NAME_ARN + "/1.0.0/3", create("1.0.0", request -> { }));
    }

    @Test
    void aVersionKeepsItsZerosAndSharesItsBuildNumbers() {
        assertEquals(NAME_ARN + "/01.02.003/1", create("01.02.003", request -> { }));
        assertEquals(NAME_ARN + "/1.2.3/2", create("1.2.3", request -> { }));
        assertEquals("01.02.003", get(NAME_ARN + "/01.02.003").get("version").stringValue());
    }

    @Test
    void anArnWithoutABuildNamesTheLatest() {
        create("1.0.0", request -> { });
        create("1.0.0", request -> request.put("data", document("two")));
        create("1.10.0", request -> { });
        create("1.9.0", request -> { });
        create("2.0.0", request -> { });
        assertEquals(NAME_ARN + "/1.0.0/2", get(NAME_ARN + "/1.0.0").get("arn").stringValue());
        assertEquals(NAME_ARN + "/1.0.0/2", get(NAME_ARN + "/1.0.x").get("arn").stringValue());
        assertEquals(NAME_ARN + "/1.10.0/1", get(NAME_ARN + "/1.x.x").get("arn").stringValue());
        assertEquals(NAME_ARN + "/2.0.0/1", get(NAME_ARN + "/x.x.x").get("arn").stringValue());
        refused("ResourceNotFoundException", () -> get(NAME_ARN + "/3.x.x"));
        refused("ResourceNotFoundException", () -> get(NAME_ARN + "/1.0.0/9"));
        for (String version : List.of("x.0.x", "1.x.0")) {
            assertEquals("The value supplied for parameter 'componentBuildVersionArn' is not valid. The supplied Arn "
                            + "does not contain a valid version.",
                    refused("InvalidParameterValueException", () -> get(NAME_ARN + "/" + version)).getMessage());
        }
    }

    @Test
    void aClientTokenIsReplayedOnlyForTheSameRequestAndWhileItsBuildIsThere() {
        ObjectNode request = request("1.0.0");
        String arn = create(request);
        assertEquals(arn, create(request.deepCopy()));
        refused("IdempotentParameterMismatchException", () -> create(request.deepCopy().put("description", "other")));
        service.deleteComponent(arn, REGION);
        refused("IdempotentParameterMismatchException", () -> create(request.deepCopy()));
    }

    @Test
    void aDryRunChecksTheRequestAndStoresNothing() {
        assertEquals(412, refused("DryRunOperationException",
                () -> create("1.0.0", request -> request.put("dryRun", true))).getHttpStatus());
        refused("InvalidParameterValueException",
                () -> create("1.0.0", request -> request.put("dryRun", true).put("data", "phases: [")));
        assertEquals(List.of(), list(MAPPER.createObjectNode()));
        create("1.0.0", request -> { });
        refused("DryRunOperationException", () -> create("1.0.0", request -> request.put("dryRun", true)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"name", "semanticVersion", "platform", "clientToken"})
    void aMissingFieldIsNamed(String field) {
        assertEquals("Your request is invalid. Request must contain ['" + field + "'] properties. Verify your request "
                + "and try again.", refused("InvalidRequestException",
                () -> create("1.0.0", request -> request.remove(field))).getMessage());
    }

    @ParameterizedTest
    @CsvSource({"name,ab", "name,a/b", "name,'abc '", "name,''", "semanticVersion,1.0", "semanticVersion,1.0.x",
            "semanticVersion,1073741824.0.0", "platform,linux", "description,''", "clientToken,''", "data,''"})
    void aValueOutOfBoundsIsRefused(String field, String value) {
        AwsException e = refused("InvalidParameterValueException",
                () -> create("1.0.0", request -> request.put(field, value)));
        assertTrue(e.getMessage().startsWith("The value supplied for parameter '" + field + "' is not valid. "));
    }

    @Test
    void aDocumentComesFromExactlyOneOfDataAndUri() {
        refused("MissingParametersException", () -> create("1.0.0", request -> request.remove("data")));
        refused("InvalidParameterCombinationException",
                () -> create("1.0.0", request -> request.put("uri", "s3://b/k")));
        Consumer<ObjectNode> fromS3 = request -> {
            request.remove("data");
            request.put("uri", "s3://b/k");
        };
        assertEquals("The value supplied for parameter 'uri' is not valid. Not Found",
                refused("InvalidParameterValueException", () -> create("1.0.0", fromS3)).getMessage());
        objects.put("b/k", document("one").getBytes(StandardCharsets.UTF_8));
        assertEquals(document("one"), get(create("1.0.0", fromS3)).get("data").stringValue());
        refused("ResourceAlreadyExistsException", () -> create("1.0.0", request -> { }));
        for (String uri : List.of("https://b.s3.amazonaws.com/k", "k", "s3://b")) {
            assertEquals("The value supplied for parameter 'uri' is not valid. Invalid S3 URI.",
                    refused("InvalidParameterValueException", () -> create("1.0.1", request -> {
                        request.remove("data");
                        request.put("uri", uri);
                    })).getMessage());
        }
    }

    @Test
    void aListHasOneEntryForEachVersionReadFromItsLatestBuild() {
        create("1.0.0", request -> { });
        create("1.0.0", request -> request.put("description", "second"));
        create("0.1.0", request -> { });
        create("0.0.1", request -> request.put("data", ComponentDocumentTest.document(
                ComponentDocumentTest.phase("test", "Hello", "ExecuteBash", "x"))));
        assertEquals(List.of("/0.1.0", "/1.0.0", "/0.0.1"), list(MAPPER.createObjectNode()));
        assertEquals(List.of("/x.x.x"), list(MAPPER.createObjectNode().put("byName", true)));
        assertEquals(List.of("/1.0.0"), list(filter("description", "sec*")));
        assertEquals(List.of("/0.0.1"), list(filter("type", "TEST")));
        assertEquals(List.of("/1.0.0"), list(filter("version", "1.0.0")));
        assertEquals(List.of(), list(filter("version", "1.0.x")));
        assertEquals(3, list(filter("name", "my-*")).size());
        assertEquals(3, list(filter("name", "*tool*")).size());
        assertEquals(List.of(), list(filter("name", "MY-TOOL")));
        assertEquals(List.of(), list(MAPPER.createObjectNode().put("owner", "Amazon")));
        assertEquals(List.of(), arns(service.listComponents(MAPPER.createObjectNode(), "us-west-2"),
                "componentVersionList"));
    }

    @Test
    void aListRefusesWhatItCannotFilterBy() {
        refused("InvalidParameterValueException", () -> list(filter("nope", "x")));
        refused("InvalidParameterValueException", () -> list(filter("version", "1.0.*")));
        refused("InvalidParameterValueException", () -> list(filter("name", "my*tool")));
        refused("InvalidParameterValueException", () -> list(filter("name", "*tool")));
        refused("InvalidParameterValueException", () -> list(MAPPER.createObjectNode().put("owner", "Nope")));
        refused("InvalidParameterValueException", () -> list(MAPPER.createObjectNode().put("maxResults", 0)));
        refused("InvalidParameterValueException", () -> list(MAPPER.createObjectNode().put("maxResults", 101)));
        refused("InvalidParameterValueException", () -> list(MAPPER.createObjectNode().put("nextToken", "nope")));
        refused("InvalidParameterCombinationException", () -> list(filter("version", "1.0.0").put("byName", true)));
    }

    @Test
    void buildsAreListedFromTheLatestAndPaged() {
        for (int i = 0; i < 11; i++) {
            String command = "echo " + i;
            create("1.0.0", request -> request.put("data", document(command)));
        }
        create("1.2.0", request -> { });
        ObjectNode request = MAPPER.createObjectNode().put("componentVersionArn", NAME_ARN + "/1.x.x");
        List<String> all = arns(service.listComponentBuildVersions(request, REGION), "componentSummaryList");
        assertEquals(List.of("/1.2.0/1", "/1.0.0/11", "/1.0.0/10", "/1.0.0/9"), all.subList(0, 4));

        List<String> paged = new ArrayList<>();
        ObjectNode page = service.listComponentBuildVersions(request.put("maxResults", 5), REGION);
        while (true) {
            paged.addAll(arns(page, "componentSummaryList"));
            if (!page.has("nextToken")) {
                break;
            }
            request.put("nextToken", page.get("nextToken").stringValue());
            page = service.listComponentBuildVersions(request, REGION);
        }
        assertEquals(all, paged);
        assertEquals(List.of(), arns(service.listComponentBuildVersions(MAPPER.createObjectNode()
                .put("componentVersionArn", NAME_ARN + "/9.9.9"), REGION), "componentSummaryList"));
        refused("InvalidParameterValueException", () -> service.listComponentBuildVersions(MAPPER.createObjectNode()
                .put("componentVersionArn", NAME_ARN + "/1.0.0/1"), REGION));
    }

    @Test
    void onlyABuildCanBeDeletedAndOnlyOnce() {
        String arn = create("1.0.0", request -> { });
        refused("InvalidParameterValueException", () -> service.deleteComponent(NAME_ARN + "/1.0.0", REGION));
        refused("ResourceNotFoundException", () -> service.deleteComponent(arn, "us-west-2"));
        service.deleteComponent(arn, REGION);
        refused("ResourceNotFoundException", () -> service.deleteComponent(arn, REGION));
        refused("ResourceNotFoundException", () -> get(arn));
    }

    @Test
    void tagsBelongToABuild() {
        String arn = create("1.0.0", request -> request.putObject("tags").put("team", "a"));
        service.tagResource(REGION, arn, Map.of("added", "1"));
        service.untagResource(REGION, arn, List.of("team"));
        assertEquals(Map.of("added", "1"), service.listTags(REGION, arn));
        assertEquals(Map.of(), service.listTags(REGION,
                create("1.0.0", request -> request.put("data", document("two")))));
        refused("BadRequestException", () -> service.listTags(REGION, NAME_ARN + "/1.0.0"));
        refused("NotFoundException", () -> service.listTags(REGION, NAME_ARN + "/1.0.0/99"));
        refused("BadRequestException", () -> create("1.0.1", request -> request.putObject("tags").put("aws:x", "1")));
        refused("InvalidParameterValueException", () -> create("1.0.1", request -> request.putObject("tags")));
        refused("BadRequestException", () -> create("1.0.1", request -> {
            ObjectNode tags = request.putObject("tags");
            for (int i = 0; i < 51; i++) {
                tags.put("k" + i, "v");
            }
        }));
    }
}
