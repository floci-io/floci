package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.cognito.CognitoService.UserPoolDomainNames;
import io.floci.aws.services.cognito.model.CognitoGroup;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.IdentityProvider;
import io.floci.aws.services.cognito.model.ManagedLoginBranding;
import io.floci.aws.services.cognito.model.ResourceServer;
import io.floci.aws.services.cognito.model.ResourceServerScope;
import io.floci.aws.services.cognito.model.RiskConfiguration;
import io.floci.aws.services.cognito.model.TermsDocument;
import io.floci.aws.services.cognito.model.UiCustomization;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.model.UserPoolClientSecret;
import io.floci.aws.services.cognito.model.UserPoolDomain;
import io.floci.aws.services.cognito.model.WebAuthnConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

@ApplicationScoped
public class CognitoJsonHandler {

    private final CognitoService service;
    private final ObjectMapper objectMapper;

    @Inject
    public CognitoJsonHandler(CognitoService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        // Every operation naming a UserPoolId is signed for the caller's region, except the unsigned
        // UpdateAuthEventFeedback, whose region Floci cannot know.
        if (region != null && request.hasNonNull("UserPoolId") && !"UpdateAuthEventFeedback".equals(action)) {
            service.requireUserPoolInRegion(JsonNodes.asText(request.path("UserPoolId")), region);
        }
        // The tag operations name the pool by ARN, and a domain is looked up by its name.
        if (region != null) {
            switch (action) {
                case "TagResource", "UntagResource", "ListTagsForResource" ->
                        service.requireUserPoolArnInRegion(JsonNodes.asText(request.path("ResourceArn")), region);
                case "DescribeUserPoolDomain" ->
                        service.requireUserPoolDomainInRegion(JsonNodes.asText(request.path("Domain")), region);
                default -> { }
            }
        }
        return switch (action) {
            case "CreateUserPool" -> handleCreateUserPool(request, region);
            case "DescribeUserPool" -> handleDescribeUserPool(request);
            case "ListUserPools" -> handleListUserPools(request);
            case "UpdateUserPool" -> handleUpdateUserPool(request, region);
            case "AddCustomAttributes" -> handleAddCustomAttributes(request);
            case "TagResource" -> handleTagResource(request);
            case "UntagResource" -> handleUntagResource(request);
            case "ListTagsForResource" -> handleListTagsForResource(request);
            case "GetUserPoolMfaConfig" -> handleGetUserPoolMfaConfig(request);
            case "SetUserPoolMfaConfig" -> handleSetUserPoolMfaConfig(request);
            case "DeleteUserPool" -> handleDeleteUserPool(request);
            case "CreateUserPoolClient" -> handleCreateUserPoolClient(request);
            case "DescribeUserPoolClient" -> handleDescribeUserPoolClient(request);
            case "ListUserPoolClients" -> handleListUserPoolClients(request);
            case "DeleteUserPoolClient" -> handleDeleteUserPoolClient(request);
            case "UpdateUserPoolClient" -> handleUpdateUserPoolClient(request);
            case "CreateResourceServer" -> handleCreateResourceServer(request);
            case "DescribeResourceServer" -> handleDescribeResourceServer(request);
            case "ListResourceServers" -> handleListResourceServers(request);
            case "UpdateResourceServer" -> handleUpdateResourceServer(request);
            case "DeleteResourceServer" -> handleDeleteResourceServer(request);
            case "CreateIdentityProvider" -> handleCreateIdentityProvider(request);
            case "DescribeIdentityProvider" -> handleDescribeIdentityProvider(request);
            case "ListIdentityProviders" -> handleListIdentityProviders(request);
            case "UpdateIdentityProvider" -> handleUpdateIdentityProvider(request);
            case "DeleteIdentityProvider" -> handleDeleteIdentityProvider(request);
            case "CreateUserPoolDomain" -> handleCreateUserPoolDomain(request);
            case "DescribeUserPoolDomain" -> handleDescribeUserPoolDomain(request);
            case "UpdateUserPoolDomain" -> handleUpdateUserPoolDomain(request);
            case "DeleteUserPoolDomain" -> handleDeleteUserPoolDomain(request);
            case "SetLogDeliveryConfiguration" -> handleSetLogDeliveryConfiguration(request);
            case "GetLogDeliveryConfiguration" -> handleGetLogDeliveryConfiguration(request);
            case "AdminResetUserPassword" -> handleAdminResetUserPassword(request);
            case "AdminCreateUser" -> handleAdminCreateUser(request);
            case "AdminGetUser" -> handleAdminGetUser(request);
            case "AdminDeleteUser" -> handleAdminDeleteUser(request);
            case "AdminSetUserPassword" -> handleAdminSetUserPassword(request);
            case "AdminUpdateUserAttributes" -> handleAdminUpdateUserAttributes(request);
            case "AdminDeleteUserAttributes" -> handleAdminDeleteUserAttributes(request);
            case "AdminUserGlobalSignOut" -> handleAdminUserGlobalSignOut(request);
            case "AdminEnableUser" -> handleAdminEnableUser(request);
            case "AdminDisableUser" -> handleAdminDisableUser(request);
            case "AdminLinkProviderForUser" -> handleAdminLinkProviderForUser(request);
            case "CreateManagedLoginBranding" -> handleCreateManagedLoginBranding(request);
            case "DescribeManagedLoginBranding" -> handleDescribeManagedLoginBranding(request);
            case "DescribeManagedLoginBrandingByClient" -> handleDescribeManagedLoginBrandingByClient(request);
            case "UpdateManagedLoginBranding" -> handleUpdateManagedLoginBranding(request);
            case "DeleteManagedLoginBranding" -> handleDeleteManagedLoginBranding(request);
            case "CreateTerms" -> termsResponse(request, service.termsDocuments().create(request));
            case "DescribeTerms" -> termsResponse(request, service.termsDocuments().describe(request));
            case "DescribeTermsByClient" -> termsResponse(request, service.termsDocuments().describeByClient(request));
            case "UpdateTerms" -> termsResponse(request, service.termsDocuments().update(request));
            case "DeleteTerms" -> handleDeleteTerms(request);
            case "ListTerms" -> handleListTerms(request);
            case "SetUICustomization" -> uiCustomizationResponse(request,
                    Optional.of(service.uiCustomizations().set(request)));
            case "GetUICustomization" -> uiCustomizationResponse(request, service.uiCustomizations().get(request));
            case "SetRiskConfiguration" -> riskConfigurationResponse(request,
                    Optional.of(service.riskConfigurations().set(request)));
            case "DescribeRiskConfiguration" -> riskConfigurationResponse(request,
                    service.riskConfigurations().describe(request));
            case "ListUsers" -> handleListUsers(request);
            case "InitiateAuth" -> handleInitiateAuth(request);
            case "AdminInitiateAuth" -> handleAdminInitiateAuth(request);
            case "RespondToAuthChallenge" -> handleRespondToAuthChallenge(request);
            case "AdminRespondToAuthChallenge" -> handleAdminRespondToAuthChallenge(request);
            case "AssociateSoftwareToken" -> handleAssociateSoftwareToken(request);
            case "VerifySoftwareToken" -> handleVerifySoftwareToken(request);
            case "SignUp" -> handleSignUp(request);
            case "ConfirmSignUp" -> handleConfirmSignUp(request);
            case "ResendConfirmationCode" -> handleResendConfirmationCode(request);
            case "AdminConfirmSignUp" -> handleAdminConfirmSignUp(request);
            case "ChangePassword" -> handleChangePassword(request);
            case "ForgotPassword" -> handleForgotPassword(request);
            case "ConfirmForgotPassword" -> handleConfirmForgotPassword(request);
            case "GetUser" -> handleGetUser(request);
            case "GetUserAuthFactors" -> handleGetUserAuthFactors(request);
            case "GetUserAttributeVerificationCode" -> handleGetUserAttributeVerificationCode(request);
            case "VerifyUserAttribute" -> handleVerifyUserAttribute(request);
            case "UpdateUserAttributes" -> handleUpdateUserAttributes(request);
            case "DeleteUserAttributes" -> handleDeleteUserAttributes(request);
            case "GlobalSignOut" -> handleGlobalSignOut(request);
            case "DeleteUser" -> handleDeleteUser(request);
            case "CreateGroup" -> handleCreateGroup(request);
            case "GetGroup" -> handleGetGroup(request);
            case "ListGroups" -> handleListGroups(request);
            case "DeleteGroup" -> handleDeleteGroup(request);
            case "UpdateGroup" -> handleUpdateGroup(request);
            case "ListUsersInGroup" -> handleListUsersInGroup(request);
            case "AdminAddUserToGroup" -> handleAdminAddUserToGroup(request);
            case "AdminRemoveUserFromGroup" -> handleAdminRemoveUserFromGroup(request);
            case "AdminListGroupsForUser" -> handleAdminListGroupsForUser(request);
            case "GetTokensFromRefreshToken" -> handleGetTokensFromRefreshToken(request);
            case "RevokeToken" -> handleRevokeToken(request);
            case "ListUserPoolClientSecrets" -> handleListUserPoolClientSecrets(request);
            case "AddUserPoolClientSecret" -> handleAddUserPoolClientSecret(request);
            case "DeleteUserPoolClientSecret" -> handleDeleteUserPoolClientSecret(request);
            case "AdminSetUserMFAPreference" -> handleAdminSetUserMFAPreference(request);
            case "SetUserMFAPreference" -> handleSetUserMFAPreference(request);
            case "StartWebAuthnRegistration" -> handleStartWebAuthnRegistration(request);
            case "CompleteWebAuthnRegistration" -> handleCompleteWebAuthnRegistration(request);
            case "ListWebAuthnCredentials" -> handleListWebAuthnCredentials(request);
            case "AdminListUserAuthEvents" -> handleAdminListUserAuthEvents(request);
            case "AdminUpdateAuthEventFeedback" -> handleAdminUpdateAuthEventFeedback(request);
            case "UpdateAuthEventFeedback" -> handleUpdateAuthEventFeedback(request);
            case "AdminListDevices" -> handleAdminListDevices(request);
            case "AdminDeleteSoftwareToken" -> handleAdminDeleteSoftwareToken(request);
            case "DeleteWebAuthnCredential" -> handleDeleteWebAuthnCredential(request);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                    .build();
        };
    }

