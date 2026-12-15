package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;
import java.util.Spliterators;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static io.floci.aws.testing.TestPatterns.UUID_PATTERN;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoJsonHandlerTest {

    private CognitoJsonHandler handler;
    private ObjectMapper mapper = JacksonConfig.jsonMapper();

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        CognitoService service = new CognitoService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(), // revokedTokenStore
                "http://localhost:4566",
                regionResolver,
                null,
                mock(AcmService.class)
        );
        handler = new CognitoJsonHandler(service, mapper);
    }

    @Test
    void signUpReturnsGeneratedSubAsUserSub() {
        ObjectNode poolReq = mapper.createObjectNode();
        poolReq.put("PoolName", "signup-pool");
        JsonNode poolBody = (JsonNode) handler.handle("CreateUserPool", poolReq, "us-east-1").getEntity();
        String poolId = poolBody.get("UserPool").get("Id").asString();

        ObjectNode clientReq = mapper.createObjectNode();
        clientReq.put("UserPoolId", poolId);
        clientReq.put("ClientName", "signup-client");
        JsonNode clientBody = (JsonNode) handler.handle("CreateUserPoolClient", clientReq, "us-east-1").getEntity();
        String clientId = clientBody.get("UserPoolClient").get("ClientId").asString();

        ObjectNode signUpReq = mapper.createObjectNode();
        signUpReq.put("ClientId", clientId);
        signUpReq.put("Username", "test@example.com");
        signUpReq.put("Password", "Password123!");
        ArrayNode attrs = signUpReq.putArray("UserAttributes");
        ObjectNode emailAttr = attrs.addObject();
        emailAttr.put("Name", "email");
        emailAttr.put("Value", "test@example.com");

        Response response = handler.handle("SignUp", signUpReq, "us-east-1");
        assertEquals(200, response.getStatus());

        JsonNode body = (JsonNode) response.getEntity();
        String userSub = body.get("UserSub").asString();
        assertNotEquals("test@example.com", userSub,
                "UserSub must be the generated UUID, not the username");
        assertTrue(userSub.matches(UUID_PATTERN),
                "UserSub should be a UUID, got: " + userSub);
    }

    @Test
    void createUserPoolReturnsRichResponse() {
        ObjectNode request = mapper.createObjectNode();
        request.put("PoolName", "test-pool");
        ArrayNode schema = request.putArray("Schema");
        ObjectNode attr = schema.addObject();
        attr.put("Name", "email");
        attr.put("AttributeDataType", "String");

        Response response = handler.handle("CreateUserPool", request, "us-east-1");
        assertEquals(200, response.getStatus());

        JsonNode body = (JsonNode) response.getEntity();
        JsonNode pool = body.get("UserPool");

        assertNotNull(pool.get("Id"));
        assertEquals("test-pool", pool.get("Name").asString());
        assertTrue(pool.get("Arn").asString().contains("arn:aws:cognito-idp:us-east-1:000000000000:userpool/"));
        assertEquals("Enabled", pool.get("Status").asString());

        // Check mandatory blocks for Terraform
        assertNotNull(pool.get("SchemaAttributes"));
        assertEquals(20, pool.get("SchemaAttributes").size(),
                "DescribeUserPool must always return all 20 Cognito standard attributes");
        assertTrue(schemaNames(pool).contains("email"));

        assertNotNull(pool.get("Policies"));
        assertNotNull(pool.get("LambdaConfig"));
        assertNotNull(pool.get("AdminCreateUserConfig"));
        assertNotNull(pool.get("AccountRecoverySetting"));
        assertEquals("ESSENTIALS", pool.get("UserPoolTier").asString());
    }

    @Test
    void adminListDevicesReadsLimitAndPaginationTokenAndListsNoDevices() {
        ObjectNode poolReq = mapper.createObjectNode();
        poolReq.put("PoolName", "devices-pool");
        poolReq.putObject("DeviceConfiguration").put("ChallengeRequiredOnNewDevice", false);
        String poolId = ((JsonNode) handler.handle("CreateUserPool", poolReq, "us-east-1").getEntity())
                .get("UserPool").get("Id").asString();
        ObjectNode userReq = mapper.createObjectNode();
        userReq.put("UserPoolId", poolId);
        userReq.put("Username", "alice");
        userReq.put("MessageAction", "SUPPRESS");
        handler.handle("AdminCreateUser", userReq, "us-east-1");

        ObjectNode listReq = mapper.createObjectNode();
        listReq.put("UserPoolId", poolId);
        listReq.put("Username", "alice");
        listReq.put("Limit", 60);
        Response listed = handler.handle("AdminListDevices", listReq, "us-east-1");
        assertEquals(200, listed.getStatus());
        assertEquals(mapper.createObjectNode().set("Devices", mapper.createArrayNode()), listed.getEntity());

        listReq.put("Limit", 61);
        assertTrue(assertThrows(AwsException.class, () -> handler.handle("AdminListDevices", listReq, "us-east-1"))
                .getMessage().contains("Value '61' at 'limit'"));
        listReq.put("Limit", 1);
        listReq.put("PaginationToken", "");
        assertTrue(assertThrows(AwsException.class, () -> handler.handle("AdminListDevices", listReq, "us-east-1"))
                .getMessage().startsWith("2 validation errors detected: Value '' at 'paginationToken'"));
        listReq.put("PaginationToken", 7);
        AwsException numericToken = assertThrows(AwsException.class,
                () -> handler.handle("AdminListDevices", listReq, "us-east-1"));
        assertEquals("SerializationException", numericToken.getErrorCode());
        assertEquals("PaginationToken must be a string.", numericToken.getMessage());
    }

    @Test
    void adminDeleteSoftwareTokenNamesTheUserItWasGiven() {
        ObjectNode poolReq = mapper.createObjectNode();
        poolReq.put("PoolName", "totp-pool");
        String poolId = ((JsonNode) handler.handle("CreateUserPool", poolReq, "us-east-1").getEntity())
                .get("UserPool").get("Id").asString();
        ObjectNode userReq = mapper.createObjectNode();
        userReq.put("UserPoolId", poolId);
        userReq.put("Username", "alice");
        userReq.put("MessageAction", "SUPPRESS");
        handler.handle("AdminCreateUser", userReq, "us-east-1");

        ObjectNode deleteReq = mapper.createObjectNode();
        deleteReq.put("UserPoolId", poolId);
        deleteReq.put("Username", "alice");
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> handler.handle("AdminDeleteSoftwareToken", deleteReq, "us-east-1")).getErrorCode());
        deleteReq.put("Username", "bob");
        assertEquals("UserNotFoundException", assertThrows(AwsException.class,
                () -> handler.handle("AdminDeleteSoftwareToken", deleteReq, "us-east-1")).getErrorCode());
    }

    @Test
    void createAndDescribeUserPoolAgreeOnUnconfiguredOptionalBlocks() {
        // #2200: CreateUserPool and a later DescribeUserPool disagreed on DeviceConfiguration,
        // EmailConfiguration, and UserPoolAddOns when the request never configured them - an
        // empty object one moment, filled in or absent the next - so a Terraform apply looked
        // clean and the very next plan reported perpetual drift.
        ObjectNode request = mapper.createObjectNode();
        request.put("PoolName", "minimal-pool");

        JsonNode created = (JsonNode) handler.handle("CreateUserPool", request, "us-east-1").getEntity();
        JsonNode createdPool = created.get("UserPool");

        ObjectNode describeReq = mapper.createObjectNode();
        describeReq.put("UserPoolId", createdPool.get("Id").asString());
        JsonNode described = (JsonNode) handler.handle("DescribeUserPool", describeReq, "us-east-1").getEntity();
        JsonNode describedPool = described.get("UserPool");

        for (JsonNode pool : List.of(createdPool, describedPool)) {
            // AWS's JSON protocol serializes only members with a value provided - an
            // unconfigured pool omits these keys entirely, it doesn't write a JSON null
            // (confirmed against moto's DescribeUserPool, which never emits either key unset).
            assertFalse(pool.has("DeviceConfiguration"));
            assertFalse(pool.has("UserPoolAddOns"));
            assertEquals("COGNITO_DEFAULT", pool.get("EmailConfiguration").get("EmailSendingAccount").asString());
        }
    }

    @Test
    void createUserPoolResponseDoesNotLeakReservedTag() {
        ObjectNode request = mapper.createObjectNode();
        request.put("PoolName", "pinned-pool");
        ObjectNode tags = request.putObject("UserPoolTags");
        tags.put(ReservedTags.OVERRIDE_ID_KEY, "us-east-1_testpool1");
        tags.put("env", "test");

        Response response = handler.handle("CreateUserPool", request, "us-east-1");
        assertEquals(200, response.getStatus());

        JsonNode body = (JsonNode) response.getEntity();
        JsonNode pool = body.get("UserPool");
        assertEquals("us-east-1_testpool1", pool.get("Id").asString());
        assertEquals("test", pool.get("UserPoolTags").get("env").asString());
        assertFalse(pool.get("UserPoolTags").has(ReservedTags.OVERRIDE_ID_KEY));
    }

    @Test
    void updateAndDescribeUserPoolResponsesDoNotLeakReservedTag() {
        ObjectNode createRequest = mapper.createObjectNode();
        createRequest.put("PoolName", "update-pool");
        JsonNode createBody = (JsonNode) handler.handle("CreateUserPool", createRequest, "us-east-1").getEntity();
        String poolId = createBody.get("UserPool").get("Id").asString();

        ObjectNode updateRequest = mapper.createObjectNode();
        updateRequest.put("UserPoolId", poolId);
        ObjectNode tags = updateRequest.putObject("UserPoolTags");
        tags.put(ReservedTags.OVERRIDE_ID_KEY, "late-id");
        tags.put("env", "test");

        Response updateResponse = handler.handle("UpdateUserPool", updateRequest, "us-east-1");
        assertEquals(200, updateResponse.getStatus());

        JsonNode updateBody = (JsonNode) updateResponse.getEntity();
        JsonNode updatedPool = updateBody.get("UserPool");
        assertEquals("test", updatedPool.get("UserPoolTags").get("env").asString());
        assertFalse(updatedPool.get("UserPoolTags").has(ReservedTags.OVERRIDE_ID_KEY));

        ObjectNode describeRequest = mapper.createObjectNode();
        describeRequest.put("UserPoolId", poolId);
        Response describeResponse = handler.handle("DescribeUserPool", describeRequest, "us-east-1");
        assertEquals(200, describeResponse.getStatus());

        JsonNode describeBody = (JsonNode) describeResponse.getEntity();
        JsonNode describedPool = describeBody.get("UserPool");
        assertEquals("test", describedPool.get("UserPoolTags").get("env").asString());
        assertFalse(describedPool.get("UserPoolTags").has(ReservedTags.OVERRIDE_ID_KEY));
    }

    @Test
    void tagListAndUntagResourceRoundTrip() {
        ObjectNode createRequest = mapper.createObjectNode();
        createRequest.put("PoolName", "tag-pool");
        JsonNode createBody = (JsonNode) handler.handle("CreateUserPool", createRequest, "us-east-1").getEntity();
        JsonNode createdPool = createBody.get("UserPool");
        String resourceArn = createdPool.get("Arn").asString();

        ObjectNode tagRequest = mapper.createObjectNode();
        tagRequest.put("ResourceArn", resourceArn);
        ObjectNode tags = tagRequest.putObject("Tags");
        tags.put("env", "test");
        tags.put("team", "platform");

        Response tagResponse = handler.handle("TagResource", tagRequest, "us-east-1");
        assertEquals(200, tagResponse.getStatus());

        ObjectNode listRequest = mapper.createObjectNode();
        listRequest.put("ResourceArn", resourceArn);
        Response listResponse = handler.handle("ListTagsForResource", listRequest, "us-east-1");
        assertEquals(200, listResponse.getStatus());
        JsonNode listedTags = ((JsonNode) listResponse.getEntity()).get("Tags");
        assertEquals("test", listedTags.get("env").asString());
        assertEquals("platform", listedTags.get("team").asString());

        ObjectNode untagRequest = mapper.createObjectNode();
        untagRequest.put("ResourceArn", resourceArn);
        untagRequest.putArray("TagKeys").add("team");

        Response untagResponse = handler.handle("UntagResource", untagRequest, "us-east-1");
        assertEquals(200, untagResponse.getStatus());

        JsonNode afterUntag = ((JsonNode) handler.handle("ListTagsForResource", listRequest, "us-east-1").getEntity()).get("Tags");
        assertEquals("test", afterUntag.get("env").asString());
        assertFalse(afterUntag.has("team"));
    }

    @Test
    void describeUserPoolWithNoSchemaReturnsAllTwentyStandardAttributes() {
        ObjectNode create = mapper.createObjectNode();
        create.put("PoolName", "no-schema-pool");
        JsonNode created = (JsonNode) handler.handle("CreateUserPool", create, "us-east-1").getEntity();
        String poolId = created.get("UserPool").get("Id").asString();

        ObjectNode describe = mapper.createObjectNode();
        describe.put("UserPoolId", poolId);
        JsonNode body = (JsonNode) handler.handle("DescribeUserPool", describe, "us-east-1").getEntity();
        JsonNode schema = body.get("UserPool").get("SchemaAttributes");

        assertEquals(20, schema.size());
        Set<String> names = schemaNames(body.get("UserPool"));
        List.of("sub", "name", "given_name", "family_name", "middle_name", "nickname",
                "preferred_username", "profile", "picture", "website", "email",
                "email_verified", "gender", "birthdate", "zoneinfo", "locale",
                "phone_number", "phone_number_verified", "address", "updated_at")
                .forEach(n -> assertTrue(names.contains(n), "missing standard attribute: " + n));
    }

    @Test
    void describeUserPoolMergesCustomAttributeAfterStandardOnes() {
        ObjectNode create = mapper.createObjectNode();
        create.put("PoolName", "custom-attr-pool");
        ArrayNode schema = create.putArray("Schema");
        ObjectNode custom = schema.addObject();
        custom.put("Name", "custom:tenant_id");
        custom.put("AttributeDataType", "String");

        JsonNode created = (JsonNode) handler.handle("CreateUserPool", create, "us-east-1").getEntity();
        String poolId = created.get("UserPool").get("Id").asString();

        ObjectNode describe = mapper.createObjectNode();
        describe.put("UserPoolId", poolId);
        JsonNode body = (JsonNode) handler.handle("DescribeUserPool", describe, "us-east-1").getEntity();
        JsonNode schemaNode = body.get("UserPool").get("SchemaAttributes");

        assertEquals(21, schemaNode.size(), "20 standard + 1 custom");
        Set<String> names = schemaNames(body.get("UserPool"));
        assertTrue(names.contains("custom:tenant_id"));
        assertTrue(names.contains("sub"));
        assertTrue(names.contains("email"));
        // custom attribute must be last (after all standard ones)
        assertEquals("custom:tenant_id", schemaNode.get(20).get("Name").asString());
    }

    @Test
    void describeUserPoolExplicitStandardAttributeOverridesDefault() {
        ObjectNode create = mapper.createObjectNode();
        create.put("PoolName", "override-attr-pool");
        ArrayNode schema = create.putArray("Schema");
        ObjectNode emailOverride = schema.addObject();
        emailOverride.put("Name", "email");
        emailOverride.put("AttributeDataType", "String");
        emailOverride.put("Required", true);

        JsonNode created = (JsonNode) handler.handle("CreateUserPool", create, "us-east-1").getEntity();
        String poolId = created.get("UserPool").get("Id").asString();

        ObjectNode describe = mapper.createObjectNode();
        describe.put("UserPoolId", poolId);
        JsonNode body = (JsonNode) handler.handle("DescribeUserPool", describe, "us-east-1").getEntity();
        JsonNode schemaNode = body.get("UserPool").get("SchemaAttributes");

        assertEquals(20, schemaNode.size(), "override should not add a duplicate entry");
        JsonNode emailAttr = StreamSupport.stream(Spliterators.spliteratorUnknownSize(
                schemaNode.values().iterator(), 0), false)
                .filter(n -> "email".equals(n.get("Name").asString()))
                .findFirst()
                .orElseThrow();
        assertTrue(emailAttr.get("Required").asBoolean(), "email must be required per the override");
    }

    // =========================================================================
    // Issue #1306 — DescribeUserPoolClient extended configuration
    // =========================================================================

    @Test
    void describeUserPoolClientReturnsExtendedConfigurationFields() {
        ObjectNode poolReq = mapper.createObjectNode();
        poolReq.put("PoolName", "client-pool");
        JsonNode poolBody = (JsonNode) handler.handle("CreateUserPool", poolReq, "us-east-1").getEntity();
        String poolId = poolBody.get("UserPool").get("Id").asString();

        ObjectNode clientReq = mapper.createObjectNode();
        clientReq.put("UserPoolId", poolId);
        clientReq.put("ClientName", "extended-client");
        clientReq.put("GenerateSecret", true);
        clientReq.put("AllowedOAuthFlowsUserPoolClient", true);
        clientReq.putArray("AllowedOAuthFlows").add("code");
        clientReq.putArray("AllowedOAuthScopes").add("openid").add("email");
        clientReq.putObject("AnalyticsConfiguration")
                .put("ApplicationId", "d70b2ba36a8c4dc5a04a0451a31a1e12")
                .put("ExternalId", "my-external-id")
                .put("RoleArn", "arn:aws:iam::123456789012:role/test-cognitouserpool-role")
                .put("UserDataShared", true);
        clientReq.putArray("CallbackURLs").add("https://example.com").add("http://localhost");
        clientReq.put("DefaultRedirectURI", "https://example.com");
        clientReq.putArray("ExplicitAuthFlows").add("ALLOW_USER_AUTH").add("ALLOW_REFRESH_TOKEN_AUTH");
        clientReq.put("AccessTokenValidity", 6);
        clientReq.put("IdTokenValidity", 7);
        clientReq.putArray("LogoutURLs").add("https://example.com/logout");
        clientReq.put("PreventUserExistenceErrors", "ENABLED");
        clientReq.putArray("ReadAttributes").add("email").add("address");
        clientReq.put("RefreshTokenValidity", 8);
        clientReq.putArray("SupportedIdentityProviders").add("COGNITO").add("Google");
        clientReq.putObject("TokenValidityUnits")
                .put("AccessToken", "hours")
                .put("IdToken", "minutes")
                .put("RefreshToken", "days");
        clientReq.putArray("WriteAttributes").add("family_name").add("email");
        clientReq.putObject("RefreshTokenRotation")
                .put("Feature", "ENABLED")
                .put("RetryGracePeriodSeconds", 30);
        clientReq.put("EnableTokenRevocation", true);

        JsonNode clientBody = (JsonNode) handler.handle("CreateUserPoolClient", clientReq, "us-east-1").getEntity();
        String clientId = clientBody.get("UserPoolClient").get("ClientId").asString();

        ObjectNode describeReq = mapper.createObjectNode();
        describeReq.put("UserPoolId", poolId);
        describeReq.put("ClientId", clientId);

        JsonNode describeBody = (JsonNode) handler.handle("DescribeUserPoolClient", describeReq, "us-east-1").getEntity();
        JsonNode client = describeBody.get("UserPoolClient");

        assertTrue(client.get("AllowedOAuthFlowsUserPoolClient").asBoolean());
        assertEquals("code", client.get("AllowedOAuthFlows").get(0).asString());
        assertEquals("openid", client.get("AllowedOAuthScopes").get(0).asString());
        assertEquals("d70b2ba36a8c4dc5a04a0451a31a1e12", client.get("AnalyticsConfiguration").get("ApplicationId").asString());
        assertEquals("https://example.com", client.get("CallbackURLs").get(0).asString());
        assertEquals("https://example.com", client.get("DefaultRedirectURI").asString());
        assertEquals("ALLOW_USER_AUTH", client.get("ExplicitAuthFlows").get(0).asString());
        assertEquals(6, client.get("AccessTokenValidity").asInt());
        assertEquals(7, client.get("IdTokenValidity").asInt());
        assertEquals("https://example.com/logout", client.get("LogoutURLs").get(0).asString());
        assertEquals("ENABLED", client.get("PreventUserExistenceErrors").asString());
        assertEquals("email", client.get("ReadAttributes").get(0).asString());
        assertEquals(8, client.get("RefreshTokenValidity").asInt());
        assertEquals("COGNITO", client.get("SupportedIdentityProviders").get(0).asString());
        assertEquals("hours", client.get("TokenValidityUnits").get("AccessToken").asString());
        assertEquals("family_name", client.get("WriteAttributes").get(0).asString());
        assertEquals("ENABLED", client.get("RefreshTokenRotation").get("Feature").asString());
        assertTrue(client.get("EnableTokenRevocation").asBoolean());
    }

    @Test
    void tagResourceRejectsReservedKey() {
        ObjectNode createRequest = mapper.createObjectNode();
        createRequest.put("PoolName", "tag-pool");
        JsonNode createBody = (JsonNode) handler.handle("CreateUserPool", createRequest, "us-east-1").getEntity();
        String resourceArn = createBody.get("UserPool").get("Arn").asString();

        ObjectNode tagRequest = mapper.createObjectNode();
        tagRequest.put("ResourceArn", resourceArn);
        tagRequest.putObject("Tags").put(ReservedTags.OVERRIDE_ID_KEY, "late-id");

        AwsException exception = assertThrows(
                AwsException.class,
                () -> handler.handle("TagResource", tagRequest, "us-east-1")
        );
        assertEquals("ValidationException", exception.getErrorCode());
    }

    // Issue #1505: CreateUserPoolClient must not emit optional block fields
    // as empty {} in the JSON response when they were not set
    @Test
    void createUserPoolClientDoesNotReturnOptionalBlockKeysWhenNotSet() {
        ObjectNode poolReq = mapper.createObjectNode();
        poolReq.put("PoolName", "minimal-pool");
        JsonNode poolBody = (JsonNode) handler.handle("CreateUserPool", poolReq, "us-east-1").getEntity();
        String poolId = poolBody.get("UserPool").get("Id").asString();

        ObjectNode clientReq = mapper.createObjectNode();
        clientReq.put("UserPoolId", poolId);
        clientReq.put("ClientName", "minimal-client");

        Response createResp = handler.handle("CreateUserPoolClient", clientReq, "us-east-1");
        assertEquals(200, createResp.getStatus());
        JsonNode createClient = ((JsonNode) createResp.getEntity()).get("UserPoolClient");

        assertFalse(createClient.has("AnalyticsConfiguration"),
                "CreateUserPoolClient must not return AnalyticsConfiguration when not set");
        assertFalse(createClient.has("TokenValidityUnits"),
                "CreateUserPoolClient must not return TokenValidityUnits when not set");
        assertFalse(createClient.has("RefreshTokenRotation"),
                "CreateUserPoolClient must not return RefreshTokenRotation when not set");
    }

    // Issue #1563 — AdminLinkProviderForUser

    @Test
    void adminLinkProviderForUserReturnsEmptyBody() {
        String poolId = createPoolWithUser("link-pool", "alice");

        Response response = handler.handle("AdminLinkProviderForUser",
                linkRequest(poolId, "alice", "Google", "google-sub-123"), "us-east-1");

        assertEquals(200, response.getStatus());
        JsonNode body = (JsonNode) response.getEntity();
        assertTrue(body.isObject());
        assertTrue(body.isEmpty(), "AdminLinkProviderForUser returns an empty JSON object");
    }

    @Test
    void adminLinkProviderForUserIdentitySurfacesInAdminGetUser() {
        String poolId = createPoolWithUser("link-getuser-pool", "alice");
        handler.handle("AdminLinkProviderForUser",
                linkRequest(poolId, "alice", "Google", "google-sub-123"), "us-east-1");

        ObjectNode getUser = mapper.createObjectNode();
        getUser.put("UserPoolId", poolId);
        getUser.put("Username", "alice");
        JsonNode body = (JsonNode) handler.handle("AdminGetUser", getUser, "us-east-1").getEntity();

        String identities = StreamSupport.stream(Spliterators.spliteratorUnknownSize(
                        body.get("UserAttributes").values().iterator(), 0), false)
                .filter(n -> "identities".equals(n.get("Name").asString()))
                .map(n -> n.get("Value").asString())
                .findFirst()
                .orElseThrow(() -> new AssertionError("identities attribute missing from AdminGetUser"));
        assertTrue(identities.contains("\"userId\":\"google-sub-123\""), identities);
        assertTrue(identities.contains("\"providerName\":\"Google\""), identities);
    }

    @Test
    void adminLinkProviderForUserUnknownUserThrows() {
        String poolId = createPoolWithUser("link-missing-pool", "alice");

        AwsException exception = assertThrows(AwsException.class, () ->
                handler.handle("AdminLinkProviderForUser",
                        linkRequest(poolId, "ghost", "Google", "google-sub-123"), "us-east-1"));
        assertEquals("UserNotFoundException", exception.getErrorCode());
    }

    private String createPoolWithUser(String poolName, String username) {
        ObjectNode poolReq = mapper.createObjectNode();
        poolReq.put("PoolName", poolName);
        JsonNode poolBody = (JsonNode) handler.handle("CreateUserPool", poolReq, "us-east-1").getEntity();
        String poolId = poolBody.get("UserPool").get("Id").asString();

        ObjectNode createUser = mapper.createObjectNode();
        createUser.put("UserPoolId", poolId);
        createUser.put("Username", username);
        handler.handle("AdminCreateUser", createUser, "us-east-1");
        return poolId;
    }

    private ObjectNode linkRequest(String poolId, String destinationUsername,
            String sourceProviderName, String sourceUserId) {
        ObjectNode request = mapper.createObjectNode();
        request.put("UserPoolId", poolId);
        request.putObject("DestinationUser")
                .put("ProviderName", "Cognito")
                .put("ProviderAttributeValue", destinationUsername);
        request.putObject("SourceUser")
                .put("ProviderName", sourceProviderName)
                .put("ProviderAttributeName", "Cognito_Subject")
                .put("ProviderAttributeValue", sourceUserId);
        return request;
    }

    private Set<String> schemaNames(JsonNode pool) {
        return StreamSupport.stream(
                        Spliterators.spliteratorUnknownSize(pool.get("SchemaAttributes").values().iterator(), 0), false)
                .map(n -> n.get("Name").asString())
                .collect(Collectors.toSet());
    }

    private String createPoolWithPrefixDomain(String domain) {
        ObjectNode poolReq = mapper.createObjectNode().put("PoolName", "domain-pool");
        String poolId = ((JsonNode) handler.handle("CreateUserPool", poolReq, "us-east-1").getEntity())
                .get("UserPool").get("Id").asString();
        ObjectNode domainReq = mapper.createObjectNode()
                .put("Domain", domain)
                .put("UserPoolId", poolId)
                .put("ManagedLoginVersion", 1);
        handler.handle("CreateUserPoolDomain", domainReq, "us-east-1");
        return poolId;
    }

    @Test
    void updateUserPoolDomainTreatsANullManagedLoginVersionAsAbsent() {
        String poolId = createPoolWithPrefixDomain("null-version");
        ObjectNode updateReq = mapper.createObjectNode().put("Domain", "null-version").put("UserPoolId", poolId);
        updateReq.putNull("ManagedLoginVersion");

        JsonNode updated = (JsonNode) handler.handle("UpdateUserPoolDomain", updateReq, "us-east-1").getEntity();

        assertEquals(1, updated.get("ManagedLoginVersion").asInt());
        JsonNode described = (JsonNode) handler.handle("DescribeUserPoolDomain",
                mapper.createObjectNode().put("Domain", "null-version"), "us-east-1").getEntity();
        assertEquals(1, described.get("DomainDescription").get("ManagedLoginVersion").asInt());
    }

    @Test
    void userPoolDomainRejectsAManagedLoginVersionThatIsNotAnInteger() {
        String poolId = createPoolWithPrefixDomain("typed-version");
        ObjectNode updateReq = mapper.createObjectNode()
                .put("Domain", "typed-version")
                .put("UserPoolId", poolId)
                .put("ManagedLoginVersion", "two");

        AwsException failure = assertThrows(AwsException.class,
                () -> handler.handle("UpdateUserPoolDomain", updateReq, "us-east-1"));

        assertEquals("SerializationException", failure.getErrorCode());
        JsonNode described = (JsonNode) handler.handle("DescribeUserPoolDomain",
                mapper.createObjectNode().put("Domain", "typed-version"), "us-east-1").getEntity();
        assertEquals(1, described.get("DomainDescription").get("ManagedLoginVersion").asInt());
    }
}
