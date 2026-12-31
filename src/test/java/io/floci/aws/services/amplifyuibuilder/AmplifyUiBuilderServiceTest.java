package io.floci.aws.services.amplifyuibuilder;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderService.Kind;
import io.floci.aws.services.amplifyuibuilder.model.UiEntity;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmplifyUiBuilderServiceTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String APP = "d1a2b3c4d5e6f7";
    private static final String ENVIRONMENT = "staging";

    private final MutableClock clock = new MutableClock();
    private final AccountAwareStorageBackend<UiEntity> entities = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AmplifyUiBuilderService service = new AmplifyUiBuilderService(
            entities, AccountAwareStorageBackend.inMemory(ACCOUNT),
            new RegionResolver(REGION, ACCOUNT), clock);

    @Test
    void createKnowsNoModifiedAtYetAndAReadDoes() {
        JsonNode created = create(Kind.COMPONENT, component("Header"));

        assertFalse(created.has("modifiedAt"));
        assertEquals(json("{}"), created.path("tags"));
        JsonNode read = service.get(Kind.COMPONENT, APP, ENVIRONMENT, id(created), REGION);
        assertEquals(created.path("createdAt"), read.path("createdAt"));
        assertEquals(read.path("createdAt"), read.path("modifiedAt"));
        assertEquals("before", read.at("/properties/label/value").stringValue());
    }

    @Test
    void updateReplacesTheFormAndKeepsItsTags() {
        String id = id(create(Kind.FORM, form("Contact")));
        clock.advance(Duration.ofSeconds(1));

        JsonNode updated = service.update(Kind.FORM, APP, ENVIRONMENT, id, json("""
                {"cta":{"position":"bottom"}}"""), REGION);

        assertEquals("Contact", updated.path("name").stringValue());
        assertEquals("bottom", updated.at("/cta/position").stringValue());
        assertFalse(updated.has("style"));
        assertEquals(json("{\"team\":\"web\"}"), updated.path("tags"));
        assertTrue(updated.path("modifiedAt").stringValue().compareTo(updated.path("createdAt").stringValue()) > 0);
    }

    @Test
    void themeValueWithoutChildrenIsReadWithAnEmptyList() {
        JsonNode created = create(Kind.THEME, """
                {"name":"dark","values":[{"key":"a","value":{"children":[{"key":"b","value":{"value":"1"}}]}}]}""");

        assertEquals(json("""
                [{"key":"a","value":{"children":[{"key":"b","value":{"value":"1","children":[]}}]}}]"""),
                created.path("values"));
    }

    @Test
    void refusalsAreThoseOfAws() {
        String id = id(create(Kind.COMPONENT, component("Header")));
        List<JsonNode> before = everything();

        assertRefused(409, "Item name already exists", () -> create(Kind.COMPONENT, component("Header")));
        assertRefused(404, "The item specified was not found",
                () -> service.get(Kind.COMPONENT, APP, ENVIRONMENT, "none", REGION));
        assertRefused(404, "The item specified was not found",
                () -> service.update(Kind.COMPONENT, APP, ENVIRONMENT, "none", json("{\"name\":\"Ghost\"}"), REGION));
        assertRefused(404, "Unable to find item to delete",
                () -> service.delete(Kind.COMPONENT, APP, ENVIRONMENT, "none", REGION));
        assertRefused(400, "The item requests does not belong to that app or environment",
                () -> service.get(Kind.COMPONENT, "dother", ENVIRONMENT, id, REGION));
        assertRefused(400, "Entity name is not a valid name", () -> create(Kind.FORM, form("contact")));
        assertRefused(400, "Feature none is not valid",
                () -> service.putFlag(APP, ENVIRONMENT, "none", json("{\"newValue\":\"true\"}"), REGION));
        assertEquals(before, everything());
    }

    @Test
    void refusedUpdateLeavesTheEntityAsItWas() {
        create(Kind.FORM, form("Contact"));
        String id = id(create(Kind.FORM, form("Order")));
        List<JsonNode> before = everything();

        assertRefused(409, "Item name already exists", () -> service.update(Kind.FORM, APP, ENVIRONMENT, id,
                json("{\"name\":\"Contact\"}"), REGION));
        assertRefused(400, "Entity name is not a valid name", () -> service.update(Kind.FORM, APP, ENVIRONMENT, id,
                json("{\"name\":\"order\"}"), REGION));
        assertEquals(before, everything());
    }

    @Test
    void reservedTagKeyIsRefusedInAnyCaseOnCreate() {
        List<JsonNode> before = everything();

        for (String key : List.of("aws:team", "AWS:team")) {
            assertRefused(400, "Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)",
                    () -> create(Kind.FORM, form("Contact").replace("\"team\"", "\"" + key + "\"")));
        }
        assertEquals(before, everything());
    }

    @Test
    void valueOutsideAnEnumIsNamedByItsPath() {
        List<JsonNode> before = everything();
        AwsException refused = assertThrows(AwsException.class,
                () -> create(Kind.FORM, form("Contact").replace("\"create\"", "\"replace\"")));

        assertEquals(json("""
                {"message":"One or more request parameters were not valid","fields":{"formToCreate.formActionType":
                 {"message":"should be one of the following; ['create', 'update']","value":"replace"}}}"""),
                refused.getExtendedData().get("errors"));
        assertEquals(before, everything());
    }

    @Test
    void entitiesAreListedInTheOrderOfTheirCreation() {
        for (String name : List.of("C", "A", "B")) {
            create(Kind.COMPONENT, component(name));
        }
        service.create(Kind.COMPONENT, APP, "other", json(component("A")), REGION);

        JsonNode first = service.list(Kind.COMPONENT, APP, ENVIRONMENT, 2, null, REGION);
        assertEquals(List.of("C", "A"), names(first));
        assertFalse(first.path("entities").get(0).has("properties"));
        JsonNode second = service.list(Kind.COMPONENT, APP, ENVIRONMENT, 2, first.path("nextToken").stringValue(),
                REGION);
        assertEquals(List.of("B"), names(second));
        assertFalse(second.has("nextToken"));
        assertTrue(service.export(Kind.COMPONENT, APP, ENVIRONMENT, null, REGION).path("entities").get(0)
                .has("properties"));
        assertThrows(AwsException.class,
                () -> service.list(Kind.COMPONENT, APP, ENVIRONMENT, 2, "none", REGION));
    }

    @Test
    void flagsAreKeptPerEnvironment() {
        service.putFlag(APP, ENVIRONMENT, "autoGenerateForms", json("{\"newValue\":\"false\"}"), REGION);

        assertEquals("false", flag(ENVIRONMENT));
        assertEquals("true", flag("other"));
    }

    @Test
    void tagsAreOfTheEntityItsArnNames() {
        String id = id(create(Kind.FORM, form("Contact")));
        String arn = "arn:aws:amplifyuibuilder:us-east-1:000000000000:app/" + APP + "/environment/staging/forms/" + id;

        service.tagResource(REGION, arn, Map.of("env", "test"));
        service.untagResource(REGION, arn, List.of("team"));

        assertEquals(Map.of("env", "test"), service.listTags(REGION, arn));
        assertEquals(Map.of("env", "test"), service.storedTags(arn));
        for (String other : List.of(arn.replace("forms", "themes"), arn.replace("staging", "dev"),
                arn.replace(ACCOUNT, "111111111111"), arn.replace("us-east-1", "us-west-2"))) {
            assertEquals("ResourceNotFoundException",
                    assertThrows(AwsException.class, () -> service.listTags(REGION, other)).getErrorCode(), other);
        }
        AwsException reserved = assertThrows(AwsException.class,
                () -> service.checkTagRequest(arn, json("{\"tags\":{\"AWS:a\":\"b\"}}")));
        assertEquals("InvalidParameterException", reserved.getErrorCode());
        assertEquals("Invalid tag key. Customers cannot set tag keys starting with aws: (case insensitive)",
                reserved.getMessage());
    }

    /** All the environment holds: its components, forms, themes and flags. */
    private List<JsonNode> everything() {
        return List.of(service.export(Kind.COMPONENT, APP, ENVIRONMENT, null, REGION),
                service.export(Kind.FORM, APP, ENVIRONMENT, null, REGION),
                service.export(Kind.THEME, APP, ENVIRONMENT, null, REGION),
                service.metadata(APP, ENVIRONMENT, REGION));
    }

    @Test
    void storedTagsAreReadFromTheAccountOfTheArnAndTagCallsAreNot() {
        String other = "111111111111";
        entities.putForAccount(other, REGION + "/themes/t1", new UiEntity(REGION, APP, ENVIRONMENT, "themes", "t1", 1,
                json("{\"name\":\"dark\"}"), Map.of("team", "other"), "now", "now"));
        String arn = "arn:aws:amplifyuibuilder:us-east-1:" + other + ":app/" + APP + "/environment/staging/themes/t1";

        assertEquals(Map.of("team", "other"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(other, ACCOUNT)));
        assertThrows(AwsException.class, () -> service.listTags(REGION, arn));
    }

    private String flag(String environment) {
        return service.metadata(APP, environment, REGION).at("/features/autoGenerateForms").stringValue();
    }

    private JsonNode create(Kind kind, String body) {
        return service.create(kind, APP, ENVIRONMENT, json(body), REGION);
    }

    private static String component(String name) {
        return """
                {"name":"%s","componentType":"Text","properties":{"label":{"value":"before"}},"variants":[],
                 "overrides":{},"bindingProperties":{}}""".formatted(name);
    }

    private static String form(String name) {
        return """
                {"name":"%s","dataType":{"dataSourceType":"DataStore","dataTypeName":"Post"},
                 "formActionType":"create","fields":{},"style":{},"sectionalElements":{},"schemaVersion":"1.0",
                 "tags":{"team":"web"}}""".formatted(name);
    }

    private static List<String> names(JsonNode page) {
        return page.path("entities").valueStream().map(entity -> entity.path("name").stringValue()).toList();
    }

    private static String id(JsonNode entity) {
        return entity.path("id").stringValue();
    }

    private static void assertRefused(int status, String message, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(status, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
