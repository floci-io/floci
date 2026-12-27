package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.amplify.AmplifyDomainService;
import io.floci.aws.services.amplify.AmplifyService;
import io.floci.aws.services.amplify.AmplifyTestServices;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.Branch;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** {@code AWS::Amplify::*} against the real Amplify services on in-memory storage. */
class AmplifyCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "000000000000";
    private static final String STACK = "site";
    private static final String APP = "AWS::Amplify::App";
    private static final String BRANCH = "AWS::Amplify::Branch";
    private static final String DOMAIN = "AWS::Amplify::Domain";
    private static final String WEBHOOK = "AWS::Amplify::Webhook";

    private AmplifyService amplify;
    private AmplifyDomainService domains;
    private AmplifyCfnProvisioner provisioner;
    private EmulatorConfig config;
    private CloudFormationTemplateEngine engine;
    /** The properties each resource was last provisioned with, the previous ones of its next update. */
    private final Map<StackResource, JsonNode> applied = new IdentityHashMap<>();

    @BeforeEach
    void setUp() {
        AmplifyTestServices services = AmplifyTestServices.create(ACCOUNT, REGION, -1);
        amplify = spy(services.amplify());
        domains = services.domains();
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().amplify().enabled()).thenReturn(true);
        provisioner = new AmplifyCfnProvisioner(amplify, domains, config);
        engine = CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, STACK, MAPPER, value -> value);
    }

    @Test
    void anAppIsMadeFromAllItsProperties() {
        StackResource resource = create(APP, """
                {"Name":"shop","Description":"The shop","Platform":"WEB",
                 "IAMServiceRole":"arn:aws:iam::000000000000:role/a",
                 "EnvironmentVariables":[{"Name":"STAGE","Value":"beta"},{"Name":"EMPTY","Value":""}],
                 "CustomRules":[{"Source":"/a","Target":"/b","Status":"302"}],
                 "BasicAuthConfig":{"EnableBasicAuth":true,"Username":"ana","Password":"secret-1"},
                 "AutoBranchCreationConfig":{"EnableAutoBranchCreation":true,"AutoBranchCreationPatterns":["feature*"],
                   "Stage":"BETA","EnvironmentVariables":[{"Name":"A","Value":"1"}]},
                 "Tags":[{"Key":"team","Value":"web"}]}""");

        App app = amplify.getApp(resource.getAttributes().get("AppId"), REGION);
        assertEquals(app.getAppArn(), resource.getPhysicalId());
        assertEquals(Map.of("Arn", app.getAppArn(), "AppId", app.getAppId(), "AppName", "shop",
                "DefaultDomain", app.getDefaultDomain()), resource.getAttributes());
        assertEquals("The shop", app.getDescription());
        assertEquals("arn:aws:iam::000000000000:role/a", app.getIamServiceRoleArn());
        assertEquals(Map.of("STAGE", "beta", "EMPTY", ""), app.getEnvironmentVariables());
        assertEquals(credentials("ana:secret-1"), app.getBasicAuthCredentials());
        assertEquals(Map.of("team", "web"), amplify.listTags(REGION, app.getAppArn()));
        JsonNode stored = MAPPER.valueToTree(app);
        assertEquals("302", stored.at("/customRules/0/status").stringValue());
        assertTrue(stored.path("enableAutoBranchCreation").booleanValue());
        assertEquals("feature*", stored.at("/autoBranchCreationPatterns/0").stringValue());
        assertEquals("BETA", stored.at("/autoBranchCreationConfig/stage").stringValue());
        assertEquals("1", stored.at("/autoBranchCreationConfig/environmentVariables/A").stringValue());
    }

    @Test
    void anUpdateKeepsWhatTheTemplateDropsButForTheTags() {
        StackResource app = create(APP, """
                {"Name":"shop","Description":"The shop",
                 "Tags":[{"Key":"team","Value":"web"},{"Key":"old","Value":"1"}]}""");
        String arn = app.getPhysicalId();

        update(app, """
                {"Name":"store","Tags":[{"Key":"team","Value":"store"}]}""");

        App updated = amplify.getApp(app.getAttributes().get("AppId"), REGION);
        assertEquals(arn, app.getPhysicalId());
        assertEquals("store", app.getAttributes().get("AppName"));
        assertEquals("The shop", updated.getDescription());
        assertEquals(Map.of("team", "store"), amplify.listTags(REGION, arn));

        assertTrue(provisioner.rollbackUpdate(app));
        assertEquals("shop", amplify.getApp(updated.getAppId(), REGION).getName());
        assertEquals(Map.of("team", "web", "old", "1"), amplify.listTags(REGION, arn));
        assertFalse(app.getAttributes().containsKey(CfnRollback.AMPLIFY_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateWhoseTaggingFailsPutsTheAppBack() {
        StackResource app = create(APP, "{\"Name\":\"shop\"}");
        doThrow(new AwsException("InternalFailureException", "tagging failed", 500))
                .when(amplify).tagResource(anyString(), anyString(), any());

        assertThrows(AwsException.class, () -> update(app, """
                {"Name":"store","Tags":[{"Key":"team","Value":"web"}]}"""));

        assertEquals("shop", amplify.getApp(app.getAttributes().get("AppId"), REGION).getName());
    }

    @Test
    void anAppThatCannotBeReadAfterItsCreateIsRemoved() {
        doThrow(new AwsException("InternalFailureException", "read failed", 500))
                .when(amplify).getApp(anyString(), anyString());

        assertThrows(AwsException.class, () -> create(APP, "{\"Name\":\"shop\"}"));

        assertTrue(amplify.listApps(null, null, REGION).items().isEmpty());
    }

    @Test
    void theTypesFollowTheServiceBeingTurnedOff() {
        assertFalse(provisioner.serviceDisabled());

        when(config.services().amplify().enabled()).thenReturn(false);

        assertTrue(provisioner.serviceDisabled());
        assertEquals("floci.services.amplify.enabled", provisioner.serviceEnabledFlag());
    }

    @Test
    void basicAuthOfAnAppNeedsBothOnlyWhenItIsOn() {
        AwsException refused = assertThrows(AwsException.class, () -> create(APP, """
                {"Name":"shop","BasicAuthConfig":{"EnableBasicAuth":true,"Username":"ana"}}"""));
        assertEquals("Username or Password cannot be empty", refused.getMessage());

        StackResource off = create(APP, """
                {"Name":"shop","BasicAuthConfig":{"EnableBasicAuth":false,"Username":"ana","Password":"secret-1"}}""");
        assertNull(amplify.getApp(off.getAttributes().get("AppId"), REGION).getBasicAuthCredentials());
    }

    @Test
    void readOnlyPropertyIsRefused() {
        AwsException refused = assertThrows(AwsException.class,
                () -> create(APP, "{\"Name\":\"shop\",\"AppId\":\"d1\"}"));
        assertTrue(refused.getMessage().contains("AppId"), refused.getMessage());
        assertTrue(amplify.listApps(null, null, REGION).items().isEmpty());
    }

    @Test
    void aBranchChangesInPlaceAndMovesWithItsName() {
        String appId = app();
        StackResource branch = create(BRANCH, """
                {"AppId":"%s","BranchName":"feature/one","Stage":"BETA",
                 "BasicAuthConfig":{"Username":"ana","Password":"secret-1"}}""".formatted(appId));
        Branch made = amplify.getBranch(appId, "feature/one", REGION);
        assertEquals(made.getBranchArn(), branch.getPhysicalId());
        assertEquals(Map.of("Arn", made.getBranchArn()), branch.getAttributes());
        assertEquals(credentials("ana:secret-1"), made.getBasicAuthCredentials());

        update(branch, """
                {"AppId":"%s","BranchName":"feature/one","Stage":"PRODUCTION"}""".formatted(appId));
        assertEquals("PRODUCTION", amplify.getBranch(appId, "feature/one", REGION).getStage());
        assertTrue(provisioner.rollbackUpdate(branch));
        assertEquals("BETA", amplify.getBranch(appId, "feature/one", REGION).getStage());

        String before = branch.getPhysicalId();
        update(branch, "{\"AppId\":\"%s\",\"BranchName\":\"two\"}".formatted(appId));
        assertNotEquals(before, branch.getPhysicalId());
        assertEquals("two", amplify.getBranch(appId, "two", REGION).getBranchName());
    }

    /** What AWS answered: it names no identifier, as the branch has none yet. */
    @Test
    void aBranchOfAnUnknownAppIsNotFound() {
        AwsException missing = assertThrows(AwsException.class,
                () -> create(BRANCH, "{\"AppId\":\"d123456789\",\"BranchName\":\"main\"}"));

        assertEquals("NotFound", missing.getErrorCode());
        assertEquals("Resource of type 'AWS::Amplify::Branch' with identifier 'null' was not found.",
                missing.getMessage());
    }

    @Test
    void aDomainHasItsRecordsAsAttributes() {
        String appId = app();
        create(BRANCH, "{\"AppId\":\"%s\",\"BranchName\":\"main\"}".formatted(appId));
        String properties = """
                {"AppId":"%s","DomainName":"site.test","SubDomainSettings":[{"Prefix":"%s","BranchName":"main"}]}""";

        StackResource domain = create(DOMAIN, properties.formatted(appId, "www"));

        Map<String, String> attributes = domain.getAttributes();
        String record = "_abc.site.test. CNAME _def.acm-validations.aws.";
        assertEquals(Set.of("Arn", "DomainStatus", "StatusReason", "CertificateRecord", "Certificate"),
                attributes.keySet());
        assertEquals("arn:aws:amplify:eu-west-1:000000000000:apps/" + appId + "/domains/site.test",
                domain.getPhysicalId());
        assertEquals("PENDING_VERIFICATION", attributes.get("DomainStatus"));
        assertEquals("No reason found", attributes.get("StatusReason"));
        assertEquals(record, attributes.get("CertificateRecord"));
        assertEquals(MAPPER.createObjectNode().put("CertificateType", "AMPLIFY_MANAGED")
                .put("CertificateVerificationDNSRecord", record), MAPPER.readTree(attributes.get("Certificate")));

        AwsException again = assertThrows(AwsException.class,
                () -> create(DOMAIN, properties.formatted(appId, "www")));
        assertEquals("AlreadyExists", again.getErrorCode());

        update(domain, properties.formatted(appId, "shop"));
        assertEquals("shop", prefix(appId));
        assertTrue(domain.getAttributes().containsKey("UpdateStatus"));
        assertTrue(provisioner.rollbackUpdate(domain));
        assertEquals("www", prefix(appId));
    }

    @Test
    void aWebhookIsTaggedAfterItIsMade() {
        String appId = app();
        create(BRANCH, "{\"AppId\":\"%s\",\"BranchName\":\"main\"}".formatted(appId));

        StackResource webhook = create(WEBHOOK, """
                {"AppId":"%s","BranchName":"main","Description":"push","Tags":[{"Key":"team","Value":"web"}]}"""
                .formatted(appId));

        Map<String, String> attributes = webhook.getAttributes();
        assertEquals(Set.of("Arn", "WebhookId", "WebhookUrl"), attributes.keySet());
        assertEquals(amplify.getWebhook(attributes.get("WebhookId"), REGION).getWebhookArn(), webhook.getPhysicalId());
        assertEquals(Map.of("team", "web"), amplify.listTags(REGION, webhook.getPhysicalId()));

        update(webhook, "{\"AppId\":\"%s\",\"BranchName\":\"main\",\"Description\":\"pull\"}".formatted(appId));
        assertEquals("pull", amplify.getWebhook(attributes.get("WebhookId"), REGION).getDescription());
        assertEquals(Map.of(), amplify.listTags(REGION, webhook.getPhysicalId()));
    }

    @Test
    void whatIsGoneAlreadyCountsAsDeleted() {
        String appId = app();
        StackResource branch = create(BRANCH, "{\"AppId\":\"%s\",\"BranchName\":\"main\"}".formatted(appId));

        amplify.deleteApp(appId, REGION);

        provisioner.delete(branch, REGION);
    }

    private String app() {
        return create(APP, "{\"Name\":\"shop\"}").getAttributes().get("AppId");
    }

    private String prefix(String appId) {
        return domains.get(appId, "site.test", REGION).at("/subDomains/0/subDomainSetting/prefix").stringValue();
    }

    /** What Amplify keeps of {@code plain}, sent as its API takes it. */
    private String credentials(String plain) {
        return amplify.createApp(MAPPER.createObjectNode().put("name", "same").put("enableBasicAuth", true)
                .put("basicAuthCredentials", Base64.getEncoder()
                        .encodeToString(plain.getBytes(StandardCharsets.UTF_8))), REGION).getBasicAuthCredentials();
    }

    private StackResource create(String type, String properties) {
        StackResource resource = new StackResource();
        resource.setLogicalId(type.substring(type.lastIndexOf(':') + 1));
        resource.setResourceType(type);
        return provision(resource, properties, null);
    }

    /** Provisions {@code resource} again with {@code properties}, as an UpdateStack does. */
    private void update(StackResource resource, String properties) {
        provision(resource, properties, resource.getPhysicalId());
    }

    private StackResource provision(StackResource resource, String properties, String priorPhysicalId) {
        JsonNode props = MAPPER.readTree(properties);
        provisioner.provision(resource, props, new ProvisionContext(engine, REGION, ACCOUNT, STACK, priorPhysicalId,
                event -> { }, applied.get(resource)));
        applied.put(resource, props);
        return resource;
    }
}
