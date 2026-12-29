package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amplifygen3.Gen3OidcClient.Discovery;
import io.floci.aws.services.amplifygen3.Gen3OidcClient.ProviderException;
import io.floci.aws.services.amplifygen3.model.Gen3AccessControl;
import io.floci.aws.services.amplifygen3.model.Gen3AccessControl.Condition;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider.Oidc;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider.Team;
import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The access control of the environments of Gen 3 apps, and the identity provider an app has for it. */
@ApplicationScoped
public class Gen3Access {

    /** OpenID Connect Core 1.0, section 5.1. */
    private static final Set<String> STANDARD_CLAIMS = Set.of("sub", "name", "given_name", "family_name",
            "middle_name", "nickname", "preferred_username", "profile", "picture", "website", "email",
            "email_verified", "gender", "birthdate", "zoneinfo", "locale", "phone_number", "phone_number_verified",
            "address", "updated_at");

    private final AmplifyGen3Service gen3;
    private final Gen3AccessStore store;
    private final Gen3OidcClient client;
    private final SsoAdminService identityCenter;
    private final IdentityStoreService identityStores;
    private final RegionResolver regionResolver;
    private final Clock clock;

    @Inject
    public Gen3Access(AmplifyGen3Service gen3, Gen3AccessStore store, Gen3OidcClient client,
                      SsoAdminService identityCenter, IdentityStoreService identityStores,
                      RegionResolver regionResolver, Clock clock) {
        this.gen3 = gen3;
        this.store = store;
        this.client = client;
        this.identityCenter = identityCenter;
        this.identityStores = identityStores;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    // ---------------------------------------------------- identity provider

    public Gen3IdentityProvider putProvider(String appName, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("PutIdentityProviderConfig",
                AmplifyGen3Service.with(request, "AppName", appName));
        gen3.requireApp(appName, region);
        JsonNode config = request.get("IdentityProviderConfig");
        // It asks the provider, so with no lock held.
        Oidc oidc = config.has("Oidc") ? oidc(config.get("Oidc")) : null;
        Team team = oidc == null ? team(config.get("IamIdentityCenter")) : null;
        synchronized (gen3.lock()) {
            gen3.requireApp(appName, region);
            Gen3IdentityProvider before = store.provider(region, appName).orElse(null);
            if (before != null && team != null) {
                throw conflict("App '" + appName + "' already has an identity provider. Delete it before you set IAM "
                        + "Identity Center.");
            }
            double now = now();
            Gen3IdentityProvider provider = new Gen3IdentityProvider(region, appName, UUID.randomUUID().toString(),
                    request.get("IdentityProviderName").stringValue(), oidc, team,
                    before == null ? now : before.createdAt(), now);
            store.put(provider);
            return provider;
        }
    }

    public Gen3IdentityProvider getProvider(String appName, String region) {
        AmplifyGen3RequestShapes.check("GetIdentityProviderConfig", AmplifyGen3Service.named(appName));
        gen3.requireApp(appName, region);
        return requireProvider(appName, region);
    }

    public void deleteProvider(String appName, String region) {
        AmplifyGen3RequestShapes.check("DeleteIdentityProviderConfig", AmplifyGen3Service.named(appName));
        synchronized (gen3.lock()) {
            gen3.requireApp(appName, region);
            if (!store.controls(region, appName).isEmpty()) {
                throw conflict("The identity provider of app '" + appName + "' is in use. Disable access control on "
                        + "each environment first.");
            }
            store.deleteProvider(region, appName);
        }
    }

    public void rotateSecret(String appName, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("RotateIdentityProviderSecret",
                AmplifyGen3Service.with(request, "AppName", appName));
        synchronized (gen3.lock()) {
            gen3.requireApp(appName, region);
            Gen3IdentityProvider provider = requireProvider(appName, region);
            if (provider.oidc() == null) {
                throw Gen3Settings.invalid("The identity provider of app '" + appName + "' has no client secret.");
            }
            store.put(provider.withSecret(request.get("ClientSecret").stringValue(), now()));
        }
    }

    private Gen3IdentityProvider requireProvider(String appName, String region) {
        return store.provider(region, appName).orElseThrow(() -> AmplifyGen3Service.notFound(
                "No identity provider configured for app '" + appName + "'. Call PutIdentityProviderConfig first."));
    }

    private Oidc oidc(JsonNode config) {
        String issuerUrl = config.get("IssuerUrl").stringValue();
        Discovery found;
        try {
            found = client.discover(issuerUrl);
        } catch (ProviderException e) {
            throw Gen3Settings.invalid("OIDC discovery failed for issuer '" + issuerUrl + "'. Ensure the issuer URL "
                    + "responds to .well-known/openid-configuration within 3 seconds.");
        }
        List<String> validations = new ArrayList<>();
        config.path("TokenValidations").forEach(audience -> validations.add(audience.stringValue()));
        return new Oidc(issuerUrl, found.issuer(), config.get("ClientId").stringValue(),
                config.get("ClientSecret").stringValue(), config.path("TokenType").stringValue("ID"), validations,
                config.path("AuthorizationEndpoint").stringValue(found.authorizationEndpoint()),
                config.path("TokenEndpoint").stringValue(found.tokenEndpoint()),
                config.path("GrantType").stringValue("CODE_WITH_PKCE"),
                config.path("RefreshTokenStrategy").stringValue("NO_SCOPE"),
                parameters(config.path("AuthorizeRequestParams")), parameters(config.path("TokenRequestParams")),
                found.claims(), found.secretInForm());
    }

    private static Map<String, String> parameters(JsonNode given) {
        Map<String, String> parameters = new LinkedHashMap<>();
        given.properties().forEach(entry -> parameters.put(entry.getKey(), entry.getValue().stringValue()));
        return parameters;
    }

    private Team team(JsonNode config) {
        String arn = config.path("InstanceArn").stringValue(null);
        String groupId = config.path("GroupId").stringValue(null);
        SsoInstance instance = identityCenter.instancesWithReadableIdentityStore(regionResolver.getAccountId())
                .stream().filter(found -> arn == null || found.instanceArn().equals(arn)).findFirst()
                .orElseThrow(() -> Gen3Settings.invalid(arn == null
                        ? "The account has no IAM Identity Center instance."
                        : "IAM Identity Center instance '" + arn + "' not found."));
        if (groupId != null && identityStores.findGroup(instance.identityStoreId(), groupId).isEmpty()) {
            throw Gen3Settings.invalid("IAM Identity Center group '" + groupId + "' not found.");
        }
        return new Team(instance.instanceArn(), instance.identityStoreId(), groupId);
    }

    // ------------------------------------------------------- access control

    public void enable(String appName, String environmentName, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("EnableAccessControl", identified(request, appName, environmentName));
        synchronized (gen3.lock()) {
            gen3.requireEnvironment(appName, environmentName, region);
            Gen3IdentityProvider provider = requireProvider(appName, region);
            if (store.control(region, appName, environmentName).isPresent()) {
                throw conflict("Access control is already enabled on environment '" + environmentName + "' in app '"
                        + appName + "'.");
            }
            double now = now();
            store.put(new Gen3AccessControl(region, appName, environmentName,
                    request.path("Scope").stringValue(Gen3AccessControl.ALL_DEPLOYMENTS),
                    conditions(request.path("Rule"), provider), now, now));
        }
    }

    /** @return whether the rule was changed, which AWS takes longer to apply than a scope */
    public boolean update(String appName, String environmentName, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("UpdateAccessControl", identified(request, appName, environmentName));
        synchronized (gen3.lock()) {
            Gen3AccessControl control = require(appName, environmentName, region);
            boolean ruled = request.hasNonNull("Rule");
            store.put(control.with(request.path("Scope").stringValue(control.scope()),
                    ruled ? conditions(request.get("Rule"), requireProvider(appName, region)) : control.conditions(),
                    now()));
            return ruled;
        }
    }

    public void disable(String appName, String environmentName, String region) {
        AmplifyGen3RequestShapes.check("DisableAccessControl",
                AmplifyGen3Service.named(appName, environmentName));
        synchronized (gen3.lock()) {
            gen3.requireEnvironment(appName, environmentName, region);
            store.deleteControl(region, appName, environmentName);
        }
    }

    public Gen3AccessControl get(String appName, String environmentName, String region) {
        AmplifyGen3RequestShapes.check("GetAccessControl", AmplifyGen3Service.named(appName, environmentName));
        return require(appName, environmentName, region);
    }

    public PaginatedResult<Gen3AccessControl> list(String appName, Integer maxResults, String nextToken,
                                                   String region) {
        AmplifyGen3RequestShapes.check("ListAccessControls",
                AmplifyGen3Service.paged(AmplifyGen3Service.named(appName), maxResults, nextToken));
        gen3.requireApp(appName, region);
        return AmplifyGen3Service.page(store.controls(region, appName), Gen3AccessControl::environmentName,
                maxResults, nextToken);
    }

    /** The provider of an environment with access control, which cannot be deleted. */
    public Gen3IdentityProvider providerOf(Gen3AccessControl control) {
        return requireProvider(control.appName(), control.region());
    }

    private Gen3AccessControl require(String appName, String environmentName, String region) {
        gen3.requireEnvironment(appName, environmentName, region);
        return store.control(region, appName, environmentName).orElseThrow(() -> AmplifyGen3Service.notFound(
                "Access control is not enabled on environment '" + environmentName + "' in app '" + appName + "'."));
    }

    private static List<Condition> conditions(JsonNode rule, Gen3IdentityProvider provider) {
        if (!rule.has("UserClaims")) {
            return null;
        }
        if (provider.oidc() == null) {
            throw Gen3Settings.invalid("USER_CLAIMS rules are not supported with IDC identity providers. "
                    + "Only ANY_AUTHENTICATED_USER is supported.");
        }
        List<Condition> conditions = new ArrayList<>();
        List<String> supported = provider.oidc().claimsSupported();
        for (JsonNode given : rule.get("UserClaims")) {
            String key = given.get("Key").stringValue();
            if (supported != null && STANDARD_CLAIMS.contains(key) && !supported.contains(key)) {
                throw Gen3Settings.invalid("The identity provider does not list the claim '" + key
                        + "' in claims_supported.");
            }
            conditions.add(new Condition(key, given.path("Operator").stringValue(Condition.EQUALS),
                    given.get("Value").stringValue()));
        }
        return conditions;
    }

    private static JsonNode identified(JsonNode request, String appName, String environmentName) {
        return AmplifyGen3Service.with(AmplifyGen3Service.with(request, "AppName", appName), "EnvironmentName",
                environmentName);
    }

    private static AwsException conflict(String message) {
        return new AwsException("ConflictException", message, 409);
    }

    private double now() {
        return EpochSeconds.fromInstant(clock.instant());
    }
}
