package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.NoAuthOperations;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityProvider;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.services.cognitoidentity.model.PooledIdentity;
import io.floci.aws.services.cognitoidentity.model.PrincipalTagAttributeMap;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Amazon Cognito Identity (federated identity pools) handler.
 *
 * <p>Operations that are not implemented fall through to a clean
 * {@code UnknownOperationException} rather than a stub success, so callers fail fast
 * instead of stranding a waiter.
 */
@ApplicationScoped
public class CognitoIdentityJsonHandler {

    private static final String TARGET_PREFIX = "AWSCognitoIdentityService.";

    private final CognitoIdentityService cognitoIdentityService;
    private final ObjectMapper objectMapper;
    private final RequestContext requestContext;

    @Inject
    public CognitoIdentityJsonHandler(CognitoIdentityService cognitoIdentityService, ObjectMapper objectMapper,
                                      RequestContext requestContext) {
        this.cognitoIdentityService = cognitoIdentityService;
        this.objectMapper = objectMapper;
        this.requestContext = requestContext;
    }

    public Response handle(String action, JsonNode request, String region) throws Exception {
        if (!NoAuthOperations.target(TARGET_PREFIX + action)) {
            cognitoIdentityService.refuseIdentityCredentials(requestContext.getAccessKeyId());
        }
        return switch (action) {
            case "CreateIdentityPool" -> Response.ok(
                    identityPoolNode(cognitoIdentityService.createIdentityPool(parsePool(request), region))).build();

            case "DescribeIdentityPool" -> Response.ok(identityPoolNode(
                    cognitoIdentityService.describeIdentityPool(text(request, "IdentityPoolId"), region))).build();

            case "UpdateIdentityPool" -> Response.ok(
                    identityPoolNode(cognitoIdentityService.updateIdentityPool(parsePool(request), region))).build();

            case "DeleteIdentityPool" -> {
                cognitoIdentityService.deleteIdentityPool(text(request, "IdentityPoolId"), region);
                yield Response.ok().build();
            }

            case "ListIdentityPools" -> {
                CognitoIdentityService.Page page = cognitoIdentityService.listIdentityPools(
                        integer(request, "MaxResults"), text(request, "NextToken"), region);
                ObjectNode response = objectMapper.createObjectNode();
                ArrayNode identityPools = response.putArray("IdentityPools");
                for (IdentityPool pool : page.identityPools()) {
                    ObjectNode summary = identityPools.addObject();
                    summary.put("IdentityPoolId", pool.getIdentityPoolId());
                    summary.put("IdentityPoolName", pool.getIdentityPoolName());
                }
                if (page.nextToken() != null) {
                    response.put("NextToken", page.nextToken());
                }
                yield Response.ok(response).build();
            }

            case "SetIdentityPoolRoles" -> {
                cognitoIdentityService.setIdentityPoolRoles(text(request, "IdentityPoolId"),
                        stringMap(request.get("Roles")), request.get("RoleMappings"), region);
                yield Response.ok().build();
            }

            case "GetIdentityPoolRoles" -> {
                IdentityPool pool = cognitoIdentityService.getIdentityPoolRoles(
                        text(request, "IdentityPoolId"), region);
                ObjectNode response = objectMapper.createObjectNode();
                response.put("IdentityPoolId", pool.getIdentityPoolId());
                response.set("Roles", objectMapper.valueToTree(pool.getRoles()));
                response.set("RoleMappings", pool.getRoleMappings() != null
                        ? pool.getRoleMappings()
                        : objectMapper.createObjectNode());
                yield Response.ok(response).build();
            }

            case "TagResource" -> {
                cognitoIdentityService.tagResource(text(request, "ResourceArn"),
                        stringMap(request.get("Tags")), region);
                yield Response.ok(objectMapper.createObjectNode()).build();
            }

            case "UntagResource" -> {
                cognitoIdentityService.untagResource(text(request, "ResourceArn"),
                        stringList(request.get("TagKeys")), region);
                yield Response.ok(objectMapper.createObjectNode()).build();
            }

            case "ListTagsForResource" -> {
                Map<String, String> tags = cognitoIdentityService.listTagsForResource(
                        text(request, "ResourceArn"), region);
                ObjectNode response = objectMapper.createObjectNode();
                response.set("Tags", objectMapper.valueToTree(tags));
                yield Response.ok(response).build();
            }

            case "SetPrincipalTagAttributeMap" -> {
                String identityPoolId = text(request, "IdentityPoolId");
                PrincipalTagAttributeMap attributeMap = cognitoIdentityService.setPrincipalTagAttributeMap(
                        identityPoolId, text(request, "IdentityProviderName"),
                        bool(request, "UseDefaults"), stringMap(request.get("PrincipalTags")), region);
                yield Response.ok(principalTagAttributeMapNode(identityPoolId, attributeMap)).build();
            }

            case "GetPrincipalTagAttributeMap" -> {
                String identityPoolId = text(request, "IdentityPoolId");
                PrincipalTagAttributeMap attributeMap = cognitoIdentityService.getPrincipalTagAttributeMap(
                        identityPoolId, text(request, "IdentityProviderName"), region);
                yield Response.ok(principalTagAttributeMapNode(identityPoolId, attributeMap)).build();
            }

            case "GetId" -> {
                ObjectNode response = objectMapper.createObjectNode();
                response.put("IdentityId", cognitoIdentityService.getId(text(request, "IdentityPoolId"),
                        strictStringMap(request.get("Logins"), "Logins"), region));
                yield Response.ok(response).build();
            }

            case "DescribeIdentity" -> {
                CognitoIdentityRequestShapes.check(action, request);
                ObjectNode response = objectMapper.createObjectNode();
                putIdentity(response, cognitoIdentityService.describeIdentity(text(request, "IdentityId"), region));
                yield Response.ok(response).build();
            }

            case "ListIdentities" -> {
                CognitoIdentityRequestShapes.check(action, request);
                String identityPoolId = text(request, "IdentityPoolId");
                CognitoIdentityService.IdentityPage page = cognitoIdentityService.listIdentities(identityPoolId,
                        integer(request, "MaxResults"), text(request, "NextToken"),
                        JsonNodes.asBoolean(request.path("HideDisabled"), false), region);
                ObjectNode response = objectMapper.createObjectNode();
                response.put("IdentityPoolId", identityPoolId);
                ArrayNode identities = response.putArray("Identities");
                page.identities().forEach(identity -> putIdentity(identities.addObject(), identity));
                if (page.nextToken() != null) {
                    response.put("NextToken", page.nextToken());
                }
                yield Response.ok(response).build();
            }

            case "DeleteIdentities" -> {
                CognitoIdentityRequestShapes.check(action, request);
                cognitoIdentityService.deleteIdentities(stringList(request.get("IdentityIdsToDelete")), region);
                ObjectNode response = objectMapper.createObjectNode();
                response.putArray("UnprocessedIdentityIds");
                yield Response.ok(response).build();
            }

            case "LookupDeveloperIdentity" -> {
                ObjectNode lookup = objectMapper.createObjectNode();
                // AWS reads an absent MaxResults as 0 and refuses it, though the model leaves it optional.
                lookup.put("MaxResults", 0);
                request.properties().stream().filter(member -> !member.getValue().isNull())
                        .forEach(member -> lookup.set(member.getKey(), member.getValue()));
                CognitoIdentityRequestShapes.check(action, lookup);
                CognitoIdentityService.DeveloperUsers users = cognitoIdentityService.lookupDeveloperIdentity(
                        text(lookup, "IdentityPoolId"), text(lookup, "IdentityId"),
                        text(lookup, "DeveloperUserIdentifier"), integer(lookup, "MaxResults"),
                        text(lookup, "NextToken"), region);
                ObjectNode response = objectMapper.createObjectNode();
                response.put("IdentityId", users.identityId());
                ArrayNode identifiers = response.putArray("DeveloperUserIdentifierList");
                users.developerUserIdentifiers().forEach(identifiers::add);
                if (users.nextToken() != null) {
                    response.put("NextToken", users.nextToken());
                }
                yield Response.ok(response).build();
            }

            case "MergeDeveloperIdentities" -> {
                CognitoIdentityRequestShapes.check(action, request);
                ObjectNode response = objectMapper.createObjectNode();
                response.put("IdentityId", cognitoIdentityService.mergeDeveloperIdentities(
                        text(request, "IdentityPoolId"), text(request, "DeveloperProviderName"),
                        text(request, "SourceUserIdentifier"), text(request, "DestinationUserIdentifier"), region));
                yield Response.ok(response).build();
            }

            case "UnlinkDeveloperIdentity" -> {
                CognitoIdentityRequestShapes.check(action, request);
                cognitoIdentityService.unlinkDeveloperIdentity(text(request, "IdentityId"),
                        text(request, "IdentityPoolId"), text(request, "DeveloperProviderName"),
                        text(request, "DeveloperUserIdentifier"), region);
                yield Response.ok().build();
            }

            case "UnlinkIdentity" -> {
                CognitoIdentityRequestShapes.checkWithLogins(action, request, List.of("IdentityId"),
                        List.of("LoginsToRemove"));
                cognitoIdentityService.unlinkIdentity(text(request, "IdentityId"),
                        strictStringMap(request.get("Logins"), "Logins"), stringList(request.get("LoginsToRemove")),
                        region);
                yield Response.ok().build();
            }

            case "GetOpenIdToken" -> {
                CognitoIdentityRequestShapes.checkWithLogins(action, request, List.of("IdentityId"), List.of());
                yield Response.ok(openIdTokenNode(cognitoIdentityService.getOpenIdToken(text(request, "IdentityId"),
                        strictStringMap(request.get("Logins"), "Logins"), region))).build();
            }

            case "GetCredentialsForIdentity" -> {
                CognitoIdentityRequestShapes.checkWithLogins(action, request, List.of("IdentityId"),
                        List.of("CustomRoleArn"));
                CognitoIdentityService.IdentityCredentials result = cognitoIdentityService.getCredentialsForIdentity(
                        text(request, "IdentityId"), strictStringMap(request.get("Logins"), "Logins"),
                        text(request, "CustomRoleArn"), region);
                ObjectNode response = objectMapper.createObjectNode();
                response.put("IdentityId", result.identityId());
                ObjectNode credentials = response.putObject("Credentials");
                credentials.put("AccessKeyId", result.session().accessKeyId());
                credentials.put("SecretKey", result.session().secretKey());
                credentials.put("SessionToken", result.session().sessionToken());
                credentials.put("Expiration", EpochSeconds.fromInstant(result.session().expiration()));
                yield Response.ok(response).build();
            }

            case "GetOpenIdTokenForDeveloperIdentity" -> {
                CognitoIdentityService.OpenIdToken result =
                        cognitoIdentityService.getOpenIdTokenForDeveloperIdentity(
                                text(request, "IdentityPoolId"),
                                text(request, "IdentityId"),
                                strictStringMap(request.get("Logins"), "Logins"),
                                strictStringMap(request.get("PrincipalTags"), "PrincipalTags"),
                                longValue(request, "TokenDuration"),
                                region);
                yield Response.ok(openIdTokenNode(result)).build();
            }

            default -> throw new AwsException("UnknownOperationException",
                    "Operation " + action + " is not supported by floci", 400);
        };
    }

