package io.floci.aws.services.msk;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.msk.model.ConfigurationRevision;
import io.floci.aws.services.msk.model.ConfigurationRevisionDetail;
import io.floci.aws.services.msk.model.CreateClusterRequest;
import io.floci.aws.services.msk.model.CreateClusterV2Request;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.MskClusterPolicy;
import io.floci.aws.services.msk.model.MskConfiguration;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class MskController {

    // Fallback for clusters persisted before clusterType was stored - everything written back
    // then was provisioned, since serverless had no representation at all.
    private static final String PROVISIONED_CLUSTER_TYPE = "PROVISIONED";

    private final MskService mskService;
    private final MskScramSecretsService mskScramSecretsService;

    @Inject
    public MskController(MskService mskService, MskScramSecretsService mskScramSecretsService) {
        this.mskService = mskService;
        this.mskScramSecretsService = mskScramSecretsService;
    }

    @POST
    @Path("/v1/clusters")
    public Response createCluster(CreateClusterRequest request) {
        MskCluster cluster = mskService.createCluster(request);
        return Response.ok(Map.of("clusterArn", cluster.getClusterArn(), "clusterName", cluster.getClusterName(), "state", cluster.getState())).build();
    }

    @POST
    @Path("/api/v2/clusters")
    public Response createClusterV2(CreateClusterV2Request request) {
        MskCluster cluster = mskService.createCluster(request);
        return Response.ok(Map.of(
                "clusterArn", cluster.getClusterArn(),
                "clusterName", cluster.getClusterName(),
                "state", cluster.getState(),
                "clusterType", clusterType(cluster))).build();
    }

    @GET
    @Path("/v1/clusters")
    public Response listClusters() {
        List<Map<String, Object>> clusters = mskService.listProvisionedClusters().stream().map(this::toClusterViewV1).toList();
        return Response.ok(Map.of("clusterInfoList", clusters)).build();
    }

    @GET
    @Path("/api/v2/clusters")
    public Response listClustersV2() {
        List<Map<String, Object>> clusters = mskService.listClusters().stream().map(this::toClusterViewV2).toList();
        return Response.ok(Map.of("clusterInfoList", clusters)).build();
    }

    @GET
    @Path("/v1/clusters/{clusterArn}")
    public Response describeCluster(@PathParam("clusterArn") String clusterArn) {
        MskCluster cluster = mskService.describeClusterV1(clusterArn);
        return Response.ok(Map.of("clusterInfo", toClusterViewV1(cluster))).build();
    }

    @GET
    @Path("/api/v2/clusters/{clusterArn}")
    public Response describeClusterV2(@PathParam("clusterArn") String clusterArn) {
        MskCluster cluster = mskService.describeCluster(clusterArn);
        return Response.ok(Map.of("clusterInfo", toClusterViewV2(cluster))).build();
    }

    @DELETE
    @Path("/v1/clusters/{clusterArn}")
    public Response deleteCluster(@PathParam("clusterArn") String clusterArn) {
        mskService.deleteCluster(clusterArn);
        return Response.ok(Map.of("clusterArn", clusterArn, "state", "DELETING")).build();
    }

    @GET
    @Path("/v1/clusters/{clusterArn}/bootstrap-brokers")
    public Response getBootstrapBrokers(@PathParam("clusterArn") String clusterArn) {
        String bootstrapBrokers = mskService.getBootstrapBrokers(clusterArn);
        return Response.ok(Map.of("bootstrapBrokerString", bootstrapBrokers)).build();
    }

    @GET
    @Path("/v1/clusters/{clusterArn}/nodes")
    public Response listNodes(@PathParam("clusterArn") String clusterArn,
                              @QueryParam("maxResults") String maxResults,
                              @QueryParam("nextToken") String nextToken) {
        PaginatedResult<MskService.BrokerNode> result = mskService.listNodes(clusterArn,
                Pagination.parseMaxResults(maxResults, "BadRequestException"), nextToken);
        Map<String, Object> response = new HashMap<>();
        response.put("nodeInfoList", result.items().stream().map(this::toNodeInfo).toList());
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/v1/clusters/{clusterArn}/scram-secrets")
    public Response batchAssociateScramSecret(@PathParam("clusterArn") String clusterArn,
                                              Map<String, Object> request) {
        List<String> secretArns = request == null ? null
                : asStringList(request.get("secretArnList"), "secretArnList");
        List<Map<String, String>> unprocessedScramSecrets =
                mskScramSecretsService.batchAssociateScramSecret(clusterArn, secretArns);
        return Response.ok(Map.of("clusterArn", clusterArn, "unprocessedScramSecrets", unprocessedScramSecrets)).build();
    }

    @GET
    @Path("/v1/clusters/{clusterArn}/scram-secrets")
    public Response listScramSecrets(@PathParam("clusterArn") String clusterArn,
                                     @QueryParam("maxResults") String maxResults,
                                     @QueryParam("nextToken") String nextToken) {
        PaginatedResult<String> result = mskScramSecretsService.listScramSecrets(clusterArn,
                Pagination.parseMaxResults(maxResults, "BadRequestException"), nextToken);
        Map<String, Object> response = new HashMap<>();
        response.put("secretArnList", result.items());
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/v1/clusters/{clusterArn}/scram-secrets")
    public Response batchDisassociateScramSecret(@PathParam("clusterArn") String clusterArn,
                                                 Map<String, Object> request) {
        List<String> secretArns = request == null ? null
                : asStringList(request.get("secretArnList"), "secretArnList");
        List<Map<String, String>> unprocessedScramSecrets =
                mskScramSecretsService.batchDisassociateScramSecret(clusterArn, secretArns);
        return Response.ok(Map.of("clusterArn", clusterArn, "unprocessedScramSecrets", unprocessedScramSecrets)).build();
    }

    // ── Cluster policies ─────────────────────────────────────────────────────

    @PUT
    @Path("/v1/clusters/{clusterArn}/policy")
    public Response putClusterPolicy(@PathParam("clusterArn") String clusterArn, Map<String, Object> request) {
        String policy = request == null ? null : asString(request.get("policy"), "policy");
        String currentVersion = request == null ? null : asString(request.get("currentVersion"), "currentVersion");
        return Response.ok(Map.of("currentVersion", mskService.putClusterPolicy(clusterArn, currentVersion, policy)))
                .build();
    }

    @GET
    @Path("/v1/clusters/{clusterArn}/policy")
    public Response getClusterPolicy(@PathParam("clusterArn") String clusterArn) {
        MskClusterPolicy policy = mskService.getClusterPolicy(clusterArn);
        return Response.ok(Map.of("currentVersion", policy.getCurrentVersion(), "policy",
                mskService.policyAsKept(policy))).build();
    }

    @DELETE
    @Path("/v1/clusters/{clusterArn}/policy")
    public Response deleteClusterPolicy(@PathParam("clusterArn") String clusterArn) {
        mskService.deleteClusterPolicy(clusterArn);
        return Response.ok(Map.of()).build();
    }

    // ── Configurations ───────────────────────────────────────────────────────

    @POST
    @Path("/v1/configurations")
    public Response createConfiguration(Map<String, Object> request) {
        String name = asString(request.get("name"), "name");
        String description = asString(request.get("description"), "description");
        List<String> kafkaVersions = asStringList(request.get("kafkaVersions"), "kafkaVersions");
        String serverProperties = decodeServerProperties(asString(request.get("serverProperties"), "serverProperties"));

        MskConfiguration configuration = mskService.createConfiguration(name, description, kafkaVersions, serverProperties);
        return Response.ok(Map.of(
                "arn", configuration.getArn(),
                "name", configuration.getName(),
                "state", configuration.getState(),
                "creationTime", configuration.getCreationTime(),
                "latestRevision", configuration.getLatestRevision())).build();
    }

    @GET
    @Path("/v1/configurations")
    public Response listConfigurations(@QueryParam("maxResults") String maxResultsParam,
                                        @QueryParam("nextToken") String nextToken) {
        PaginatedResult<MskConfiguration> result = mskService.listConfigurations(
                Pagination.parseMaxResults(maxResultsParam, "BadRequestException"), nextToken);
        List<Map<String, Object>> configurations = result.items().stream()
                .map(this::toConfigurationView)
                .toList();

        Map<String, Object> response = new HashMap<>();
        response.put("configurations", configurations);
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/v1/configurations/{arn}")
    public Response describeConfiguration(@PathParam("arn") String arn) {
        MskConfiguration configuration = mskService.describeConfiguration(arn);
        return Response.ok(toConfigurationView(configuration)).build();
    }

    @DELETE
    @Path("/v1/configurations/{arn}")
    public Response deleteConfiguration(@PathParam("arn") String arn) {
        mskService.deleteConfiguration(arn);
        return Response.ok(Map.of("arn", arn, "state", "DELETING")).build();
    }

    @PUT
    @Path("/v1/configurations/{arn}")
    public Response updateConfiguration(@PathParam("arn") String arn, Map<String, Object> request) {
        String description = asString(request.get("description"), "description");
        String serverProperties = decodeServerProperties(asString(request.get("serverProperties"), "serverProperties"));

        MskConfiguration configuration = mskService.updateConfiguration(arn, description, serverProperties);
        return Response.ok(Map.of(
                "arn", configuration.getArn(),
                "latestRevision", configuration.getLatestRevision())).build();
    }

    @GET
    @Path("/v1/configurations/{arn}/revisions")
    public Response listConfigurationRevisions(@PathParam("arn") String arn,
                                                @QueryParam("maxResults") String maxResultsParam,
                                                @QueryParam("nextToken") String nextToken) {
        PaginatedResult<ConfigurationRevision> result = mskService.listConfigurationRevisions(arn,
                Pagination.parseMaxResults(maxResultsParam, "BadRequestException"), nextToken);

        Map<String, Object> response = new HashMap<>();
        response.put("revisions", result.items());
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/v1/configurations/{arn}/revisions/{revision}")
    public Response describeConfigurationRevision(@PathParam("arn") String arn,
                                                    @PathParam("revision") String revisionParam) {
        long revision = parseRevision(revisionParam);
        ConfigurationRevisionDetail detail = mskService.describeConfigurationRevision(arn, revision);

        Map<String, Object> response = new HashMap<>();
        response.put("arn", detail.getArn());
        response.put("creationTime", detail.getCreationTime());
        response.put("description", detail.getDescription() != null ? detail.getDescription() : "");
        response.put("revision", detail.getRevision());
        response.put("serverProperties",
                Base64.getEncoder().encodeToString(detail.getServerProperties().getBytes(StandardCharsets.UTF_8)));
        return Response.ok(response).build();
    }

    // The v1 ClusterInfo is flat: broker node group, encryption, client auth, monitoring and
    // logging all sit directly on the cluster object.
    //
    // Built explicitly rather than by serializing MskCluster, because that model is also the
    // persisted shape and carries internal bookkeeping (bootstrapBrokers, containerId,
    // accountId, volumeId) that must stay in the store but never reach a client.
    private Map<String, Object> toClusterViewV1(MskCluster cluster) {
        Map<String, Object> view = commonClusterFields(cluster);
        view.putAll(provisionedFields(cluster));
        return view;
    }

    // The v2 ClusterInfo is NOT the v1 shape with extra members: everything provisioned-specific
    // nests under "provisioned", and a "clusterType" discriminator selects between that and the
    // serverless shape. An AWS SDK v2 client - which is what terraform-provider-aws calls -
    // looks for these fields only there, so returning them flat leaves them invisible to it.
    private Map<String, Object> toClusterViewV2(MskCluster cluster) {
        Map<String, Object> view = commonClusterFields(cluster);
        view.put("clusterType", clusterType(cluster));
        if (mskService.isServerless(cluster)) {
            putIfPresent(view, "serverless", cluster.getServerless());
        } else {
            view.put("provisioned", provisionedFields(cluster));
        }
        return view;
    }

    private String clusterType(MskCluster cluster) {
        return cluster.getClusterType() != null ? cluster.getClusterType() : PROVISIONED_CLUSTER_TYPE;
    }

    // Members that stay top-level in both versions.
    private Map<String, Object> commonClusterFields(MskCluster cluster) {
        Map<String, Object> view = new HashMap<>();
        view.put("clusterArn", cluster.getClusterArn());
        view.put("clusterName", cluster.getClusterName());
        view.put("state", cluster.getState());
        view.put("creationTime", cluster.getCreationTime());
        view.put("currentVersion", cluster.getCurrentVersion());
        view.put("tags", cluster.getTags() != null ? cluster.getTags() : Map.of());
        return view;
    }

    // Members that are flat on v1's ClusterInfo and nested under v2's "provisioned".
    private Map<String, Object> provisionedFields(MskCluster cluster) {
        Map<String, Object> view = new HashMap<>();
        view.put("numberOfBrokerNodes", cluster.getNumberOfBrokerNodes());
        view.put("zookeeperConnectString", cluster.getZookeeperConnectString());
        view.put("currentBrokerSoftwareInfo", cluster.getCurrentBrokerSoftwareInfo());
        // Absent optional members are omitted rather than sent as null, matching AWS.
        putIfPresent(view, "brokerNodeGroupInfo", cluster.getBrokerNodeGroupInfo());
        putIfPresent(view, "encryptionInfo", cluster.getEncryptionInfo());
        putIfPresent(view, "clientAuthentication", cluster.getClientAuthentication());
        putIfPresent(view, "enhancedMonitoring", cluster.getEnhancedMonitoring());
        putIfPresent(view, "loggingInfo", cluster.getLoggingInfo());
        putIfPresent(view, "openMonitoring", cluster.getOpenMonitoring());
        putIfPresent(view, "storageMode", cluster.getStorageMode());
        putIfPresent(view, "rebalancing", cluster.getRebalancing());
        return view;
    }

    // A NodeInfo of a broker. ListNodes publishes no format for nodeARN, and Floci gives a broker no elastic network
    // interface of its own, so neither nodeARN nor attachedENIId is reported; both are optional in the shape.
    private Map<String, Object> toNodeInfo(MskService.BrokerNode node) {
        MskCluster cluster = node.cluster();
        Map<String, Object> broker = new HashMap<>();
        broker.put("brokerId", node.brokerId());
        putIfPresent(broker, "clientSubnet", node.clientSubnet());
        putIfPresent(broker, "clientVpcIpAddress", node.address());
        broker.put("endpoints", List.of(node.endpoint()));
        putIfPresent(broker, "currentBrokerSoftwareInfo", cluster.getCurrentBrokerSoftwareInfo());
        broker.put("brokerNodeType", MskBrokerAddresses.expressBrokers(cluster) ? "EXPRESS" : "STANDARD");
        Map<String, Object> info = new HashMap<>();
        info.put("addedToClusterTime", DateTimeFormatter.ISO_INSTANT.format(cluster.getCreationTime()));
        info.put("brokerNodeInfo", broker);
        putIfPresent(info, "instanceType", MskBrokerAddresses.instanceType(cluster));
        info.put("nodeType", "BROKER");
        return info;
    }

    private void putIfPresent(Map<String, Object> view, String key, Object value) {
        if (value != null) {
            view.put(key, value);
        }
    }

    // AWS's Configuration/DescribeConfigurationResponse shape never includes
    // serverProperties (that's only returned via DescribeConfigurationRevision), so build
    // an explicit view instead of serializing the model directly.
    private Map<String, Object> toConfigurationView(MskConfiguration configuration) {
        Map<String, Object> view = new HashMap<>();
        view.put("arn", configuration.getArn());
        view.put("name", configuration.getName());
        view.put("description", configuration.getDescription() != null ? configuration.getDescription() : "");
        view.put("kafkaVersions", configuration.getKafkaVersions() != null ? configuration.getKafkaVersions() : List.of());
        view.put("state", configuration.getState());
        view.put("creationTime", configuration.getCreationTime());
        view.put("latestRevision", configuration.getLatestRevision());
        return view;
    }

    // Bound as String rather than @PathParam long, matching the same reasoning as
    // maxResults: a failed path-param conversion should return an AWS-shaped 400, not
    // whatever the framework's own default handling produces.
    private long parseRevision(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new AwsException("BadRequestException", "revision must be an integer.", 400);
        }
    }

    private String decodeServerProperties(String serverPropertiesB64) {
        if (serverPropertiesB64 == null) {
            return null;
        }
        try {
            return new String(Base64.getDecoder().decode(serverPropertiesB64), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new AwsException("BadRequestException", "serverProperties must be base64-encoded.", 400);
        }
    }

    private String asString(Object value, String fieldName) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof String s)) {
            throw new AwsException("BadRequestException", fieldName + " must be a string.", 400);
        }
        return s;
    }

    private List<String> asStringList(Object value, String fieldName) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> list) || list.stream().anyMatch(item -> !(item instanceof String))) {
            throw new AwsException("BadRequestException", fieldName + " must be an array of strings.", 400);
        }
        return list.stream().map(String.class::cast).toList();
    }
}
