package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.model.UserPoolDomain;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Provisions the Cognito user pool types.
 *
 * <p>{@code AWS::Cognito::UserPool}: the physical id is the pool id, the whole resolved property
 * set is handed to the service as the API request, and the pool name falls back to a generated one.
 * {@code Fn::GetAtt ProviderName} has AWS's shape, {@code cognito-idp.<region>.amazonaws.com/<id>},
 * while {@code ProviderURL} is the issuer of the tokens Floci mints, {@code <base-url>/<id>}.
 * {@code AWS::Cognito::UserPoolClient}: the physical id is the client id and {@code ClientSecret}
 * is only an attribute when the client has one, as on AWS. A pool is updated in place. A client is
 * updated in place unless {@code UserPoolId} or {@code GenerateSecret}, its create-only properties,
 * changed, in which case a new client is created and the {@link ReplacementCleanup} record deletes
 * the displaced one once the update commits or restores it on rollback, as CloudFormation does.
 * Before an in-place update of either, the settings it can change are snapshotted, so a stack update
 * that fails later puts them back.
 *
 * <p>{@code AWS::Cognito::UserPoolDomain}: the physical id is the domain name, as in AWS, and
 * {@code Fn::GetAtt CloudFrontDistribution} is the CloudFront name a custom domain's DNS alias
 * points at. A prefix domain has no distribution of its own in Floci, so for one the attribute is
 * empty rather than the literal {@code LogicalId.CloudFrontDistribution} an unset attribute yields.
 * {@code Routing} (regional failover) is accepted and ignored; nothing in the emulator fails over.
 */