    private Response handleCreateUserPool(JsonNode request, String region) {
        @SuppressWarnings("unchecked")
        Map<String, Object> reqMap = objectMapper.convertValue(request, Map.class);
        UserPool pool = service.createUserPool(reqMap, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("UserPool", userPoolToFullNode(pool));
        return Response.ok(response).build();
    }

    private Response handleDescribeUserPool(JsonNode request) {
        UserPool pool = service.describeUserPool(JsonNodes.asText(request.path("UserPoolId")));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("UserPool", userPoolToFullNode(pool));
        return Response.ok(response).build();
    }

    private Response handleListUserPools(JsonNode request) {
        PaginatedResult<UserPool> page = service.listUserPools(maxResults(request), nextToken(request));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("UserPools");
        page.items().forEach(p -> items.add(userPoolToDescriptionNode(p)));
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleUpdateUserPool(JsonNode request, String region) {
        @SuppressWarnings("unchecked")
        Map<String, Object> reqMap = objectMapper.convertValue(request, Map.class);
        UserPool pool = service.updateUserPool(reqMap, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("UserPool", userPoolToFullNode(pool));
        return Response.ok(response).build();
    }

    private Response handleAddCustomAttributes(JsonNode request) {
        String userPoolId = JsonNodes.asText(request.path("UserPoolId"));
        List<Map<String, Object>> customAttributes = new ArrayList<>();
        JsonNode attrsNode = request.path("CustomAttributes");
        if (attrsNode.isArray()) {
            for (JsonNode attrNode : attrsNode) {
                Map<String, Object> attr = objectMapper.convertValue(attrNode, new TypeReference<Map<String, Object>>() {});
                customAttributes.add(attr);
            }
        }
        if (customAttributes.isEmpty() || customAttributes.size() > 25) {
            throw new AwsException("InvalidParameterException", "CustomAttributes list size must be between 1 and 25.", 400);
        }
        service.addCustomAttributes(userPoolId, customAttributes);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleTagResource(JsonNode request) {
        @SuppressWarnings("unchecked")
        Map<String, String> tags = objectMapper.convertValue(request.path("Tags"), Map.class);
        service.tagResource(JsonNodes.asText(request.path("ResourceArn")), tags);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request) {
        service.untagResource(JsonNodes.asText(request.path("ResourceArn")), readStringList(request.path("TagKeys")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForResource(JsonNode request) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Tags", objectMapper.valueToTree(service.listTagsForResource(JsonNodes.asText(request.path("ResourceArn")))));
        return Response.ok(response).build();
    }

    private Response handleGetUserPoolMfaConfig(JsonNode request) {
        UserPool pool = service.describeUserPool(JsonNodes.asText(request.path("UserPoolId")));
        return Response.ok(buildMfaConfigResponse(pool)).build();
    }

    private Response handleSetUserPoolMfaConfig(JsonNode request) {
        JsonNode softwareToken = request.path("SoftwareTokenMfaConfiguration");
        UserPool pool = service.setUserPoolMfaConfig(
                JsonNodes.asText(request.path("UserPoolId")),
                request.hasNonNull("MfaConfiguration") ? JsonNodes.asText(request.path("MfaConfiguration")) : null,
                softwareToken.hasNonNull("Enabled") ? JsonNodes.asBoolean(softwareToken.path("Enabled"), false) : null,
                objectMember(request, "SmsMfaConfiguration"),
                objectMember(request, "EmailMfaConfiguration"),
                webAuthnConfiguration(request.path("WebAuthnConfiguration")));
        return Response.ok(buildMfaConfigResponse(pool)).build();
    }

    private Map<String, Object> objectMember(JsonNode request, String name) {
        return request.hasNonNull(name)
                ? objectMapper.convertValue(request.path(name), new TypeReference<Map<String, Object>>() {})
                : null;
    }

    private static WebAuthnConfiguration webAuthnConfiguration(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        WebAuthnConfiguration configuration = new WebAuthnConfiguration();
        configuration.setRelyingPartyId(node.hasNonNull("RelyingPartyId") ? JsonNodes.asText(node.path("RelyingPartyId")) : null);
        configuration.setUserVerification(
                node.hasNonNull("UserVerification") ? JsonNodes.asText(node.path("UserVerification")) : null);
        configuration.setFactorConfiguration(
                node.hasNonNull("FactorConfiguration") ? JsonNodes.asText(node.path("FactorConfiguration")) : null);
        return configuration;
    }

    /**
     * Shared by Get and Set, which answer with the same members. SoftwareTokenMfaConfiguration
     * and WebAuthnConfiguration are omitted while unset, matching the live service, which returns
     * only the factors that have been configured. A stored WebAuthnConfiguration reports
     * UserVerification as {@code preferred} when it was not given, the AWS default.
     */
    private ObjectNode buildMfaConfigResponse(UserPool pool) {
        ObjectNode response = objectMapper.createObjectNode();
        if (pool.getSoftwareTokenMfaEnabled() != null) {
            response.putObject("SoftwareTokenMfaConfiguration")
                    .put("Enabled", pool.getSoftwareTokenMfaEnabled());
        }
        response.put("MfaConfiguration", pool.getMfaConfiguration());
        if (pool.getSmsMfaConfiguration() != null) {
            response.set("SmsMfaConfiguration", objectMapper.valueToTree(pool.getSmsMfaConfiguration()));
        }
        if (pool.getEmailMfaConfiguration() != null) {
            response.set("EmailMfaConfiguration", objectMapper.valueToTree(pool.getEmailMfaConfiguration()));
        }
        WebAuthnConfiguration webAuthn = pool.getWebAuthnConfiguration();
        if (webAuthn != null) {
            ObjectNode node = response.putObject("WebAuthnConfiguration");
            if (webAuthn.getFactorConfiguration() != null) {
                node.put("FactorConfiguration", webAuthn.getFactorConfiguration());
            }
            if (webAuthn.getRelyingPartyId() != null) {
                node.put("RelyingPartyId", webAuthn.getRelyingPartyId());
            }
            node.put("UserVerification", CognitoService.webAuthnUserVerification(pool));
        }
        return response;
    }

    private Response handleDeleteUserPool(JsonNode request) {
        service.deleteUserPool(JsonNodes.asText(request.path("UserPoolId")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleCreateUserPoolClient(JsonNode request) {
        UserPoolClient client = service.createUserPoolClient(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ClientName")),
                JsonNodes.asBoolean(request.path("GenerateSecret"), false),
                JsonNodes.asBoolean(request.path("AllowedOAuthFlowsUserPoolClient"), false),
                readStringList(request.path("AllowedOAuthFlows")),
                readStringList(request.path("AllowedOAuthScopes")),
                request.path("AnalyticsConfiguration").isObject()
                        ? objectMapper.convertValue(request.path("AnalyticsConfiguration"),
                                new TypeReference<Map<String, Object>>() {})
                        : null,
                readStringList(request.path("CallbackURLs")),
                JsonNodes.asText(request.path("DefaultRedirectURI"), null),
                readStringList(request.path("ExplicitAuthFlows")),
                request.has("AccessTokenValidity") ? JsonNodes.asInt(request.path("AccessTokenValidity"), 0)
                        : null,
                request.has("IdTokenValidity") ? JsonNodes.asInt(request.path("IdTokenValidity"), 0) : null,
                readStringList(request.path("LogoutURLs")),
                JsonNodes.asText(request.path("PreventUserExistenceErrors"), null),
                readStringList(request.path("ReadAttributes")),
                request.has("RefreshTokenValidity") ? JsonNodes.asInt(request.path("RefreshTokenValidity"), 0)
                        : null,
                readStringList(request.path("SupportedIdentityProviders")),
                request.path("TokenValidityUnits").isObject()
                        ? objectMapper.convertValue(request.path("TokenValidityUnits"),
                                new TypeReference<Map<String, String>>() {})
                        : null,
                readStringList(request.path("WriteAttributes")),
                request.path("RefreshTokenRotation").isObject()
                        ? objectMapper.convertValue(request.path("RefreshTokenRotation"),
                                new TypeReference<Map<String, Object>>() {})
                        : null,
                request.has("EnableTokenRevocation")
                        ? JsonNodes.asBoolean(request.path("EnableTokenRevocation"), false)
                        : null,
                authSessionValidity(request),
                propagateUserContext(request)
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.set("UserPoolClient", clientToNode(client));
        return Response.ok(response).build();
    }

    private Response handleDescribeUserPoolClient(JsonNode request) {
        UserPoolClient client = service.addressedUserPoolClient(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ClientId"))
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.set("UserPoolClient", clientToNode(client));
        return Response.ok(response).build();
    }

    private Response handleListUserPoolClients(JsonNode request) {
        PaginatedResult<UserPoolClient> page = service.listUserPoolClients(
                JsonNodes.asText(request.path("UserPoolId")), maxResults(request), nextToken(request));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("UserPoolClients");
        page.items().forEach(c -> items.add(clientToDescriptionNode(c)));
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleDeleteUserPoolClient(JsonNode request) {
        service.deleteUserPoolClient(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ClientId"))
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUpdateUserPoolClient(JsonNode request) {
        UserPoolClient client = service.updateUserPoolClient(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ClientId")),
                request.has("ClientName") ? JsonNodes.asText(request.path("ClientName")) : null,
                request.has("AllowedOAuthFlowsUserPoolClient") ? JsonNodes.asBoolean(request.path("AllowedOAuthFlowsUserPoolClient"), false) : null,
                request.has("AllowedOAuthFlows") ? readStringList(request.path("AllowedOAuthFlows")) : null,
                request.has("AllowedOAuthScopes") ? readStringList(request.path("AllowedOAuthScopes")) : null,
                request.path("AnalyticsConfiguration").isObject()
                        ? objectMapper.convertValue(request.path("AnalyticsConfiguration"),
                        new TypeReference<Map<String, Object>>() {})
                        : null,
                request.has("CallbackURLs") ? readStringList(request.path("CallbackURLs")) : null,
                request.has("DefaultRedirectURI") ? JsonNodes.asText(request.path("DefaultRedirectURI"), null) : null,
                request.has("ExplicitAuthFlows") ? readStringList(request.path("ExplicitAuthFlows")) : null,
                request.has("AccessTokenValidity") ? JsonNodes.asInt(request.path("AccessTokenValidity"), 0) : null,
                request.has("IdTokenValidity") ? JsonNodes.asInt(request.path("IdTokenValidity"), 0) : null,
                request.has("LogoutURLs") ? readStringList(request.path("LogoutURLs")) : null,
                request.has("PreventUserExistenceErrors") ? JsonNodes.asText(request.path("PreventUserExistenceErrors"), null) : null,
                request.has("ReadAttributes") ? readStringList(request.path("ReadAttributes")) : null,
                request.has("RefreshTokenValidity") ? JsonNodes.asInt(request.path("RefreshTokenValidity"), 0) : null,
                request.has("SupportedIdentityProviders") ? readStringList(request.path("SupportedIdentityProviders")) : null,
                request.path("TokenValidityUnits").isObject()
                        ? objectMapper.convertValue(request.path("TokenValidityUnits"),
                        new TypeReference<Map<String, String>>() {})
                        : null,
                request.has("WriteAttributes") ? readStringList(request.path("WriteAttributes")) : null,
                request.path("RefreshTokenRotation").isObject()
                        ? objectMapper.convertValue(request.path("RefreshTokenRotation"),
                        new TypeReference<Map<String, Object>>() {})
                        : null,
                request.has("EnableTokenRevocation") ? JsonNodes.asBoolean(request.path("EnableTokenRevocation"), false) : null,
                authSessionValidity(request),
                propagateUserContext(request)
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.set("UserPoolClient", clientToNode(client));
        return Response.ok(response).build();
    }

    private Response handleCreateResourceServer(JsonNode request) {
        ResourceServer server = service.createResourceServer(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Identifier")),
                JsonNodes.asText(request.path("Name")),
                parseScopes(request.path("Scopes"))
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ResourceServer", resourceServerToNode(server));
        return Response.ok(response).build();
    }

    private Response handleDescribeResourceServer(JsonNode request) {
        ResourceServer server = service.describeResourceServer(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Identifier"))
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ResourceServer", resourceServerToNode(server));
        return Response.ok(response).build();
    }

    private Response handleListResourceServers(JsonNode request) {
        PaginatedResult<ResourceServer> page = service.listResourceServers(
                JsonNodes.asText(request.path("UserPoolId")), maxResults(request), nextToken(request));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("ResourceServers");
        page.items().forEach(server -> items.add(resourceServerToNode(server)));
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleUpdateResourceServer(JsonNode request) {
        ResourceServer server = service.updateResourceServer(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Identifier")),
                JsonNodes.asText(request.path("Name")),
                parseScopes(request.path("Scopes"))
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ResourceServer", resourceServerToNode(server));
        return Response.ok(response).build();
    }

    private Response handleDeleteResourceServer(JsonNode request) {
        service.deleteResourceServer(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Identifier"))
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleCreateIdentityProvider(JsonNode request) {
        IdentityProvider provider = service.createIdentityProvider(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ProviderName")),
                JsonNodes.asText(request.path("ProviderType"), null),
                readStringMap(request, "ProviderDetails"),
                readStringMap(request, "AttributeMapping"),
                readStringList(request, "IdpIdentifiers")
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.set("IdentityProvider", identityProviderToNode(provider, request.has("IdpIdentifiers")));
        return Response.ok(response).build();
    }

    private Response handleDescribeIdentityProvider(JsonNode request) {
        IdentityProvider provider = service.describeIdentityProvider(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ProviderName"))
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.set("IdentityProvider", identityProviderToNode(provider, true));
        return Response.ok(response).build();
    }

    private Response handleListIdentityProviders(JsonNode request) {
        PaginatedResult<IdentityProvider> page = service.listIdentityProviders(
                JsonNodes.asText(request.path("UserPoolId")), maxResults(request), nextToken(request));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("Providers");
        page.items().forEach(provider -> items.add(providerDescriptionToNode(provider)));
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleUpdateIdentityProvider(JsonNode request) {
        IdentityProvider provider = service.updateIdentityProvider(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ProviderName")),
                readStringMap(request, "ProviderDetails"),
                readStringMap(request, "AttributeMapping"),
                readStringList(request, "IdpIdentifiers")
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.set("IdentityProvider", identityProviderToNode(provider, request.has("IdpIdentifiers")));
        return Response.ok(response).build();
    }

    private Response handleDeleteIdentityProvider(JsonNode request) {
        service.deleteIdentityProvider(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ProviderName"))
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleCreateUserPoolDomain(JsonNode request) {
        UserPoolDomain domain = service.createUserPoolDomain(
                JsonNodes.asText(request.path("Domain")),
                JsonNodes.asText(request.path("UserPoolId")),
                customDomainConfig(request),
                managedLoginVersion(request)
        );
        return Response.ok(userPoolDomainResultToNode(domain)).build();
    }

    private Response handleUpdateUserPoolDomain(JsonNode request) {
        UserPoolDomain domain = service.updateUserPoolDomain(
                JsonNodes.asText(request.path("Domain")),
                JsonNodes.asText(request.path("UserPoolId")),
                customDomainConfig(request),
                managedLoginVersion(request)
        );
        return Response.ok(userPoolDomainResultToNode(domain)).build();
    }

    private Map<String, Object> customDomainConfig(JsonNode request) {
        JsonNode node = request.path("CustomDomainConfig");
        return node.isObject()
                ? objectMapper.convertValue(node, new TypeReference<Map<String, Object>>() {})
                : null;
    }

    /** Absent or null yields null; a value of another JSON type is a SerializationException, as on AWS. */
    private static Integer managedLoginVersion(JsonNode request) {
        JsonNode node = request.get("ManagedLoginVersion");
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber()) {
            throw new AwsException("SerializationException", "Expected integer or null", 400);
        }
        return JsonNodes.intValue(node);
    }

    /** CreateUserPoolDomain and UpdateUserPoolDomain share this result shape. */
    private ObjectNode userPoolDomainResultToNode(UserPoolDomain domain) {
        ObjectNode response = objectMapper.createObjectNode();
        if (domain.isCustomDomain()) {
            response.put("CloudFrontDomain", domain.getCloudFrontDistribution());
        }
        if (domain.getManagedLoginVersion() != null) {
            response.put("ManagedLoginVersion", domain.getManagedLoginVersion());
        }
        return response;
    }

    private Response handleDescribeUserPoolDomain(JsonNode request) {
        UserPoolDomain domain = service.describeUserPoolDomain(JsonNodes.asText(request.path("Domain")));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("DomainDescription", userPoolDomainToNode(domain));
        return Response.ok(response).build();
    }

    private Response handleSetLogDeliveryConfiguration(JsonNode request) {
        UserPool pool = service.setLogDeliveryConfiguration(
                JsonNodes.asText(request.path("UserPoolId")),
                readObjectList(request, "LogConfigurations")
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.set("LogDeliveryConfiguration", logDeliveryConfigurationToNode(pool));
        return Response.ok(response).build();
    }

    private Response handleGetLogDeliveryConfiguration(JsonNode request) {
        UserPool pool = service.getLogDeliveryConfiguration(JsonNodes.asText(request.path("UserPoolId")));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("LogDeliveryConfiguration", logDeliveryConfigurationToNode(pool));
        return Response.ok(response).build();
    }

    private ObjectNode logDeliveryConfigurationToNode(UserPool pool) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("UserPoolId", pool.getId());
        ArrayNode configurations = node.putArray("LogConfigurations");
        pool.getLogConfigurations().forEach(config -> configurations.add(objectMapper.valueToTree(config)));
        return node;
    }

    /** Absent or null yields null so the service can reject it. */
    private List<Map<String, Object>> readObjectList(JsonNode request, String member) {
        return readList(request, member, JsonNode::isObject,
                element -> objectMapper.convertValue(element, new TypeReference<Map<String, Object>>() {}),
                "Expected list or null", "Expected null");
    }

    /**
     * Reads a list member element by element. Absent or null yields null. A value that is not an array,
     * or an element that fails {@code elementCheck}, is a deserialization failure, which AWS reports as
     * SerializationException; a null element inside the array is dropped, which is what AWS does with it.
     */
    private static <T> List<T> readList(JsonNode request, String member, Predicate<JsonNode> elementCheck,
            Function<JsonNode, T> convert, String notListMessage, String badElementMessage) {
        JsonNode node = request.get(member);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new AwsException("SerializationException", notListMessage, 400);
        }
        List<T> values = new ArrayList<>();
        for (JsonNode element : node) {
            if (element.isNull()) {
                continue;
            }
            if (!elementCheck.test(element)) {
                throw new AwsException("SerializationException", badElementMessage, 400);
            }
            values.add(convert.apply(element));
        }
        return values;
    }

    private Response handleDeleteUserPoolDomain(JsonNode request) {
        service.deleteUserPoolDomain(
                JsonNodes.asText(request.path("Domain")),
                JsonNodes.asText(request.path("UserPoolId"))
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private ObjectNode userPoolDomainToNode(UserPoolDomain d) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("AWSAccountId", d.getAwsAccountId());
        if (d.getCloudFrontDistribution() != null) {
            node.put("CloudFrontDistribution", d.getCloudFrontDistribution());
        }
        if (d.isCustomDomain()) {
            ObjectNode customDomainConfig = node.putObject("CustomDomainConfig");
            customDomainConfig.put("CertificateArn", d.getCertificateArn());
            customDomainConfig.put("SecurityPolicy", d.getSecurityPolicy());
        }
        node.put("Domain", d.getDomain());
        if (d.getManagedLoginVersion() != null) {
            node.put("ManagedLoginVersion", d.getManagedLoginVersion());
        }
        node.put("S3Bucket", d.getS3Bucket());
        node.put("Status", d.getStatus());
        node.put("UserPoolId", d.getUserPoolId());
        node.put("Version", d.getVersion());
        return node;
    }

    private Response handleAdminCreateUser(JsonNode request) {
        Map<String, String> attrs = readNameValuePairs(request, "UserAttributes");
        String tempPassword = request.path("TemporaryPassword").isMissingNode() ? null
                : JsonNodes.asText(request.path("TemporaryPassword"), null);
        String messageAction = request.path("MessageAction").isMissingNode() ? null
                : JsonNodes.asText(request.path("MessageAction"), null);
        Map<String, String> validationData = readNameValuePairs(request, "ValidationData");
        Map<String, String> clientMetadata = clientMetadata(request);
        List<String> desiredDeliveryMediums = new ArrayList<>();
        request.path("DesiredDeliveryMediums").forEach(m -> desiredDeliveryMediums.add(JsonNodes.asText(m)));

        CognitoUser user = service.adminCreateUser(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username")),
                attrs,
                tempPassword,
                messageAction,
                JsonNodes.asBoolean(request.path("ForceAliasCreation"), false),
                desiredDeliveryMediums,
                validationData,
                clientMetadata
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.set("User", userToNode(user));
        return Response.ok(response).build();
    }

    private Response handleAdminGetUser(JsonNode request) {
        CognitoUser user = service.adminGetUser(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username"))
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.put("Username", user.getUsername());
        response.put("UserStatus", user.getUserStatus());
        response.put("Enabled", user.isEnabled());
        response.put("UserCreateDate", user.getCreationDate());
        response.put("UserLastModifiedDate", user.getLastModifiedDate());
        ArrayNode attrs = response.putArray("UserAttributes");
        user.getAttributes().forEach((k, v) -> {
            ObjectNode attr = attrs.addObject();
            attr.put("Name", k);
            attr.put("Value", v);
        });
        Map<String, Object> mfaSettings = new LinkedHashMap<>();
        CognitoService.putMfaSettings(mfaSettings, service.describeUserPool(JsonNodes.asText(request.path("UserPoolId"))), user);
        response.setAll(objectMapper.<ObjectNode>valueToTree(mfaSettings));
        return Response.ok(response).build();
    }

    private Response handleAdminResetUserPassword(JsonNode request) {
        service.adminResetUserPassword(JsonNodes.asText(request.path("UserPoolId")), JsonNodes.asText(request.path("Username")),
                clientMetadata(request));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAdminDeleteUser(JsonNode request) {
        service.adminDeleteUser(JsonNodes.asText(request.path("UserPoolId")), JsonNodes.asText(request.path("Username")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAdminSetUserPassword(JsonNode request) {
        service.adminSetUserPassword(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username")),
                JsonNodes.asText(request.path("Password")),
                JsonNodes.asBoolean(request.path("Permanent"), true)
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAdminUpdateUserAttributes(JsonNode request) {
        Map<String, String> attrs = readNameValuePairs(request, "UserAttributes");
        service.adminUpdateUserAttributes(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username")),
                attrs,
                clientMetadata(request)
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAdminDeleteUserAttributes(JsonNode request) {
        String userPoolId = JsonNodes.asText(request.path("UserPoolId"));
        String username = JsonNodes.asText(request.path("Username"));
        List<String> attributeNames = readStringList(request.path("UserAttributeNames"));
        service.adminDeleteUserAttributes(userPoolId, username, attributeNames);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAdminUserGlobalSignOut(JsonNode request) {
        service.adminUserGlobalSignOut(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username"))
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAdminEnableUser(JsonNode request) {
        service.adminEnableUser(JsonNodes.asText(request.path("UserPoolId")), JsonNodes.asText(request.path("Username")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAdminDisableUser(JsonNode request) {
        service.adminDisableUser(JsonNodes.asText(request.path("UserPoolId")), JsonNodes.asText(request.path("Username")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    /**
     * AWS coerces a JSON string in this member instead of rejecting it, and rejects every
     * other non-boolean type. Measured against Cognito in ap-southeast-1:
     *
     * <pre>
     * absent          accepted, stored false
     * true / false    accepted as given
     * "true", "yes"   accepted, stored true
     * "false"         accepted, stored false
     * 1, null, {}, [] SerializationException
     * </pre>
     *
     * <p>Jackson would map all of those last four to false through {@code asBoolean()},
     * which is how a malformed flag used to be accepted alongside valid settings and
     * persisted as unintended branding state.
     */
    private static Boolean readUseCognitoProvidedValues(JsonNode request) {
        if (!request.has("UseCognitoProvidedValues")) {
            return null;
        }
        JsonNode node = request.path("UseCognitoProvidedValues");
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isString()) {
            return !"false".equalsIgnoreCase(JsonNodes.asText(node));
        }
        throw new AwsException("SerializationException", null, 400);
    }

    private Response handleCreateManagedLoginBranding(JsonNode request) {
        ManagedLoginBranding branding = service.createManagedLoginBranding(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ClientId")),
                readUseCognitoProvidedValues(request),
                readObjectMap(request, "Settings"),
                readMapList(request, "Assets")
        );
        return brandingResponse(branding);
    }

    private Response handleDescribeManagedLoginBranding(JsonNode request) {
        return brandingResponse(service.describeManagedLoginBranding(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ManagedLoginBrandingId"), null)));
    }

    private Response handleDescribeManagedLoginBrandingByClient(JsonNode request) {
        return brandingResponse(service.describeManagedLoginBrandingByClient(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ClientId"))));
    }

    private Response handleUpdateManagedLoginBranding(JsonNode request) {
        return brandingResponse(service.updateManagedLoginBranding(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ManagedLoginBrandingId"), null),
                readUseCognitoProvidedValues(request),
                readObjectMap(request, "Settings"),
                readMapList(request, "Assets")));
    }

    private Response handleDeleteManagedLoginBranding(JsonNode request) {
        service.deleteManagedLoginBranding(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ManagedLoginBrandingId"), null));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response termsResponse(JsonNode request, CognitoTermsDocuments.ClientTerms terms) {
        TermsDocument document = terms.document();
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode node = response.putObject("Terms");
        node.put("TermsId", document.termsId());
        node.put("UserPoolId", JsonNodes.asText(request.path("UserPoolId")));
        node.put("ClientId", terms.clientId());
        node.put("TermsName", document.termsName());
        node.put("TermsSource", document.termsSource());
        node.put("Enforcement", document.enforcement());
        node.set("Links", objectMapper.valueToTree(document.links()));
        node.put("CreationDate", document.creationDate());
        node.put("LastModifiedDate", document.lastModifiedDate());
        return Response.ok(response).build();
    }

    private Response handleDeleteTerms(JsonNode request) {
        service.termsDocuments().delete(request);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTerms(JsonNode request) {
        PaginatedResult<TermsDocument> page = service.termsDocuments().list(request);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("Terms");
        for (TermsDocument document : page.items()) {
            ObjectNode item = items.addObject();
            item.put("TermsId", document.termsId());
            item.put("TermsName", document.termsName());
            item.put("Enforcement", document.enforcement());
            item.put("CreationDate", document.creationDate());
            item.put("LastModifiedDate", document.lastModifiedDate());
        }
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    /** AWS documents an empty object for a user pool and client that never had branding. */
    private Response uiCustomizationResponse(JsonNode request, Optional<CognitoUiCustomizations.Applied> applied) {
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode node = response.putObject("UICustomization");
        applied.ifPresent(branding -> {
            String userPoolId = JsonNodes.asText(request.path("UserPoolId"));
            UiCustomization customization = branding.customization();
            node.put("UserPoolId", userPoolId);
            node.put("ClientId", branding.clientId());
            if (customization.image() != null) {
                node.put("ImageUrl", service.uiLogoUrl(userPoolId, branding));
            }
            if (customization.css() != null) {
                node.put("CSS", customization.css());
            }
            node.put("CSSVersion", customization.cssVersion());
            node.put("LastModifiedDate", customization.lastModifiedDate());
            node.put("CreationDate", customization.creationDate());
        });
        return Response.ok(response).build();
    }

    /** AWS leaves {@code RiskConfiguration} out for a user pool or client that has none of its own. */
    private Response riskConfigurationResponse(JsonNode request, Optional<RiskConfiguration> configuration) {
        ObjectNode response = objectMapper.createObjectNode();
        configuration.ifPresent(risk -> {
            ObjectNode node = response.putObject("RiskConfiguration");
            node.put("UserPoolId", JsonNodes.asText(request.path("UserPoolId")));
            if (request.hasNonNull("ClientId")) {
                node.put("ClientId", JsonNodes.asText(request.path("ClientId")));
            }
            putIfPresent(node, "CompromisedCredentialsRiskConfiguration", risk.compromisedCredentials());
            putIfPresent(node, "AccountTakeoverRiskConfiguration", risk.accountTakeover());
            if (risk.exceptions() != null) {
                ObjectNode exceptions = node.putObject("RiskExceptionConfiguration");
                putIfPresent(exceptions, "BlockedIPRangeList", risk.exceptions().blockedIpRanges());
                putIfPresent(exceptions, "SkippedIPRangeList", risk.exceptions().skippedIpRanges());
            }
            node.put("LastModifiedDate", risk.lastModifiedDate());
        });
        return Response.ok(response).build();
    }

    private void putIfPresent(ObjectNode node, String member, Object value) {
        if (value != null) {
            node.set(member, objectMapper.valueToTree(value));
        }
    }

    private Response brandingResponse(ManagedLoginBranding branding) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ManagedLoginBranding", managedLoginBrandingToNode(branding));
        return Response.ok(response).build();
    }

    /** AWS omits Settings entirely when none was supplied, but always returns Assets. */
    private ObjectNode managedLoginBrandingToNode(ManagedLoginBranding branding) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ManagedLoginBrandingId", branding.getManagedLoginBrandingId());
        node.put("UserPoolId", branding.getUserPoolId());
        node.put("UseCognitoProvidedValues", branding.isUseCognitoProvidedValues());
        if (branding.getSettings() != null) {
            node.set("Settings", objectMapper.valueToTree(branding.getSettings()));
        }
        ArrayNode assets = node.putArray("Assets");
        branding.getAssets().forEach(asset -> assets.add(objectMapper.valueToTree(asset)));
        node.put("CreationDate", branding.getCreationDate());
        node.put("LastModifiedDate", branding.getLastModifiedDate());
        return node;
    }

    /** Absent or null yields null; a value of the wrong JSON type is a deserialization failure. */
    private Map<String, Object> readObjectMap(JsonNode request, String member) {
        JsonNode node = request.get(member);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new AwsException("SerializationException", "Unexpected field type", 400);
        }
        return objectMapper.convertValue(node, new TypeReference<LinkedHashMap<String, Object>>() {});
    }

    /**
     * Elements are checked before conversion so a scalar cannot escape as an IllegalArgumentException.
     * AWS separates the two failures: a null element is a validation error, a non-object element a
     * deserialization one. Note this differs from LogConfigurations, where a null element is dropped.
     */
    private List<Map<String, Object>> readMapList(JsonNode request, String member) {
        JsonNode node = request.get(member);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new AwsException("SerializationException", "Unexpected field type", 400);
        }
        List<Map<String, Object>> values = new ArrayList<>();
        for (JsonNode element : node) {
            if (element.isNull()) {
                throw SmithyValidationErrors.exception("InvalidParameterException",
                        "Value '" + node + "' at '"
                                + Character.toLowerCase(member.charAt(0)) + member.substring(1)
                                + "' failed to satisfy constraint: Member must satisfy constraint: "
                                + "[Member must not be null]");
            }
            if (!element.isObject()) {
                throw new AwsException("SerializationException", "Unexpected value type in payload", 400);
            }
            values.add(objectMapper.convertValue(element, new TypeReference<Map<String, Object>>() {}));
        }
        return values;
    }

    private Response handleAdminLinkProviderForUser(JsonNode request) {
        JsonNode sourceUser = request.path("SourceUser");
        service.adminLinkProviderForUser(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("DestinationUser").path("ProviderAttributeValue")),
                JsonNodes.asText(sourceUser.path("ProviderName")),
                JsonNodes.asText(sourceUser.path("ProviderAttributeValue")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListUsers(JsonNode request) {
        String filter = request.path("Filter").isMissingNode() ? null : JsonNodes.asText(request.path("Filter"), null);
        Set<String> attributesToGet = readAttributesToGet(request);
        PaginatedResult<CognitoUser> page = service.listUsers(JsonNodes.asText(request.path("UserPoolId")), filter,
                Pagination.parseMaxResults(request, "Limit", "SerializationException"),
                Pagination.parseNextToken(request, "PaginationToken", "SerializationException"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("Users");
        page.items().forEach(u -> items.add(userToNode(u, attributesToGet)));
        if (page.nextToken() != null) {
            response.put("PaginationToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleGetTokensFromRefreshToken(JsonNode request) {
        Map<String, Object> result = service.getTokensFromRefreshToken(
                JsonNodes.asText(request.path("ClientId")),
                JsonNodes.asText(request.path("RefreshToken")),
                clientMetadata(request)
        );
        return Response.ok(objectMapper.valueToTree(result)).build();
    }

    private Response handleRevokeToken(JsonNode request) {
        service.revokeToken(
                JsonNodes.asText(request.path("ClientId"), null),
                JsonNodes.asText(request.path("Token"), null),
                JsonNodes.asText(request.path("ClientSecret"), null)
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private static boolean isRefresh(JsonNode request) {
        String flow = JsonNodes.asText(request.path("AuthFlow"));
        return "REFRESH_TOKEN_AUTH".equals(flow) || "REFRESH_TOKEN".equals(flow);
    }

    private void requireSecretHash(String operation, JsonNode request) {
        CognitoRequestShapes.checkMember(operation, "SecretHash", request);
        service.requireSecretHash(JsonNodes.asText(request.path("ClientId")),
                JsonNodes.asText(request.path("Username")), JsonNodes.asText(request.path("SecretHash"), null));
    }

    private void refuseBlockedUserContext(JsonNode request, String username) {
        service.refuseBlockedUserContext(JsonNodes.asText(request.path("ClientId")), username,
                JsonNodes.asText(request.path("UserContextData").path("IpAddress"), null));
    }

    /** The caller of an administrative sign-in is a server, so only the address it passes on counts. */
    private void refuseBlockedAdminContext(JsonNode request, String username) {
        String address = JsonNodes.asText(request.path("ContextData").path("IpAddress"), null);
        if (address != null) {
            service.refuseBlockedAddress(service.describeUserPoolClient(JsonNodes.asText(request.path("UserPoolId")),
                    JsonNodes.asText(request.path("ClientId"))), username, address);
        }
    }

    private Response handleInitiateAuth(JsonNode request) {
        Map<String, String> params = new HashMap<>();
        request.path("AuthParameters").properties().iterator().forEachRemaining(e -> params.put(e.getKey(), JsonNodes.asText(e.getValue())));
        Map<String, String> clientMetadata = clientMetadata(request);

        // The address lists do not affect a token refresh.
        if (!isRefresh(request)) {
            refuseBlockedUserContext(request, params.get("USERNAME"));
        }
        Map<String, Object> result = service.initiateAuth(
                JsonNodes.asText(request.path("ClientId")),
                JsonNodes.asText(request.path("AuthFlow")),
                params,
                JsonNodes.asText(request.path("Session"), null),
                clientMetadata
        );
        return Response.ok(objectMapper.valueToTree(result)).build();
    }

    private Response handleAdminInitiateAuth(JsonNode request) {
        Map<String, String> params = new HashMap<>();
        request.path("AuthParameters").properties().iterator().forEachRemaining(e -> params.put(e.getKey(), JsonNodes.asText(e.getValue())));
        Map<String, String> clientMetadata = clientMetadata(request);

        if (!isRefresh(request)) {
            refuseBlockedAdminContext(request, params.get("USERNAME"));
        }
        Map<String, Object> result = service.adminInitiateAuth(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ClientId")),
                JsonNodes.asText(request.path("AuthFlow")),
                params,
                JsonNodes.asText(request.path("Session"), null),
                clientMetadata
        );
        return Response.ok(objectMapper.valueToTree(result)).build();
    }

    private Response handleRespondToAuthChallenge(JsonNode request) {
        Map<String, String> responses = new HashMap<>();
        request.path("ChallengeResponses").properties().iterator().forEachRemaining(e -> responses.put(e.getKey(), JsonNodes.asText(e.getValue())));
        Map<String, String> clientMetadata = clientMetadata(request);

        refuseBlockedUserContext(request, responses.get("USERNAME"));
        Map<String, Object> result = service.respondToAuthChallenge(
                JsonNodes.asText(request.path("ClientId")),
                JsonNodes.asText(request.path("ChallengeName")),
                JsonNodes.asText(request.path("Session"), null),
                responses,
                clientMetadata
        );
        return Response.ok(objectMapper.valueToTree(result)).build();
    }

    private Response handleAdminRespondToAuthChallenge(JsonNode request) {
        Map<String, String> responses = new HashMap<>();
        request.path("ChallengeResponses").properties().iterator().forEachRemaining(e -> responses.put(e.getKey(), JsonNodes.asText(e.getValue())));
        Map<String, String> clientMetadata = clientMetadata(request);

        refuseBlockedAdminContext(request, responses.get("USERNAME"));
        Map<String, Object> result = service.adminRespondToAuthChallenge(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("ClientId")),
                JsonNodes.asText(request.path("ChallengeName")),
                JsonNodes.asText(request.path("Session"), null),
                responses,
                clientMetadata
        );
        return Response.ok(objectMapper.valueToTree(result)).build();
    }

    private Response handleAssociateSoftwareToken(JsonNode request) {
        Map<String, Object> result = service.associateSoftwareToken(
                JsonNodes.asText(request.path("AccessToken"), null), JsonNodes.asText(request.path("Session"), null));
        return Response.ok(objectMapper.valueToTree(result)).build();
    }

    private Response handleVerifySoftwareToken(JsonNode request) {
        Map<String, Object> result = service.verifySoftwareToken(
                JsonNodes.asText(request.path("AccessToken"), null), JsonNodes.asText(request.path("Session"), null),
                JsonNodes.asText(request.path("UserCode"), null), JsonNodes.asText(request.path("FriendlyDeviceName"), null));
        return Response.ok(objectMapper.valueToTree(result)).build();
    }

    private Response handleSignUp(JsonNode request) {
        requireSecretHash("SignUp", request);
        Map<String, String> attrs = readNameValuePairs(request, "UserAttributes");
        Map<String, String> validationData = readNameValuePairs(request, "ValidationData");
        Map<String, String> clientMetadata = clientMetadata(request);

        refuseBlockedUserContext(request, null);
        CognitoUser user = service.signUp(
                JsonNodes.asText(request.path("ClientId")),
                JsonNodes.asText(request.path("Username")),
                JsonNodes.asText(request.path("Password")),
                attrs,
                validationData,
                clientMetadata
        );
        ObjectNode response = objectMapper.createObjectNode();
        response.put("UserConfirmed", "CONFIRMED".equals(user.getUserStatus()));
        response.put("UserSub", user.getAttributes().get("sub"));
        if (!"CONFIRMED".equals(user.getUserStatus())) {
            Map<String, String> deliveryDetails = service.signUpCodeDeliveryDetails(user);
            if (!deliveryDetails.isEmpty()) {
                ObjectNode delivery = response.putObject("CodeDeliveryDetails");
                delivery.put("AttributeName", deliveryDetails.get("AttributeName"));
                delivery.put("DeliveryMedium", deliveryDetails.get("DeliveryMedium"));
                delivery.put("Destination", deliveryDetails.get("Destination"));
            }
        }
        return Response.ok(response).build();
    }

    private Response handleConfirmSignUp(JsonNode request) {
        requireSecretHash("ConfirmSignUp", request);
        Map<String, String> clientMetadata = clientMetadata(request);
        String session = service.confirmSignUp(
                JsonNodes.asText(request.path("ClientId")),
                JsonNodes.asText(request.path("Username")),
                JsonNodes.asText(request.path("ConfirmationCode")),
                clientMetadata
        );
        ObjectNode response = objectMapper.createObjectNode();
        if (session != null) {
            response.put("Session", session);
        }
        return Response.ok(response).build();
    }

    private Response handleResendConfirmationCode(JsonNode request) {
        requireSecretHash("ResendConfirmationCode", request);
        Map<String, String> deliveryDetails = service.resendConfirmationCode(
                JsonNodes.asText(request.path("ClientId")),
                JsonNodes.asText(request.path("Username")),
                clientMetadata(request)
        );
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode delivery = response.putObject("CodeDeliveryDetails");
        delivery.put("AttributeName", deliveryDetails.get("AttributeName"));
        delivery.put("DeliveryMedium", deliveryDetails.get("DeliveryMedium"));
        delivery.put("Destination", deliveryDetails.get("Destination"));
        return Response.ok(response).build();
    }

    private Response handleAdminConfirmSignUp(JsonNode request) {
        Map<String, String> clientMetadata = clientMetadata(request);
        service.adminConfirmSignUp(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username")),
                clientMetadata
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleChangePassword(JsonNode request) {
        service.changePassword(
                JsonNodes.asText(request.path("AccessToken")),
                JsonNodes.asText(request.path("PreviousPassword")),
                JsonNodes.asText(request.path("ProposedPassword"))
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleForgotPassword(JsonNode request) {
        requireSecretHash("ForgotPassword", request);
        Map<String, Object> deliveryDetails = service.forgotPassword(
                JsonNodes.asText(request.path("ClientId")),
                JsonNodes.asText(request.path("Username")),
                clientMetadata(request)
        );
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode delivery = response.putObject("CodeDeliveryDetails");
        delivery.put("AttributeName", String.valueOf(deliveryDetails.get("AttributeName")));
        delivery.put("DeliveryMedium", String.valueOf(deliveryDetails.get("DeliveryMedium")));
        delivery.put("Destination", String.valueOf(deliveryDetails.get("Destination")));
        return Response.ok(response).build();
    }

    private Response handleConfirmForgotPassword(JsonNode request) {
        requireSecretHash("ConfirmForgotPassword", request);
        Map<String, String> clientMetadata = clientMetadata(request);
        service.confirmForgotPassword(
                JsonNodes.asText(request.path("ClientId")),
                JsonNodes.asText(request.path("Username")),
                JsonNodes.asText(request.path("ConfirmationCode")),
                JsonNodes.asText(request.path("Password")),
                clientMetadata
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGetUser(JsonNode request) {
        Map<String, Object> result = service.getUser(JsonNodes.asText(request.path("AccessToken")));
        return Response.ok(objectMapper.valueToTree(result)).build();
    }

    private Response handleGetUserAuthFactors(JsonNode request) {
        Map<String, Object> result = service.getUserAuthFactors(JsonNodes.asText(request.path("AccessToken")));
        return Response.ok(objectMapper.valueToTree(result)).build();
    }

    private Response handleGetUserAttributeVerificationCode(JsonNode request) {
        Map<String, Object> deliveryDetails = service.getUserAttributeVerificationCode(
                JsonNodes.asText(request.path("AccessToken")),
                JsonNodes.asText(request.path("AttributeName")),
                clientMetadata(request)
        );
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode delivery = response.putObject("CodeDeliveryDetails");
        delivery.put("AttributeName", (String) deliveryDetails.get("AttributeName"));
        delivery.put("DeliveryMedium", (String) deliveryDetails.get("DeliveryMedium"));
        delivery.put("Destination", (String) deliveryDetails.get("Destination"));
        return Response.ok(response).build();
    }

    private Response handleVerifyUserAttribute(JsonNode request) {
        service.verifyUserAttribute(
                JsonNodes.asText(request.path("AccessToken")),
                JsonNodes.asText(request.path("AttributeName")),
                JsonNodes.asText(request.path("Code"))
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUpdateUserAttributes(JsonNode request) {
        Map<String, String> attrs = readNameValuePairs(request, "UserAttributes");
        List<Map<String, Object>> deliveryDetails = service.updateUserAttributes(
                JsonNodes.asText(request.path("AccessToken")), attrs, clientMetadata(request));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("CodeDeliveryDetailsList", objectMapper.valueToTree(deliveryDetails));
        return Response.ok(response).build();
    }

    private Response handleDeleteUserAttributes(JsonNode request) {
        String accessToken = JsonNodes.asText(request.path("AccessToken"));
        List<String> attributeNames = readStringList(request.path("UserAttributeNames"));
        service.deleteUserAttributes(accessToken, attributeNames);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGlobalSignOut(JsonNode request) {
        service.globalSignOut(JsonNodes.asText(request.path("AccessToken"), null));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteUser(JsonNode request) {
        service.deleteUser(JsonNodes.asText(request.path("AccessToken"), null));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private ObjectNode userPoolToDescriptionNode(UserPool p) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Id", p.getId());
        node.put("Name", p.getName());
        node.set("LambdaConfig", objectMapper.valueToTree(p.getLambdaConfig() != null ? p.getLambdaConfig() : new HashMap<>()));
        node.put("Status", p.getStatus());
        node.put("LastModifiedDate", (double) p.getLastModifiedDate());
        node.put("CreationDate", (double) p.getCreationDate());
        return node;
    }

    private ObjectNode userPoolToFullNode(UserPool p) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Id", p.getId());
        node.put("Name", p.getName());
        node.put("Arn", p.getArn());
        node.put("Status", p.getStatus());
        node.put("CreationDate", (double) p.getCreationDate());
        node.put("LastModifiedDate", (double) p.getLastModifiedDate());

        UserPoolDomainNames domains = service.findDomainNamesForPool(p.getId());
        if (domains.domain() != null) {
            node.put("Domain", domains.domain());
        }
        if (domains.customDomain() != null) {
            node.put("CustomDomain", domains.customDomain());
        }

        node.set("Policies", objectMapper.valueToTree(p.getPolicies() != null ? p.getPolicies() : new HashMap<>()));
        node.put("DeletionProtection", p.getDeletionProtection() != null ? p.getDeletionProtection() : "INACTIVE");
        node.set("LambdaConfig", objectMapper.valueToTree(p.getLambdaConfig() != null ? p.getLambdaConfig() : new HashMap<>()));
        node.set("SchemaAttributes", objectMapper.valueToTree(CognitoStandardAttributes.merge(p.getSchemaAttributes())));
        node.set("AutoVerifiedAttributes", objectMapper.valueToTree(p.getAutoVerifiedAttributes() != null ? p.getAutoVerifiedAttributes() : new ArrayList<>()));
        node.set("AliasAttributes", objectMapper.valueToTree(p.getAliasAttributes() != null ? p.getAliasAttributes() : new ArrayList<>()));
        node.set("UsernameAttributes", objectMapper.valueToTree(p.getUsernameAttributes() != null ? p.getUsernameAttributes() : new ArrayList<>()));

        if (p.getSmsVerificationMessage() != null) node.put("SmsVerificationMessage", p.getSmsVerificationMessage());
        if (p.getEmailVerificationMessage() != null) node.put("EmailVerificationMessage", p.getEmailVerificationMessage());
        if (p.getEmailVerificationSubject() != null) node.put("EmailVerificationSubject", p.getEmailVerificationSubject());

        node.set("VerificationMessageTemplate", objectMapper.valueToTree(p.getVerificationMessageTemplate() != null ? p.getVerificationMessageTemplate() : new HashMap<>()));

        if (p.getSmsAuthenticationMessage() != null) node.put("SmsAuthenticationMessage", p.getSmsAuthenticationMessage());

        node.put("MfaConfiguration", p.getMfaConfiguration() != null ? p.getMfaConfiguration() : "OFF");
        // AWS's JSON protocol serializes only members with a value provided - an unconfigured
        // pool omits this key entirely, it doesn't emit a JSON null (confirmed against moto's
        // DescribeUserPool, which never writes the key when unset). An empty object here (the
        // prior bug) made a re-planning Terraform see one block with false/false the first time
        // and no block at all the next, reporting perpetual drift.
        if (p.getDeviceConfiguration() != null && !p.getDeviceConfiguration().isEmpty()) {
            node.set("DeviceConfiguration", objectMapper.valueToTree(p.getDeviceConfiguration()));
        }
        node.put("EstimatedNumberOfUsers", p.getEstimatedNumberOfUsers());
        Map<String, Object> emailConfig = p.getEmailConfiguration() != null
                ? new HashMap<>(p.getEmailConfiguration()) : new HashMap<>();
        emailConfig.putIfAbsent("EmailSendingAccount", "COGNITO_DEFAULT");
        node.set("EmailConfiguration", objectMapper.valueToTree(emailConfig));
        node.set("SmsConfiguration", objectMapper.valueToTree(p.getSmsConfiguration() != null ? p.getSmsConfiguration() : new HashMap<>()));
        node.set("UserPoolTags", objectMapper.valueToTree(p.getUserPoolTags() != null ? p.getUserPoolTags() : new HashMap<>()));
        node.set("AdminCreateUserConfig", objectMapper.valueToTree(p.getAdminCreateUserConfig() != null ? p.getAdminCreateUserConfig() : new HashMap<>()));
        // Same reasoning as DeviceConfiguration above: an unconfigured pool omits the
        // UserPoolAddOns key entirely, it isn't present with AdvancedSecurityMode filled in or
        // as a JSON null - confirmed by re-planning Terraform, which otherwise saw the block
        // appear at apply (captured into state) and disappear on the next refresh.
        if (p.getUserPoolAddOns() != null && !p.getUserPoolAddOns().isEmpty()) {
            node.set("UserPoolAddOns", objectMapper.valueToTree(p.getUserPoolAddOns()));
        }
        node.set("UsernameConfiguration", objectMapper.valueToTree(p.getUsernameConfiguration() != null ? p.getUsernameConfiguration() : new HashMap<>()));
        node.set("AccountRecoverySetting", objectMapper.valueToTree(p.getAccountRecoverySetting() != null ? p.getAccountRecoverySetting() : new HashMap<>()));
        // Same reasoning as UserPoolAddOns above: an unconfigured pool omits this optional
        // member entirely rather than returning an empty object.
        if (p.getUserAttributeUpdateSettings() != null && !p.getUserAttributeUpdateSettings().isEmpty()) {
            node.set("UserAttributeUpdateSettings", objectMapper.valueToTree(p.getUserAttributeUpdateSettings()));
        }
        node.put("UserPoolTier", p.getUserPoolTier() != null ? p.getUserPoolTier() : "ESSENTIALS");

        return node;
    }


    @SuppressWarnings("unchecked")



    private ObjectNode clientToDescriptionNode(UserPoolClient c) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ClientId", c.getClientId());
        node.put("ClientName", c.getClientName());
        node.put("UserPoolId", c.getUserPoolId());
        return node;
    }

    private ObjectNode clientToNode(UserPoolClient c) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ClientId", c.getClientId());
        node.put("UserPoolId", c.getUserPoolId());
        node.put("ClientName", c.getClientName());
        node.put("AuthSessionValidity", c.getAuthSessionValidity());
        if (c.getClientSecret() != null) {
            node.put("ClientSecret", c.getClientSecret());
        }
        node.put("GenerateSecret", c.isGenerateSecret());
        node.put("AllowedOAuthFlowsUserPoolClient", c.isAllowedOAuthFlowsUserPoolClient());
        ArrayNode flows = node.putArray("AllowedOAuthFlows");
        c.getAllowedOAuthFlows().forEach(flows::add);
        ArrayNode scopes = node.putArray("AllowedOAuthScopes");
        c.getAllowedOAuthScopes().forEach(scopes::add);
        Optional.ofNullable(c.getAnalyticsConfiguration())
                .ifPresent(it -> node.set("AnalyticsConfiguration", objectMapper.valueToTree(it)));
        ArrayNode callbackUrls = node.putArray("CallbackURLs");
        c.getCallbackURLs().forEach(callbackUrls::add);
        if (c.getDefaultRedirectURI() != null) {
            node.put("DefaultRedirectURI", c.getDefaultRedirectURI());
        }
        ArrayNode explicitAuthFlows = node.putArray("ExplicitAuthFlows");
        c.getExplicitAuthFlows().forEach(explicitAuthFlows::add);
        if (c.getAccessTokenValidity() != null) {
            node.put("AccessTokenValidity", c.getAccessTokenValidity());
        }
        if (c.getIdTokenValidity() != null) {
            node.put("IdTokenValidity", c.getIdTokenValidity());
        }
        ArrayNode logoutUrls = node.putArray("LogoutURLs");
        c.getLogoutURLs().forEach(logoutUrls::add);
        if (c.getPreventUserExistenceErrors() != null) {
            node.put("PreventUserExistenceErrors", c.getPreventUserExistenceErrors());
        }
        ArrayNode readAttributes = node.putArray("ReadAttributes");
        c.getReadAttributes().forEach(readAttributes::add);
        if (c.getRefreshTokenValidity() != null) {
            node.put("RefreshTokenValidity", c.getRefreshTokenValidity());
        }
        ArrayNode supportedIdentityProviders = node.putArray("SupportedIdentityProviders");
        c.getSupportedIdentityProviders().forEach(supportedIdentityProviders::add);
        Optional.ofNullable(c.getTokenValidityUnits())
                .ifPresent(it -> node.set("TokenValidityUnits", objectMapper.valueToTree(it)));
        ArrayNode writeAttributes = node.putArray("WriteAttributes");
        c.getWriteAttributes().forEach(writeAttributes::add);
        Optional.ofNullable(c.getRefreshTokenRotation())
                .ifPresent(it -> node.set("RefreshTokenRotation", objectMapper.valueToTree(it)));
        if (c.getEnableTokenRevocation() != null) {
            node.put("EnableTokenRevocation", c.getEnableTokenRevocation());
        }
        node.put("EnablePropagateAdditionalUserContextData",
                Boolean.TRUE.equals(c.getEnablePropagateAdditionalUserContextData()));
        node.put("CreationDate", c.getCreationDate());
        node.put("LastModifiedDate", c.getLastModifiedDate());
        return node;
    }

    private static Boolean propagateUserContext(JsonNode request) {
        JsonNode value = request.path("EnablePropagateAdditionalUserContextData");
        return value.isBoolean() ? value.booleanValue() : null;
    }

    private static Integer authSessionValidity(JsonNode request) {
        JsonNode value = request.get("AuthSessionValidity");
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || !JsonNodes.canConvertToInt(value)) {
            throw new AwsException("SerializationException", "Expected integer or null", 400);
        }
        return JsonNodes.intValue(value);
    }

    private ObjectNode resourceServerToNode(ResourceServer server) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("UserPoolId", server.getUserPoolId());
        node.put("Identifier", server.getIdentifier());
        node.put("Name", server.getName());
        node.put("CreationDate", server.getCreationDate());
        node.put("LastModifiedDate", server.getLastModifiedDate());
        ArrayNode scopes = node.putArray("Scopes");
        for (ResourceServerScope scope : server.getScopes()) {
            ObjectNode item = scopes.addObject();
            item.put("ScopeName", scope.getScopeName());
            if (scope.getScopeDescription() != null) {
                item.put("ScopeDescription", scope.getScopeDescription());
            }
        }
        return node;
    }

    /**
     * {@code IdpIdentifiers} is echoed only when the caller supplied the member: AWS omits it
     * from CreateIdentityProvider and UpdateIdentityProvider responses otherwise, whatever the
     * stored value, while DescribeIdentityProvider always returns it.
     */
    private ObjectNode identityProviderToNode(IdentityProvider provider, boolean includeIdpIdentifiers) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("UserPoolId", provider.getUserPoolId());
        node.put("ProviderName", provider.getProviderName());
        node.put("ProviderType", provider.getProviderType());
        ObjectNode details = node.putObject("ProviderDetails");
        provider.getProviderDetails().forEach(details::put);
        ObjectNode mapping = node.putObject("AttributeMapping");
        provider.getAttributeMapping().forEach(mapping::put);
        if (includeIdpIdentifiers) {
            ArrayNode identifiers = node.putArray("IdpIdentifiers");
            provider.getIdpIdentifiers().forEach(identifiers::add);
        }
        node.put("CreationDate", provider.getCreationDate());
        node.put("LastModifiedDate", provider.getLastModifiedDate());
        return node;
    }

    private ObjectNode providerDescriptionToNode(IdentityProvider provider) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ProviderName", provider.getProviderName());
        node.put("ProviderType", provider.getProviderType());
        node.put("LastModifiedDate", provider.getLastModifiedDate());
        node.put("CreationDate", provider.getCreationDate());
        return node;
    }

    private Map<String, String> clientMetadata(JsonNode request) {
        Map<String, String> metadata = readStringMap(request, "ClientMetadata");
        return metadata != null ? metadata : new HashMap<>();
    }

    private Map<String, String> readStringMap(JsonNode request, String member) {
        JsonNode node = request.get(member);
        if (node == null || !node.isObject()) {
            return null;
        }
        Map<String, String> values = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(entry -> values.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return values;
    }

    private Map<String, String> readNameValuePairs(JsonNode request, String member) {
        Map<String, String> pairs = new HashMap<>();
        request.path(member).forEach(a -> pairs.put(JsonNodes.asText(a.path("Name")), JsonNodes.asText(a.path("Value"))));
        return pairs;
    }

    private List<String> readStringList(JsonNode request, String member) {
        JsonNode node = request.get(member);
        if (node == null || !node.isArray()) {
            return null;
        }
        List<String> values = new ArrayList<>();
        node.forEach(item -> values.add(JsonNodes.asText(item)));
        return values;
    }

    private List<ResourceServerScope> parseScopes(JsonNode scopesNode) {
        if (scopesNode == null || !scopesNode.isArray()) {
            return List.of();
        }

        List<ResourceServerScope> scopes = new ArrayList<>();
        scopesNode.forEach(item -> {
            ResourceServerScope scope = new ResourceServerScope();
            scope.setScopeName(JsonNodes.asText(item.path("ScopeName")));
            scope.setScopeDescription(JsonNodes.asText(item.path("ScopeDescription"), null));
            scopes.add(scope);
        });
        return scopes;
    }

    private List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }

        List<String> values = new ArrayList<>();
        node.forEach(item -> values.add(JsonNodes.asText(item)));
        return values;
    }

    /** Absent, null or empty yields null: every attribute is returned, as when the member is not sent. */
    private static Set<String> readAttributesToGet(JsonNode request) {
        List<String> names = readList(request, "AttributesToGet", JsonNode::isString, JsonNode::asString,
                "Unexpected field type", "Unexpected value type in payload");
        return names == null || names.isEmpty() ? null : new HashSet<>(names);
    }

    private ObjectNode userToNode(CognitoUser u) {
        return userToNode(u, null);
    }

    private ObjectNode userToNode(CognitoUser u, Set<String> attributesToGet) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Username", u.getUsername());
        node.put("UserStatus", u.getUserStatus());
        node.put("Enabled", u.isEnabled());
        node.put("UserCreateDate", u.getCreationDate());
        node.put("UserLastModifiedDate", u.getLastModifiedDate());
        ArrayNode attrs = node.putArray("Attributes");
        u.getAttributes().forEach((k, v) -> {
            if (attributesToGet != null && !attributesToGet.contains(k)) {
                return;
            }
            ObjectNode attr = attrs.addObject();
            attr.put("Name", k);
            attr.put("Value", v);
        });
        return node;
    }

    private Response handleCreateGroup(JsonNode request) {
        String userPoolId = JsonNodes.asText(request.path("UserPoolId"));
        String groupName = JsonNodes.asText(request.path("GroupName"));
        String description = JsonNodes.asText(request.path("Description"), null);
        JsonNode precNode = request.path("Precedence");
        Integer precedence = precNode.isMissingNode() || precNode.isNull() ? null : JsonNodes.asInt(precNode, 0);
        String roleArn = JsonNodes.asText(request.path("RoleArn"), null);
        CognitoGroup group = service.createGroup(userPoolId, groupName, description, precedence, roleArn);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Group", groupToNode(group));
        return Response.ok(response).build();
    }

    private Response handleGetGroup(JsonNode request) {
        CognitoGroup group = service.getGroup(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("GroupName")));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Group", groupToNode(group));
        return Response.ok(response).build();
    }

    private Response handleListGroups(JsonNode request) {
        PaginatedResult<CognitoGroup> page = service.listGroups(JsonNodes.asText(request.path("UserPoolId")),
                Pagination.parseMaxResults(request, "Limit", "SerializationException"),
                Pagination.parseNextToken(request, "NextToken", "SerializationException"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("Groups");
        page.items().forEach(g -> items.add(groupToNode(g)));
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleDeleteGroup(JsonNode request) {
        service.deleteGroup(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("GroupName")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAdminAddUserToGroup(JsonNode request) {
        service.adminAddUserToGroup(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("GroupName")),
                JsonNodes.asText(request.path("Username")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAdminRemoveUserFromGroup(JsonNode request) {
        service.adminRemoveUserFromGroup(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("GroupName")),
                JsonNodes.asText(request.path("Username")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAdminListGroupsForUser(JsonNode request) {
        List<CognitoGroup> groups = service.adminListGroupsForUser(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username")));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("Groups");
        groups.forEach(g -> items.add(groupToNode(g)));
        return Response.ok(response).build();
    }

    private Response handleUpdateGroup(JsonNode request) {
        String userPoolId = JsonNodes.asText(request.path("UserPoolId"));
        String groupName = JsonNodes.asText(request.path("GroupName"));
        String description = request.has("Description") ? JsonNodes.asText(request.path("Description")) : null;
        JsonNode precNode = request.path("Precedence");
        Integer precedence = precNode.isMissingNode() || precNode.isNull() ? null : JsonNodes.asInt(precNode, 0);
        String roleArn = request.has("RoleArn") ? JsonNodes.asText(request.path("RoleArn")) : null;
        CognitoGroup group = service.updateGroup(userPoolId, groupName, description, precedence, roleArn);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Group", groupToNode(group));
        return Response.ok(response).build();
    }

    private Response handleListUsersInGroup(JsonNode request) {
        String userPoolId = JsonNodes.asText(request.path("UserPoolId"));
        String groupName = JsonNodes.asText(request.path("GroupName"));
        PaginatedResult<CognitoUser> page = service.listUsersInGroup(userPoolId, groupName,
                Pagination.parseMaxResults(request, "Limit", "SerializationException"),
                Pagination.parseNextToken(request, "NextToken", "SerializationException"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("Users");
        page.items().forEach(u -> items.add(userToNode(u)));
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private static Integer maxResults(JsonNode request) {
        return Pagination.parseMaxResults(request, "MaxResults", "SerializationException");
    }

    private static String nextToken(JsonNode request) {
        return Pagination.parseNextToken(request, "NextToken", "SerializationException");
    }

    private static void putNextToken(ObjectNode response, PaginatedResult<?> page) {
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
    }

    private ObjectNode groupToNode(CognitoGroup g) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("GroupName", g.getGroupName());
        node.put("UserPoolId", g.getUserPoolId());
        if (g.getDescription() != null) node.put("Description", g.getDescription());
        if (g.getPrecedence() != null) node.put("Precedence", g.getPrecedence());
        if (g.getRoleArn() != null) node.put("RoleArn", g.getRoleArn());
        node.put("CreationDate", g.getCreationDate());
        node.put("LastModifiedDate", g.getLastModifiedDate());
        return node;
    }

    private Response handleListUserPoolClientSecrets(JsonNode request) {
        List<UserPoolClientSecret> clientSecrets =
                service.listUserPoolClientSecrets(
                        JsonNodes.asText(request.path("UserPoolId")),
                        JsonNodes.asText(request.path("ClientId"))
                );
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("ClientSecrets");
        clientSecrets.forEach(cs -> items.add(clientSecretToNode(cs, false)));
        return Response.ok(response).build();
    }

    private Response handleAddUserPoolClientSecret(JsonNode request) {
        String clientId = JsonNodes.asText(request.path("ClientId"));
        String clientSecret = JsonNodes.asText(request.path("ClientSecret"), null);
        String userPoolId = JsonNodes.asText(request.path("UserPoolId"));

        UserPoolClientSecret cs = service.addUserPoolClientSecret(
                clientId, clientSecret, userPoolId
        );

        boolean includeClientSecretValue = clientSecret == null;
        ObjectNode wrapper = objectMapper.createObjectNode();
        wrapper.set("ClientSecretDescriptor", clientSecretToNode(cs, includeClientSecretValue));
        return Response.ok(wrapper).build();
    }

    private Response handleDeleteUserPoolClientSecret(JsonNode request) {
        String clientId = JsonNodes.asText(request.path("ClientId"));
        String clientSecretId = JsonNodes.asText(request.path("ClientSecretId"));
        String userPoolId = JsonNodes.asText(request.path("UserPoolId"));

        service.deleteUserPoolClientSecret(clientId, clientSecretId, userPoolId);

        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private ObjectNode clientSecretToNode(UserPoolClientSecret cs,
                                          boolean includeClientSecretValue) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ClientSecretId", cs.getClientSecretId());
        if (includeClientSecretValue) {
            node.put("ClientSecretValue", cs.getClientSecretValue());
        }
        node.put("ClientSecretCreateDate", cs.getClientSecretCreateDate());
        return node;
    }
    private Response handleAdminSetUserMFAPreference(JsonNode request) {
        service.adminSetUserMFAPreference(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username")),
                mfaSettingsUpdate(request.path("SMSMfaSettings")),
                mfaSettingsUpdate(request.path("EmailMfaSettings")),
                mfaSettingsUpdate(request.path("SoftwareTokenMfaSettings")),
                webAuthnMfaEnabled(request));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleSetUserMFAPreference(JsonNode request) {
        service.setUserMFAPreference(
                JsonNodes.asText(request.path("AccessToken")),
                mfaSettingsUpdate(request.path("SMSMfaSettings")),
                mfaSettingsUpdate(request.path("EmailMfaSettings")),
                mfaSettingsUpdate(request.path("SoftwareTokenMfaSettings")),
                webAuthnMfaEnabled(request));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private static CognitoService.MfaSettingsUpdate mfaSettingsUpdate(JsonNode settings) {
        return new CognitoService.MfaSettingsUpdate(
                settings.has("Enabled") ? JsonNodes.asBoolean(settings.path("Enabled"), false) : null,
                settings.has("PreferredMfa") ? JsonNodes.asBoolean(settings.path("PreferredMfa"), false) : null);
    }

    /** {@code WebAuthnMfaSettings.Enabled}, or null when the request leaves passkey MFA as it is. */
    private static Boolean webAuthnMfaEnabled(JsonNode request) {
        JsonNode settings = request.path("WebAuthnMfaSettings");
        return settings.has("Enabled") ? JsonNodes.asBoolean(settings.path("Enabled"), false) : null;
    }

    private Response handleStartWebAuthnRegistration(JsonNode request) {
        return Response.ok(objectMapper.valueToTree(
                service.startWebAuthnRegistration(JsonNodes.asText(request.path("AccessToken"))))).build();
    }

    /**
     * {@code Credential} is a document, so the SDKs send the {@code RegistrationResponseJSON} as a
     * JSON object; a client that sends it as a JSON string is accepted too.
     */
    private Response handleCompleteWebAuthnRegistration(JsonNode request) {
        JsonNode credential = request.path("Credential");
        if (credential.isString()) {
            try {
                credential = objectMapper.readTree(JsonNodes.asText(credential));
            } catch (Exception e) {
                throw new AwsException("InvalidParameterException", "Credential is not valid JSON", 400);
            }
        }
        service.completeWebAuthnRegistration(JsonNodes.asText(request.path("AccessToken")), credential);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListWebAuthnCredentials(JsonNode request) {
        return Response.ok(objectMapper.valueToTree(service.listWebAuthnCredentials(
                JsonNodes.asText(request.path("AccessToken")),
                Pagination.parseMaxResults(request, "MaxResults", "SerializationException"),
                request.hasNonNull("NextToken") ? JsonNodes.asText(request.path("NextToken")) : null))).build();
    }

    private Response handleAdminListUserAuthEvents(JsonNode request) {
        return Response.ok(objectMapper.valueToTree(service.adminListUserAuthEvents(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username")),
                Pagination.parseMaxResults(request, "MaxResults", "SerializationException"),
                request.hasNonNull("NextToken") ? JsonNodes.asText(request.path("NextToken")) : null))).build();
    }

    private Response handleAdminUpdateAuthEventFeedback(JsonNode request) {
        service.adminUpdateAuthEventFeedback(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username")),
                JsonNodes.asText(request.path("EventId"), null),
                JsonNodes.asText(request.path("FeedbackValue"), null));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUpdateAuthEventFeedback(JsonNode request) {
        service.updateAuthEventFeedback(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username")),
                JsonNodes.asText(request.path("EventId"), null),
                JsonNodes.asText(request.path("FeedbackToken"), null),
                JsonNodes.asText(request.path("FeedbackValue"), null));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAdminListDevices(JsonNode request) {
        return Response.ok(objectMapper.valueToTree(service.adminListDevices(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username")),
                Pagination.parseMaxResults(request, "Limit", "SerializationException"),
                Pagination.parseNextToken(request, "PaginationToken", "SerializationException")))).build();
    }

    private Response handleAdminDeleteSoftwareToken(JsonNode request) {
        service.adminDeleteSoftwareToken(
                JsonNodes.asText(request.path("UserPoolId")),
                JsonNodes.asText(request.path("Username")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteWebAuthnCredential(JsonNode request) {
        service.deleteWebAuthnCredential(JsonNodes.asText(request.path("AccessToken")), JsonNodes.asText(request.path("CredentialId")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

}
