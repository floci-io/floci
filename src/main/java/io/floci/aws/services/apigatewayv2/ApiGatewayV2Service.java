package io.floci.aws.services.apigatewayv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ModelTemplateGenerator;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.StorageOperations;
import io.floci.aws.services.apigateway.AuthorizerResultCache;
import io.floci.aws.services.apigateway.HttpApiAuthorizerKey;
import io.floci.aws.services.apigateway.StageScope;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.apigatewayv2.model.Deployment;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.IntegrationResponse;
import io.floci.aws.services.apigatewayv2.model.IntegrationSubtype;
import io.floci.aws.services.apigatewayv2.model.Model;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.RouteResponse;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.services.apigatewayv2.model.VpcLink;
import io.floci.aws.services.apigatewayv2.proxy.AwsServiceIntegrationMapper;
import io.floci.aws.services.apigatewayv2.proxy.PinnedHttpClient;
import io.floci.aws.services.apigatewayv2.proxy.ResponseParameterMapper;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ApplicationScoped
public class ApiGatewayV2Service {

    private static final Logger LOG = Logger.getLogger(ApiGatewayV2Service.class);

    private final AccountAwareStorageBackend<Api> apiStore;
    private final StorageBackend<String, Route> routeStore;
    private final StorageBackend<String, Integration> integrationStore;
    private final StorageBackend<String, Authorizer> authorizerStore;
    private final StorageBackend<String, Deployment> deploymentStore;
    private final StorageBackend<String, Stage> stageStore;
    private final StorageBackend<String, RouteResponse> routeResponseStore;
    private final StorageBackend<String, IntegrationResponse> integrationResponseStore;
    private final StorageBackend<String, Model> modelStore;
    private final StorageBackend<String, VpcLink> vpcLinkStore;
    private final RegionResolver regionResolver;
    private final ApiEndpointFormatter apiEndpointFormatter;
    private final AuthorizerResultCache<HttpApiAuthorizerKey, JsonNode> authorizerResults =
            new AuthorizerResultCache<>(Clock.systemUTC());

    public record ApiOwner(String accountId, String region) {}

    @Inject
    public ApiGatewayV2Service(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver) {
        this.apiStore = storageFactory.create("apigatewayv2", "apigatewayv2-apis.json",
                new TypeReference<>() {});
        this.routeStore = storageFactory.create("apigatewayv2", "apigatewayv2-routes.json",
                new TypeReference<>() {});
        this.integrationStore = storageFactory.create("apigatewayv2", "apigatewayv2-integrations.json",
                new TypeReference<>() {});
        this.authorizerStore = storageFactory.create("apigatewayv2", "apigatewayv2-authorizers.json",
                new TypeReference<>() {});
        this.deploymentStore = storageFactory.create("apigatewayv2", "apigatewayv2-deployments.json",
                new TypeReference<>() {});
        this.stageStore = storageFactory.create("apigatewayv2", "apigatewayv2-stages.json",
                new TypeReference<>() {});
        this.routeResponseStore = storageFactory.create("apigatewayv2", "apigatewayv2-routeresponses.json",
                new TypeReference<>() {});
        this.integrationResponseStore = storageFactory.create("apigatewayv2", "apigatewayv2-integrationresponses.json",
                new TypeReference<>() {});
        this.modelStore = storageFactory.create("apigatewayv2", "apigatewayv2-models.json",
                new TypeReference<>() {});
        this.vpcLinkStore = storageFactory.create("apigatewayv2", "apigatewayv2-vpclinks.json",
                new TypeReference<>() {});
        this.regionResolver = regionResolver;
        this.apiEndpointFormatter = ApiEndpointFormatter.from(config);
    }

    // ──────────────────────────── API CRUD ────────────────────────────