    private ObjectNode openIdTokenNode(CognitoIdentityService.OpenIdToken result) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("IdentityId", result.identityId());
        response.put("Token", result.token());
        return response;
    }

    private static void putIdentity(ObjectNode node, PooledIdentity identity) {
        node.put("IdentityId", identity.identityId());
        node.put("CreationDate", EpochSeconds.fromInstant(identity.creationDate()));
        node.put("LastModifiedDate", EpochSeconds.fromInstant(identity.lastModifiedDate()));
        if (!identity.logins().isEmpty()) {
            ArrayNode logins = node.putArray("Logins");
            identity.logins().forEach(logins::add);
        }
    }

    private IdentityPool parsePool(JsonNode request) {
        IdentityPool pool = new IdentityPool();
        pool.setIdentityPoolId(text(request, "IdentityPoolId"));
        pool.setIdentityPoolName(text(request, "IdentityPoolName"));
        pool.setAllowUnauthenticatedIdentities(requiredBool(request, "AllowUnauthenticatedIdentities"));
        JsonNode allowClassicFlow = request.path("AllowClassicFlow");
        pool.setAllowClassicFlow(allowClassicFlow.isBoolean() ? allowClassicFlow.booleanValue() : null);
        pool.setSupportedLoginProviders(stringMap(request.get("SupportedLoginProviders")));
        pool.setDeveloperProviderName(text(request, "DeveloperProviderName"));
        pool.setOpenIdConnectProviderArns(stringList(request.get("OpenIdConnectProviderARNs")));
        pool.setSamlProviderArns(stringList(request.get("SamlProviderARNs")));
        pool.setIdentityPoolTags(stringMap(request.get("IdentityPoolTags")));

        List<CognitoIdentityProvider> providers = new ArrayList<>();
        JsonNode providersNode = request.get("CognitoIdentityProviders");
        if (providersNode != null && providersNode.isArray()) {
            for (JsonNode node : providersNode) {
                CognitoIdentityProvider provider = new CognitoIdentityProvider();
                provider.setProviderName(text(node, "ProviderName"));
                provider.setClientId(text(node, "ClientId"));
                provider.setServerSideTokenCheck(JsonNodes.asBoolean(node.path("ServerSideTokenCheck"), false));
                providers.add(provider);
            }
        }
        pool.setCognitoIdentityProviders(providers);
        return pool;
    }

    private ObjectNode identityPoolNode(IdentityPool pool) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("IdentityPoolId", pool.getIdentityPoolId());
        node.put("IdentityPoolName", pool.getIdentityPoolName());
        node.put("AllowUnauthenticatedIdentities", pool.isAllowUnauthenticatedIdentities());
        if (pool.getAllowClassicFlow() != null) {
            node.put("AllowClassicFlow", pool.getAllowClassicFlow());
        }
        node.set("SupportedLoginProviders", objectMapper.valueToTree(pool.getSupportedLoginProviders()));
        if (pool.getDeveloperProviderName() != null) {
            node.put("DeveloperProviderName", pool.getDeveloperProviderName());
        }
        node.set("OpenIdConnectProviderARNs", objectMapper.valueToTree(pool.getOpenIdConnectProviderArns()));
        node.set("SamlProviderARNs", objectMapper.valueToTree(pool.getSamlProviderArns()));
        node.set("IdentityPoolTags", objectMapper.valueToTree(pool.getIdentityPoolTags()));

        ArrayNode providers = node.putArray("CognitoIdentityProviders");
        for (CognitoIdentityProvider provider : pool.getCognitoIdentityProviders()) {
            ObjectNode providerNode = providers.addObject();
            providerNode.put("ProviderName", provider.getProviderName());
            providerNode.put("ClientId", provider.getClientId());
            providerNode.put("ServerSideTokenCheck", provider.isServerSideTokenCheck());
        }
        return node;
    }

    private ObjectNode principalTagAttributeMapNode(String identityPoolId, PrincipalTagAttributeMap attributeMap) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("IdentityPoolId", identityPoolId);
        node.put("IdentityProviderName", attributeMap.getIdentityProviderName());
        node.put("UseDefaults", attributeMap.isUseDefaults());
        node.set("PrincipalTags", objectMapper.valueToTree(attributeMap.getPrincipalTags()));
        return node;
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return JsonNodes.asText(value);
    }

    private Integer integer(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isNumber()) {
            return null;
        }
        return JsonNodes.asInt(value, 0);
    }

    private Long longValue(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new AwsException("SerializationException", field + " must be an integer.", 400);
        }
        return value.longValue();
    }

    private Boolean bool(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isBoolean()) {
            throw new AwsException("SerializationException", field + " must be a boolean.", 400);
        }
        return JsonNodes.asBoolean(value, false);
    }

    private boolean requiredBool(JsonNode node, String field) {
        Boolean value = bool(node, field);
        if (value == null) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull(Character.toLowerCase(field.charAt(0)) + field.substring(1)));
        }
        return value;
    }

    private Map<String, String> strictStringMap(JsonNode node, String field) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new AwsException("SerializationException", field + " must be a map of strings.", 400);
        }
        Map<String, String> values = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(entry -> {
            if (!entry.getValue().isString()) {
                throw new AwsException("SerializationException", field + " values must be strings.", 400);
            }
            values.put(entry.getKey(), entry.getValue().asString());
        });
        return values;
    }

    private Map<String, String> stringMap(JsonNode node) {
        Map<String, String> values = new LinkedHashMap<>();
        if (node != null && node.isObject()) {
            node.properties().iterator().forEachRemaining(entry -> values.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        }
        return values;
    }

    private List<String> stringList(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(element -> values.add(JsonNodes.asText(element)));
        }
        return values;
    }
}
