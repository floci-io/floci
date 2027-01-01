package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.dns.ClientVpcs;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.eks.model.Addon;
import io.floci.aws.services.eks.model.AssociateAccessPolicyRequest;
import io.floci.aws.services.eks.model.AssociatedAccessPolicy;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.CreateAccessEntryRequest;
import io.floci.aws.services.eks.model.CreateAddonRequest;
import io.floci.aws.services.eks.model.CreateClusterRequest;
import io.floci.aws.services.eks.model.CreateFargateProfileRequest;
import io.floci.aws.services.eks.model.CreateNodeGroupRequest;
import io.floci.aws.services.eks.model.CreatePodIdentityAssociationRequest;
import io.floci.aws.services.eks.model.FargateProfile;
import io.floci.aws.services.eks.model.KubernetesNetworkConfig;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.aws.services.eks.model.PodIdentityAssociation;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpdateAccessEntryRequest;
import io.floci.aws.services.eks.model.UpdateAddonRequest;
import io.floci.aws.services.eks.model.UpdateClusterConfigRequest;
import io.floci.aws.services.eks.model.UpdateClusterVersionRequest;
import io.floci.aws.services.eks.model.UpdateNodegroupVersionRequest;
import io.floci.aws.services.eks.model.UpdatePodIdentityAssociationRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * EKS REST-JSON controller.
 *
 * <p>
 * EKS uses standard HTTP verbs with JSON bodies - not JSON 1.1 (X-Amz-Target)
 * or Query protocol.
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class EksController {

    /**
     * A cluster access policy ARN as a path carries it, its {@code :} and {@code /} encoded or not. Only such an
     * ARN after {@code access-policies} makes a DELETE a disassociate, so an entry whose IAM path holds an
     * {@code access-policies} segment can still be deleted.
     */
    private static final String ACCESS_POLICY_ARN = "arn(?::|%3[aA])[a-z-]+(?::|%3[aA])eks(?::|%3[aA])(?::|%3[aA])"
            + "aws(?::|%3[aA])cluster-access-policy(?:/|%2[fF])[^/]+";


    private static final List<String> UPDATE_CONFIG_FAMILIES =
            List.of("resourcesVpcConfig", "logging", "accessConfig", "upgradePolicy", "deletionProtection");
    /** The members that together make one EKS Auto Mode update. */
    private static final List<String> AUTO_MODE_MEMBERS = List.of("computeConfig", "storageConfig", "kubernetesNetworkConfig");
    private static final Set<String> UPDATE_CONFIG_MEMBERS = Set.of("name", "clientRequestToken", "resourcesVpcConfig",
            "logging", "accessConfig", "upgradePolicy", "computeConfig", "storageConfig", "kubernetesNetworkConfig",
            "deletionProtection");

    private final EksService eksService;
    private final EksAccessEntryService accessEntries;
    private final EksPodIdentityAssociationService podIdentityAssociations;
    private final EksAddonService addons;
    private final ObjectMapper objectMapper;
    private final EksClusterManager clusterManager;
    private final ClientVpcs clientVpcs;

    @Inject
    public EksController(EksService eksService, EksAccessEntryService accessEntries,
                         EksPodIdentityAssociationService podIdentityAssociations,
                         EksAddonService addons, ObjectMapper objectMapper, EksClusterManager clusterManager,
                         ClientVpcs clientVpcs) {
        this.eksService = eksService;
        this.accessEntries = accessEntries;
        this.podIdentityAssociations = podIdentityAssociations;
        this.addons = addons;
        this.objectMapper = objectMapper;
        this.clusterManager = clusterManager;
        this.clientVpcs = clientVpcs;
    }

    /**
     * The body is checked against its botocore shape before it is bound, as EKS refuses a member of the wrong JSON
     * type: bound first, a number for a boolean member would reach the cluster as {@code true}. A body that passes
     * the check but still does not bind is refused the same way.
     */
    @POST
    @Path("/clusters")
    public Response createCluster(JsonNode body) {
        CreateClusterRequest request = null;
        if (body != null) {
            EksRequestShapes.check("CreateCluster", body);
            try {
                request = objectMapper.treeToValue(body, CreateClusterRequest.class);
            } catch (JacksonException e) {
                throw new AwsException("SerializationException", e.getOriginalMessage(), 400);
            }
        }
        Cluster cluster = eksService.createCluster(request, body);
        return Response.ok(Map.of("cluster", toClusterResponse(cluster))).build();
    }

    @GET
    @Path("/clusters")
    public Response listClusters(@QueryParam("maxResults") String maxResults,
                                 @QueryParam("nextToken") String nextToken,
                                 @QueryParam("include") List<String> include) {
        PaginatedResult<String> page = eksService.listClusters(
                Pagination.parseMaxResults(maxResults, "InvalidParameterException"), nextToken, include);
        return Response.ok(page.nextToken() == null ? Map.of("clusters", page.items())
                : Map.of("clusters", page.items(), "nextToken", page.nextToken())).build();
    }

    @GET
    @Path("/clusters/{name}")
    public Response describeCluster(@PathParam("name") String name) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        return Response.ok(Map.of("cluster", toClusterResponse(cluster))).build();
    }

    @DELETE
    @Path("/clusters/{name}")
    public Response deleteCluster(@PathParam("name") String name) {
        // Read before the delete: stopping the node forgets what tells whether port 443 served it.
        String named = endpointNameBeforeDelete(name);
        Cluster cluster = eksService.deleteClusterInRequestRegion(name);
        return Response.ok(Map.of("cluster", toClusterResponse(cluster, named))).build();
    }

    /**
     * The endpoint name every caller is given for the cluster about to be deleted ({@link #endpointNameForEveryCaller});
     * null when it is given none, or when the cluster can't be read.
     */
    private String endpointNameBeforeDelete(String name) {
        try {
            return endpointNameForEveryCaller(eksService.requireClusterInRequestRegion(name));
        } catch (AwsException expected) {
            // The delete looks the cluster up again and reports the same error, so no name is needed here.
            return null;
        }
    }

    /** The endpoint name every caller is given ({@link EksClusterManager#endpointNameForEveryCaller}), or null. */
    private String endpointNameForEveryCaller(Cluster cluster) {
        return clusterManager == null ? null : clusterManager.endpointNameForEveryCaller(cluster).orElse(null);
    }

    /**
     * The endpoint the current caller is given ({@link EksService#reportedEndpoint(Cluster, ClientVpc, Predicate)}):
     * the private one in the cluster's VPC, or in a VPC whose routes reach the node through a peering connection or a
     * transit gateway.
     */
    private String reportedEndpoint(Cluster cluster) {
        if (clientVpcs == null) {
            return EksService.reportedEndpoint(cluster, Optional.empty());
        }
        Optional<String> address = clientVpcs.currentRequestAddress();
        return EksService.reportedEndpoint(cluster, clientVpcs.ofCurrentRequest().orElse(null),
                caller -> address.isPresent() && eksService.reachesNodeThroughRouter(cluster, caller, address.get()));
    }

    /**
     * Sanitizes the cluster model before emitting it as an AWS API response.
     * The endpoint is the one the caller is given ({@link #reportedEndpoint(Cluster)}): the private endpoint for a
     * caller in the cluster's VPC, or in a VPC whose routes reach the node through a peering connection or a transit
     * gateway, found from the request's source address, while Floci's DNS resolves its name there.
     * explicitVersion is internal Floci metadata used for container image resolution
     * across restarts and must not be included on the wire. Clearing it on a copy
     * causes Jackson to omit the property due to @JsonInclude(NON_DEFAULT).
     */
    private Cluster toClusterResponse(Cluster stored) {
        return toClusterResponse(stored, stored == null ? null : endpointNameForEveryCaller(stored));
    }

    /** As above; {@code named} is the endpoint name every caller is given, or null for none. */
    private Cluster toClusterResponse(Cluster stored, String named) {
        Cluster cluster = stored == null ? null : EksService.withReportedDefaults(stored);
        String reported = named != null ? named
                : cluster == null || EksService.privateEndpoint(cluster).isEmpty()
                || clusterManager == null || !clusterManager.privateEndpointResolves() ? null
                : reportedEndpoint(cluster);
        if (cluster != null && reported != null && !Objects.equals(cluster.getEndpoint(), reported)) {
            cluster = cluster.copy();
            cluster.setEndpoint(reported);
        }
        if (cluster == null || (!cluster.isExplicitVersion() && cluster.getNodeInstanceType() == null
                && cluster.getNodePrivateIp() == null && cluster.getNodeSubnetId() == null
                && cluster.getNodePodPrefixes() == null
                && cluster.getClusterArgs() == null && cluster.getDefaultStorageClass() == null
                && cluster.getJoinedInstanceIds() == null && cluster.getDockerNameRegion() == null
                && cluster.getCreateRequest() == null && cluster.getClientRequestToken() == null
                && cluster.getCreatedWithAutoModeCompute() == null && cluster.getCreatorPrincipalArn() == null
                && cluster.getCreatorPrincipalId() == null)) {
            return cluster;
        }
        Cluster response = cluster.copy();
        response.setDockerNameRegion(null);
        response.setExplicitVersion(false);
        response.setNodeInstanceType(null);
        response.setNodePrivateIp(null);
        response.setNodeSubnetId(null);
        response.setNodePodPrefixes(null);
        response.setClusterArgs(null);
        response.setDefaultStorageClass(null);
        response.setJoinedInstanceIds(null);
        response.setCreateRequest(null);
        response.setClientRequestToken(null);
        response.setCreatedWithAutoModeCompute(null);
        response.setCreatorPrincipalArn(null);
        response.setCreatorPrincipalId(null);
        return response;
    }

    // Keep these concrete EKS resource paths declared explicitly so they outrank
    // the S3 catch-all route; see issue #1137.
    @POST
    @Path("/clusters/{name}/node-groups")
    public Response createNodeGroup(@PathParam("name") String name, CreateNodeGroupRequest request) {
        eksService.requireClusterInRequestRegion(name);
        Nodegroup nodeGroup = eksService.createNodeGroup(name, request);
        return Response.ok(Map.of("nodegroup", toNodegroupResponse(nodeGroup))).build();
    }

    @GET
    @Path("/clusters/{name}/node-groups")
    public Response listNodeGroups(@PathParam("name") String name,
                                   @QueryParam("maxResults") String maxResults,
                                   @QueryParam("nextToken") String nextToken) {
        eksService.requireClusterInRequestRegion(name);
        PaginatedResult<String> page = eksService.listNodeGroups(name,
                Pagination.parseMaxResults(maxResults, "InvalidParameterException"), nextToken);
        return Response.ok(page.nextToken() == null ? Map.of("nodegroups", page.items())
                : Map.of("nodegroups", page.items(), "nextToken", page.nextToken())).build();
    }

    @GET
    @Path("/clusters/{name}/node-groups/{nodegroupName}")
    public Response describeNodeGroup(@PathParam("name") String name,
            @PathParam("nodegroupName") String nodegroupName) {
        eksService.requireClusterInRequestRegion(name);
        Nodegroup nodeGroup = eksService.describeNodeGroup(name, nodegroupName);
        return Response.ok(Map.of("nodegroup", toNodegroupResponse(nodeGroup))).build();
    }

    @DELETE
    @Path("/clusters/{name}/node-groups/{nodegroupName}")
    public Response deleteNodeGroup(@PathParam("name") String name,
            @PathParam("nodegroupName") String nodegroupName) {
        eksService.requireClusterInRequestRegion(name);
        Nodegroup nodeGroup = eksService.deleteNodeGroup(name, nodegroupName);
        return Response.ok(Map.of("nodegroup", toNodegroupResponse(nodeGroup))).build();
    }

    /**
     * The node group without {@link Nodegroup#isAutoScalingGroupCreated()} and {@link Nodegroup#isBootstrapPending()},
     * which are Floci's own records.
     */
    private static Nodegroup toNodegroupResponse(Nodegroup nodeGroup) {
        if (!nodeGroup.isAutoScalingGroupCreated() && !nodeGroup.isBootstrapPending()) {
            return nodeGroup;
        }
        Nodegroup response = nodeGroup.copy();
        response.setAutoScalingGroupCreated(false);
        response.setBootstrapPending(false);
        return response;
    }

    @POST
    @Path("/clusters/{name}/fargate-profiles")
    public Response createFargateProfile(@PathParam("name") String name, CreateFargateProfileRequest request) {
        eksService.requireClusterInRequestRegion(name);
        FargateProfile profile = eksService.createFargateProfile(name, request);
        return Response.ok(Map.of("fargateProfile", profile)).build();
    }

    @GET
    @Path("/clusters/{name}/fargate-profiles")
    public Response listFargateProfiles(@PathParam("name") String name) {
        eksService.requireClusterInRequestRegion(name);
        List<String> profileNames = eksService.listFargateProfiles(name);
        return Response.ok(Map.of("fargateProfileNames", profileNames)).build();
    }

    @GET
    @Path("/clusters/{name}/fargate-profiles/{fargateProfileName}")
    public Response describeFargateProfile(@PathParam("name") String name,
            @PathParam("fargateProfileName") String fargateProfileName) {
        eksService.requireClusterInRequestRegion(name);
        FargateProfile profile = eksService.describeFargateProfile(name, fargateProfileName);
        return Response.ok(Map.of("fargateProfile", profile)).build();
    }

    @DELETE
    @Path("/clusters/{name}/fargate-profiles/{fargateProfileName}")
    public Response deleteFargateProfile(@PathParam("name") String name,
            @PathParam("fargateProfileName") String fargateProfileName) {
        eksService.requireClusterInRequestRegion(name);
        FargateProfile profile = eksService.deleteFargateProfile(name, fargateProfileName);
        return Response.ok(Map.of("fargateProfile", profile)).build();
    }

    // Read-only sub-resource lists for resources the emulator does not model. Explicit routes
    // so S3's path-style catch-all (@Path("/{bucket}/{key: .+}")) cannot swallow them
    // (issue #1754, same family as #1137): validate the cluster, then return the documented
    // empty list under each operation's model-exact result key.

    @POST
    @Path("/clusters/{name}/access-entries")
    public Response createAccessEntry(@PathParam("name") String name, CreateAccessEntryRequest request) {
        return Response.ok(Map.of("accessEntry", accessEntries.create(eksService.requireClusterInRequestRegion(name), request))).build();
    }

    @GET
    @Path("/clusters/{name}/access-entries")
    public Response listAccessEntries(@PathParam("name") String name,
                                     @QueryParam("maxResults") String maxResults,
                                     @QueryParam("nextToken") String nextToken,
                                     @QueryParam("associatedPolicyArn") String associatedPolicyArn) {
        EksAccessEntryService.Page page = accessEntries.list(eksService.requireClusterInRequestRegion(name),
                Pagination.parseMaxResults(maxResults, "InvalidParameterException"), nextToken, associatedPolicyArn);
        return Response.ok(page.nextToken() == null ? Map.of("accessEntries", page.accessEntries())
                : Map.of("accessEntries", page.accessEntries(), "nextToken", page.nextToken())).build();
    }

    @GET
    @Path("/clusters/{name}/access-entries/{principalArn: .+}")
    public Response describeAccessEntry(@PathParam("name") String name, @PathParam("principalArn") String principalArn) {
        return Response.ok(Map.of("accessEntry", accessEntries.describe(eksService.requireClusterInRequestRegion(name), principalArn))).build();
    }

    @POST
    @Path("/clusters/{name}/access-entries/{principalArn: .+}")
    public Response updateAccessEntry(@PathParam("name") String name, @PathParam("principalArn") String principalArn,
                                      UpdateAccessEntryRequest request) {
        return Response.ok(Map.of("accessEntry",
                accessEntries.update(eksService.requireClusterInRequestRegion(name), principalArn, request))).build();
    }

    @DELETE
    @Path("/clusters/{name}/access-entries/{principalArn: .+}")
    public Response deleteAccessEntry(@PathParam("name") String name, @PathParam("principalArn") String principalArn) {
        accessEntries.delete(eksService.requireClusterInRequestRegion(name), principalArn);
        return Response.ok(Map.of()).build();
    }

    @POST
    @Path("/clusters/{name}/access-entries/{principalArn: .+}/access-policies")
    public Response associateAccessPolicy(@PathParam("name") String name, @PathParam("principalArn") String principalArn,
                                          AssociateAccessPolicyRequest request) {
        AssociatedAccessPolicy policy = accessEntries.associate(eksService.requireClusterInRequestRegion(name), principalArn, request);
        return Response.ok(Map.of("clusterName", name, "principalArn", principalArn,
                "associatedAccessPolicy", policy)).build();
    }

    @GET
    @Path("/access-policies")
    public Response listAccessPolicies(@QueryParam("maxResults") String maxResults,
                                       @QueryParam("nextToken") String nextToken) {
        EksAccessEntryService.AvailablePolicyPage page = accessEntries.listAvailableAccessPolicies(
                eksService.requestPartition(), Pagination.parseMaxResults(maxResults, "InvalidParameterException"),
                nextToken);
        return Response.ok(page.nextToken() == null ? Map.of("accessPolicies", page.accessPolicies())
                : Map.of("accessPolicies", page.accessPolicies(), "nextToken", page.nextToken())).build();
    }

    @GET
    @Path("/clusters/{name}/access-entries/{principalArn: .+}/access-policies")
    public Response listAssociatedAccessPolicies(@PathParam("name") String name,
                                                 @PathParam("principalArn") String principalArn,
                                                 @QueryParam("maxResults") String maxResults,
                                                 @QueryParam("nextToken") String nextToken) {
        EksAccessEntryService.PolicyPage page = accessEntries.listAccessPolicies(eksService.requireClusterInRequestRegion(name),
                principalArn, Pagination.parseMaxResults(maxResults, "InvalidParameterException"), nextToken);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("clusterName", name);
        body.put("principalArn", principalArn);
        body.put("associatedAccessPolicies", page.associatedAccessPolicies());
        if (page.nextToken() != null) {
            body.put("nextToken", page.nextToken());
        }
        return Response.ok(body).build();
    }

    @DELETE
    @Path("/clusters/{name}/access-entries/{principalArn: .+}/access-policies/{policyArn: " + ACCESS_POLICY_ARN + "}")
    public Response disassociateAccessPolicy(@PathParam("name") String name,
                                             @PathParam("principalArn") String principalArn,
                                             @PathParam("policyArn") String policyArn) {
        accessEntries.disassociate(eksService.requireClusterInRequestRegion(name), principalArn, policyArn);
        return Response.ok(Map.of()).build();
    }

    @POST
    @Path("/clusters/{name}/addons")
    public Response createAddon(@PathParam("name") String name, CreateAddonRequest request) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        Addon addon = addons.create(cluster, request);
        // After the add-on is stored and outside the add-on service's lock: the node is changed by an exec.
        if (isPodIdentityAgent(addon)) {
            clusterManager.podIdentityAgentChanged(cluster);
        }
        if (isVpcCni(addon) && clusterManager.vpcCniChanged(cluster)) {
            // As on AWS: CREATING until the node serves the ENIConfig kind; DescribeAddon, which clients poll, moves it
            addon = addons.transition(cluster, addon.addonName(), "ACTIVE", "CREATING").orElse(addon);
        }
        return Response.ok(Map.of("addon", addon)).build();
    }

    @GET
    @Path("/clusters/{name}/addons")
    public Response listAddons(@PathParam("name") String name,
                               @QueryParam("maxResults") String maxResults,
                               @QueryParam("nextToken") String nextToken) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        EksAddonService.AddonNamesPage page = addons.list(cluster,
                Pagination.parseMaxResults(maxResults, "InvalidParameterException"), nextToken);
        return Response.ok(page.nextToken() == null
                ? Map.of("addons", page.addons())
                : Map.of("addons", page.addons(), "nextToken", page.nextToken())).build();
    }

    @GET
    @Path("/clusters/{name}/addons/{addonName}")
    public Response describeAddon(@PathParam("name") String name,
                                  @PathParam("addonName") String addonName) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        Addon addon = addons.describe(cluster, addonName);
        if (isVpcCni(addon) && "CREATING".equals(addon.status()) && clusterManager.vpcCniKindServed(cluster)) {
            addon = addons.transition(cluster, addon.addonName(), "CREATING", "ACTIVE").orElse(addon);
        }
        return Response.ok(Map.of("addon", addon)).build();
    }

    @POST
    @Path("/clusters/{name}/addons/{addonName}/update")
    public Response updateAddon(@PathParam("name") String name,
                                @PathParam("addonName") String addonName,
                                UpdateAddonRequest request) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        Update update = addons.update(cluster, addonName, request);
        return Response.ok(Map.of("update", update)).build();
    }

    /**
     * The body is checked against its botocore shape as {@link #createCluster} checks its own. A member floci does
     * not apply is refused rather than dropped. The service applies every family the request names; this endpoint
     * refuses more than one, as EKS does.
     */
    @POST
    @Path("/clusters/{name}/update-config")
    public Response updateClusterConfig(@PathParam("name") String name, JsonNode body) {
        UpdateClusterConfigRequest request = null;
        if (body != null) {
            EksRequestShapes.check("UpdateClusterConfig", body);
            for (String member : body.propertyNames()) {
                if (!UPDATE_CONFIG_MEMBERS.contains(member)) {
                    throw new AwsException("InvalidParameterException",
                            "Floci does not support updating " + member + " through UpdateClusterConfig yet", 400);
                }
            }
            JsonNode network = body.path("kubernetesNetworkConfig");
            for (String member : network.propertyNames()) {
                // The Terraform AWS provider sends the cluster's current ipFamily and serviceIpv4Cidr with
                // elasticLoadBalancing, as EKS accepts them unchanged; only a change is one Floci doesn't apply.
                if (!"elasticLoadBalancing".equals(member)
                        && !unchangedNetworkMember(name, member, network.get(member))) {
                    throw new AwsException("InvalidParameterException",
                            "Floci does not support updating kubernetesNetworkConfig." + member
                                    + " through UpdateClusterConfig yet", 400);
                }
            }
            for (String member : network.path("elasticLoadBalancing").propertyNames()) {
                if (!"enabled".equals(member)) {
                    throw new AwsException("InvalidParameterException",
                            "Floci does not support updating kubernetesNetworkConfig.elasticLoadBalancing." + member
                                    + " through UpdateClusterConfig yet", 400);
                }
            }
            long families = UPDATE_CONFIG_FAMILIES.stream().filter(body::has).count()
                    + (AUTO_MODE_MEMBERS.stream().anyMatch(body::has) ? 1 : 0);
            if (families > 1) {
                throw new AwsException("InvalidParameterException", "Only one type of update can be allowed.", 400);
            }
            try {
                request = objectMapper.treeToValue(body, UpdateClusterConfigRequest.class);
            } catch (JacksonException e) {
                throw new AwsException("SerializationException", e.getOriginalMessage(), 400);
            }
        }
        return Response.ok(Map.of("update", eksService.updateClusterConfig(name, request).get(0))).build();
    }

    /**
     * Whether an UpdateClusterConfig {@code kubernetesNetworkConfig} member other than {@code elasticLoadBalancing}
     * names the cluster's current value: {@code ipFamily} (case aside) or {@code serviceIpv4Cidr}.
     */
    private boolean unchangedNetworkMember(String name, String member, JsonNode value) {
        if (!value.isString()) {
            return false;
        }
        KubernetesNetworkConfig current = eksService.requireClusterInRequestRegion(name).getKubernetesNetworkConfig();
        if (current == null) {
            return false;
        }
        return switch (member) {
            case "ipFamily" -> JsonNodes.asText(value).equalsIgnoreCase(current.getIpFamily());
            case "serviceIpv4Cidr" -> JsonNodes.asText(value).equals(current.getServiceIpv4Cidr());
            default -> false;
        };
    }

    @POST
    @Path("/clusters/{name}/updates")
    public Response updateClusterVersion(@PathParam("name") String name, JsonNode body) {
        UpdateClusterVersionRequest request = null;
        if (body != null) {
            EksRequestShapes.check("UpdateClusterVersion", body);
            if (body.has("rollbackConfig")) {
                throw new AwsException("InvalidParameterException",
                        "Floci does not support rollbackConfig through UpdateClusterVersion yet", 400);
            }
            try {
                request = objectMapper.treeToValue(body, UpdateClusterVersionRequest.class);
            } catch (JacksonException e) {
                throw new AwsException("SerializationException", e.getOriginalMessage(), 400);
            }
        }
        return Response.ok(Map.of("update", eksService.updateClusterVersion(name, request))).build();
    }

    @POST
    @Path("/clusters/{name}/node-groups/{nodegroupName}/update-version")
    public Response updateNodegroupVersion(@PathParam("name") String name,
                                           @PathParam("nodegroupName") String nodegroupName, JsonNode body) {
        UpdateNodegroupVersionRequest request = null;
        if (body != null) {
            EksRequestShapes.check("UpdateNodegroupVersion", body);
            try {
                request = objectMapper.treeToValue(body, UpdateNodegroupVersionRequest.class);
            } catch (JacksonException e) {
                throw new AwsException("SerializationException", e.getOriginalMessage(), 400);
            }
        }
        return Response.ok(Map.of("update", eksService.updateNodegroupVersion(name, nodegroupName, request))).build();
    }

    @GET
    @Path("/clusters/{name}/updates")
    public Response listUpdates(@PathParam("name") String name,
                                @QueryParam("addonName") String addonName,
                                @QueryParam("nodegroupName") String nodegroupName,
                                @QueryParam("maxResults") String maxResults,
                                @QueryParam("nextToken") String nextToken) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        boolean nodegroupNamed = nodegroupName != null && !nodegroupName.isBlank();
        boolean addonNamed = addonName != null && !addonName.isBlank();
        if (nodegroupNamed && addonNamed) {
            throw new AwsException("InvalidParameterException",
                    "Only one of nodegroupName, addonName and capabilityName can be specified.", 400);
        }
        if ((nodegroupNamed && !eksService.listNodeGroups(name).contains(nodegroupName))
                || (addonNamed && !addons.hasAddon(cluster, addonName))) {
            throw new AwsException("ResourceNotFoundException", "The requested resource does not exist.", 404);
        }
        PaginatedResult<String> page = addons.listUpdateIds(cluster, addonName, nodegroupName,
                Pagination.parseMaxResults(maxResults, "InvalidParameterException"), nextToken);
        return Response.ok(page.nextToken() == null
                ? Map.of("updateIds", page.items())
                : Map.of("updateIds", page.items(), "nextToken", page.nextToken())).build();
    }

    @GET
    @Path("/clusters/{name}/updates/{updateId}")
    public Response describeUpdate(@PathParam("name") String name,
                                   @PathParam("updateId") String updateId,
                                   @QueryParam("addonName") String addonName,
                                   @QueryParam("nodegroupName") String nodegroupName) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        Update update = addons.describeUpdate(cluster, updateId, addonName, nodegroupName);
        return Response.ok(Map.of("update", update)).build();
    }

    @DELETE
    @Path("/clusters/{name}/addons/{addonName}")
    public Response deleteAddon(@PathParam("name") String name,
                                @PathParam("addonName") String addonName,
                                @QueryParam("preserve") Boolean preserve) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        Addon addon = addons.delete(cluster, addonName, Boolean.TRUE.equals(preserve));
        // With preserve, EKS leaves the add-on's software running on the cluster, and so its answers.
        if (isPodIdentityAgent(addon) && !Boolean.TRUE.equals(preserve)) {
            clusterManager.podIdentityAgentChanged(cluster);
        }
        if (isVpcCni(addon) && !Boolean.TRUE.equals(preserve)) {
            clusterManager.vpcCniChanged(cluster);
        }
        return Response.ok(Map.of("addon", addon)).build();
    }

    @GET
    @Path("/addons/supported-versions")
    public Response describeAddonVersions(@QueryParam("addonName") String addonName,
                                          @QueryParam("kubernetesVersion") String kubernetesVersion,
                                          @QueryParam("maxResults") String maxResults,
                                          @QueryParam("nextToken") String nextToken,
                                          @QueryParam("publishers") List<String> publishers,
                                          @QueryParam("types") List<String> types,
                                          @QueryParam("owners") List<String> owners) {
        EksAddonService.AddonVersionsPage page = addons.describeAddonVersions(
                addonName,
                kubernetesVersion,
                Pagination.parseMaxResults(maxResults, "InvalidParameterException"),
                nextToken,
                publishers,
                types,
                owners
        );
        return Response.ok(page.nextToken() == null
                ? Map.of("addons", page.addons())
                : Map.of("addons", page.addons(), "nextToken", page.nextToken())).build();
    }

    @GET
    @Path("/clusters/{name}/identity-provider-configs")
    public Response listIdentityProviderConfigs(@PathParam("name") String name) {
        eksService.requireClusterInRequestRegion(name);
        return Response.ok(Map.of("identityProviderConfigs", List.of())).build();
    }

    @POST
    @Path("/clusters/{name}/pod-identity-associations")
    public Response createPodIdentityAssociation(@PathParam("name") String name,
                                                 CreatePodIdentityAssociationRequest request) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        PodIdentityAssociation association = podIdentityAssociations.create(cluster, request);
        return Response.ok(Map.of("association", association)).build();
    }

    @GET
    @Path("/clusters/{name}/pod-identity-associations")
    public Response listPodIdentityAssociations(@PathParam("name") String name,
                                                @QueryParam("namespace") String namespace,
                                                @QueryParam("serviceAccount") String serviceAccount,
                                                @QueryParam("maxResults") String maxResults,
                                                @QueryParam("nextToken") String nextToken) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        EksPodIdentityAssociationService.Page page = podIdentityAssociations.list(cluster, namespace, serviceAccount,
                Pagination.parseMaxResults(maxResults, "InvalidParameterException"), nextToken);
        return Response.ok(page.nextToken() == null
                ? Map.of("associations", page.associations())
                : Map.of("associations", page.associations(), "nextToken", page.nextToken())).build();
    }

    @GET
    @Path("/clusters/{name}/pod-identity-associations/{associationId}")
    public Response describePodIdentityAssociation(@PathParam("name") String name,
                                                   @PathParam("associationId") String associationId) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        PodIdentityAssociation association = podIdentityAssociations.describe(cluster, associationId);
        return Response.ok(Map.of("association", association)).build();
    }

    @POST
    @Path("/clusters/{name}/pod-identity-associations/{associationId}")
    public Response updatePodIdentityAssociation(@PathParam("name") String name,
                                                 @PathParam("associationId") String associationId,
                                                 UpdatePodIdentityAssociationRequest request) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        PodIdentityAssociation association = podIdentityAssociations.update(cluster, associationId, request);
        return Response.ok(Map.of("association", association)).build();
    }

    @DELETE
    @Path("/clusters/{name}/pod-identity-associations/{associationId}")
    public Response deletePodIdentityAssociation(@PathParam("name") String name,
                                                 @PathParam("associationId") String associationId) {
        Cluster cluster = eksService.requireClusterInRequestRegion(name);
        PodIdentityAssociation association = podIdentityAssociations.delete(cluster, associationId);
        return Response.ok(Map.of("association", association)).build();
    }

    private static boolean isVpcCni(Addon addon) {
        return isAddon(addon, EksClusterManager.VPC_CNI_ADDON);
    }

    private static boolean isPodIdentityAgent(Addon addon) {
        return isAddon(addon, EksPodIdentityWebhook.POD_IDENTITY_ADDON);
    }

    private static boolean isAddon(Addon addon, String name) {
        return name.equalsIgnoreCase(addon.addonName());
    }
}