    public Api createApi(String region, Map<String, Object> request) {
        String name = (String) request.get("name");
        String protocolType = (String) request.getOrDefault("protocolType", "HTTP");
        String routeSelectionExpression = (String) request.get("routeSelectionExpression");
        String description = (String) request.get("description");
        String apiKeySelectionExpression = (String) request.get("apiKeySelectionExpression");

        if ("WEBSOCKET".equals(protocolType) && (routeSelectionExpression == null || routeSelectionExpression.isBlank())) {
            throw new AwsException("BadRequestException",
                    "RouteSelectionExpression is required for WEBSOCKET protocol", 400);
        }

        // Apply AWS defaults
        if (apiKeySelectionExpression == null) {
            apiKeySelectionExpression = "$request.header.x-api-key";
        }
        if ("HTTP".equals(protocolType) && routeSelectionExpression == null) {
            routeSelectionExpression = "${request.method} ${request.path}";
        }

        @SuppressWarnings("unchecked")
        Map<String, String> tags = (Map<String, String>) request.get("tags");
        String overrideId = ReservedTags.extractOverrideApiId(tags);
        String apiId = overrideId != null ? overrideId : shortId(10);
        if (findApiOwner(apiId).isPresent()) {
            throw new AwsException("ConflictException",
                    "API with id '" + apiId + "' already exists", 409);
        }

        Api api = new Api();
        api.setApiId(apiId);
        api.setName(name);
        api.setProtocolType(protocolType);
        api.setCreatedDate(System.currentTimeMillis());
        api.setRouteSelectionExpression(routeSelectionExpression);
        api.setDescription(description);
        api.setApiKeySelectionExpression(apiKeySelectionExpression);
        api.setVersion((String) request.get("version"));
        api.setDisableExecuteApiEndpoint(booleanValue(request.get("disableExecuteApiEndpoint")));

        api.setApiEndpoint(apiEndpointFormatter.format(api.getApiId(), region, "WEBSOCKET".equals(protocolType)));

        if (tags != null) {
            api.setTags(ReservedTags.stripApiGatewayReservedTags(tags));
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> corsConfig = (Map<String, Object>) request.get("corsConfiguration");
        if (corsConfig != null) {
            api.setCorsConfiguration(toCors(corsConfig));
        }

        apiStore.put(apiKey(region, api.getApiId()), api);
        LOG.infov("Created {0} API: {1} ({2}) in {3}", protocolType, api.getName(), api.getApiId(), region);

        // Quick create: when the caller supplies Target (a Lambda ARN or HTTP URL), AWS
        // auto-provisions an integration, a "$default" catch-all route pointing at it, and an
        // auto-deploy "$default" stage. Without this the API has no route and no stage, so
        // ApiGatewayExecuteApiHostFilter's stage lookup fails and every invocation falls
        // through to whichever other virtual-hosted-style filter claims the request next.
        Object targetValue = request.get("target");
        String target = targetValue != null ? String.valueOf(targetValue) : null;
        if ("HTTP".equals(protocolType) && target != null && !target.isBlank()) {
            boolean isLambdaTarget = AwsArnUtils.looksLikeArn(target);
            Map<String, Object> integrationRequest = new HashMap<>(Map.of(
                    "integrationType", isLambdaTarget ? "AWS_PROXY" : "HTTP_PROXY",
                    "integrationUri", target,
                    "integrationMethod", isLambdaTarget ? "POST" : "ANY",
                    "payloadFormatVersion", "2.0"));
            if (isLambdaTarget) {
                integrationRequest.put("credentialsArn", request.get("credentialsArn"));
            }
            Integration integration = createIntegration(region, apiId, integrationRequest);
            createRoute(region, apiId, Map.of(
                    "routeKey", "$default",
                    "target", "integrations/" + integration.getIntegrationId()));
            createStage(region, apiId, Map.of(
                    "stageName", "$default",
                    "autoDeploy", "true"));
            LOG.infov("Quick create: provisioned {0} integration, $default route and stage for API {1} -> {2}",
                    integration.getIntegrationType(), apiId, target);
        }

        return api;
    }

    public Api getApi(String region, String apiId) {
        return apiStore.get(apiKey(region, apiId))
                .orElseThrow(() -> new AwsException("NotFoundException", "Invalid API id specified", 404));
    }

    public boolean hasApi(String region, String apiId) {
        return apiStore.get(apiKey(region, apiId)).isPresent();
    }

    /** Persists an Api the caller already holds — used to attach OpenAPI import diagnostics. */
    public void putApi(String region, Api api) {
        apiStore.put(apiKey(region, api.getApiId()), api);
    }

    /**
     * Mirrors ApiGatewayService#resolveRestApiRegion: unsigned data-plane requests carry no
     * region, so preferredRegion is whatever RegionResolver defaults to, which need not match
     * where the API was actually created. Falls back to scanning stored keys for the apiId.
     */
    public String resolveApiRegion(String preferredRegion, String apiId) {
        if (apiStore.get(apiKey(preferredRegion, apiId)).isPresent()) {
            return preferredRegion;
        }

        return apiStore.keys().stream()
                .filter(k -> k.endsWith("::" + apiId))
                .map(k -> k.substring(0, k.indexOf("::")))
                .findFirst()
                .orElse(preferredRegion);
    }

    /** Resolves the account and region that own an API ID for data-plane requests. */
    public Optional<ApiOwner> findApiOwner(String apiId) {
        List<AccountAwareStorageBackend.AccountEntry<Api>> matches = apiStore
                .scanAllAccountEntries(key -> key.endsWith("::" + apiId));
        if (matches.size() > 1) {
            throw new AwsException("ConflictException",
                    "API id '" + apiId + "' is ambiguous across accounts", 409);
        }
        return matches.stream()
                .findFirst()
                .map(entry -> new ApiOwner(entry.accountId(), regionFromApiKey(entry.key())));
    }

    /** Connection management only needs to know whether any owner uses this ID for WebSocket. */
    public boolean hasWebSocketApi(String apiId) {
        return apiStore.scanAllAccountEntries(key -> key.endsWith("::" + apiId)).stream()
                .anyMatch(entry -> "WEBSOCKET".equals(entry.value().getProtocolType()));
    }

    /**
     * Whether a WebSocket API of this ID, in any owner's account, has its default execute-api endpoint disabled, so
     * connection management may reach it through a custom domain alone.
     */
    public boolean webSocketApiEndpointDisabled(String apiId) {
        return apiStore.scanAllAccountEntries(key -> key.endsWith("::" + apiId)).stream()
                .anyMatch(entry -> "WEBSOCKET".equals(entry.value().getProtocolType())
                        && entry.value().isDisableExecuteApiEndpoint());
    }

    private static String regionFromApiKey(String key) {
        int delimiter = key.indexOf("::");
        if (delimiter <= 0) {
            throw new IllegalStateException("Invalid API storage key: " + key);
        }
        return key.substring(0, delimiter);
    }

    public List<Api> getApis(String region) {
        String prefix = region + "::";
        return apiStore.scan(k -> k.startsWith(prefix));
    }

    public PaginatedResult<Api> getApis(String region, Integer maxResults, String nextToken) {
        if (maxResults != null && maxResults < 1) {
            throw new AwsException("BadRequestException", "MaxResults must be at least 1", 400);
        }
        return Pagination.paginate(getApis(region), Api::getApiId,
                maxResults == null ? Integer.MAX_VALUE : maxResults, nextToken,
                "apis:" + regionResolver.getAccountId() + ":" + region,
                token -> new AwsException("BadRequestException", "Invalid NextToken", 400));
    }

    public void deleteApi(String region, String apiId) {
        getApi(region, apiId);
        apiStore.delete(apiKey(region, apiId));
        // Cascade-delete every child resource keyed under region::apiId::*.
        // VpcLink is region-scoped (region::vpcLinkId, shared across APIs) and excluded.
        String prefix = region + "::" + apiId + "::";
        StorageOperations.deleteByPrefix(routeStore, prefix);
        StorageOperations.deleteByPrefix(integrationStore, prefix);
        StorageOperations.deleteByPrefix(authorizerStore, prefix);
        StorageOperations.deleteByPrefix(deploymentStore, prefix);
        StorageOperations.deleteByPrefix(stageStore, prefix);
        StorageOperations.deleteByPrefix(modelStore, prefix);
        StorageOperations.deleteByPrefix(routeResponseStore, prefix);
        StorageOperations.deleteByPrefix(integrationResponseStore, prefix);
        authorizerResults.flushApi(regionResolver.getAccountId(), region, apiId);
        LOG.infov("Deleted HTTP API: {0} in {1}", apiId, region);
    }

    public Api updateApi(String region, String apiId, Map<String, Object> request) {
        Api api = getApi(region, apiId);
        // Validated before any field is set, so a rejected update leaves the API as it was.
        @SuppressWarnings("unchecked")
        Map<String, String> tags = (Map<String, String>) request.get("tags");
        if (request.containsKey("tags")) {
            ReservedTags.rejectApiGatewayReservedTagsOnUpdate(tags, apiId);
        }

        if (request.containsKey("name") && request.get("name") != null) {
            api.setName((String) request.get("name"));
        }
        if (request.containsKey("description") && request.get("description") != null) {
            api.setDescription((String) request.get("description"));
        }
        if (request.containsKey("routeSelectionExpression") && request.get("routeSelectionExpression") != null) {
            api.setRouteSelectionExpression((String) request.get("routeSelectionExpression"));
        }
        if (request.containsKey("version") && request.get("version") != null) {
            api.setVersion((String) request.get("version"));
        }
        if (request.containsKey("apiKeySelectionExpression") && request.get("apiKeySelectionExpression") != null) {
            api.setApiKeySelectionExpression((String) request.get("apiKeySelectionExpression"));
        }
        if (request.containsKey("disableExecuteApiEndpoint")
                && request.get("disableExecuteApiEndpoint") != null) {
            api.setDisableExecuteApiEndpoint(booleanValue(request.get("disableExecuteApiEndpoint")));
        }
        if (request.containsKey("tags")) {
            api.setTags(ReservedTags.stripApiGatewayReservedTags(tags));
        }
        if (request.containsKey("corsConfiguration")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> corsConfig = (Map<String, Object>) request.get("corsConfiguration");
            api.setCorsConfiguration(corsConfig == null ? null : toCors(corsConfig));
        }

        apiStore.put(apiKey(region, apiId), api);
        return api;
    }

    /** Removes the optional HTTP API CORS configuration. */
    public void deleteCorsConfiguration(String region, String apiId) {
        Api api = getApi(region, apiId);
        api.setCorsConfiguration(null);
        apiStore.put(apiKey(region, apiId), api);
    }

    private static boolean booleanValue(Object value) {
        return value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    private static Api.Cors toCors(Map<String, Object> m) {
        @SuppressWarnings("unchecked")
        List<String> allowOrigins = (List<String>) m.get("allowOrigins");
        @SuppressWarnings("unchecked")
        List<String> allowMethods = (List<String>) m.get("allowMethods");
        @SuppressWarnings("unchecked")
        List<String> allowHeaders = (List<String>) m.get("allowHeaders");
        @SuppressWarnings("unchecked")
        List<String> exposeHeaders = (List<String>) m.get("exposeHeaders");
        Integer maxAge = m.get("maxAge") == null ? null : ((Number) m.get("maxAge")).intValue();
        Boolean allowCredentials = m.get("allowCredentials") == null
                ? null
                : Boolean.parseBoolean(String.valueOf(m.get("allowCredentials")));
        return new Api.Cors(allowOrigins, allowMethods, allowHeaders, exposeHeaders, maxAge, allowCredentials);
    }

    // ──────────────────────────── Stage settings coercion ────────────────────────────

    private static Stage.AccessLogSettings toAccessLogSettings(Object raw) {
        if (!(raw instanceof Map<?, ?> m) || m.isEmpty()) {
            return null;
        }
        return new Stage.AccessLogSettings(
                stringOrNull(m.get("destinationArn")),
                stringOrNull(m.get("format")));
    }

    private static Stage.RouteSettings toRouteSettings(Object raw) {
        if (!(raw instanceof Map<?, ?> m) || m.isEmpty()) {
            return null;
        }
        return new Stage.RouteSettings(
                booleanOrNull(m.get("detailedMetricsEnabled")),
                booleanOrNull(m.get("dataTraceEnabled")),
                stringOrNull(m.get("loggingLevel")),
                m.get("throttlingBurstLimit") instanceof Number burst ? burst.intValue() : null,
                m.get("throttlingRateLimit") instanceof Number rate ? rate.doubleValue() : null);
    }

    private static Map<String, Stage.RouteSettings> toRouteSettingsMap(Object raw) {
        if (!(raw instanceof Map<?, ?> m) || m.isEmpty()) {
            return null;
        }
        Map<String, Stage.RouteSettings> settings = new LinkedHashMap<>();
        m.forEach((key, value) -> {
            Stage.RouteSettings parsed = toRouteSettings(value);
            if (parsed != null) {
                settings.put(String.valueOf(key), parsed);
            }
        });
        return settings.isEmpty() ? null : settings;
    }

    private static String stringOrNull(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Boolean booleanOrNull(Object value) {
        return value == null ? null : Boolean.parseBoolean(String.valueOf(value));
    }

    // ──────────────────────────── Authorizer CRUD ────────────────────────────

    public Authorizer createAuthorizer(String region, String apiId, Map<String, Object> request) {
        getApi(region, apiId);
        Authorizer auth = new Authorizer();
        auth.setAuthorizerId(shortId(8));
        auth.setName((String) request.get("name"));
        auth.setAuthorizerType((String) request.get("authorizerType"));

        Object identitySourceRaw = request.get("identitySource");
        if (identitySourceRaw instanceof String s) {
            auth.setIdentitySource(List.of(s));
        } else if (identitySourceRaw instanceof List<?>) {
            @SuppressWarnings("unchecked")
            List<String> identitySource = (List<String>) identitySourceRaw;
            auth.setIdentitySource(identitySource);
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> jwtConfig = (Map<String, Object>) request.get("jwtConfiguration");
        if (jwtConfig != null) {
            @SuppressWarnings("unchecked")
            List<String> audience = (List<String>) jwtConfig.get("audience");
            String issuer = (String) jwtConfig.get("issuer");
            auth.setJwtConfiguration(new Authorizer.JwtConfiguration(audience, issuer));
        }

        auth.setAuthorizerCredentialsArn((String) request.get("authorizerCredentialsArn"));
        auth.setAuthorizerUri((String) request.get("authorizerUri"));
        auth.setAuthorizerPayloadFormatVersion((String) request.get("authorizerPayloadFormatVersion"));
        auth.setAuthorizerResultTtlInSeconds(authorizerResultTtl(request.get("authorizerResultTtlInSeconds")));
        if (request.get("enableSimpleResponses") != null) {
            auth.setEnableSimpleResponses(Boolean.parseBoolean(String.valueOf(request.get("enableSimpleResponses"))));
        }

        authorizerStore.put(authorizerKey(region, apiId, auth.getAuthorizerId()), auth);
        LOG.infov("Created authorizer: {0} ({1}) for API {2}", auth.getName(), auth.getAuthorizerId(), apiId);
        return auth;
    }

    public Authorizer getAuthorizer(String region, String apiId, String authorizerId) {
        return authorizerStore.get(authorizerKey(region, apiId, authorizerId))
                .orElseThrow(() -> new AwsException("NotFoundException", "Authorizer not found", 404));
    }

    public List<Authorizer> getAuthorizers(String region, String apiId) {
        getApi(region, apiId);
        String prefix = region + "::" + apiId + "::";
        return authorizerStore.scan(k -> k.startsWith(prefix));
    }

    public void deleteAuthorizer(String region, String apiId, String authorizerId) {
        getAuthorizer(region, apiId, authorizerId);
        authorizerStore.delete(authorizerKey(region, apiId, authorizerId));
    }

    /** Restores an authorizer with its original ID for a higher-level transactional rollback. */
    public void restoreAuthorizer(String region, String apiId, Authorizer authorizer) {
        getApi(region, apiId);
        Authorizer restored = new Authorizer();
        restored.setAuthorizerId(authorizer.getAuthorizerId());
        restored.setAuthorizerType(authorizer.getAuthorizerType());
        restored.setName(authorizer.getName());
        restored.setJwtConfiguration(authorizer.getJwtConfiguration());
        restored.setIdentitySource(authorizer.getIdentitySource());
        restored.setAuthorizerCredentialsArn(authorizer.getAuthorizerCredentialsArn());
        restored.setAuthorizerUri(authorizer.getAuthorizerUri());
        restored.setAuthorizerPayloadFormatVersion(authorizer.getAuthorizerPayloadFormatVersion());
        restored.setAuthorizerResultTtlInSeconds(authorizer.getAuthorizerResultTtlInSeconds());
        restored.setEnableSimpleResponses(authorizer.getEnableSimpleResponses());
        authorizerStore.put(authorizerKey(region, apiId, restored.getAuthorizerId()), restored);
    }

    public Authorizer updateAuthorizer(String region, String apiId, String authorizerId,
                                       Map<String, Object> request) {
        Authorizer auth = getAuthorizer(region, apiId, authorizerId);
        // Validated before any field changes: the store hands back the live authorizer.
        Integer ttl = authorizerResultTtl(request.get("authorizerResultTtlInSeconds"));

        if (request.containsKey("name") && request.get("name") != null) {
            auth.setName((String) request.get("name"));
        }
        if (request.get("authorizerCredentialsArn") != null) {
            auth.setAuthorizerCredentialsArn((String) request.get("authorizerCredentialsArn"));
        }
        if (request.containsKey("authorizerType") && request.get("authorizerType") != null) {
            auth.setAuthorizerType((String) request.get("authorizerType"));
        }
        if (request.containsKey("identitySource") && request.get("identitySource") != null) {
            Object identitySourceRaw = request.get("identitySource");
            if (identitySourceRaw instanceof String s) {
                auth.setIdentitySource(List.of(s));
            } else if (identitySourceRaw instanceof List<?>) {
                @SuppressWarnings("unchecked")
                List<String> identitySource = (List<String>) identitySourceRaw;
                auth.setIdentitySource(identitySource);
            }
        }
        if (request.containsKey("jwtConfiguration") && request.get("jwtConfiguration") != null) {
            @SuppressWarnings("unchecked")
            Map<String, Object> jwtConfig = (Map<String, Object>) request.get("jwtConfiguration");
            @SuppressWarnings("unchecked")
            List<String> audience = (List<String>) jwtConfig.get("audience");
            String issuer = (String) jwtConfig.get("issuer");
            auth.setJwtConfiguration(new Authorizer.JwtConfiguration(audience, issuer));
        }
        if (request.containsKey("authorizerUri") && request.get("authorizerUri") != null) {
            auth.setAuthorizerUri((String) request.get("authorizerUri"));
        }
        if (request.containsKey("authorizerPayloadFormatVersion") && request.get("authorizerPayloadFormatVersion") != null) {
            auth.setAuthorizerPayloadFormatVersion((String) request.get("authorizerPayloadFormatVersion"));
        }
        if (ttl != null) {
            auth.setAuthorizerResultTtlInSeconds(ttl);
        }
        if (request.containsKey("enableSimpleResponses") && request.get("enableSimpleResponses") != null) {
            auth.setEnableSimpleResponses(Boolean.parseBoolean(String.valueOf(request.get("enableSimpleResponses"))));
        }

        authorizerStore.put(authorizerKey(region, apiId, authorizerId), auth);
        return auth;
    }

    /**
     * Sets the template-owned authorizer settings exactly as given, including nulls.
     * UpdateAuthorizer preserves omitted fields, so CloudFormation clears removed properties here.
     */
    public Authorizer replaceAuthorizerSettings(String region, String apiId, String authorizerId,
                                                String authorizerUri, String authorizerPayloadFormatVersion,
                                                Authorizer.JwtConfiguration jwtConfiguration,
                                                Integer authorizerResultTtlInSeconds,
                                                Boolean enableSimpleResponses, String credentialsArn) {
        Authorizer auth = getAuthorizer(region, apiId, authorizerId);
        auth.setAuthorizerUri(authorizerUri);
        auth.setAuthorizerPayloadFormatVersion(authorizerPayloadFormatVersion);
        auth.setJwtConfiguration(jwtConfiguration);
        auth.setAuthorizerResultTtlInSeconds(authorizerResultTtlInSeconds);
        auth.setEnableSimpleResponses(enableSimpleResponses);
        auth.setAuthorizerCredentialsArn(credentialsArn);
        authorizerStore.put(authorizerKey(region, apiId, authorizerId), auth);
        return auth;
    }

    // AuthorizerResultTtlInSeconds is modeled as an integer in [0, 3600]. doubleValue() keeps the
    // bounds check exact for a Long or BigInteger body value that intValue() would wrap into range.
    static Integer authorizerResultTtl(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Number ttl) || ttl.doubleValue() < 0 || ttl.doubleValue() > 3600) {
            throw new AwsException("BadRequestException",
                    "authorizerResultTtlInSeconds must be an integer between 0 and 3600", 400);
        }
        return ttl.intValue();
    }

    // ──────────────────────────── Route CRUD ────────────────────────────

    public Route createRoute(String region, String apiId, Map<String, Object> request) {
        getApi(region, apiId);
        String requestedRouteKey = (String) request.get("routeKey");
        ensureRouteKeyAvailable(region, apiId, requestedRouteKey, null);
        Route route = new Route();
        route.setRouteId(shortId(8));
        route.setRouteKey(requestedRouteKey);
        route.setAuthorizationType((String) request.getOrDefault("authorizationType", "NONE"));
        route.setAuthorizerId((String) request.get("authorizerId"));
        route.setAuthorizationScopes(toStringList(request.get("authorizationScopes")));
        route.setTarget((String) request.get("target"));
        route.setRouteResponseSelectionExpression((String) request.get("routeResponseSelectionExpression"));
        route.setRequestParameters(toRouteParameters(request.get("requestParameters")));

        routeStore.put(routeKey(region, apiId, route.getRouteId()), route);
        return route;
    }

    public Route getRoute(String region, String apiId, String routeId) {
        return routeStore.get(routeKey(region, apiId, routeId))
                .orElseThrow(() -> new AwsException("NotFoundException", "Invalid route identifier specified", 404));
    }

    public List<Route> getRoutes(String region, String apiId) {
        getApi(region, apiId);
        String prefix = region + "::" + apiId + "::";
        return routeStore.scan(k -> k.startsWith(prefix));
    }

    public void deleteRoute(String region, String apiId, String routeId) {
        getRoute(region, apiId, routeId);
        routeStore.delete(routeKey(region, apiId, routeId));
    }

    /** Restores a route without treating any conflicting route as rollback-owned. */
    public void restoreRoute(String region, String apiId, Route route) {
        restoreRoute(region, apiId, route, Set.of());
    }

    /**
     * Restores a route with its original ID for a higher-level transactional rollback.
     * Only conflicts explicitly identified as part of the failed replacement may be removed;
     * independently managed routes must never be deleted as a rollback side effect.
     */
    public void restoreRoute(String region, String apiId, Route route,
                             Collection<String> replaceableRouteIds) {
        getApi(region, apiId);
        // A failed cleanup can leave a replacement route behind. Remove that conflicting
        // route only when the caller proves it belongs to that failed replacement.
        for (Route existing : getRoutes(region, apiId)) {
            if (!Objects.equals(existing.getRouteId(), route.getRouteId())
                    && Objects.equals(existing.getRouteKey(), route.getRouteKey())) {
                if (replaceableRouteIds.contains(existing.getRouteId())) {
                    routeStore.delete(routeKey(region, apiId, existing.getRouteId()));
                } else {
                    throw new AwsException("ConflictException",
                            "Cannot restore route with key '" + route.getRouteKey()
                                    + "' because an independently managed route already exists",
                            409);
                }
            }
        }
        Route restored = new Route();
        restored.setRouteId(route.getRouteId());
        restored.setRouteKey(route.getRouteKey());
        restored.setAuthorizationType(route.getAuthorizationType());
        restored.setAuthorizerId(route.getAuthorizerId());
        restored.setAuthorizationScopes(route.getAuthorizationScopes());
        restored.setTarget(route.getTarget());
        restored.setRouteResponseSelectionExpression(route.getRouteResponseSelectionExpression());
        restored.setRequestParameters(route.getRequestParameters());
        routeStore.put(routeKey(region, apiId, restored.getRouteId()), restored);
    }

    public Route updateRoute(String region, String apiId, String routeId, Map<String, Object> request) {
        Route route = getRoute(region, apiId, routeId);
        Map<String, Route.ParameterConstraints> parameters = toRouteParameters(request.get("requestParameters"));

        if (request.containsKey("routeKey") && request.get("routeKey") != null) {
            String requestedRouteKey = (String) request.get("routeKey");
            ensureRouteKeyAvailable(region, apiId, requestedRouteKey, routeId);
            route.setRouteKey(requestedRouteKey);
        }
        if (request.containsKey("authorizationType") && request.get("authorizationType") != null) {
            route.setAuthorizationType((String) request.get("authorizationType"));
        }
        if (request.containsKey("authorizerId") && request.get("authorizerId") != null) {
            route.setAuthorizerId((String) request.get("authorizerId"));
        }
        if (request.containsKey("authorizationScopes") && request.get("authorizationScopes") != null) {
            route.setAuthorizationScopes(toStringList(request.get("authorizationScopes")));
        }
        if (request.containsKey("target") && request.get("target") != null) {
            route.setTarget((String) request.get("target"));
        }
        if (request.containsKey("routeResponseSelectionExpression") && request.get("routeResponseSelectionExpression") != null) {
            route.setRouteResponseSelectionExpression((String) request.get("routeResponseSelectionExpression"));
        }
        if (parameters != null) {
            Map<String, Route.ParameterConstraints> merged = new LinkedHashMap<>();
            if (route.getRequestParameters() != null) {
                merged.putAll(route.getRequestParameters());
            }
            merged.putAll(parameters);
            route.setRequestParameters(merged);
        }

        routeStore.put(routeKey(region, apiId, routeId), route);
        return route;
    }

    /** Removes one request parameter of a route, which UpdateRoute only adds to or changes. */
    public void deleteRouteRequestParameter(String region, String apiId, String routeId, String parameterKey) {
        requireApi(region, apiId);
        Route route = getRoute(region, apiId, routeId);
        route.setRequestParameters(without(route.getRequestParameters(), parameterKey,
                "Invalid request parameter specified"));
        routeStore.put(routeKey(region, apiId, routeId), route);
    }

    /** {@code held} without {@code key}, null once empty. A key it does not hold is not found. */
    private static <V> Map<String, V> without(Map<String, V> held, String key, String missing) {
        if (held == null || !held.containsKey(key)) {
            throw new AwsException("NotFoundException", missing, 404);
        }
        Map<String, V> left = new LinkedHashMap<>(held);
        left.remove(key);
        return left.isEmpty() ? null : left;
    }

    private static Map<String, Route.ParameterConstraints> toRouteParameters(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> parameters)) {
            throw new AwsException("BadRequestException", "requestParameters must be an object", 400);
        }
        Map<String, Route.ParameterConstraints> constraints = new LinkedHashMap<>();
        parameters.forEach((key, constraint) -> {
            if (!(constraint instanceof Map<?, ?> members)) {
                throw new AwsException("BadRequestException",
                        "requestParameters entry " + key + " must be an object", 400);
            }
            Object required = members.get("required");
            if (required != null && !(required instanceof Boolean)) {
                throw new AwsException("BadRequestException",
                        "required of requestParameters entry " + key + " must be a boolean", 400);
            }
            constraints.put(String.valueOf(key), new Route.ParameterConstraints((Boolean) required));
        });
        return constraints.isEmpty() ? null : constraints;
    }