@ApplicationScoped
public class CognitoCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(CognitoCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String NOT_FOUND = "ResourceNotFoundException";

    private static final String USER_POOL = "AWS::Cognito::UserPool";
    private static final String USER_POOL_CLIENT = "AWS::Cognito::UserPoolClient";
    private static final String USER_POOL_DOMAIN = "AWS::Cognito::UserPoolDomain";

    /**
     * Serialises the existence check and the create of a client whose id is derived from its name.
     * The service's store write is unconditional and the engine runs stack operations on a thread
     * pool, so two stacks could otherwise both find the id free and the later create would
     * overwrite the earlier stack's client. Static so every instance, the CDI bean and the test
     * fixture's, shares it.
     */
    private static final Object DETERMINISTIC_CLIENT_ID_LOCK = new Object();

    private final CognitoService cognitoService;

    public CognitoCfnProvisioner(CognitoService cognitoService) {
        this.cognitoService = cognitoService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(USER_POOL, USER_POOL_CLIENT, USER_POOL_DOMAIN);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case USER_POOL -> {
                // A snapshot describes the update in flight; one an earlier update left behind is stale.
                r.getAttributes().remove(CfnRollback.COGNITO_UPDATE_SNAPSHOT_ATTR);
                Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
                provisionUserPool(r, props, ctx);
                ReplacementCleanup.record(r, ctx, attributesBefore);
            }
            case USER_POOL_CLIENT -> {
                r.getAttributes().remove(CfnRollback.COGNITO_UPDATE_SNAPSHOT_ATTR);
                Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
                provisionUserPoolClient(r, props, ctx);
                ReplacementCleanup.record(r, ctx, attributesBefore);
            }
            // The domain replaces and removes its predecessor within the provision itself, since the
            // domain name is unique across pools, so it keeps no cleanup record.
            case USER_POOL_DOMAIN -> provisionUserPoolDomain(r, props, ctx);
            default -> throw new IllegalStateException("CognitoCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    /**
     * A user pool domain deletes from the pool recorded at create time, since DeleteUserPoolDomain
     * needs both; without that record it looks the pool up. The other types delete by id.
     */
    @Override
    public void delete(StackResource resource, String region) {
        if (!USER_POOL_DOMAIN.equals(resource.getResourceType())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
            return;
        }
        String userPoolId = resource.getAttributes() == null ? null : resource.getAttributes().get("UserPoolId");
        if (userPoolId == null || userPoolId.isBlank()) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
            return;
        }
        deleteDomain(resource.getPhysicalId(), userPoolId);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        switch (resourceType) {
            // Only the service's own not-found code is tolerated. A pool that still has a domain is
            // refused with InvalidParameterException, and that must fail the stack delete as it does
            // on AWS; in a stack the domain resource depends on the pool, so it is deleted first.
            case USER_POOL -> CfnDeletes.safeDelete("user pool", physicalId,
                    () -> cognitoService.deleteUserPool(physicalId), NOT_FOUND);
            case USER_POOL_CLIENT -> CfnDeletes.safeDelete("user pool client", physicalId,
                    () -> cognitoService.deleteUserPoolClient(physicalId), NOT_FOUND);
            // Only the domain itself can say which pool owns it here; one already gone needs nothing.
            case USER_POOL_DOMAIN -> {
                UserPoolDomain existing = findExisting(physicalId);
                if (existing != null) {
                    deleteDomain(physicalId, existing.getUserPoolId());
                }
            }
            default -> { }
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    /**
     * The engine calls this for every resource once a stack update commits, but {@link #clearUpdate}
     * only after a replacement's cleanup, so an in-place update's snapshot is dropped here: the update
     * committed and nothing will roll it back.
     */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.COGNITO_UPDATE_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.COGNITO_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * A replacement is undone through the cleanup record, and an in-place update of a pool or a
     * client from the snapshot taken before it. With neither, a pool or client provision failed
     * before it changed anything, since its update call is preceded by the snapshot, so there is
     * nothing to undo. A domain keeps no snapshot: its in-place update is still reported as not
     * rolled back.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        if (USER_POOL_DOMAIN.equals(resource.getResourceType())) {
            return false;
        }
        // The snapshot is spent only once the restore succeeded: a restore that throws leaves it in
        // place for the next attempt instead of reporting a rollback that never happened.
        String raw = resource.getAttributes().get(CfnRollback.COGNITO_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return true;
        }
        try {
            if (USER_POOL.equals(resource.getResourceType())) {
                cognitoService.restoreUserPoolSettings(MAPPER.readValue(raw, UserPool.class));
            } else {
                cognitoService.restoreUserPoolClientSettings(MAPPER.readValue(raw, UserPoolClient.class));
            }
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the Cognito update snapshot for "
                    + resource.getLogicalId(), e);
        }
        resource.getAttributes().remove(CfnRollback.COGNITO_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private static void snapshot(StackResource r, Object settings) {
        try {
            r.getAttributes().put(CfnRollback.COGNITO_UPDATE_SNAPSHOT_ATTR, MAPPER.writeValueAsString(settings));
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not snapshot " + r.getLogicalId() + " before its update", e);
        }
    }

    private void provisionUserPool(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, Object> req = new HashMap<>();
        if (props != null) {
            req.putAll(jsonObjectToMap(ctx.engine().resolveNode(props)));
        }
        // UserPoolName is updatable in place. A pool the template does not name keeps the name its
        // first execution generated: sending a fresh generated name on every update would rename it.
        String poolName = ctx.resolveOptional(props, "UserPoolName");
        if (poolName != null && !poolName.isBlank()) {
            req.put("PoolName", poolName);
        } else if (!ctx.isUpdate()) {
            req.put("PoolName", ctx.generatePhysicalName(r.getLogicalId(), 128, false));
        }

        Map<String, String> tags = resolveUserPoolTags(props, ctx);
        if (tags != null) {
            req.put("UserPoolTags", tags);
        }

        boolean enabledMfasManaged = declaresEnabledMfas(props, ctx) || ctx.previouslyDeclared("EnabledMfas");
        UserPool pool;
        if (ctx.isUpdate()) {
            req.put("UserPoolId", ctx.priorPhysicalId());
            snapshot(r, cognitoService.userPoolSettings(ctx.priorPhysicalId()));
            if (enabledMfasManaged) {
                // The MFA mode goes out together with its factors in applyEnabledMfas, so the pool
                // never pairs the new mode with the old factors.
                req.remove("MfaConfiguration");
            }
            pool = cognitoService.updateUserPool(req, ctx.region());
        } else {
            pool = cognitoService.createUserPool(req, ctx.region());
        }

        r.setPhysicalId(pool.getId());
        r.getAttributes().put("Arn", pool.getArn());
        r.getAttributes().put("UserPoolId", pool.getId());
        // ProviderName is what a template feeds into an identity pool's CognitoIdentityProviders,
        // cognito-idp.<region>.amazonaws.com/<pool id> on AWS. ProviderURL stays the issuer Floci
        // mints tokens with, so a template wiring it into a JWT authorizer validates locally.
        r.getAttributes().put("ProviderName", AwsEndpoints.host("cognito-idp", ctx.region()) + "/" + pool.getId());
        r.getAttributes().put("ProviderURL", cognitoService.getIssuer(pool.getId()));
        if (enabledMfasManaged) {
            // The pool is already created or updated here, so a refused MFA configuration has to
            // undo that: a new pool is deleted, an updated one gets its snapshot back.
            String poolId = pool.getId();
            CfnRollback.guarded(r, ctx, !ctx.isUpdate(),
                    () -> delete(USER_POOL, poolId, ctx.region()),
                    () -> rollbackUpdate(r),
                    () -> applyEnabledMfas(poolId, props, ctx));
        }
    }

    private static boolean declaresEnabledMfas(JsonNode props, ProvisionContext ctx) {
        JsonNode enabledMfas = props != null ? ctx.engine().resolveNode(props).path("EnabledMfas") : null;
        return enabledMfas != null && enabledMfas.isArray() && !enabledMfas.isEmpty();
    }

    /**
     * EnabledMfas only exists in CloudFormation: CreateUserPool and UpdateUserPool have no such
     * member, so CloudFormation turns it into SetUserPoolMfaConfig. The pool ends up with exactly
     * the listed factors, together with the template's MfaConfiguration. SMS_MFA takes the pool's
     * SmsAuthenticationMessage and SmsConfiguration, EMAIL_OTP its EmailAuthenticationMessage and
     * EmailAuthenticationSubject.
     */
    private void applyEnabledMfas(String poolId, JsonNode props, ProvisionContext ctx) {
        JsonNode resolved = props != null ? ctx.engine().resolveNode(props) : MAPPER.createObjectNode();
        Set<String> factors = new HashSet<>();
        resolved.path("EnabledMfas").forEach(factor -> factors.add(JsonNodes.asText(factor)));

        Boolean softwareTokenEnabled = factors.contains("SOFTWARE_TOKEN_MFA") ? Boolean.TRUE : null;
        Map<String, Object> smsMfaConfiguration = null;
        if (factors.contains("SMS_MFA")) {
            smsMfaConfiguration = new LinkedHashMap<>();
            putIfText(smsMfaConfiguration, "SmsAuthenticationMessage", resolved.path("SmsAuthenticationMessage"));
            if (resolved.path("SmsConfiguration").isObject()) {
                smsMfaConfiguration.put("SmsConfiguration", jsonObjectToMap(resolved.path("SmsConfiguration")));
            }
        }
        Map<String, Object> emailMfaConfiguration = null;
        if (factors.contains("EMAIL_OTP")) {
            emailMfaConfiguration = new LinkedHashMap<>();
            putIfText(emailMfaConfiguration, "Message", resolved.path("EmailAuthenticationMessage"));
            putIfText(emailMfaConfiguration, "Subject", resolved.path("EmailAuthenticationSubject"));
        }
        String mfaConfiguration = resolved.path("MfaConfiguration").isString()
                ? JsonNodes.asText(resolved.path("MfaConfiguration")) : null;
        cognitoService.replaceUserPoolMfaConfig(poolId, mfaConfiguration, softwareTokenEnabled,
                smsMfaConfiguration, emailMfaConfiguration);
    }

    private static void putIfText(Map<String, Object> target, String key, JsonNode value) {
        if (value.isString()) {
            target.put(key, JsonNodes.asText(value));
        }
    }

    private void provisionUserPoolClient(StackResource r, JsonNode props, ProvisionContext ctx) {
        String userPoolId = ctx.resolveOptional(props, "UserPoolId");
        if (userPoolId == null || userPoolId.isBlank()) {
            throw new AwsException("ValidationError", "AWS::Cognito::UserPoolClient requires UserPoolId", 400);
        }
        String requestedClientName = ctx.resolveOptional(props, "ClientName");
        String clientName = requestedClientName == null || requestedClientName.isBlank()
                ? ctx.generatePhysicalName(r.getLogicalId(), 128, false)
                : requestedClientName;
        boolean generateSecret = Boolean.parseBoolean(ctx.resolveOrDefault(props, "GenerateSecret", "false"));
        boolean allowedOAuthFlowsUserPoolClient =
                Boolean.parseBoolean(ctx.resolveOrDefault(props, "AllowedOAuthFlowsUserPoolClient", "false"));
        List<String> allowedOAuthFlows = ctx.resolveStringList(props, "AllowedOAuthFlows");
        List<String> allowedOAuthScopes = ctx.resolveStringList(props, "AllowedOAuthScopes");

        Map<String, Object> analyticsConfiguration = resolveMapOrNull(props, "AnalyticsConfiguration", ctx);
        List<String> callbackURLs = ctx.resolveStringList(props, "CallbackURLs");
        String defaultRedirectURI = ctx.resolveOptional(props, "DefaultRedirectURI");
        List<String> explicitAuthFlows = ctx.resolveStringList(props, "ExplicitAuthFlows");
        Integer accessTokenValidity = parseInteger(props, "AccessTokenValidity", ctx);
        Integer idTokenValidity = parseInteger(props, "IdTokenValidity", ctx);
        List<String> logoutURLs = ctx.resolveStringList(props, "LogoutURLs");
        String preventUserExistenceErrors = ctx.resolveOptional(props, "PreventUserExistenceErrors");
        List<String> readAttributes = ctx.resolveStringList(props, "ReadAttributes");
        Integer refreshTokenValidity = parseInteger(props, "RefreshTokenValidity", ctx);
        List<String> supportedIdentityProviders = ctx.resolveStringList(props, "SupportedIdentityProviders");
        Map<String, String> tokenValidityUnits = resolveStringMapOrNull(props, "TokenValidityUnits", ctx);
        List<String> writeAttributes = ctx.resolveStringList(props, "WriteAttributes");
        Map<String, Object> refreshTokenRotation = resolveMapOrNull(props, "RefreshTokenRotation", ctx);
        Boolean enableTokenRevocation = parseBooleanOrNull(ctx.resolveOptional(props, "EnableTokenRevocation"));
        Integer authSessionValidity = parseInteger(props, "AuthSessionValidity", ctx);
        Boolean propagateUserContext = parseBooleanOrNull(
                ctx.resolveOptional(props, "EnablePropagateAdditionalUserContextData"));

        // UserPoolId and GenerateSecret are createOnly in the schema: a change to either replaces
        // the client, as on AWS, and the service's own update would refuse the pool move anyway,
        // since a client is only found through the pool that owns it.
        UserPoolClient prior = ctx.isUpdate() ? findClient(ctx.priorPhysicalId()) : null;
        UserPoolClient client;
        if (prior != null && Objects.equals(userPoolId, prior.getUserPoolId())
                && generateSecret == prior.isGenerateSecret()) {
            snapshot(r, cognitoService.userPoolClientSettings(userPoolId, prior.getClientId()));
            client = cognitoService.updateUserPoolClient(
                    userPoolId, prior.getClientId(), clientName, allowedOAuthFlowsUserPoolClient,
                    allowedOAuthFlows, allowedOAuthScopes, analyticsConfiguration, callbackURLs,
                    defaultRedirectURI, explicitAuthFlows, accessTokenValidity, idTokenValidity,
                    logoutURLs, preventUserExistenceErrors, readAttributes, refreshTokenValidity,
                    supportedIdentityProviders, tokenValidityUnits, writeAttributes,
                    refreshTokenRotation, enableTokenRevocation, authSessionValidity, propagateUserContext);
        } else {
            Supplier<UserPoolClient> create = () -> cognitoService.createUserPoolClient(
                    userPoolId, clientName, generateSecret, allowedOAuthFlowsUserPoolClient,
                    allowedOAuthFlows, allowedOAuthScopes, analyticsConfiguration, callbackURLs,
                    defaultRedirectURI, explicitAuthFlows, accessTokenValidity, idTokenValidity,
                    logoutURLs, preventUserExistenceErrors, readAttributes, refreshTokenValidity,
                    supportedIdentityProviders, tokenValidityUnits, writeAttributes,
                    refreshTokenRotation, enableTokenRevocation, authSessionValidity, propagateUserContext);
            // AWS client ids are random, so a create never collides with an existing client. Under
            // Floci's floci:override-cognito-client-id tag the id follows the name, and the store
            // would overwrite whichever client already holds it, the one being replaced or any
            // other, with no way back; so the create is refused before anything changes, and the
            // check and the create happen under one lock so a concurrent stack cannot slip between.
            String derivedId = cognitoService.deterministicClientIdFor(userPoolId, clientName);
            if (derivedId == null) {
                client = create.get();
            } else {
                synchronized (DETERMINISTIC_CLIENT_ID_LOCK) {
                    refuseIfALiveClientHolds(derivedId);
                    client = create.get();
                }
            }
        }

        r.setPhysicalId(client.getClientId());
        r.getAttributes().put("ClientId", client.getClientId());
        r.getAttributes().put("Name", client.getClientName());
        // The engine hands an update the prior attributes, so a replacement without a secret must
        // drop the displaced client's, or Fn::GetAtt ClientSecret keeps serving it.
        if (client.getClientSecret() != null) {
            r.getAttributes().put("ClientSecret", client.getClientSecret());
        } else {
            r.getAttributes().remove("ClientSecret");
        }
    }

    private void provisionUserPoolDomain(StackResource r, JsonNode props, ProvisionContext ctx) {
        String domain = ctx.resolveOptional(props, "Domain");
        String userPoolId = ctx.resolveOptional(props, "UserPoolId");
        if (domain == null || domain.isBlank() || userPoolId == null || userPoolId.isBlank()) {
            throw new IllegalArgumentException("AWS::Cognito::UserPoolDomain requires Domain and UserPoolId");
        }
        Map<String, Object> customDomainConfig = resolveCustomDomainConfig(props, ctx);
        Integer managedLoginVersion = resolveManagedLoginVersion(props, ctx);

        // Domain and UserPoolId are createOnly in the schema: a change to either replaces the
        // domain, and the prior one is removed once the new one exists. Domain names are unique
        // across pools, so a change to UserPoolId alone fails on the create, as it does on AWS,
        // where CloudFormation also creates the replacement before deleting the original. Anything
        // else, a renewed certificate or another managed login version, is applied in place so the
        // CloudFront distribution a DNS alias points at survives, as on AWS.
        UserPoolDomain existing = ctx.isUpdate() ? findExisting(ctx.priorPhysicalId()) : null;
        UserPoolDomain provisioned;
        if (existing != null && ctx.reusesPriorEntity(domain) && userPoolId.equals(existing.getUserPoolId())) {
            provisioned = cognitoService.updateUserPoolDomain(domain, userPoolId, customDomainConfig, managedLoginVersion);
        } else {
            provisioned = cognitoService.createUserPoolDomain(domain, userPoolId, customDomainConfig, managedLoginVersion);
            if (existing != null) {
                deleteDomain(existing.getDomain(), existing.getUserPoolId());
            }
        }
        r.setPhysicalId(domain);
        // Recorded so delete can name the owning pool: DeleteUserPoolDomain needs both.
        r.getAttributes().put("UserPoolId", userPoolId);
        r.getAttributes().put("CloudFrontDistribution",
                provisioned.getCloudFrontDistribution() == null ? "" : provisioned.getCloudFrontDistribution());
    }

    /**
     * A record whose pool no longer exists is an orphan of a deleted pool (the pool delete does not
     * cascade to clients yet, see #2949), not a live client: the create may take its id over.
     */
    private void refuseIfALiveClientHolds(String derivedId) {
        UserPoolClient holder = findClient(derivedId);
        if (holder == null) {
            return;
        }
        try {
            cognitoService.describeUserPool(holder.getUserPoolId());
        } catch (AwsException e) {
            if (!NOT_FOUND.equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("User pool client {0} belongs to deleted pool {1}; treating the record as stale",
                    derivedId, holder.getUserPoolId());
            return;
        }
        throw new AwsException("ValidationError", "User pool client id " + derivedId
                + ", derived from ClientName under the pool's floci:override-cognito-client-id override,"
                + " already belongs to an existing client; give the client a different ClientName"
                + " or remove the override.", 400);
    }

    private UserPoolClient findClient(String clientId) {
        try {
            return cognitoService.describeUserPoolClient(clientId);
        } catch (AwsException e) {
            if (!NOT_FOUND.equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("User pool client {0} does not exist", clientId);
            return null;
        }
    }

    private void deleteDomain(String domain, String userPoolId) {
        CfnDeletes.safeDelete("user pool domain", domain,
                () -> cognitoService.deleteUserPoolDomain(domain, userPoolId), NOT_FOUND);
    }

    private UserPoolDomain findExisting(String domain) {
        try {
            return cognitoService.describeUserPoolDomain(domain);
        } catch (AwsException e) {
            if (!NOT_FOUND.equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("User pool domain {0} is gone", domain);
            return null;
        }
    }

    /**
     * UserPoolTags is a map in the schema (the type's tagProperty), not the Key/Value list most types
     * carry, so it is resolved as one; through the raw property map a numeric tag value would reach
     * the service as a number. The list shape, which hand-written templates sometimes use and which
     * the switch accepted, is still taken.
     */
    private static Map<String, String> resolveUserPoolTags(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("UserPoolTags") || props.get("UserPoolTags").isNull()) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get("UserPoolTags"));
        if (resolved != null && resolved.isArray()) {
            return ctx.resolveTags(props, "UserPoolTags");
        }
        return resolveStringMapOrNull(props, "UserPoolTags", ctx);
    }

    private static Map<String, Object> resolveCustomDomainConfig(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull("CustomDomainConfig")) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get("CustomDomainConfig"));
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        Map<String, Object> config = new LinkedHashMap<>();
        resolved.properties().iterator().forEachRemaining(field -> {
            // A JSON null is an absent value, not the text "null" that asText() would make of it.
            if (!field.getValue().isNull()) {
                config.put(field.getKey(), JsonNodes.asText(field.getValue()));
            }
        });
        return config;
    }

    private static Integer resolveManagedLoginVersion(JsonNode props, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, "ManagedLoginVersion");
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "AWS::Cognito::UserPoolDomain ManagedLoginVersion must be an integer, got: " + value, e);
        }
    }

    private static Integer parseInteger(JsonNode props, String name, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "Value of property " + name + " must be an integer.", 400);
        }
    }

    private static Boolean parseBooleanOrNull(String value) {
        return (value == null || value.isBlank()) ? null : Boolean.valueOf(value);
    }

    private static Map<String, Object> resolveMapOrNull(JsonNode props, String name, ProvisionContext ctx) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get(name));
        return resolved != null && resolved.isObject() ? jsonObjectToMap(resolved) : null;
    }

    private static Map<String, String> resolveStringMapOrNull(JsonNode props, String name, ProvisionContext ctx) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get(name));
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        resolved.properties().iterator().forEachRemaining(e -> out.put(e.getKey(), JsonNodes.asText(e.getValue())));
        return out;
    }

    private static Map<String, Object> jsonObjectToMap(JsonNode node) {
        Map<String, Object> out = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(e -> out.put(e.getKey(), jsonNodeToValue(e.getValue())));
        return out;
    }

    private static Object jsonNodeToValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject()) {
            return jsonObjectToMap(node);
        }
        if (node.isArray()) {
            List<Object> values = new ArrayList<>();
            node.forEach(v -> values.add(jsonNodeToValue(v)));
            return values;
        }
        if (node.isBoolean()) {
            return JsonNodes.asBoolean(node, false);
        }
        if (node.isIntegralNumber()) {
            return JsonNodes.asLong(node, 0L);
        }
        if (node.isFloatingPointNumber()) {
            return JsonNodes.asDouble(node, 0.0);
        }
        return JsonNodes.asText(node);
    }
}
