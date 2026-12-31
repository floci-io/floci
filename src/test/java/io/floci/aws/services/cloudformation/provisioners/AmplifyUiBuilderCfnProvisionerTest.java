package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderService;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderService.Kind;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderTestService;
import io.floci.aws.services.amplifyuibuilder.model.UiEntity;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.IdentityHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code AWS::AmplifyUIBuilder::*} against the real service on in-memory storage. */
class AmplifyUiBuilderCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "000000000000";
    private static final String STACK = "studio";
    private static final String APP = "d1a2b3c4d5e6f7";
    private static final String COMPONENT = "AWS::AmplifyUIBuilder::Component";
    private static final String FORM = "AWS::AmplifyUIBuilder::Form";
    private static final String THEME = "AWS::AmplifyUIBuilder::Theme";

    private final MutableClock clock = new MutableClock();
    private final AmplifyUiBuilderService service = spy(AmplifyUiBuilderTestService.create(ACCOUNT, REGION, clock));
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final AmplifyUiBuilderCfnProvisioner provisioner = new AmplifyUiBuilderCfnProvisioner(service, config);
    private final CloudFormationTemplateEngine engine =
            CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, STACK, MAPPER, value -> value);
    /** The properties each resource was last provisioned with, the previous ones of its next update. */
    private final Map<StackResource, JsonNode> applied = new IdentityHashMap<>();

    @BeforeEach
    void enableTheService() {
        when(config.services().amplifyuibuilder().enabled()).thenReturn(true);
    }

    @Test
    void theTypesFollowTheServiceBeingTurnedOff() {
        assertFalse(provisioner.serviceDisabled());

        when(config.services().amplifyuibuilder().enabled()).thenReturn(false);

        assertTrue(provisioner.serviceDisabled());
        assertEquals("floci.services.amplifyuibuilder.enabled", provisioner.serviceEnabledFlag());
    }

    @Test
    void aThemeThatCannotBeReadAfterItsCreateIsRemoved() {
        doThrow(new AwsException("InternalServerException", "read failed", 500))
                .when(service).stored(any(), anyString(), anyString(), anyString(), anyString());

        assertThrows(AwsException.class, () -> create(THEME, "\"Name\":\"Dark\",\"Values\":[]"));

        verify(service).delete(any(), anyString(), anyString(), anyString(), anyString());
    }

    /** The template AWS deployed in a recorded check, but for the names. */
    @Test
    void keysOfTheTemplatesMapsAreKept() {
        StackResource resource = create(COMPONENT, """
                "Name":"Header","ComponentType":"Text","Properties":{"Label":{"Value":"Hello World"}},
                "Variants":[{"VariantValues":{"Platform":"web"},
                  "Overrides":{"Button-1":{"type":"style","value":"red"}}}],
                "Overrides":{"Button-1":{"type":"style","value":"green"}},
                "BindingProperties":{"Label":{"Type":"String","DefaultValue":"untitled",
                  "BindingProperties":{"Field":"title","Model":"Post"}}},"Tags":{"Team":"web"}""");

        UiEntity stored = stored(Kind.COMPONENT, resource);
        assertEquals(json("""
                {"name":"Header","componentType":"Text","properties":{"Label":{"value":"Hello World"}},
                 "variants":[{"variantValues":{"Platform":"web"},
                   "overrides":{"Button-1":{"type":"style","value":"red"}}}],
                 "overrides":{"Button-1":{"type":"style","value":"green"}},
                 "bindingProperties":{"Label":{"type":"String","defaultValue":"untitled",
                   "bindingProperties":{"field":"title","model":"Post"}}}}"""), stored.content());
        assertEquals(Map.of("Team", "web"), stored.tags());
        assertEquals(APP + "|staging|" + stored.id(), resource.getPhysicalId());
        assertEquals(Map.of("Id", stored.id(), "CreatedAt", stored.createdAt(), "ModifiedAt", stored.modifiedAt()),
                resource.getAttributes());
    }

    @Test
    void formHasOnlyItsIdAsAnAttribute() {
        StackResource form = create(FORM, form("Contact"));

        UiEntity stored = stored(Kind.FORM, form);
        assertEquals(Map.of("Id", stored.id()), form.getAttributes());
        assertEquals("16px", stored.content().at("/style/outerPadding/value").stringValue());
        assertEquals("Heading", stored.content().at("/sectionalElements/heading1/type").stringValue());
    }

    @Test
    void updateReplacesTheThemeAndRollsBack() {
        StackResource theme = create(THEME, """
                "Name":"Dark","Values":[],"Overrides":[],"Tags":{"team":"web","old":"1"}""");
        UiEntity before = stored(Kind.THEME, theme);
        clock.advance(Duration.ofSeconds(1));

        update(theme, """
                "Name":"Light","Values":[{"Key":"font","Value":{"Value":"Inter"}}],"Tags":{"team":"store"}""");

        UiEntity after = stored(Kind.THEME, theme);
        assertEquals(before.id(), after.id());
        assertEquals("Light", after.content().path("name").stringValue());
        assertFalse(after.content().has("overrides"));
        assertEquals(Map.of("team", "store"), after.tags());
        assertEquals(after.modifiedAt(), theme.getAttributes().get("ModifiedAt"));

        assertTrue(provisioner.rollbackUpdate(theme));
        assertEquals(before, stored(Kind.THEME, theme));
    }

    @Test
    void updateWhoseTaggingFailsPutsTheEntityBack() {
        StackResource theme = create(THEME, "\"Name\":\"Dark\",\"Values\":[]");
        UiEntity before = stored(Kind.THEME, theme);
        doThrow(new AwsException("InternalServerException", "tagging failed", 500))
                .when(service).tagResource(anyString(), anyString(), any());

        assertThrows(AwsException.class,
                () -> update(theme, "\"Name\":\"Light\",\"Values\":[],\"Tags\":{\"team\":\"web\"}"));

        assertEquals(before, stored(Kind.THEME, theme));
    }

    @Test
    void tagCallThatFindsNothingNamesTheApp() {
        StackResource theme = create(THEME, "\"Name\":\"Dark\",\"Values\":[]");
        doThrow(new AwsException("ResourceNotFoundException", "Resource was not found", 404))
                .when(service).tagResource(anyString(), anyString(), any());

        AwsException missing = assertThrows(AwsException.class,
                () -> update(theme, "\"Name\":\"Dark\",\"Values\":[],\"Tags\":{\"team\":\"web\"}"));

        assertEquals("Resource of type 'AWS::AmplifyUIBuilder::Theme' with identifier '" + APP + "' was not found.",
                missing.getMessage());
    }

    @Test
    void reservedTagKeyIsRefusedOnAnUpdateToo() {
        StackResource theme = create(THEME, "\"Name\":\"Dark\",\"Values\":[],\"Tags\":{\"team\":\"web\"}");
        UiEntity before = stored(Kind.THEME, theme);

        AwsException refused = assertThrows(AwsException.class,
                () -> update(theme, "\"Name\":\"Light\",\"Values\":[],\"Tags\":{\"AWS:team\":\"web\"}"));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(before, stored(Kind.THEME, theme));
    }

    @Test
    void missingOrEmptyPathMembersAreRefusedBeforeAnythingIsStored() {
        for (Map.Entry<String, String> refusal : Map.of(
                "\"EnvironmentName\":\"staging\"", "Parameter 'appId' must not be null",
                "\"AppId\":\"" + APP + "\"", "Parameter 'environmentName' must not be null",
                "\"AppId\":\"\",\"EnvironmentName\":\"staging\"", "appId cannot be empty.").entrySet()) {
            StackResource theme = new StackResource();
            theme.setLogicalId("Theme");
            theme.setResourceType(THEME);

            AwsException refused = assertThrows(AwsException.class, () -> provision(theme,
                    "{" + refusal.getKey() + ",\"Name\":\"Dark\",\"Values\":[]}", null));

            assertEquals("InternalFailure", refused.getErrorCode());
            assertEquals(refusal.getValue(), refused.getMessage());
        }
        verify(service, never()).create(any(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void newEnvironmentMakesANewEntity() {
        StackResource theme = create(THEME, "\"Name\":\"Dark\",\"Values\":[]");
        String before = theme.getPhysicalId();

        provision(theme, """
                {"AppId":"%s","EnvironmentName":"prod","Name":"Dark","Values":[]}""".formatted(APP), before);

        assertNotEquals(before, theme.getPhysicalId());
        assertTrue(theme.getPhysicalId().startsWith(APP + "|prod|"));
    }

    /** What AWS answered for such a form. */
    @Test
    void refusalWithoutAnErrorTypeIsAnInternalFailure() {
        AwsException refused = assertThrows(AwsException.class, () -> create(FORM, form("contact")));

        assertEquals("InternalFailure", refused.getErrorCode());
        assertEquals("Entity name is not a valid name", refused.getMessage());
    }

    @Test
    void deletedEntityIsGoneAndAMissingOneIsFine() {
        StackResource theme = create(THEME, "\"Name\":\"Dark\",\"Values\":[]");

        provisioner.delete(theme, REGION);
        provisioner.delete(theme, REGION);

        AwsException missing = assertThrows(AwsException.class,
                () -> update(theme, "\"Name\":\"Light\",\"Values\":[]"));
        assertEquals("NotFound", missing.getErrorCode());
        assertEquals("Resource of type 'AWS::AmplifyUIBuilder::Theme' with identifier "
                + "'The item specified was not found' was not found.", missing.getMessage());
    }

    private static String form(String name) {
        return """
                "Name":"%s","DataType":{"DataSourceType":"DataStore","DataTypeName":"Post"},
                "FormActionType":"create","SchemaVersion":"1.0","Fields":{"title":{"Label":"Title"}},
                "Style":{"OuterPadding":{"Value":"16px"}},
                "SectionalElements":{"heading1":{"Type":"Heading","Level":2,"Text":"New Post"}}""".formatted(name);
    }

    private UiEntity stored(Kind kind, StackResource resource) {
        return service.stored(kind, APP, "staging", resource.getAttributes().get("Id"), REGION);
    }

    private StackResource create(String type, String properties) {
        StackResource resource = new StackResource();
        resource.setLogicalId(type.substring(type.lastIndexOf(':') + 1));
        resource.setResourceType(type);
        return provision(resource, inStaging(properties), null);
    }

    private void update(StackResource resource, String properties) {
        provision(resource, inStaging(properties), resource.getPhysicalId());
    }

    private static String inStaging(String properties) {
        return "{\"AppId\":\"" + APP + "\",\"EnvironmentName\":\"staging\"," + properties + "}";
    }

    private StackResource provision(StackResource resource, String properties, String priorPhysicalId) {
        JsonNode props = MAPPER.readTree(properties);
        provisioner.provision(resource, props, new ProvisionContext(engine, REGION, ACCOUNT, STACK, priorPhysicalId,
                event -> { }, applied.get(resource)));
        applied.put(resource, props);
        return resource;
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