    /**
     * Sets the authorizer id and the target exactly as given, null included. UpdateRoute keeps a
     * field the request leaves out, so it cannot remove one that CloudFormation dropped.
     */
    public Route replaceRouteLinks(String region, String apiId, String routeId, String authorizerId,
                                   String target) {
        Route route = getRoute(region, apiId, routeId);
        route.setAuthorizerId(authorizerId);
        route.setTarget(target);
        routeStore.put(routeKey(region, apiId, routeId), route);
        return route;
    }

    private void ensureRouteKeyAvailable(String region, String apiId, String requestedRouteKey,
                                         String currentRouteId) {
        if (requestedRouteKey == null) {
            return;
        }
        boolean duplicate = getRoutes(region, apiId).stream()
                .anyMatch(existing -> !Objects.equals(existing.getRouteId(), currentRouteId)
                        && requestedRouteKey.equals(existing.getRouteKey()));
        if (duplicate) {
            throw new AwsException("ConflictException",
                    "Route with key '" + requestedRouteKey + "' already exists", 409);
        }
    }

    // JSON bodies can carry non-string elements (numbers, booleans); downstream code
    // (response serialization, scope enforcement) assumes String elements, so normalize
    // at ingestion instead of unchecked-casting. A present-but-non-array value must be
    // rejected, not treated as absent — silently returning null would create the route
    // without scope enforcement (or clear it on update).
    private static List<String> toStringList(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> list)) {
            throw new AwsException("BadRequestException",
                    "authorizationScopes must be a list of strings", 400);
        }
        return list.stream()
                .filter(Objects::nonNull)
                .map(String::valueOf)
                .toList();
    }

    /**
     * Finds the best matching route for the given HTTP method and path.
     * Priority: exact method and path > non-greedy path > greedy path > $default.
     */
    public Route findMatchingRoute(String region, String apiId, String httpMethod, String path) {
        List<Route> routes = getRoutes(region, apiId);
        String candidate = httpMethod.toUpperCase() + " " + path;

        // 1. Exact match
        for (Route r : routes) {
            if (candidate.equals(r.getRouteKey())) return r;
        }

        // 2. Most-specific path-template match
        Route bestMatch = null;
        for (Route r : routes) {
            if (r.getRouteKey() == null || r.getRouteKey().equals("$default")) continue;
            if (routeKeyMatchesPath(r.getRouteKey(), httpMethod, path)
                    && (bestMatch == null || compareRouteSpecificity(r.getRouteKey(),
                            bestMatch.getRouteKey()) > 0)) {
                bestMatch = r;
            }
        }
        if (bestMatch != null) {
            return bestMatch;
        }

        // 3. $default catch-all
        for (Route r : routes) {
            if ("$default".equals(r.getRouteKey())) return r;
        }

        return null;
    }

    private int compareRouteSpecificity(String firstKey, String secondKey) {
        boolean firstGreedy = firstKey.contains("+}");
        boolean secondGreedy = secondKey.contains("+}");
        if (firstGreedy != secondGreedy) {
            return firstGreedy ? -1 : 1;
        }

        String[] firstSegments = firstKey.substring(firstKey.indexOf(' ') + 1).split("/", -1);
        String[] secondSegments = secondKey.substring(secondKey.indexOf(' ') + 1).split("/", -1);
        for (int i = 0; i < Math.min(firstSegments.length, secondSegments.length); i++) {
            int comparison = Integer.compare(segmentSpecificity(firstSegments[i]),
                    segmentSpecificity(secondSegments[i]));
            if (comparison != 0) {
                return comparison;
            }
        }
        int lengthComparison = Integer.compare(firstSegments.length, secondSegments.length);
        if (lengthComparison != 0) {
            return lengthComparison;
        }
        return Boolean.compare(!firstKey.startsWith("ANY "), !secondKey.startsWith("ANY "));
    }

    private int segmentSpecificity(String segment) {
        if (segment.startsWith("{") && segment.endsWith("+}")) {
            return 0;
        }
        if (segment.startsWith("{") && segment.endsWith("}")) {
            return 1;
        }
        return 2;
    }

    /**
     * Finds a route by its exact routeKey (e.g. "$connect", "$disconnect", "$default").
     * Returns null if no route with the given key exists on the API.
     */
    public Route findRouteByKey(String region, String apiId, String routeKey) {
        List<Route> routes = getRoutes(region, apiId);
        for (Route r : routes) {
            if (routeKey.equals(r.getRouteKey())) {
                return r;
            }
        }
        return null;
    }

    private boolean routeKeyMatchesPath(String routeKey, String httpMethod, String path) {
        int space = routeKey.indexOf(' ');
        if (space < 0) return false;
        String method = routeKey.substring(0, space);
        String pattern = routeKey.substring(space + 1);
        // ANY is the AWS wildcard method — matches any inbound HTTP method.
        if (!"ANY".equalsIgnoreCase(method) && !method.equalsIgnoreCase(httpMethod)) return false;

        // Build regex from path template: {proxy+} -> .+, {param} -> [^/]+
        // Quote literal segments to avoid regex injection from path patterns
        StringBuilder regex = new StringBuilder("^");
        Matcher m = Pattern.compile("\\{([^}]*)}").matcher(pattern);
        int last = 0;
        while (m.find()) {
            regex.append(Pattern.quote(pattern.substring(last, m.start())));
            regex.append(m.group(1).endsWith("+") ? ".*" : "[^/]+");
            last = m.end();
        }
        regex.append(Pattern.quote(pattern.substring(last)));
        regex.append("$");
        return path.matches(regex.toString());
    }

    // ──────────────────────────── Integration CRUD ────────────────────────────

    public Integration createIntegration(String region, String apiId, Map<String, Object> request) {
        Api api = getApi(region, apiId);
        String integrationSubtype = (String) request.get("integrationSubtype");
        String payloadFormatVersion = request.get("payloadFormatVersion") != null
                ? (String) request.get("payloadFormatVersion")
                : defaultPayloadFormatVersion(integrationSubtype);
        Map<String, String> requestParameters = stringParameters(request.get("requestParameters"), "RequestParameters");
        validateIntegrationSubtype(api.getProtocolType(), (String) request.get("integrationType"),
                integrationSubtype, payloadFormatVersion, requestParameters);
        Map<String, Map<String, String>> responseParameters = responseParameters(request.get("responseParameters"));

        Integration integration = new Integration();
        integration.setIntegrationId(shortId(8));
        integration.setDescription(stringMember(request, "description", "Description"));
        integration.setIntegrationType((String) request.get("integrationType"));
        integration.setIntegrationSubtype(integrationSubtype);
        integration.setCredentialsArn((String) request.get("credentialsArn"));
        integration.setIntegrationUri((String) request.get("integrationUri"));
        // AWS defaults an omitted ConnectionType to INTERNET; CloudFormation passes the key with a null value.
        String connectionType = (String) request.get("connectionType");
        integration.setConnectionType(connectionType != null ? connectionType : "INTERNET");
        if ("WEBSOCKET".equals(api.getProtocolType())) { // both members are WebSocket-only in AWS
            integration.setPassthroughBehavior(stringMember(request, "passthroughBehavior", "PassthroughBehavior"));
            integration.setContentHandlingStrategy(
                    stringMember(request, "contentHandlingStrategy", "ContentHandlingStrategy"));
        }
        integration.setPayloadFormatVersion(payloadFormatVersion);
        integration.setIntegrationMethod((String) request.get("integrationMethod"));
        integration.setTemplateSelectionExpression((String) request.get("templateSelectionExpression"));

        if (request.get("timeoutInMillis") != null) {
            integration.setTimeoutInMillis(((Number) request.get("timeoutInMillis")).intValue());
        }

        @SuppressWarnings("unchecked")
        Map<String, String> requestTemplates = (Map<String, String>) request.get("requestTemplates");
        integration.setRequestTemplates(requestTemplates);

        @SuppressWarnings("unchecked")
        Map<String, String> responseTemplates = (Map<String, String>) request.get("responseTemplates");
        integration.setResponseTemplates(responseTemplates);

        integration.setRequestParameters(requestParameters);
        integration.setResponseParameters(responseParameters);

        integration.setConnectionId((String) request.get("connectionId"));
        integration.setTlsConfig(integrationTlsConfig(request.get("tlsConfig")));

        integrationStore.put(integrationKey(region, apiId, integration.getIntegrationId()), integration);
        return integration;
    }

    public Integration getIntegration(String region, String apiId, String integrationId) {
        return integrationStore.get(integrationKey(region, apiId, integrationId))
                .orElseThrow(() -> new AwsException("NotFoundException", "Integration not found", 404));
    }

    public List<Integration> getIntegrations(String region, String apiId) {
        getApi(region, apiId);
        String prefix = region + "::" + apiId + "::";
        return integrationStore.scan(k -> k.startsWith(prefix));
    }

    public void deleteIntegration(String region, String apiId, String integrationId) {
        getIntegration(region, apiId, integrationId);
        integrationStore.delete(integrationKey(region, apiId, integrationId));
    }

    /** Restores an integration with its original ID for a higher-level transactional rollback. */
    public void restoreIntegration(String region, String apiId, Integration integration) {
        getApi(region, apiId);
        integrationStore.put(integrationKey(region, apiId, integration.getIntegrationId()),
                new Integration(integration));
    }

    /** Replaces template-owned credentials, including clearing a removed CloudFormation property. */
    public void replaceIntegrationCredentials(String region, String apiId, String integrationId,
                                              String credentialsArn) {
        Integration resource = new Integration(getIntegration(region, apiId, integrationId));
        resource.setCredentialsArn(credentialsArn);
        integrationStore.put(integrationKey(region, apiId, integrationId), resource);
    }

    /** Clears members a CloudFormation update removed; UpdateIntegration keeps a member it is not given. */
    public void clearIntegrationMembers(String region, String apiId, String integrationId,
                                        boolean description, boolean passthroughBehavior,
                                        boolean contentHandlingStrategy) {
        Integration resource = new Integration(getIntegration(region, apiId, integrationId));
        if (description) {
            resource.setDescription(null);
        }
        if (passthroughBehavior) {
            resource.setPassthroughBehavior(null);
        }
        if (contentHandlingStrategy) {
            resource.setContentHandlingStrategy(null);
        }
        integrationStore.put(integrationKey(region, apiId, integrationId), resource);
    }

    public Integration updateIntegration(String region, String apiId, String integrationId,
                                         Map<String, Object> request) {
        Integration integration = getIntegration(region, apiId, integrationId);
        Integration.TlsConfig tlsConfig = integrationTlsConfig(request.get("tlsConfig"));
        Map<String, String> requestParameters = mergedParameters(integration.getRequestParameters(),
                stringParameters(request.get("requestParameters"), "RequestParameters"));
        Map<String, Map<String, String>> responseParameters = mergedResponseParameters(
                integration.getResponseParameters(), responseParameters(request.get("responseParameters")));
        String payloadFormatVersion = (String) request.get("payloadFormatVersion");
        if (payloadFormatVersion == null) {
            payloadFormatVersion = request.get("integrationSubtype") != null
                    && integration.getIntegrationSubtype() == null
                    ? defaultPayloadFormatVersion((String) request.get("integrationSubtype"))
                    : integration.getPayloadFormatVersion();
        }
        validateIntegrationSubtype(getApi(region, apiId).getProtocolType(),
                updatedValue(request, "integrationType", integration.getIntegrationType()),
                updatedValue(request, "integrationSubtype", integration.getIntegrationSubtype()),
                payloadFormatVersion, requestParameters);

        // Description and the WebSocket members are checked before the stored object changes.
        String description = stringMember(request, "description", "Description");
        boolean websocket = "WEBSOCKET".equals(getApi(region, apiId).getProtocolType());
        String passthroughBehavior = websocket
                ? stringMember(request, "passthroughBehavior", "PassthroughBehavior") : null;
        String contentHandlingStrategy = websocket
                ? stringMember(request, "contentHandlingStrategy", "ContentHandlingStrategy") : null;
        if (description != null) {
            integration.setDescription(description);
        }
        if (request.get("credentialsArn") != null) {
            integration.setCredentialsArn((String) request.get("credentialsArn"));
        }
        if (request.containsKey("integrationType") && request.get("integrationType") != null) {
            integration.setIntegrationType((String) request.get("integrationType"));
        }
        if (passthroughBehavior != null) {
            integration.setPassthroughBehavior(passthroughBehavior);
        }
        if (contentHandlingStrategy != null) {
            integration.setContentHandlingStrategy(contentHandlingStrategy);
        }
        if (request.get("integrationSubtype") != null) {
            integration.setIntegrationSubtype((String) request.get("integrationSubtype"));
        }
        if (request.containsKey("integrationUri") && request.get("integrationUri") != null) {
            integration.setIntegrationUri((String) request.get("integrationUri"));
        }
        if (request.containsKey("connectionType") && request.get("connectionType") != null) {
            integration.setConnectionType((String) request.get("connectionType"));
        }
        integration.setPayloadFormatVersion(payloadFormatVersion);
        if (request.containsKey("integrationMethod") && request.get("integrationMethod") != null) {
            integration.setIntegrationMethod((String) request.get("integrationMethod"));
        }
        if (request.containsKey("templateSelectionExpression") && request.get("templateSelectionExpression") != null) {
            integration.setTemplateSelectionExpression((String) request.get("templateSelectionExpression"));
        }
        if (request.containsKey("timeoutInMillis") && request.get("timeoutInMillis") != null) {
            integration.setTimeoutInMillis(((Number) request.get("timeoutInMillis")).intValue());
        }
        if (request.containsKey("requestTemplates") && request.get("requestTemplates") != null) {
            @SuppressWarnings("unchecked")
            Map<String, String> requestTemplates = (Map<String, String>) request.get("requestTemplates");
            integration.setRequestTemplates(requestTemplates);
        }
        if (request.containsKey("responseTemplates") && request.get("responseTemplates") != null) {
            @SuppressWarnings("unchecked")
            Map<String, String> responseTemplates = (Map<String, String>) request.get("responseTemplates");
            integration.setResponseTemplates(responseTemplates);
        }
        integration.setRequestParameters(requestParameters);
        integration.setResponseParameters(responseParameters);
        if (request.containsKey("connectionId") && request.get("connectionId") != null) {
            integration.setConnectionId((String) request.get("connectionId"));
        }
        if (request.get("tlsConfig") != null) {
            integration.setTlsConfig(tlsConfig);
        }

        integrationStore.put(integrationKey(region, apiId, integrationId), integration);
        return integration;
    }

    private static String stringMember(Map<String, Object> request, String key, String label) {
        Object value = request.get(key);
        if (value != null && !(value instanceof String)) {
            throw new AwsException("BadRequestException", label + " must be a string.", 400);
        }
        return (String) value;
    }

    private static Integration.TlsConfig integrationTlsConfig(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> tlsConfig)) {
            throw new AwsException("BadRequestException", "TlsConfig must be an object.", 400);
        }
        Object serverName = tlsConfig.get("serverNameToVerify");
        if (serverName != null && !(serverName instanceof String)) {
            throw new AwsException("BadRequestException", "ServerNameToVerify must be a string.", 400);
        }
        return new Integration.TlsConfig((String) serverName);
    }

    @SuppressWarnings("unchecked")
    private static <T> T updatedValue(Map<String, Object> request, String key, T stored) {
        Object value = request.get(key);
        return value != null ? (T) value : stored;
    }

    /**
     * The payload format version an integration gets when the request leaves it out: 1.0 for an
     * integration with a subtype, which supports only 1.0, and 2.0 otherwise.
     */
    public static String defaultPayloadFormatVersion(String integrationSubtype) {
        return integrationSubtype != null ? "1.0" : "2.0";
    }

    /**
     * The stored RequestParameters with the update's entries merged in, as UpdateIntegration applies
     * them: an entry whose value is the empty string removes that key, and every other entry adds or
     * replaces it. An update without RequestParameters keeps the stored map, and a merge that removes
     * every key leaves none.
     */
    private static Map<String, String> mergedParameters(Map<String, String> stored, Map<String, String> update) {
        if (update == null) {
            return stored;
        }
        Map<String, String> merged = stored != null ? new LinkedHashMap<>(stored) : new LinkedHashMap<>();
        update.forEach((key, value) -> {
            if ("".equals(value)) {
                merged.remove(key);
            } else {
                merged.put(key, value);
            }
        });
        return merged.isEmpty() ? null : merged;
    }

    /**
     * The stored ResponseParameters with the update's status codes merged in: a status code whose
     * mappings are empty is removed, and any other replaces that status code's mappings. An update
     * without ResponseParameters keeps the stored map, and a merge that removes every status code
     * leaves none.
     */
    private static Map<String, Map<String, String>> mergedResponseParameters(
            Map<String, Map<String, String>> stored, Map<String, Map<String, String>> update) {
        if (update == null) {
            return stored;
        }
        Map<String, Map<String, String>> merged = stored != null ? new LinkedHashMap<>(stored) : new LinkedHashMap<>();
        update.forEach((statusCode, mappings) -> {
            if (mappings.isEmpty()) {
                merged.remove(statusCode);
            } else {
                merged.put(statusCode, mappings);
            }
        });
        return merged.isEmpty() ? null : merged;
    }

    /**
     * Parameters with every number or boolean value read as its text. An object or array value is a
     * {@code BadRequestException} naming {@code member}.
     */
    private static Map<String, String> stringParameters(Object parameters, String member) {
        if (!(parameters instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, String> strings = new LinkedHashMap<>();
        map.forEach((key, value) -> {
            if (value instanceof Map<?, ?> || value instanceof Collection<?>) {
                throw new AwsException("BadRequestException",
                        member + " value for " + key + " must be a string.", 400);
            }
            strings.put(String.valueOf(key), value == null ? null : String.valueOf(value));
        });
        return strings;
    }

    private static final Pattern RESPONSE_STATUS_CODE = Pattern.compile("[2-5][0-9]{2}");
    private static final String STATUS_CODE_OVERWRITE = "overwrite:statuscode";
    private static final Pattern RESPONSE_HEADER_KEY = Pattern.compile("(?:append|overwrite|remove):header\\.(.+)");

    /**
     * ResponseParameters as CreateIntegration and UpdateIntegration accept them: a map whose keys
     * are status codes from 200 to 599, and each of its mappings {@code overwrite:statuscode} or an
     * {@code append}, {@code overwrite} or {@code remove} of {@code header.<name>} with a valid
     * header name. A static {@code overwrite:statuscode} value must be a status code from 100 to
     * 599. Anything else is a {@code BadRequestException}.
     */
    static Map<String, Map<String, String>> responseParameters(Object responseParameters) {
        if (responseParameters == null) {
            return null;
        }
        if (!(responseParameters instanceof Map<?, ?> map)) {
            throw new AwsException("BadRequestException", "ResponseParameters must be a map.", 400);
        }
        Map<String, Map<String, String>> parsed = new LinkedHashMap<>();
        map.forEach((key, value) -> {
            String statusCode = String.valueOf(key);
            if (!RESPONSE_STATUS_CODE.matcher(statusCode).matches()) {
                throw new AwsException("BadRequestException",
                        "The selection key must be a valid HTTP status code within the range of 200-599.", 400);
            }
            if (!(value instanceof Map<?, ?>)) {
                throw new AwsException("BadRequestException",
                        "ResponseParameters value for " + statusCode + " must be a map.", 400);
            }
            Map<String, String> mappings = stringParameters(value, "ResponseParameters");
            mappings.forEach((mapping, source) -> {
                if (STATUS_CODE_OVERWRITE.equals(mapping)) {
                    if ((source == null || !source.startsWith("$")) && ResponseParameterMapper.statusCode(source) == null) {
                        throw new AwsException("BadRequestException",
                                "ResponseParameters overwrite:statuscode value for status code " + statusCode
                                        + " must be a status code from 100 to 599.", 400);
                    }
                    return;
                }
                Matcher header = RESPONSE_HEADER_KEY.matcher(mapping);
                if (!header.matches() || !PinnedHttpClient.isValidHeaderName(header.group(1))) {
                    throw new AwsException("BadRequestException",
                            "ResponseParameters key " + mapping + " for status code " + statusCode
                                    + " must be overwrite:statuscode or append, overwrite or remove of header.<name>.",
                            400);
                }
            });
            parsed.put(statusCode, mappings);
        });
        return parsed;
    }

    /**
     * Rejects an integration subtype the way CreateIntegration does: only on an HTTP API
     * {@code AWS_PROXY} integration with payload format 1.0, a subtype AWS defines, every required
     * parameter mapped to a non-empty value, every JSON parameter either a source expression or a
     * JSON object, every source expression one the gateway reads, and no parameter the subtype's
     * action does not take. OpenAPI import runs it over every integration before it changes anything.
     */
    static void validateIntegrationSubtype(String protocolType, String integrationType, String integrationSubtype,
                                           String payloadFormatVersion, Map<String, String> requestParameters) {
        if (integrationSubtype == null) {
            return;
        }
        if ("WEBSOCKET".equals(protocolType)) {
            throw new AwsException("BadRequestException",
                    "IntegrationSubtype is supported only for HTTP APIs.", 400);
        }
        if (!"AWS_PROXY".equals(integrationType)) {
            throw new AwsException("BadRequestException",
                    "IntegrationSubtype is supported only for AWS_PROXY integrations.", 400);
        }
        IntegrationSubtype subtype = IntegrationSubtype.fromName(integrationSubtype)
                .orElseThrow(() -> new AwsException("BadRequestException",
                        "Unsupported IntegrationSubtype: " + integrationSubtype, 400));
        if (!"1.0".equals(payloadFormatVersion)) {
            throw new AwsException("BadRequestException",
                    "PayloadFormatVersion must be 1.0 for an integration with an IntegrationSubtype.", 400);
        }
        Map<String, String> parameters = requestParameters != null ? requestParameters : Map.of();
        for (String required : subtype.requiredParameters()) {
            String value = parameters.get(required);
            if (value == null || value.isEmpty()) {
                throw new AwsException("BadRequestException",
                        "Missing required parameter " + required + " for IntegrationSubtype "
                                + subtype.subtypeName() + ".", 400);
            }
        }
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            if (!subtype.accepts(parameter.getKey())) {
                throw new AwsException("BadRequestException",
                        "Parameter " + parameter.getKey() + " is not supported for IntegrationSubtype "
                                + subtype.subtypeName() + ".", 400);
            }
            if (subtype.isJsonParameter(parameter.getKey())
                    && !AwsServiceIntegrationMapper.isValidJsonParameter(parameter.getValue())) {
                throw new AwsException("BadRequestException",
                        "Parameter " + parameter.getKey() + " must be a JSON object or a source expression.", 400);
            }
            String unsupported = AwsServiceIntegrationMapper.unsupportedExpression(parameter.getValue(),
                    subtype.isJsonParameter(parameter.getKey()));
            if (unsupported != null) {
                throw new AwsException("BadRequestException",
                        "Parameter " + parameter.getKey() + " has an unsupported source expression: "
                                + unsupported + ".", 400);
            }
        }
    }

    /**
     * Sets the integration subtype exactly as given, null included. UpdateIntegration keeps a field
     * the request leaves out, so it cannot remove a subtype that CloudFormation dropped.
     */
    public Integration replaceIntegrationSubtype(String region, String apiId, String integrationId,
                                                 String integrationSubtype) {
        Integration integration = getIntegration(region, apiId, integrationId);
        integration.setIntegrationSubtype(integrationSubtype);
        integrationStore.put(integrationKey(region, apiId, integrationId), integration);
        return integration;
    }

    /**
     * Sets the connection type and id exactly as given, null included. UpdateIntegration keeps a
     * field the request leaves out, so it cannot remove a connection that CloudFormation dropped.
     */
    public Integration replaceIntegrationConnection(String region, String apiId, String integrationId,
                                                    String connectionType, String connectionId) {
        Integration integration = getIntegration(region, apiId, integrationId);
        integration.setConnectionType(connectionType);
        integration.setConnectionId(connectionId);
        integrationStore.put(integrationKey(region, apiId, integrationId), integration);
        return integration;
    }

    /**
     * Sets the method, template selection expression, timeout and the three mapping tables exactly as
     * given, null included. A timeout of 0 is the unset value. UpdateIntegration keeps a field the
     * request leaves out, so it cannot remove one that CloudFormation dropped.
     */
    public Integration replaceIntegrationSettings(String region, String apiId, String integrationId,
                                                  String integrationMethod, String templateSelectionExpression,
                                                  int timeoutInMillis, Map<String, String> requestParameters,
                                                  Map<String, Map<String, String>> responseParameters,
                                                  Map<String, String> requestTemplates) {
        Integration integration = getIntegration(region, apiId, integrationId);
        integration.setIntegrationMethod(integrationMethod);
        integration.setTemplateSelectionExpression(templateSelectionExpression);
        integration.setTimeoutInMillis(timeoutInMillis);
        integration.setRequestParameters(requestParameters);
        integration.setResponseParameters(responseParameters);
        integration.setRequestTemplates(requestTemplates);
        integrationStore.put(integrationKey(region, apiId, integrationId), integration);
        return integration;
    }

    // ──────────────────────────── Stage CRUD ────────────────────────────

    /** Holds the service's monitor, so of two creates of one name at the same time the second finds the first's stage. */
    public synchronized Stage createStage(String region, String apiId, Map<String, Object> request) {
        getApi(region, apiId);
        String stageName = (String) request.getOrDefault("stageName", "$default");
        if (stageStore.get(stageKey(region, apiId, stageName)).isPresent()) {
            throw new AwsException("ConflictException", "Stage already exists", 409);
        }
        Stage stage = new Stage();
        stage.setStageName(stageName);
        stage.setDeploymentId((String) request.get("deploymentId"));
        stage.setAutoDeploy(Boolean.parseBoolean(String.valueOf(request.getOrDefault("autoDeploy", "false"))));
        stage.setCreatedDate(System.currentTimeMillis());
        stage.setLastUpdatedDate(System.currentTimeMillis());

        @SuppressWarnings("unchecked")
        Map<String, String> stageVariables = (Map<String, String>) request.get("stageVariables");
        stage.setStageVariables(stageVariables);

        @SuppressWarnings("unchecked")
        Map<String, String> tags = (Map<String, String>) request.get("tags");
        if (tags != null) {
            stage.setTags(ReservedTags.stripApiGatewayReservedTags(tags));
        }

        stage.setDescription((String) request.get("description"));
        stage.setAccessLogSettings(toAccessLogSettings(request.get("accessLogSettings")));
        stage.setDefaultRouteSettings(toRouteSettings(request.get("defaultRouteSettings")));
        stage.setRouteSettings(toRouteSettingsMap(request.get("routeSettings")));

        stageStore.put(stageKey(region, apiId, stage.getStageName()), stage);
        LOG.infov("Created stage: {0} for API {1}", stage.getStageName(), apiId);
        return stage;
    }

    public Stage getStage(String region, String apiId, String stageName) {
        return stageStore.get(stageKey(region, apiId, stageName))
                .orElseThrow(() -> new AwsException("NotFoundException", "Invalid stage identifier specified", 404));
    }

    public Map<String, String> getStageVariables(String region, String apiId, String stageName) {
        return stageStore.get(stageKey(region, apiId, stageName))
                .map(Stage::getStageVariables)
                .orElse(Map.of());
    }

    public List<Stage> getStages(String region, String apiId) {
        getApi(region, apiId);
        String prefix = region + "::" + apiId + "::";
        return stageStore.scan(k -> k.startsWith(prefix));
    }

    public void deleteStage(String region, String apiId, String stageName) {
        getStage(region, apiId, stageName);
        stageStore.delete(stageKey(region, apiId, stageName));
        authorizerResults.flush(stageScope(region, apiId, stageName));
    }

    /** Turns access logging off for a stage; one that has none stays as it is. */
    public void deleteAccessLogSettings(String region, String apiId, String stageName) {
        requireApi(region, apiId);
        Stage stage = getStage(region, apiId, stageName);
        stage.setAccessLogSettings(null);
        stageStore.put(stageKey(region, apiId, stageName), stage);
    }

    /** Removes a stage's own settings for one route, which then takes the stage's defaults. */
    public void deleteRouteSettings(String region, String apiId, String stageName, String routeKey) {
        requireApi(region, apiId);
        Stage stage = getStage(region, apiId, stageName);
        stage.setRouteSettings(without(stage.getRouteSettings(), routeKey,
                "The settings for the Route with key '" + routeKey + "' does not exist"));
        stageStore.put(stageKey(region, apiId, stageName), stage);
    }

    /** Drops what the Lambda authorizers of a stage returned, so the next request of each caller asks again. */
    public void resetAuthorizersCache(String region, String apiId, String stageName) {
        requireApi(region, apiId);
        getStage(region, apiId, stageName);
        authorizerResults.flush(stageScope(region, apiId, stageName));
    }

    /** The Lambda authorizer results of the HTTP APIs' stages. */
    public AuthorizerResultCache<HttpApiAuthorizerKey, JsonNode> authorizerResults() {
        return authorizerResults;
    }

    private StageScope stageScope(String region, String apiId, String stageName) {
        return new StageScope(regionResolver.getAccountId(), region, apiId, stageName);
    }

    /** The error of the operations that name the account with the API they do not find. */
    private void requireApi(String region, String apiId) {
        if (!hasApi(region, apiId)) {
            throw new AwsException("NotFoundException", "Invalid API identifier specified "
                    + regionResolver.getAccountId() + ":" + apiId, 404);
        }
    }

    public Stage updateStage(String region, String apiId, String stageName,
                             Map<String, Object> request) {
        Stage stage = getStage(region, apiId, stageName);

        if (request.containsKey("deploymentId") && request.get("deploymentId") != null) {
            stage.setDeploymentId((String) request.get("deploymentId"));
        }
        if (request.containsKey("autoDeploy") && request.get("autoDeploy") != null) {
            stage.setAutoDeploy(Boolean.parseBoolean(String.valueOf(request.get("autoDeploy"))));
        }
        if (request.containsKey("stageVariables") && request.get("stageVariables") != null) {
            @SuppressWarnings("unchecked")
            Map<String, String> stageVariables = (Map<String, String>) request.get("stageVariables");
            stage.setStageVariables(stageVariables);
        }
        if (request.containsKey("description") && request.get("description") != null) {
            stage.setDescription((String) request.get("description"));
        }
        if (request.containsKey("accessLogSettings") && request.get("accessLogSettings") != null) {
            stage.setAccessLogSettings(toAccessLogSettings(request.get("accessLogSettings")));
        }
        if (request.containsKey("defaultRouteSettings") && request.get("defaultRouteSettings") != null) {
            stage.setDefaultRouteSettings(toRouteSettings(request.get("defaultRouteSettings")));
        }
        if (request.containsKey("routeSettings") && request.get("routeSettings") != null) {
            stage.setRouteSettings(toRouteSettingsMap(request.get("routeSettings")));
        }

        stage.setLastUpdatedDate(System.currentTimeMillis());
        stageStore.put(stageKey(region, apiId, stageName), stage);
        return stage;
    }

    // ──────────────────────────── Deployment CRUD ────────────────────────────

    public Deployment createDeployment(String region, String apiId, Map<String, Object> request) {
        getApi(region, apiId);

        // Validate stage exists before creating deployment to avoid orphans
        String stageName = (String) request.get("stageName");
        Stage stage = null;
        if (stageName != null && !stageName.isBlank()) {
            stage = stageStore.get(stageKey(region, apiId, stageName))
                    .orElseThrow(() -> new AwsException("NotFoundException",
                            "Stage " + stageName + " not found", 404));
        }

        Deployment deployment = new Deployment();
        deployment.setDeploymentId(shortId(8));
        deployment.setDeploymentStatus("DEPLOYED");
        deployment.setDescription((String) request.get("description"));
        deployment.setCreatedDate(System.currentTimeMillis());

        deploymentStore.put(deploymentKey(region, apiId, deployment.getDeploymentId()), deployment);

        if (stage != null) {
            stage.setDeploymentId(deployment.getDeploymentId());
            stage.setLastUpdatedDate(System.currentTimeMillis());
            stageStore.put(stageKey(region, apiId, stageName), stage);
        }

        return deployment;
    }

    public Deployment getDeployment(String region, String apiId, String deploymentId) {
        return deploymentStore.get(deploymentKey(region, apiId, deploymentId))
                .orElseThrow(() -> new AwsException("NotFoundException", "Deployment not found", 404));
    }

    public List<Deployment> getDeployments(String region, String apiId) {
        getApi(region, apiId);
        String prefix = region + "::" + apiId + "::";
        return deploymentStore.scan(k -> k.startsWith(prefix));
    }

    public void deleteDeployment(String region, String apiId, String deploymentId) {
        getDeployment(region, apiId, deploymentId);
        deploymentStore.delete(deploymentKey(region, apiId, deploymentId));
    }

    public Deployment updateDeployment(String region, String apiId, String deploymentId,
                                       Map<String, Object> request) {
        Deployment deployment = getDeployment(region, apiId, deploymentId);

        if (request.containsKey("description") && request.get("description") != null) {
            deployment.setDescription((String) request.get("description"));
        }

        deploymentStore.put(deploymentKey(region, apiId, deploymentId), deployment);
        return deployment;
    }

    // ──────────────────────────── Route Response CRUD ────────────────────────────

    public RouteResponse createRouteResponse(String region, String apiId, String routeId, Map<String, Object> request) {
        getApi(region, apiId);
        getRoute(region, apiId, routeId);

        RouteResponse rr = new RouteResponse();
        rr.setRouteResponseId(shortId(8));
        rr.setRouteId(routeId);
        rr.setRouteResponseKey((String) request.get("routeResponseKey"));
        rr.setModelSelectionExpression((String) request.get("modelSelectionExpression"));

        @SuppressWarnings("unchecked")
        Map<String, String> responseModels = (Map<String, String>) request.get("responseModels");
        rr.setResponseModels(responseModels);

        @SuppressWarnings("unchecked")
        Map<String, String> responseParameters = (Map<String, String>) request.get("responseParameters");
        rr.setResponseParameters(responseParameters);

        routeResponseStore.put(routeResponseKey(region, apiId, routeId, rr.getRouteResponseId()), rr);
        return rr;
    }

    public RouteResponse getRouteResponse(String region, String apiId, String routeId, String routeResponseId) {
        return routeResponseStore.get(routeResponseKey(region, apiId, routeId, routeResponseId))
                .orElseThrow(() -> new AwsException("NotFoundException", "Route response not found", 404));
    }

    public List<RouteResponse> getRouteResponses(String region, String apiId, String routeId) {
        getApi(region, apiId);
        String prefix = region + "::" + apiId + "::" + routeId + "::";
        return routeResponseStore.scan(k -> k.startsWith(prefix));
    }

    public RouteResponse updateRouteResponse(String region, String apiId, String routeId, String routeResponseId, Map<String, Object> request) {
        RouteResponse rr = getRouteResponse(region, apiId, routeId, routeResponseId);

        if (request.containsKey("routeResponseKey") && request.get("routeResponseKey") != null) {
            rr.setRouteResponseKey((String) request.get("routeResponseKey"));
        }
        if (request.containsKey("modelSelectionExpression") && request.get("modelSelectionExpression") != null) {
            rr.setModelSelectionExpression((String) request.get("modelSelectionExpression"));
        }
        if (request.containsKey("responseModels") && request.get("responseModels") != null) {
            @SuppressWarnings("unchecked")
            Map<String, String> responseModels = (Map<String, String>) request.get("responseModels");
            rr.setResponseModels(responseModels);
        }
        if (request.containsKey("responseParameters") && request.get("responseParameters") != null) {
            @SuppressWarnings("unchecked")
            Map<String, String> responseParameters = (Map<String, String>) request.get("responseParameters");
            rr.setResponseParameters(responseParameters);
        }

        routeResponseStore.put(routeResponseKey(region, apiId, routeId, routeResponseId), rr);
        return rr;
    }

    public void deleteRouteResponse(String region, String apiId, String routeId, String routeResponseId) {
        getRouteResponse(region, apiId, routeId, routeResponseId);
        routeResponseStore.delete(routeResponseKey(region, apiId, routeId, routeResponseId));
    }

    // ──────────────────────────── Integration Response CRUD ────────────────────────────

    public IntegrationResponse createIntegrationResponse(String region, String apiId, String integrationId, Map<String, Object> request) {
        getApi(region, apiId);
        getIntegration(region, apiId, integrationId);

        IntegrationResponse ir = new IntegrationResponse();
        ir.setIntegrationResponseId(shortId(8));
        ir.setIntegrationId(integrationId);
        ir.setIntegrationResponseKey((String) request.get("integrationResponseKey"));
        ir.setContentHandlingStrategy((String) request.get("contentHandlingStrategy"));
        ir.setTemplateSelectionExpression((String) request.get("templateSelectionExpression"));

        @SuppressWarnings("unchecked")
        Map<String, String> responseTemplates = (Map<String, String>) request.get("responseTemplates");
        ir.setResponseTemplates(responseTemplates);

        @SuppressWarnings("unchecked")
        Map<String, String> responseParameters = (Map<String, String>) request.get("responseParameters");
        ir.setResponseParameters(responseParameters);

        integrationResponseStore.put(integrationResponseKey(region, apiId, integrationId, ir.getIntegrationResponseId()), ir);
        return ir;
    }

    public IntegrationResponse getIntegrationResponse(String region, String apiId, String integrationId, String integrationResponseId) {
        return integrationResponseStore.get(integrationResponseKey(region, apiId, integrationId, integrationResponseId))
                .orElseThrow(() -> new AwsException("NotFoundException", "Integration response not found", 404));
    }

    public List<IntegrationResponse> getIntegrationResponses(String region, String apiId, String integrationId) {
        getApi(region, apiId);
        String prefix = region + "::" + apiId + "::" + integrationId + "::";
        return integrationResponseStore.scan(k -> k.startsWith(prefix));
    }

    public IntegrationResponse updateIntegrationResponse(String region, String apiId, String integrationId, String integrationResponseId, Map<String, Object> request) {
        IntegrationResponse ir = getIntegrationResponse(region, apiId, integrationId, integrationResponseId);

        if (request.containsKey("integrationResponseKey") && request.get("integrationResponseKey") != null) {
            ir.setIntegrationResponseKey((String) request.get("integrationResponseKey"));
        }
        if (request.containsKey("contentHandlingStrategy") && request.get("contentHandlingStrategy") != null) {
            ir.setContentHandlingStrategy((String) request.get("contentHandlingStrategy"));
        }
        if (request.containsKey("templateSelectionExpression") && request.get("templateSelectionExpression") != null) {
            ir.setTemplateSelectionExpression((String) request.get("templateSelectionExpression"));
        }
        if (request.containsKey("responseTemplates") && request.get("responseTemplates") != null) {
            @SuppressWarnings("unchecked")
            Map<String, String> responseTemplates = (Map<String, String>) request.get("responseTemplates");
            ir.setResponseTemplates(responseTemplates);
        }
        if (request.containsKey("responseParameters") && request.get("responseParameters") != null) {
            @SuppressWarnings("unchecked")
            Map<String, String> responseParameters = (Map<String, String>) request.get("responseParameters");
            ir.setResponseParameters(responseParameters);
        }

        integrationResponseStore.put(integrationResponseKey(region, apiId, integrationId, integrationResponseId), ir);
        return ir;
    }

    public void deleteIntegrationResponse(String region, String apiId, String integrationId, String integrationResponseId) {
        getIntegrationResponse(region, apiId, integrationId, integrationResponseId);
        integrationResponseStore.delete(integrationResponseKey(region, apiId, integrationId, integrationResponseId));
    }

    // ──────────────────────────── Model CRUD ────────────────────────────

    public Model createModel(String region, String apiId, Map<String, Object> request) {
        Api api = getApi(region, apiId);
        if (!"WEBSOCKET".equals(api.getProtocolType())) {
            throw new AwsException("BadRequestException",
                    "Currently, Models are not permitted for APIs with a protocol type of HTTP", 400);
        }
        Model model = new Model();
        model.setModelId(shortId(10));
        model.setName((String) request.get("name"));
        model.setSchema((String) request.get("schema"));
        model.setDescription((String) request.get("description"));
        model.setContentType((String) request.get("contentType"));
        modelStore.put(modelKey(region, apiId, model.getModelId()), model);
        return model;
    }

    public Model getModel(String region, String apiId, String modelId) {
        return modelStore.get(modelKey(region, apiId, modelId))
                .orElseThrow(() -> new AwsException("NotFoundException", "Model not found", 404));
    }

    public String getModelTemplate(String region, String apiId, String modelId) {
        getApi(region, apiId);
        Model model = modelStore.get(modelKey(region, apiId, modelId))
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "Invalid model identifier specified: " + modelId, 404));
        return ModelTemplateGenerator.generate(model.getSchema(), model.getContentType());
    }

    public List<Model> getModels(String region, String apiId) {
        getApi(region, apiId);
        String prefix = region + "::" + apiId + "::";
        return modelStore.scan(k -> k.startsWith(prefix));
    }

    public Model updateModel(String region, String apiId, String modelId, Map<String, Object> request) {
        Model model = getModel(region, apiId, modelId);

        if (request.containsKey("name") && request.get("name") != null) {
            model.setName((String) request.get("name"));
        }
        if (request.containsKey("schema") && request.get("schema") != null) {
            model.setSchema((String) request.get("schema"));
        }
        if (request.containsKey("description") && request.get("description") != null) {
            model.setDescription((String) request.get("description"));
        }
        if (request.containsKey("contentType") && request.get("contentType") != null) {
            model.setContentType((String) request.get("contentType"));
        }

        modelStore.put(modelKey(region, apiId, modelId), model);
        return model;
    }

    public void deleteModel(String region, String apiId, String modelId) {
        getModel(region, apiId, modelId);
        modelStore.delete(modelKey(region, apiId, modelId));
    }

    // ──────────────────────────── VPC Link CRUD ────────────────────────────

    public VpcLink createVpcLink(String region, Map<String, Object> request) {
        VpcLink link = new VpcLink();
        link.setVpcLinkId(shortId(10));
        link.setName((String) request.get("name"));

        @SuppressWarnings("unchecked")
        List<String> subnetIds = (List<String>) request.get("subnetIds");
        link.setSubnetIds(subnetIds);

        @SuppressWarnings("unchecked")
        List<String> securityGroupIds = (List<String>) request.get("securityGroupIds");
        link.setSecurityGroupIds(securityGroupIds);

        // Floci has no real VPC — provision the link as AVAILABLE immediately.
        link.setVpcLinkStatus("AVAILABLE");
        link.setCreatedDate(System.currentTimeMillis());

        @SuppressWarnings("unchecked")
        Map<String, String> tags = (Map<String, String>) request.get("tags");
        if (tags != null) {
            link.setTags(tags);
        }

        vpcLinkStore.put(vpcLinkKey(region, link.getVpcLinkId()), link);
        LOG.infov("Created VPC Link: {0} ({1}) in {2}", link.getName(), link.getVpcLinkId(), region);
        return link;
    }

    public VpcLink getVpcLink(String region, String vpcLinkId) {
        return vpcLinkStore.get(vpcLinkKey(region, vpcLinkId))
                .orElseThrow(() -> new AwsException("NotFoundException", "VpcLink not found", 404));
    }

    public boolean hasVpcLink(String region, String vpcLinkId) {
        return vpcLinkStore.get(vpcLinkKey(region, vpcLinkId)).isPresent();
    }

    public List<VpcLink> getVpcLinks(String region) {
        String prefix = region + "::";
        return vpcLinkStore.scan(k -> k.startsWith(prefix));
    }

    /** UpdateVpcLink: only the name can change, as in the API model. */
    public VpcLink updateVpcLink(String region, String vpcLinkId, Map<String, Object> request) {
        VpcLink link = getVpcLink(region, vpcLinkId);
        if (request.get("name") instanceof String name) {
            link.setName(name);
        }
        vpcLinkStore.put(vpcLinkKey(region, vpcLinkId), link);
        return link;
    }

    public void deleteVpcLink(String region, String vpcLinkId) {
        getVpcLink(region, vpcLinkId);
        vpcLinkStore.delete(vpcLinkKey(region, vpcLinkId));
    }

    // ──────────────────────────── Standalone Tagging ────────────────────────────

    /** A taggable v2 resource: an API, a stage within one, or a VPC link. */
    private record TaggedResource(String region, String apiId, String stageName, String vpcLinkId) {
        boolean isStage() {
            return stageName != null;
        }

        boolean isVpcLink() {
            return vpcLinkId != null;
        }
    }

    /**
     * Parses an API Gateway v2 resource ARN.
     *
     * <p>Accepted forms: {@code arn:aws:apigateway:{region}::/apis/{apiId}},
     * {@code arn:aws:apigateway:{region}::/apis/{apiId}/stages/{stageName}} and
     * {@code arn:aws:apigateway:{region}::/vpclinks/{vpcLinkId}}. Matching on the
     * trailing segment alone would read a stage ARN's stage name as the API id, which surfaces as
     * a misleading "Invalid API id specified" on TagResource.
     */
    private TaggedResource parseArn(String resourceArn) {
        if (resourceArn == null || resourceArn.isBlank()) {
            throw new AwsException("BadRequestException", "ResourceArn must not be blank", 400);
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("BadRequestException",
                    "Invalid ResourceArn format: " + resourceArn, 400);
        }
        String region = arn.region();
        // e.g. "/apis/abc1234567" or "/apis/abc1234567/stages/$default"
        String[] segments = arn.resource().replaceFirst("^/", "").split("/");
        if (segments.length >= 4 && "apis".equals(segments[0]) && "stages".equals(segments[2])
                && !segments[1].isEmpty() && !segments[3].isEmpty()) {
            return new TaggedResource(region, segments[1], segments[3], null);
        }
        if (segments.length >= 2 && "apis".equals(segments[0]) && !segments[1].isEmpty()) {
            return new TaggedResource(region, segments[1], null, null);
        }
        if (segments.length == 2 && "vpclinks".equals(segments[0]) && !segments[1].isEmpty()) {
            return new TaggedResource(region, null, null, segments[1]);
        }
        throw new AwsException("BadRequestException",
                "Cannot extract apiId from ResourceArn: " + resourceArn, 400);
    }

    /**
     * Both tag writes hold the service's monitor and replace the resource's tag map instead of changing it in place,
     * so {@link #storedTags} and a {@code GetTags} in flight copy a map no writer changes.
     */
    public synchronized void tagResource(String resourceArn, Map<String, String> tags) {
        TaggedResource target = parseArn(resourceArn);
        if (target.isVpcLink()) {
            ReservedTags.rejectApiGatewayReservedTagsOnUpdate(tags);
            VpcLink link = getVpcLink(target.region(), target.vpcLinkId());
            link.setTags(withTags(link.getTags(), tags));
            vpcLinkStore.put(vpcLinkKey(target.region(), target.vpcLinkId()), link);
            return;
        }
        if (target.isStage()) {
            ReservedTags.rejectApiGatewayReservedTagsOnUpdate(tags);
            Stage stage = getStage(target.region(), target.apiId(), target.stageName());
            stage.setTags(withTags(stage.getTags(), tags));
            stageStore.put(stageKey(target.region(), target.apiId(), target.stageName()), stage);
            return;
        }
        Api api = getApi(target.region(), target.apiId());
        ReservedTags.rejectApiGatewayReservedTagsOnUpdate(tags, target.apiId());
        api.setTags(withTags(api.getTags(), tags == null ? null : ReservedTags.stripApiGatewayReservedTags(tags)));
        apiStore.put(apiKey(target.region(), target.apiId()), api);
    }

    public synchronized void untagResource(String resourceArn, List<String> tagKeys) {
        TaggedResource target = parseArn(resourceArn);
        if (target.isVpcLink()) {
            VpcLink link = getVpcLink(target.region(), target.vpcLinkId());
            link.setTags(withoutTags(link.getTags(), tagKeys));
            vpcLinkStore.put(vpcLinkKey(target.region(), target.vpcLinkId()), link);
            return;
        }
        if (target.isStage()) {
            Stage stage = getStage(target.region(), target.apiId(), target.stageName());
            stage.setTags(withoutTags(stage.getTags(), tagKeys));
            stageStore.put(stageKey(target.region(), target.apiId(), target.stageName()), stage);
            return;
        }
        Api api = getApi(target.region(), target.apiId());
        api.setTags(withoutTags(api.getTags(), tagKeys));
        apiStore.put(apiKey(target.region(), target.apiId()), api);
    }

    /** A new map of the tags held with those given added; the held map itself when none are given. */
    private static Map<String, String> withTags(Map<String, String> held, Map<String, String> added) {
        if (added == null || added.isEmpty()) {
            return held;
        }
        Map<String, String> merged = held == null ? new HashMap<>() : new HashMap<>(held);
        merged.putAll(added);
        return merged;
    }

    /** A new map of the tags held without the keys given; the held map itself when it or the keys are none. */
    private static Map<String, String> withoutTags(Map<String, String> held, List<String> removed) {
        if (held == null || removed == null) {
            return held;
        }
        Map<String, String> remaining = new HashMap<>(held);
        removed.forEach(remaining::remove);
        return remaining;
    }

    /**
     * The tags API Gateway holds on the caller's HTTP or WebSocket API, its stage, or VPC link the ARN names, in the
     * ARN's Region, the ones {@code GetTags} reads; none for an ARN of another account, of no such resource, or naming
     * nothing this service holds. The kind is the first segment of the ARN's resource path, as its format names it.
     * Read in place from each store, no legacy entry moved, under the monitor the tag writes hold.
     */
    public synchronized Map<String, String> storedTags(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException expected) {
            // Not an ARN: it names no API Gateway resource.
            return Map.of();
        }
        String account = regionResolver.getAccountId();
        String region = parsed.region();
        String[] path = parsed.resource().split("/", -1);
        if (!"apigateway".equals(parsed.service()) || region.isBlank() || path.length < 3 || !path[0].isEmpty()
                || path[2].isEmpty() || !(parsed.accountId().isEmpty() || parsed.accountId().equals(account))) {
            return Map.of();
        }
        String id = path[2];
        Optional<Map<String, String>> tags = switch (path[1]) {
            case "apis" -> AccountAwareStorageBackend.readInAccount(apiStore, account, apiKey(region, id))
                    .flatMap(api -> path.length == 3 ? Optional.ofNullable(api.getTags())
                            : path.length == 5 && "stages".equals(path[3]) && !path[4].isEmpty()
                            ? AccountAwareStorageBackend.readInAccount(stageStore, account,
                                    stageKey(region, id, path[4])).map(Stage::getTags)
                            : Optional.empty());
            case "vpclinks" -> path.length == 3
                    ? AccountAwareStorageBackend.readInAccount(vpcLinkStore, account, vpcLinkKey(region, id))
                            .map(VpcLink::getTags)
                    : Optional.empty();
            default -> Optional.empty();
        };
        return tags.filter(Objects::nonNull).<Map<String, String>>map(LinkedHashMap::new).orElse(Map.of());
    }

    public Map<String, String> getTags(String resourceArn) {
        TaggedResource target = parseArn(resourceArn);
        Map<String, String> tags;
        if (target.isVpcLink()) {
            tags = getVpcLink(target.region(), target.vpcLinkId()).getTags();
        } else if (target.isStage()) {
            tags = getStage(target.region(), target.apiId(), target.stageName()).getTags();
        } else {
            tags = getApi(target.region(), target.apiId()).getTags();
        }
        return (tags != null) ? new HashMap<>(tags) : Collections.emptyMap();
    }

    // ──────────────────────────── Key helpers ────────────────────────────

    private String apiKey(String region, String apiId) {
        return region + "::" + apiId;
    }

    private String routeKey(String region, String apiId, String routeId) {
        return region + "::" + apiId + "::" + routeId;
    }

    private String integrationKey(String region, String apiId, String integrationId) {
        return region + "::" + apiId + "::" + integrationId;
    }

    private String authorizerKey(String region, String apiId, String authorizerId) {
        return region + "::" + apiId + "::" + authorizerId;
    }

    private String stageKey(String region, String apiId, String stageName) {
        return region + "::" + apiId + "::" + stageName;
    }

    private String deploymentKey(String region, String apiId, String deploymentId) {
        return region + "::" + apiId + "::" + deploymentId;
    }

    private String routeResponseKey(String region, String apiId, String routeId, String routeResponseId) {
        return region + "::" + apiId + "::" + routeId + "::" + routeResponseId;
    }

    private String integrationResponseKey(String region, String apiId, String integrationId, String integrationResponseId) {
        return region + "::" + apiId + "::" + integrationId + "::" + integrationResponseId;
    }

    private String modelKey(String region, String apiId, String modelId) {
        return region + "::" + apiId + "::" + modelId;
    }

    private String vpcLinkKey(String region, String vpcLinkId) {
        return region + "::" + vpcLinkId;
    }

    private static String shortId(int length) {
        return UUID.randomUUID().toString().replace("-", "").substring(0, length);
    }
}
