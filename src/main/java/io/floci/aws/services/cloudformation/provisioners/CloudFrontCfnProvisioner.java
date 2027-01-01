package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.ResponseHeadersPolicyConfigCodec;
import io.floci.aws.services.cloudfront.model.CacheBehavior;
import io.floci.aws.services.cloudfront.model.CacheBehaviorSettings;
import io.floci.aws.services.cloudfront.model.CachePolicy;
import io.floci.aws.services.cloudfront.model.CloudFrontFunction;
import io.floci.aws.services.cloudfront.model.ConnectionGroup;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.DistributionTenant;
import io.floci.aws.services.cloudfront.model.KeyGroup;
import io.floci.aws.services.cloudfront.model.ManagedCertificateRequest;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.cloudfront.model.OriginAccessControl;
import io.floci.aws.services.cloudfront.model.OriginRequestPolicy;
import io.floci.aws.services.cloudfront.model.PublicKey;
import io.floci.aws.services.cloudfront.model.ResponseHeadersPolicy;
import io.floci.aws.services.cloudfront.model.TenantCustomizations;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Provisions the CloudFront configuration types a distribution references by id: response headers
 * policies, cache policies, origin request policies and origin access controls. It also provisions
 * public keys, key groups and functions, described on their own provision methods.
 *
 * <p>Each type has a single required {@code <Type>Config} property and no create-only property, so
 * the physical id is the id the service assigns and every update is applied in place through the
 * service's etag-guarded update, reading the current etag first as a client would. {@code Fn::GetAtt}
 * exposes {@code Id} and {@code LastModifiedTime} (origin access controls only {@code Id}), the
 * registry schema's read-only properties. Before this provisioner these types fell through to the
 * dispatcher's stub arm, whose synthetic id a distribution then refused (issue #2441).
 *
 * <p>A policy configuration is handed to the service as nested maps and lists with every scalar as
 * text, since the service's validator and codec read the blocks as string maps; the response headers
 * config is additionally reshaped by {@link ResponseHeadersPolicyConfigCodec#fromItemsTree} into the
 * flattened form that codec stores. {@code Name} and {@code Comment} are model fields, not part of
 * the map.
 *
 * <p>When a later resource fails the update, the engine puts an in-place update back by provisioning
 * the previous properties for the types {@code rollback-policy.tsv} marks {@code replay}. The other
 * types keep the new configuration.
 */
@ApplicationScoped
public class CloudFrontCfnProvisioner implements CfnResourceProvisioner {

    static final String DISTRIBUTION = "AWS::CloudFront::Distribution";
    static final String RESPONSE_HEADERS_POLICY = "AWS::CloudFront::ResponseHeadersPolicy";
    static final String CACHE_POLICY = "AWS::CloudFront::CachePolicy";
    static final String ORIGIN_REQUEST_POLICY = "AWS::CloudFront::OriginRequestPolicy";
    static final String ORIGIN_ACCESS_CONTROL = "AWS::CloudFront::OriginAccessControl";
    static final String PUBLIC_KEY = "AWS::CloudFront::PublicKey";
    static final String KEY_GROUP = "AWS::CloudFront::KeyGroup";
    static final String FUNCTION = "AWS::CloudFront::Function";
    static final String CONNECTION_GROUP = "AWS::CloudFront::ConnectionGroup";
    static final String DISTRIBUTION_TENANT = "AWS::CloudFront::DistributionTenant";

    static final String NO_SUCH_RESPONSE_HEADERS_POLICY = "NoSuchResponseHeadersPolicy";
    static final String NO_SUCH_CACHE_POLICY = "NoSuchCachePolicy";
    static final String NO_SUCH_ORIGIN_REQUEST_POLICY = "NoSuchOriginRequestPolicy";
    static final String NO_SUCH_ORIGIN_ACCESS_CONTROL = "NoSuchOriginAccessControl";
    static final String NO_SUCH_PUBLIC_KEY = "NoSuchPublicKey";
    static final String NO_SUCH_KEY_GROUP = "NoSuchResource";
    static final String NO_SUCH_FUNCTION = "NoSuchFunctionExists";
    static final String ENTITY_NOT_FOUND = "EntityNotFound";

    private static final Set<String> MODEL_FIELDS = Set.of("Name", "Comment");

    private final CloudFrontService cloudFrontService;

    public CloudFrontCfnProvisioner(CloudFrontService cloudFrontService) {
        this.cloudFrontService = cloudFrontService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(DISTRIBUTION, RESPONSE_HEADERS_POLICY, CACHE_POLICY, ORIGIN_REQUEST_POLICY,
                ORIGIN_ACCESS_CONTROL, PUBLIC_KEY, KEY_GROUP, FUNCTION, CONNECTION_GROUP, DISTRIBUTION_TENANT);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case DISTRIBUTION -> provisionDistribution(r, props, ctx);
            case RESPONSE_HEADERS_POLICY -> provisionResponseHeadersPolicy(r, props, ctx);
            case CACHE_POLICY -> provisionCachePolicy(r, props, ctx);
            case ORIGIN_REQUEST_POLICY -> provisionOriginRequestPolicy(r, props, ctx);
            case ORIGIN_ACCESS_CONTROL -> provisionOriginAccessControl(r, props, ctx);
            case PUBLIC_KEY -> provisionPublicKey(r, props, ctx);
            case KEY_GROUP -> provisionKeyGroup(r, props, ctx);
            case FUNCTION -> provisionFunction(r, props, ctx);
            case CONNECTION_GROUP -> provisionConnectionGroup(r, props, ctx);
            case DISTRIBUTION_TENANT -> provisionDistributionTenant(r, props, ctx);
            default -> throw new IllegalArgumentException("Unsupported resource type: " + r.getResourceType());
        }
    }

    /**
     * For the policy types, public keys and key groups, the physical id only changes here when the
     * prior object was already gone: {@code prior} returns the entity whenever the service still
     * knows it, so an update either mutates that entity in place under the same id or recreates a
     * missing one under a new id. The delete these hooks run for it is then a no-op tolerated by its
     * not-found code, but they are still needed: without them a recorded entity would never leave
     * the cleanup list. A function also gets a new id when its create-only {@code Name} changes, and
     * these hooks then delete the old function after the update.
     */
    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    /**
     * Undoes a recreation when a later resource fails the stack update: the resource names the
     * prior id again with the attributes it carried, and the object this update created is
     * deleted. Without this the engine reached its "Rollback is not implemented" arm, which never
     * deletes, so the replacement stayed behind.
     *
     * <p>An in-place update leaves the physical id unchanged, so no rollback fields are recorded
     * and this answers false. The engine then provisions the previous properties again for a type
     * {@code rollback-policy.tsv} marks {@code replay}, and reports any other as not rolled back.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        // Only the type's own not-found code is tolerated. A policy still attached to a distribution
        // is refused with <Type>InUse, which must fail the stack delete as it does on AWS; in a stack
        // the distribution depends on the policy, so it is deleted first.
        switch (resourceType) {
            // removeDistribution is the stack-level delete: no disable or If-Match guard, and it
            // tolerates an id that is already gone, so no not-found code needs listing here.
            case DISTRIBUTION -> cloudFrontService.removeDistribution(physicalId);
            case RESPONSE_HEADERS_POLICY -> deleteWithEtag("response headers policy", physicalId,
                    id -> cloudFrontService.getResponseHeadersPolicy(id).getEtag(),
                    cloudFrontService::deleteResponseHeadersPolicy, NO_SUCH_RESPONSE_HEADERS_POLICY);
            case CACHE_POLICY -> deleteWithEtag("cache policy", physicalId,
                    id -> cloudFrontService.getCachePolicy(id).getEtag(),
                    cloudFrontService::deleteCachePolicy, NO_SUCH_CACHE_POLICY);
            case ORIGIN_REQUEST_POLICY -> deleteWithEtag("origin request policy", physicalId,
                    id -> cloudFrontService.getOriginRequestPolicy(id).getEtag(),
                    cloudFrontService::deleteOriginRequestPolicy, NO_SUCH_ORIGIN_REQUEST_POLICY);
            case ORIGIN_ACCESS_CONTROL -> deleteWithEtag("origin access control", physicalId,
                    id -> cloudFrontService.getOriginAccessControl(id).getEtag(),
                    cloudFrontService::deleteOriginAccessControl, NO_SUCH_ORIGIN_ACCESS_CONTROL);
            // A public key still in a key group, or a key group still trusted by a distribution,
            // is refused with PublicKeyInUse or ResourceInUse, which must fail the stack delete.
            case PUBLIC_KEY -> deleteWithEtag("public key", physicalId,
                    id -> cloudFrontService.getPublicKey(id).getEtag(),
                    cloudFrontService::deletePublicKey, NO_SUCH_PUBLIC_KEY);
            case KEY_GROUP -> deleteWithEtag("key group", physicalId,
                    id -> cloudFrontService.getKeyGroup(id).getEtag(),
                    cloudFrontService::deleteKeyGroup, NO_SUCH_KEY_GROUP);
            case FUNCTION -> deleteFunction(physicalId);
            case CONNECTION_GROUP -> deleteConnectionGroup(physicalId);
            case DISTRIBUTION_TENANT -> deleteDistributionTenant(physicalId);
            default -> { }
        }
    }

    /**
     * An enabled group refuses its delete with {@code ResourceNotDisabled}, so a stack delete, a
     * replacement cleanup or a rollback disables it first with the etag it carries and deletes it
     * with the fresh one the disable minted. Only the type's own not-found code is tolerated.
     */
    private void deleteConnectionGroup(String physicalId) {
        CfnDeletes.safeDelete("connection group", physicalId, () -> {
            ConnectionGroup group = cloudFrontService.getConnectionGroup(physicalId);
            String etag = group.getEtag();
            if (Boolean.TRUE.equals(group.getEnabled())) {
                etag = cloudFrontService.updateConnectionGroup(physicalId, etag, null, false, null, null)
                        .getEtag();
            }
            cloudFrontService.deleteConnectionGroup(physicalId, etag);
        }, ENTITY_NOT_FOUND);
    }

    /**
     * The group the template names is created on first use and updated in place afterwards:
     * {@code Name} is the only create-only property the registry schema declares, so an update whose
     * resolved {@code Name} differs from the prior group's replaces it, and the engine's replacement
     * cleanup deletes the old group through {@link #deleteConnectionGroup} once the update commits.
     * Otherwise the physical id only changes when the prior group is already gone. The registry
     * schema's read-only members ({@code Id}, {@code Arn}, {@code RoutingEndpoint}, {@code Status},
     * {@code IsDefault}, {@code ETag} and the two timestamps) travel to {@code Fn::GetAtt} from the
     * provisioned object.
     *
     * <p>An update drives the tags to the template's desired set and treats a present
     * {@code ViewerFallback} property as authoritative, so removing it clears the group's fallback
     * distribution; an update whose template drops the property keeps the prior one.
     */
    private void provisionConnectionGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "Name");
        String anycastIpListId = ctx.resolveOptional(props, "AnycastIpListId");
        Boolean enabled = ctx.resolveOptionalBoolean(props, "Enabled");
        Boolean ipv6Enabled = ctx.resolveOptionalBoolean(props, "Ipv6Enabled");
        JsonNode viewerFallbackRaw = props.get("ViewerFallback");
        JsonNode viewerFallback = viewerFallbackRaw == null || viewerFallbackRaw.isNull()
                ? viewerFallbackRaw : ctx.engine().resolveNode(viewerFallbackRaw);
        boolean viewerFallbackDeclared = viewerFallback != null;
        String viewerFallbackDistributionId =
                viewerFallback == null || viewerFallback.isNull() ? null
                        : text(viewerFallback, "DistributionId");
        Boolean clearViewerFallback = viewerFallbackDeclared && viewerFallbackDistributionId == null
                ? Boolean.TRUE : null;
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        ConnectionGroup provisioned;
        ConnectionGroup prior = prior(ctx, "connection group",
                cloudFrontService::getConnectionGroup, ENTITY_NOT_FOUND);
        if (prior == null) {
            requireConnectionGroupName(name);
            provisioned = cloudFrontService.createConnectionGroup(name, anycastIpListId,
                    enabled, ipv6Enabled, viewerFallbackDistributionId, tags);
        } else if (name != null && !name.isBlank() && !name.equals(prior.getName())) {
            requireConnectionGroupName(name);
            provisioned = cloudFrontService.createConnectionGroup(name, anycastIpListId,
                    enabled, ipv6Enabled, viewerFallbackDistributionId, tags);
        } else {
            provisioned = cloudFrontService.updateConnectionGroup(prior.getId(), prior.getEtag(),
                    anycastIpListId != null ? anycastIpListId : prior.getAnycastIpListId(),
                    enabled != null ? enabled : prior.getEnabled(),
                    ipv6Enabled != null ? ipv6Enabled : prior.getIpv6Enabled(),
                    viewerFallbackDistributionId, clearViewerFallback, tags);
        }
        r.setPhysicalId(provisioned.getId());
        r.getAttributes().put("Id", provisioned.getId());
        r.getAttributes().put("Arn", provisioned.getArn());
        r.getAttributes().put("RoutingEndpoint", provisioned.getRoutingEndpoint());
        r.getAttributes().put("Status", provisioned.getStatus());
        r.getAttributes().put("IsDefault", String.valueOf(provisioned.getIsDefault()));
        r.getAttributes().put("ETag", provisioned.getEtag());
        r.getAttributes().put("CreatedTime",
                provisioned.getCreatedTime() == null ? "" : provisioned.getCreatedTime().toString());
        r.getAttributes().put("LastModifiedTime",
                provisioned.getLastModifiedTime() == null ? "" : provisioned.getLastModifiedTime().toString());
    }

    /**
     * An enabled tenant refuses its delete with {@code ResourceNotDisabled}, so a stack delete, a
     * replacement cleanup or a rollback disables it first with the etag it carries and deletes it
     * with the fresh one the disable minted, as the registry schema's delete handler does (it asks
     * for {@code UpdateDistributionTenant} as well as {@code DeleteDistributionTenant}). The tags
     * kept under the ARN go with the tenant. Only the type's own not-found code is tolerated.
     */
    private void deleteDistributionTenant(String physicalId) {
        CfnDeletes.safeDelete("distribution tenant", physicalId, () -> {
            DistributionTenant tenant = cloudFrontService.readDistributionTenant(physicalId);
            String etag = tenant.getEtag();
            if (Boolean.TRUE.equals(tenant.getEnabled())) {
                etag = cloudFrontService.updateDistributionTenant(physicalId, etag, null, null, null, null,
                        null, false).getEtag();
            }
            cloudFrontService.deleteDistributionTenant(physicalId, etag);
        }, ENTITY_NOT_FOUND);
    }

    /**
     * The tenant the template names is created on first use and updated in place afterwards:
     * {@code Name} is the only create-only property the registry schema declares, so an update whose
     * resolved {@code Name} differs from the prior tenant's replaces it, and the engine's
     * replacement cleanup deletes the old tenant through {@link #deleteDistributionTenant} once the
     * update commits. Otherwise the physical id only changes when the prior tenant is already gone.
     * The schema's read-only members ({@code Id}, {@code Arn}, {@code ETag}, {@code Status} and the
     * two timestamps) travel to {@code Fn::GetAtt} from the provisioned object; {@code DomainResults}
     * is a list, which attributes as Floci keeps them (text) cannot hold.
     *
     * <p>An update is declarative: it drives the tags, {@code Customizations} and {@code Parameters}
     * to the template's set, so a template that drops one clears it, and it reads an absent
     * {@code Enabled} as the default, true, and a dropped {@code ConnectionGroupId} as the account's
     * default connection group, which is what a create picks. {@code ManagedCertificateRequest} requests
     * the tenant's managed certificate on create, and on an update only when it differs from the request
     * behind the certificate the tenant holds, so an unrelated change does not request another one.
     * {@code DomainMappings} and {@code OnDomainTakeover} are accepted and ignored: Floci serves every
     * domain the same way. The prior tenant is read with its managed certificate's current status, so the
     * {@code ETag} the update sends is the one the service holds.
     */
    private void provisionDistributionTenant(StackResource r, JsonNode props, ProvisionContext ctx) {
        String distributionId = requireText(DISTRIBUTION_TENANT, "DistributionId", props, ctx);
        String name = requireText(DISTRIBUTION_TENANT, "Name", props, ctx);
        List<String> domains = tenantDomains(props, ctx);
        TenantCustomizations customizations = tenantCustomizations(props, ctx);
        Map<String, String> parameters = tenantParameters(props, ctx);
        String connectionGroupId = ctx.resolveOptional(props, "ConnectionGroupId");
        Boolean enabled = ctx.resolveOptionalBoolean(props, "Enabled");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        ManagedCertificateRequest managedCertificate = managedCertificateRequest(props, ctx);

        DistributionTenant provisioned;
        DistributionTenant prior = prior(ctx, "distribution tenant",
                cloudFrontService::readDistributionTenant, ENTITY_NOT_FOUND);
        if (prior == null || !name.equals(prior.getName())) {
            provisioned = cloudFrontService.createDistributionTenant(distributionId, name, domains, tags,
                    customizations, parameters, connectionGroupId, enabled, managedCertificate);
        } else {
            String groupId = connectionGroupId == null || connectionGroupId.isBlank()
                    ? cloudFrontService.ensureDefaultConnectionGroup().getId() : connectionGroupId;
            provisioned = cloudFrontService.updateDistributionTenant(prior.getId(), prior.getEtag(),
                    distributionId, domains, customizations == null ? new TenantCustomizations() : customizations,
                    parameters == null ? Map.of() : parameters, groupId,
                    enabled == null ? Boolean.TRUE : enabled,
                    Objects.equals(managedCertificate, prior.getManagedCertificateRequest()) ? null
                            : managedCertificate);
            reconcileTags(provisioned.getArn(), tags);
        }
        r.setPhysicalId(provisioned.getId());
        r.getAttributes().put("Id", provisioned.getId());
        r.getAttributes().put("Arn", provisioned.getArn());
        r.getAttributes().put("ETag", provisioned.getEtag());
        r.getAttributes().put("Status", provisioned.getStatus());
        r.getAttributes().put("CreatedTime",
                provisioned.getCreatedTime() == null ? "" : provisioned.getCreatedTime().toString());
        r.getAttributes().put("LastModifiedTime",
                provisioned.getLastModifiedTime() == null ? "" : provisioned.getLastModifiedTime().toString());
    }

    private static List<String> tenantDomains(JsonNode props, ProvisionContext ctx) {
        JsonNode raw = props.get("Domains");
        JsonNode resolved = raw == null || raw.isNull() ? null : ctx.engine().resolveNode(raw);
        if (resolved == null || !resolved.isArray() || resolved.isEmpty()) {
            throw new AwsException("ValidationError", DISTRIBUTION_TENANT + " requires Domains", 400);
        }
        List<String> domains = new ArrayList<>();
        for (JsonNode domain : resolved) {
            domains.add(JsonNodes.asText(domain));
        }
        return domains;
    }

    private static Map<String, String> tenantParameters(JsonNode props, ProvisionContext ctx) {
        JsonNode raw = props.get("Parameters");
        JsonNode resolved = raw == null || raw.isNull() ? null : ctx.engine().resolveNode(raw);
        if (resolved == null || !resolved.isArray()) {
            return null;
        }
        Map<String, String> parameters = new LinkedHashMap<>();
        for (JsonNode parameter : resolved) {
            parameters.put(text(parameter, "Name"), text(parameter, "Value"));
        }
        return parameters;
    }

    private static ManagedCertificateRequest managedCertificateRequest(JsonNode props, ProvisionContext ctx) {
        JsonNode raw = props.get("ManagedCertificateRequest");
        JsonNode resolved = raw == null || raw.isNull() ? null : ctx.engine().resolveNode(raw);
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        return new ManagedCertificateRequest(text(resolved, "ValidationTokenHost"),
                text(resolved, "PrimaryDomainName"), text(resolved, "CertificateTransparencyLoggingPreference"));
    }

    private static TenantCustomizations tenantCustomizations(JsonNode props, ProvisionContext ctx) {
        JsonNode raw = props.get("Customizations");
        JsonNode resolved = raw == null || raw.isNull() ? null : ctx.engine().resolveNode(raw);
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        TenantCustomizations customizations = new TenantCustomizations();
        JsonNode webAcl = resolved.get("WebAcl");
        if (webAcl != null && webAcl.isObject()) {
            customizations.setWebAclAction(text(webAcl, "Action"));
            customizations.setWebAclArn(text(webAcl, "Arn"));
        }
        JsonNode certificate = resolved.get("Certificate");
        if (certificate != null && certificate.isObject()) {
            customizations.setCertificateArn(text(certificate, "Arn"));
        }
        JsonNode geo = resolved.get("GeoRestrictions");
        if (geo != null && geo.isObject()) {
            customizations.setGeoRestrictionType(text(geo, "RestrictionType"));
            customizations.setGeoLocations(textList(geo, "Locations"));
        }
        return customizations;
    }

    private static void requireConnectionGroupName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationError", CONNECTION_GROUP + " requires Name", 400);
        }
    }

    private void provisionResponseHeadersPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        JsonNode config = requireConfig(RESPONSE_HEADERS_POLICY, "ResponseHeadersPolicyConfig", props, ctx);
        ResponseHeadersPolicy policy = new ResponseHeadersPolicy();
        policy.setName(text(config, "Name"));
        policy.setComment(text(config, "Comment"));
        policy.setConfig(ResponseHeadersPolicyConfigCodec.fromItemsTree(toConfigMap(config)));
        ResponseHeadersPolicy prior = prior(ctx, "response headers policy",
                cloudFrontService::getResponseHeadersPolicy, NO_SUCH_RESPONSE_HEADERS_POLICY);
        ResponseHeadersPolicy provisioned = prior == null
                ? cloudFrontService.createResponseHeadersPolicy(policy)
                : cloudFrontService.updateResponseHeadersPolicy(prior.getId(), prior.getEtag(), policy);
        expose(r, provisioned.getId(), provisioned.getLastModifiedTime());
    }

    private void provisionCachePolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        JsonNode config = requireConfig(CACHE_POLICY, "CachePolicyConfig", props, ctx);
        CachePolicy policy = new CachePolicy();
        policy.setName(text(config, "Name"));
        policy.setComment(text(config, "Comment"));
        policy.setConfig(toConfigMap(config));
        CloudFrontService.refuseInvalidCachePolicyTtls(policy.getConfig());
        CachePolicy prior = prior(ctx, "cache policy", cloudFrontService::getCachePolicy, NO_SUCH_CACHE_POLICY);
        CachePolicy provisioned = prior == null
                ? cloudFrontService.createCachePolicy(policy)
                : cloudFrontService.updateCachePolicy(prior.getId(), prior.getEtag(), policy);
        expose(r, provisioned.getId(), provisioned.getLastModifiedTime());
    }

    private void provisionOriginRequestPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        JsonNode config = requireConfig(ORIGIN_REQUEST_POLICY, "OriginRequestPolicyConfig", props, ctx);
        OriginRequestPolicy policy = new OriginRequestPolicy();
        policy.setName(text(config, "Name"));
        policy.setComment(text(config, "Comment"));
        policy.setConfig(toConfigMap(config));
        OriginRequestPolicy prior = prior(ctx, "origin request policy",
                cloudFrontService::getOriginRequestPolicy, NO_SUCH_ORIGIN_REQUEST_POLICY);
        OriginRequestPolicy provisioned = prior == null
                ? cloudFrontService.createOriginRequestPolicy(policy)
                : cloudFrontService.updateOriginRequestPolicy(prior.getId(), prior.getEtag(), policy);
        expose(r, provisioned.getId(), provisioned.getLastModifiedTime());
    }

    private void provisionOriginAccessControl(StackResource r, JsonNode props, ProvisionContext ctx) {
        JsonNode config = requireConfig(ORIGIN_ACCESS_CONTROL, "OriginAccessControlConfig", props, ctx);
        OriginAccessControl oac = new OriginAccessControl();
        oac.setName(text(config, "Name"));
        oac.setDescription(text(config, "Description"));
        oac.setSigningBehavior(text(config, "SigningBehavior"));
        oac.setSigningProtocol(text(config, "SigningProtocol"));
        oac.setOriginAccessControlOriginType(text(config, "OriginAccessControlOriginType"));
        OriginAccessControl prior = prior(ctx, "origin access control",
                cloudFrontService::getOriginAccessControl, NO_SUCH_ORIGIN_ACCESS_CONTROL);
        OriginAccessControl provisioned = prior == null
                ? cloudFrontService.createOriginAccessControl(oac)
                : cloudFrontService.updateOriginAccessControl(prior.getId(), prior.getEtag(), oac);
        r.setPhysicalId(provisioned.getId());
        r.getAttributes().put("Id", provisioned.getId());
    }

    /**
     * UpdatePublicKey can only change the comment, as in the AWS API. A change of the caller
     * reference, name or encoded key fails the stack update with the service's
     * CannotChangeImmutablePublicKeyFields; it does not replace the key.
     */
    private void provisionPublicKey(StackResource r, JsonNode props, ProvisionContext ctx) {
        JsonNode config = requireConfig(PUBLIC_KEY, "PublicKeyConfig", props, ctx);
        PublicKey key = new PublicKey();
        key.setCallerReference(text(config, "CallerReference"));
        key.setName(text(config, "Name"));
        key.setEncodedKey(text(config, "EncodedKey"));
        key.setComment(text(config, "Comment"));
        PublicKey prior = prior(ctx, "public key", cloudFrontService::getPublicKey, NO_SUCH_PUBLIC_KEY);
        PublicKey provisioned = prior == null
                ? cloudFrontService.createPublicKey(key)
                : cloudFrontService.updatePublicKey(prior.getId(), prior.getEtag(), key);
        r.setPhysicalId(provisioned.getId());
        r.getAttributes().put("Id", provisioned.getId());
        r.getAttributes().put("CreatedTime",
                provisioned.getCreatedTime() == null ? "" : provisioned.getCreatedTime().toString());
    }

    private void provisionKeyGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        JsonNode config = requireConfig(KEY_GROUP, "KeyGroupConfig", props, ctx);
        KeyGroup group = new KeyGroup();
        group.setName(text(config, "Name"));
        group.setComment(text(config, "Comment"));
        group.setItems(textList(config, "Items"));
        KeyGroup prior = prior(ctx, "key group", cloudFrontService::getKeyGroup, NO_SUCH_KEY_GROUP);
        KeyGroup provisioned = prior == null
                ? cloudFrontService.createKeyGroup(group)
                : cloudFrontService.updateKeyGroup(prior.getId(), prior.getEtag(), group);
        expose(r, provisioned.getId(), provisioned.getLastModifiedTime());
    }

    /**
     * The physical id is the function ARN, the registry schema's primary identifier. {@code Name} is
     * create-only: a new name creates a new function, and {@link ReplacementCleanup} deletes the old
     * one after the update. Any other change updates the DEVELOPMENT stage in place, and
     * {@code AutoPublish: true} then publishes it to LIVE, which {@code Fn::GetAtt Stage} reports.
     * Floci has no Key Value Store, so {@code FunctionConfig.KeyValueStoreAssociations} is ignored.
     * The template's {@code FunctionCode} is the raw code text, as in the CloudFormation example
     * templates, and it is stored in the base64 form the CreateFunction API carries on the wire, so
     * {@code GetFunction} serves the template text back.
     *
     * <p>When publishing or tagging fails, a function this call created is deleted again. An
     * in-place update is not reverted: code an update published to LIVE would stay there.
     */
    private void provisionFunction(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = requireText(FUNCTION, "Name", props, ctx);
        String code = requireText(FUNCTION, "FunctionCode", props, ctx);
        JsonNode config = requireConfig(FUNCTION, "FunctionConfig", props, ctx);
        String runtime = text(config, "Runtime");
        if (runtime == null || runtime.isBlank()) {
            throw new AwsException("ValidationError", FUNCTION + " requires FunctionConfig.Runtime", 400);
        }
        if (!config.hasNonNull("Comment")) {
            throw new AwsException("ValidationError", FUNCTION + " requires FunctionConfig.Comment", 400);
        }
        boolean autoPublish = autoPublish(props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        CloudFrontFunction fn = new CloudFrontFunction();
        fn.setName(name);
        fn.setFunctionCode(Base64.getEncoder().encodeToString(code.getBytes(StandardCharsets.UTF_8)));
        fn.setComment(text(config, "Comment"));
        fn.setRuntime(runtime);

        String arn = cloudFrontService.arn("function/" + name);
        CloudFrontFunction prior = arn.equals(ctx.priorPhysicalId())
                ? prior(ctx, "function", this::developmentFunction, NO_SUCH_FUNCTION)
                : null;
        CloudFrontFunction provisioned = prior == null
                ? cloudFrontService.createFunction(fn)
                : cloudFrontService.updateFunction(name, prior.getEtag(), fn);
        try {
            if (autoPublish) {
                cloudFrontService.publishFunction(name, provisioned.getEtag());
            }
            reconcileTags(arn, tags);
        } catch (RuntimeException failure) {
            if (prior == null) {
                // The stack keeps its prior id when this resource fails, so nothing else would
                // ever delete the function created here.
                try {
                    deleteFunction(arn);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
        r.setPhysicalId(arn);
        r.getAttributes().put("FunctionARN", arn);
        r.getAttributes().put("FunctionMetadata.FunctionARN", arn);
        r.getAttributes().put("Stage", autoPublish ? "LIVE" : "DEVELOPMENT");
    }

    /** False when absent. Any value other than true or false is rejected before the service is called. */
    private static boolean autoPublish(JsonNode props, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, "AutoPublish");
        if (value == null || "false".equalsIgnoreCase(value)) {
            return false;
        }
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        throw new AwsException("ValidationError", FUNCTION + " AutoPublish must be a boolean", 400);
    }

    private CloudFrontFunction developmentFunction(String arn) {
        return cloudFrontService.describeFunction(functionName(arn), null);
    }

    private static String functionName(String arn) {
        return arn.substring(arn.lastIndexOf('/') + 1);
    }

    private void reconcileTags(String arn, Map<String, String> desired) {
        List<String> stale = ProvisionContext.staleTagKeys(cloudFrontService.listTagsForResource(arn), desired);
        if (!stale.isEmpty()) {
            cloudFrontService.untagResource(arn, stale);
        }
        if (!desired.isEmpty()) {
            cloudFrontService.tagResource(arn, desired);
        }
    }

    /**
     * Deletes the function, then the tags kept under its ARN, which the service delete leaves. The
     * tags are dropped even when the function was already deleted outside the stack, so a later
     * function with the same name does not get them.
     */
    private void deleteFunction(String arn) {
        CfnDeletes.safeDelete("function", arn,
                () -> cloudFrontService.deleteFunction(functionName(arn), developmentFunction(arn).getEtag()),
                NO_SUCH_FUNCTION);
        List<String> tagKeys = List.copyOf(cloudFrontService.listTagsForResource(arn).keySet());
        if (!tagKeys.isEmpty()) {
            cloudFrontService.untagResource(arn, tagKeys);
        }
    }

    private static void expose(StackResource r, String id, Instant lastModifiedTime) {
        r.setPhysicalId(id);
        r.getAttributes().put("Id", id);
        r.getAttributes().put("LastModifiedTime", lastModifiedTime == null ? "" : lastModifiedTime.toString());
    }

    /**
     * The prior entity on an update, or null on a create or when the record is stale: a prior id the
     * service no longer knows (the emulator restarted without persistence) is recreated rather than
     * failing the update on a policy nobody can see.
     */
    private <T> T prior(ProvisionContext ctx, String description, Function<String, T> get, String notFound) {
        if (!ctx.isUpdate() || ctx.priorPhysicalId() == null || ctx.priorPhysicalId().isBlank()) {
            return null;
        }
        return CfnLookups.findOrNull(description, ctx.priorPhysicalId(),
                () -> get.apply(ctx.priorPhysicalId()), notFound);
    }

    private static void deleteWithEtag(String description, String physicalId, Function<String, String> etagOf,
                                       BiConsumer<String, String> delete, String notFound) {
        CfnDeletes.safeDelete(description, physicalId,
                () -> delete.accept(physicalId, etagOf.apply(physicalId)), notFound);
    }

    private static JsonNode requireConfig(String type, String name, JsonNode props, ProvisionContext ctx) {
        JsonNode raw = props == null ? null : props.get(name);
        JsonNode resolved = raw == null || raw.isNull() ? null : ctx.engine().resolveNode(raw);
        if (resolved == null || !resolved.isObject()) {
            throw new AwsException("ValidationError", type + " requires " + name, 400);
        }
        return resolved;
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.get(name);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    private static List<String> textList(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || !value.isArray()) {
            return null;
        }
        List<String> list = new ArrayList<>();
        for (JsonNode element : value) {
            list.add(JsonNodes.asText(element));
        }
        return list;
    }

    private static String requireText(String type, String name, JsonNode props, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", type + " requires " + name, 400);
        }
        return value;
    }

    /**
     * The configuration blocks as the service's codec shapes them: objects to maps, arrays to lists,
     * every scalar as its text (a JSON {@code true} arrives as {@code "true"}), nulls dropped.
     */
    static Map<String, Object> toConfigMap(JsonNode config) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = config.properties().iterator(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> field = it.next();
            if (MODEL_FIELDS.contains(field.getKey())) {
                continue;
            }
            Object value = toConfigValue(field.getValue());
            if (value != null) {
                map.put(field.getKey(), value);
            }
        }
        return map;
    }

    private static Object toConfigValue(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Iterator<Map.Entry<String, JsonNode>> it = node.properties().iterator(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> field = it.next();
                Object value = toConfigValue(field.getValue());
                if (value != null) {
                    map.put(field.getKey(), value);
                }
            }
            return map;
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonNode element : node) {
                Object value = toConfigValue(element);
                if (value != null) {
                    list.add(value);
                }
            }
            return list;
        }
        return JsonNodes.asText(node);
    }

    // The distribution itself, moved out of the former CloudFormation monolith. It reads the
    // policy ids the types above hand it, which is why the two live in one provisioner.

    /**
     * Provisions an {@code AWS::CloudFront::Distribution} by translating its {@code DistributionConfig}
     * property tree into a {@link DistributionConfig} and creating or updating the distribution.
     * {@code Ref} returns the distribution id; {@code Fn::GetAtt} exposes {@code Id} and
     * {@code DomainName} (closes #1147, where {@code Fn::GetAtt DomainName} previously returned an
     * unresolved token).
     */
    private void provisionDistribution(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        JsonNode dc = props != null ? props.path("DistributionConfig") : null;
        DistributionConfig config = new DistributionConfig();
        if (dc != null && !dc.isMissingNode() && !dc.isNull()) {
            config.setEnabled(cfnBool(dc, "Enabled", engine, true));
            config.setComment(cfnText(dc, "Comment", engine));
            config.setDefaultRootObject(cfnText(dc, "DefaultRootObject", engine));
            config.setHttpVersion(cfnTextOrDefault(dc, "HttpVersion", engine, "http2"));
            config.setPriceClass(cfnTextOrDefault(dc, "PriceClass", engine, "PriceClass_All"));
            String connectionMode = cfnText(dc, "ConnectionMode", engine);
            if (!connectionMode.isEmpty()) {
                config.setConnectionMode(connectionMode);
            }
            String ipv6Enabled = cfnText(dc, "IPV6Enabled", engine);
            CloudFrontService.refuseIpv6OnAMultiTenantDistribution(connectionMode, ipv6Enabled);
            if (!ipv6Enabled.isEmpty()) {
                config.setIPV6Enabled("true".equalsIgnoreCase(ipv6Enabled));
            }
            config.setAliases(cfnStringList(dc.path("Aliases"), engine));
            config.setOrigins(cfnOrigins(dc, engine));
            config.setDefaultCacheBehavior(cfnDefaultCacheBehavior(dc.path("DefaultCacheBehavior"), engine));
            config.setCacheBehaviors(cfnCacheBehaviors(dc, engine));
            config.setCustomErrorResponses(cfnCustomErrorResponses(dc, engine));
            config.setViewerCertificate(cfnViewerCertificate(dc.path("ViewerCertificate"), engine));
            config.setTenantConfig(cfnTenantConfig(dc.path("TenantConfig"), engine));
        }

        Distribution dist = new Distribution();
        dist.setConfig(config);
        if (!ctx.isUpdate()) {
            dist = cloudFrontService.createDistribution(dist, Map.of());
        } else {
            Distribution existing = cloudFrontService.getDistribution(ctx.priorPhysicalId());
            dist = cloudFrontService.updateDistribution(
                    existing.getId(), existing.getEtag(), dist);
        }

        r.setPhysicalId(dist.getId());
        r.getAttributes().put("Id", dist.getId());
        r.getAttributes().put("DomainName", dist.getDomainName());
        r.getAttributes().put("Arn", dist.getArn());
    }

    /**
     * The template's {@code TenantConfig} under the model the REST controller stores, so the service's parameter
     * rules read a stack's parameter definitions the way they read a request's. A template with none leaves it
     * unset.
     */
    private DistributionConfig.TenantConfig cfnTenantConfig(JsonNode node, CloudFormationTemplateEngine engine) {
        // A conditional TenantConfig, or a conditional piece of it, is chosen before its shape is read.
        JsonNode resolved = node == null ? null : engine.resolveNodeOmittingNoValue(node);
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        List<DistributionConfig.ParameterDefinition> definitions = new ArrayList<>();
        for (JsonNode member : resolved.path("ParameterDefinitions")) {
            DistributionConfig.ParameterDefinitionDetails details = new DistributionConfig.ParameterDefinitionDetails();
            JsonNode schemaNode = member.path("Definition").path("StringSchema");
            if (schemaNode.isObject()) {
                DistributionConfig.StringSchema schema = new DistributionConfig.StringSchema();
                schema.setRequired(cfnBool(schemaNode, "Required", engine, false));
                schema.setComment(schemaNode.has("Comment") ? cfnText(schemaNode, "Comment", engine) : null);
                schema.setDefaultValue(schemaNode.has("DefaultValue")
                        ? cfnText(schemaNode, "DefaultValue", engine) : null);
                details.setStringSchema(schema);
            }
            DistributionConfig.ParameterDefinition definition = new DistributionConfig.ParameterDefinition();
            definition.setName(cfnText(member, "Name", engine));
            definition.setDefinition(details);
            definitions.add(definition);
        }
        DistributionConfig.TenantConfig tenantConfig = new DistributionConfig.TenantConfig();
        tenantConfig.setParameterDefinitions(definitions);
        return tenantConfig;
    }

    /**
     * The template's {@code ViewerCertificate} under the API member names the REST controller stores,
     * so the service's certificate rules read it the same way. Only members the template sets are
     * carried; a template with none leaves the config unset, which the service reads as the default
     * certificate.
     */
    private Map<String, String> cfnViewerCertificate(JsonNode node, CloudFormationTemplateEngine engine) {
        if (node == null || !node.isObject()) {
            return null;
        }
        Map<String, String> certificate = new LinkedHashMap<>();
        putIfPresent(certificate, "ACMCertificateArn", cfnText(node, "AcmCertificateArn", engine));
        putIfPresent(certificate, "IAMCertificateId", cfnText(node, "IamCertificateId", engine));
        putIfPresent(certificate, "CloudFrontDefaultCertificate",
                cfnText(node, "CloudFrontDefaultCertificate", engine).toLowerCase(Locale.ROOT));
        putIfPresent(certificate, "MinimumProtocolVersion", cfnText(node, "MinimumProtocolVersion", engine));
        putIfPresent(certificate, "SSLSupportMethod", cfnText(node, "SslSupportMethod", engine));
        return certificate.isEmpty() ? null : certificate;
    }

    private List<Origin> cfnOrigins(JsonNode dc, CloudFormationTemplateEngine engine) {
        List<Origin> origins = new ArrayList<>();
        JsonNode items = dc.path("Origins");
        if (items.isArray()) {
            for (JsonNode node : items) {
                Origin origin = new Origin();
                origin.setId(cfnText(node, "Id", engine));
                origin.setDomainName(cfnText(node, "DomainName", engine));
                String originPath = cfnText(node, "OriginPath", engine);
                if (!originPath.isEmpty()) {
                    origin.setOriginPath(originPath);
                }
                String originAccessControlId =
                        cfnText(node, "OriginAccessControlId", engine);
                if (!originAccessControlId.isEmpty()) {
                    origin.setOriginAccessControlId(originAccessControlId);
                }
                Integer connectionAttempts = cfnInt(node, "ConnectionAttempts", engine);
                if (connectionAttempts != null) {
                    origin.setConnectionAttempts(connectionAttempts);
                }
                Integer connectionTimeout = cfnInt(node, "ConnectionTimeout", engine);
                if (connectionTimeout != null) {
                    origin.setConnectionTimeout(connectionTimeout);
                }
                Integer responseCompletionTimeout = cfnInt(node, "ResponseCompletionTimeout", engine);
                if (responseCompletionTimeout != null) {
                    origin.setResponseCompletionTimeout(responseCompletionTimeout);
                }
                JsonNode originCustomHeaders = node.path("OriginCustomHeaders");
                if (originCustomHeaders.isArray()) {
                    List<Map<String, String>> customHeaders = new ArrayList<>();
                    for (JsonNode customHeader : originCustomHeaders) {
                        Map<String, String> mapped = new LinkedHashMap<>();
                        mapped.put("HeaderName", cfnText(customHeader, "HeaderName", engine));
                        mapped.put("HeaderValue", cfnText(customHeader, "HeaderValue", engine));
                        customHeaders.add(mapped);
                    }
                    origin.setCustomHeaders(customHeaders);
                }
                JsonNode s3 = node.path("S3OriginConfig");
                JsonNode custom = node.path("CustomOriginConfig");
                if (!custom.isMissingNode() && !custom.isNull()) {
                    Map<String, Object> coc = new LinkedHashMap<>();
                    coc.put("HTTPPort", cfnTextOrDefault(custom, "HTTPPort", engine, "80"));
                    coc.put("HTTPSPort", cfnTextOrDefault(custom, "HTTPSPort", engine, "443"));
                    coc.put("OriginProtocolPolicy",
                            cfnTextOrDefault(custom, "OriginProtocolPolicy", engine, "https-only"));
                    Integer originReadTimeout = cfnInt(custom, "OriginReadTimeout", engine);
                    if (originReadTimeout != null) {
                        coc.put("OriginReadTimeout", originReadTimeout);
                    }
                    Integer originKeepaliveTimeout = cfnInt(custom, "OriginKeepaliveTimeout", engine);
                    if (originKeepaliveTimeout != null) {
                        coc.put("OriginKeepaliveTimeout", originKeepaliveTimeout);
                    }
                    origin.setCustomOriginConfig(coc);
                } else {
                    // No CustomOriginConfig => S3 origin (S3OriginConfig may be present or defaulted).
                    Map<String, String> s3c = new LinkedHashMap<>();
                    s3c.put("OriginAccessIdentity",
                            s3.isMissingNode() || s3.isNull() ? "" : cfnText(s3, "OriginAccessIdentity", engine));
                    origin.setS3OriginConfig(s3c);
                }
                origins.add(origin);
            }
        }
        return origins;
    }
    private DefaultCacheBehavior cfnDefaultCacheBehavior(JsonNode node, CloudFormationTemplateEngine engine) {
        DefaultCacheBehavior dcb = new DefaultCacheBehavior();
        if (node != null && !node.isMissingNode() && !node.isNull()) {
            cfnCacheBehaviorSettings(node, dcb, engine);
        }
        return dcb;
    }
    private List<CacheBehavior> cfnCacheBehaviors(JsonNode dc, CloudFormationTemplateEngine engine) {
        List<CacheBehavior> behaviors = new ArrayList<>();
        JsonNode items = dc.path("CacheBehaviors");
        if (items.isArray()) {
            for (JsonNode node : items) {
                CacheBehavior cb = new CacheBehavior();
                cb.setPathPattern(cfnText(node, "PathPattern", engine));
                cfnCacheBehaviorSettings(node, cb, engine);
                behaviors.add(cb);
            }
        }
        return behaviors;
    }

    /**
     * The members a default and an ordered cache behavior share, under the model the REST controller
     * stores, so a stack's distribution forwards, caches and allows what a {@code CreateDistribution}
     * request with the same behavior would. A member the template leaves out stays unset, apart from
     * {@code ViewerProtocolPolicy}, which reads as {@code allow-all}.
     */
    private void cfnCacheBehaviorSettings(JsonNode node, CacheBehaviorSettings target,
                                          CloudFormationTemplateEngine engine) {
        target.setTargetOriginId(cfnText(node, "TargetOriginId", engine));
        target.setViewerProtocolPolicy(cfnTextOrDefault(node, "ViewerProtocolPolicy", engine, "allow-all"));
        target.setResponseHeadersPolicyId(cfnText(node, "ResponseHeadersPolicyId", engine));
        target.setCachePolicyId(cfnTextOrNull(node, "CachePolicyId", engine));
        target.setOriginRequestPolicyId(cfnTextOrNull(node, "OriginRequestPolicyId", engine));
        target.setFieldLevelEncryptionId(cfnTextOrNull(node, "FieldLevelEncryptionId", engine));
        target.setRealtimeLogConfigArn(cfnTextOrNull(node, "RealtimeLogConfigArn", engine));
        target.setCompress(cfnBool(node, "Compress", engine, false));
        target.setSmoothStreaming(cfnBool(node, "SmoothStreaming", engine, false));
        target.setMinTTL(cfnLong(node, "MinTTL", engine));
        target.setDefaultTTL(cfnLong(node, "DefaultTTL", engine));
        target.setMaxTTL(cfnLong(node, "MaxTTL", engine));
        List<String> allowedMethods = cfnStringList(node.path("AllowedMethods"), engine);
        if (!allowedMethods.isEmpty()) {
            target.setAllowedMethods(allowedMethods);
        }
        List<String> cachedMethods = cfnStringList(node.path("CachedMethods"), engine);
        if (!cachedMethods.isEmpty()) {
            target.setCachedMethods(cachedMethods);
        }
        List<String> trustedKeyGroups = cfnStringList(node.path("TrustedKeyGroups"), engine);
        if (!trustedKeyGroups.isEmpty()) {
            target.setTrustedKeyGroups(trustedKeyGroups);
        }
        List<Map<String, String>> functionAssociations = cfnFunctionAssociations(node, engine);
        if (!functionAssociations.isEmpty()) {
            target.setFunctionAssociations(functionAssociations);
        }
        List<Map<String, Object>> lambdaFunctionAssociations = cfnLambdaFunctionAssociations(node, engine);
        if (!lambdaFunctionAssociations.isEmpty()) {
            target.setLambdaFunctionAssociations(lambdaFunctionAssociations);
        }
        target.setForwardedValues(cfnForwardedValues(node.path("ForwardedValues"), engine));
    }

    private List<Map<String, String>> cfnFunctionAssociations(JsonNode behavior, CloudFormationTemplateEngine engine) {
        return cfnAssociations(behavior.path("FunctionAssociations"), engine, item -> {
            Map<String, String> association = new LinkedHashMap<>();
            association.put("FunctionARN", cfnText(item, "FunctionARN", engine));
            association.put("EventType", cfnText(item, "EventType", engine));
            return association;
        });
    }

    private List<Map<String, Object>> cfnLambdaFunctionAssociations(JsonNode behavior,
                                                                    CloudFormationTemplateEngine engine) {
        return cfnAssociations(behavior.path("LambdaFunctionAssociations"), engine, item -> {
            Map<String, Object> association = new LinkedHashMap<>();
            association.put("LambdaFunctionARN", cfnText(item, "LambdaFunctionARN", engine));
            association.put("EventType", cfnText(item, "EventType", engine));
            association.put("IncludeBody", cfnBool(item, "IncludeBody", engine, false));
            return association;
        });
    }

    private <T> List<T> cfnAssociations(JsonNode list, CloudFormationTemplateEngine engine,
                                        Function<JsonNode, T> toAssociation) {
        List<T> associations = new ArrayList<>();
        JsonNode items = engine.resolveNodeOmittingNoValue(list);
        if (items != null && items.isArray()) {
            for (JsonNode item : items) {
                associations.add(toAssociation.apply(item));
            }
        }
        return associations;
    }

    /**
     * A cache behavior's legacy {@code ForwardedValues} under the model the REST controller stores, which serving
     * reads and the multi-tenant rules refuse; null when the template has none.
     */
    private Map<String, Object> cfnForwardedValues(JsonNode node, CloudFormationTemplateEngine engine) {
        JsonNode resolved = node == null ? null : engine.resolveNodeOmittingNoValue(node);
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        JsonNode cookies = resolved.path("Cookies");
        String cookiesForward = cfnText(cookies, "Forward", engine);
        return CacheBehaviorSettings.forwardedValues(
                cfnBool(resolved, "QueryString", engine, false),
                cookiesForward.isEmpty() ? null : cookiesForward,
                cfnStringList(cookies.path("WhitelistedNames"), engine),
                cfnStringList(resolved.path("Headers"), engine),
                cfnStringList(resolved.path("QueryStringCacheKeys"), engine));
    }

    private List<Map<String, Object>> cfnCustomErrorResponses(JsonNode dc, CloudFormationTemplateEngine engine) {
        List<Map<String, Object>> result = new ArrayList<>();
        JsonNode items = dc.path("CustomErrorResponses");
        if (items.isArray()) {
            for (JsonNode node : items) {
                Map<String, Object> cer = new LinkedHashMap<>();
                Integer errorCode = cfnNumber(node, "ErrorCode", engine, "custom error response", Integer::valueOf);
                if (errorCode != null) {
                    cer.put("ErrorCode", errorCode.toString());
                }
                putIfPresent(cer, "ResponseCode", cfnText(node, "ResponseCode", engine));
                putIfPresent(cer, "ResponsePagePath", cfnText(node, "ResponsePagePath", engine));
                Long errorCachingMinTtl =
                        cfnNumber(node, "ErrorCachingMinTTL", engine, "custom error response", Long::valueOf);
                if (errorCachingMinTtl != null) {
                    CloudFrontService.refuseNegativeErrorCachingMinTtl(errorCachingMinTtl);
                    cer.put("ErrorCachingMinTTL", errorCachingMinTtl.toString());
                }
                result.add(cer);
            }
        }
        return result;
    }
    private static void putIfPresent(Map<String, ? super String> map, String key, String value) {
        if (value != null && !value.isEmpty()) {
            map.put(key, value);
        }
    }
    /**
     * A list property, whether the template writes it as a literal array or as an intrinsic that returns one
     * ({@code Fn::If} choosing a list, {@code Fn::Split}, a list parameter's {@code Ref}); an
     * {@code AWS::NoValue} item or branch and blank items are left out.
     */
    private List<String> cfnStringList(JsonNode node, CloudFormationTemplateEngine engine) {
        return engine.resolveStringList(node);
    }
    private String cfnText(JsonNode parent, String field, CloudFormationTemplateEngine engine) {
        return parent == null ? "" : engine.resolve(parent.path(field));
    }
    private String cfnTextOrDefault(JsonNode parent, String field, CloudFormationTemplateEngine engine,
                                    String dflt) {
        String value = cfnText(parent, field, engine);
        return value.isEmpty() ? dflt : value;
    }
    private String cfnTextOrNull(JsonNode parent, String field, CloudFormationTemplateEngine engine) {
        String value = cfnText(parent, field, engine);
        return value.isEmpty() ? null : value;
    }
    private boolean cfnBool(JsonNode parent, String field, CloudFormationTemplateEngine engine, boolean dflt) {
        String value = cfnText(parent, field, engine);
        return value.isEmpty() ? dflt : "true".equalsIgnoreCase(value);
    }

    /**
     * A template value the registry schema types as an integer. Template properties arrive as text,
     * and an uncaught {@link NumberFormatException} would surface as a 500 instead of the failed
     * validation it is. A missing or null property stays unset so the model's own default stands.
     */
    private Integer cfnInt(JsonNode parent, String field, CloudFormationTemplateEngine engine) {
        return cfnNumber(parent, field, engine, "origin", Integer::valueOf);
    }

    /** As {@link #cfnInt}, for the cache behavior TTLs, which the model holds as longs. */
    private Long cfnLong(JsonNode parent, String field, CloudFormationTemplateEngine engine) {
        return cfnNumber(parent, field, engine, "cache behavior", Long::valueOf);
    }

    private <T> T cfnNumber(JsonNode parent, String field, CloudFormationTemplateEngine engine, String block,
                            Function<String, T> parse) {
        String value = cfnText(parent, field, engine);
        if (value.isEmpty()) {
            return null;
        }
        try {
            return parse.apply(value.trim());
        } catch (NumberFormatException notAnInteger) {
            throw new AwsException("ValidationError",
                    "AWS::CloudFront::Distribution " + block + " " + field + " must be an integer, but was '"
                            + value + "'", 400);
        }
    }
}
