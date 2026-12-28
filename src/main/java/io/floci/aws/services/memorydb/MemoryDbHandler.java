package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJson11Controller;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RequestShapeCheck;
import io.floci.aws.services.memorydb.model.Acl;
import io.floci.aws.services.memorydb.model.AuthMode;
import io.floci.aws.services.memorydb.model.Cluster;
import io.floci.aws.services.memorydb.model.User;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * MemoryDB JSON 1.1 handler. Dispatched from {@link AwsJson11Controller} under the
 * {@code AmazonMemoryDB.} target prefix.
 */
@ApplicationScoped
public class MemoryDbHandler {

    private static final Logger LOG = Logger.getLogger(MemoryDbHandler.class);
    private static final String INVALID_PARAMETER = "InvalidParameterValueException";
    private static final int DEFAULT_PAGE_SIZE = 100;
    /**
     * MemoryDB's request bodies, from the vendored {@code aws/memorydb-request-shapes.json}, generated from
     * botocore's MemoryDB model by {@code tools/aws/regen_memorydb_shapes.py}. MemoryDB's own wording for a boolean
     * has not been measured, so a body is answered with {@link RequestShapeCheck#UNMEASURED_WORDING}: only a boolean
     * member's scalar is checked, and a structure, list or map of the wrong kind is refused too.
     */
    private static final RequestShapeCheck.Operations SHAPES = new RequestShapeCheck.Operations(
            "aws/memorydb-request-shapes.json", "MemoryDB request shapes", RequestShapeCheck.UNMEASURED_WORDING);

    private final MemoryDbService service;
    private final ObjectMapper objectMapper;

    @Inject
    public MemoryDbHandler(MemoryDbService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        LOG.debugv("MemoryDB action: {0}", action);
        try {
            Supplier<Response> served = switch (action) {
                case "CreateCluster" -> () -> handleCreateCluster(request, region);
                case "DescribeClusters" -> () -> handleDescribeClusters(request, region);
                case "UpdateCluster" -> () -> handleUpdateCluster(request, region);
                case "DeleteCluster" -> () -> handleDeleteCluster(request, region);
                case "CreateUser" -> () -> handleCreateUser(request, region);
                case "DescribeUsers" -> () -> handleDescribeUsers(request, region);
                case "DeleteUser" -> () -> handleDeleteUser(request, region);
                case "CreateACL" -> () -> handleCreateAcl(request, region);
                case "DescribeACLs" -> () -> handleDescribeAcls(request, region);
                case "DeleteACL" -> () -> handleDeleteAcl(request, region);
                case "ListTags" -> () -> handleListTags(request);
                case "TagResource" -> () -> handleTagResource(request);
                case "UntagResource" -> () -> handleUntagResource(request);
                default -> null;
            };
            if (served == null) {
                return Response.status(400)
                        .entity(new AwsErrorResponse("UnknownOperationException",
                                "Operation " + action + " is not supported."))
                        .build();
            }
            // A number for a boolean, which IAM gives no condition key, is refused before anything reads it.
            SHAPES.checkKnown(action, request);
            return served.get();
        } catch (AwsException e) {
            return Response.status(e.getHttpStatus())
                    .entity(new AwsErrorResponse(e.jsonType(), e.getMessage()))
                    .build();
        } catch (Exception e) {
            LOG.errorv("MemoryDB error processing action {0}: {1}", action, e.getMessage());
            return Response.status(500)
                    .entity(new AwsErrorResponse("InternalFailure", e.getMessage()))
                    .build();
        }
    }

    private Response handleCreateCluster(JsonNode request, String region) {
        Cluster spec = new Cluster();
        spec.setName(text(request, "ClusterName"));
        spec.setDescription(text(request, "Description"));
        spec.setNodeType(text(request, "NodeType"));
        if (request.hasNonNull("NumShards")) {
            spec.setNumberOfShards(JsonNodes.asInt(request.get("NumShards"), 0));
        }
        spec.setEngine(text(request, "Engine"));
        spec.setEngineVersion(text(request, "EngineVersion"));
        spec.setAclName(text(request, "ACLName"));
        // MemoryDB encrypts in transit unless the request turns it off: "Encryption in-transit [...] This is enabled
        // by default" (developer guide), as memorydb:TLSEnabled "defaults to true value if parameter is not present".
        spec.setTlsEnabled(!request.hasNonNull("TLSEnabled")
                || JsonBooleanCoercion.checked(request.path("TLSEnabled")));
        spec.setTags(parseTags(request.path("Tags")));
        Cluster created = service.createCluster(spec, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Cluster", clusterNode(created));
        return Response.ok(response).build();
    }

    private record Paging(int limit, String nextToken) { }

    private static Paging paging(JsonNode request) {
        Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", INVALID_PARAMETER);
        if (maxResults != null && maxResults < 1) {
            throw new AwsException(INVALID_PARAMETER, "MaxResults must be at least 1.", 400);
        }
        return new Paging(maxResults == null ? DEFAULT_PAGE_SIZE : Math.min(maxResults, DEFAULT_PAGE_SIZE),
                Pagination.parseNextToken(request, "NextToken", INVALID_PARAMETER));
    }

    private static <T> PaginatedResult<T> page(String operation, String region, String name, Paging paging,
                                               Collection<T> all, Function<T, String> nameOf) {
        return Pagination.paginate(new ArrayList<>(all), nameOf, paging.limit(), paging.nextToken(),
                "memorydb:" + operation + ":" + region + ":" + (name == null ? "" : name),
                token -> new AwsException(INVALID_PARAMETER, "Invalid NextToken.", 400));
    }

    private static void putNextToken(ObjectNode response, PaginatedResult<?> page) {
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
    }

    private Response handleDescribeClusters(JsonNode request, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Clusters");
        Paging paging = paging(request);
        String name = text(request, "ClusterName");
        PaginatedResult<Cluster> page = page("DescribeClusters", region, name, paging,
                service.describeClusters(name, region), Cluster::getName);
        for (Cluster cluster : page.items()) {
            arr.add(clusterNode(cluster));
        }
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleUpdateCluster(JsonNode request, String region) {
        Cluster updated = service.updateCluster(text(request, "ClusterName"), text(request, "Description"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Cluster", clusterNode(updated));
        return Response.ok(response).build();
    }

    private Response handleDeleteCluster(JsonNode request, String region) {
        Cluster deleted = service.deleteCluster(text(request, "ClusterName"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Cluster", clusterNode(deleted));
        return Response.ok(response).build();
    }

    private Response handleCreateUser(JsonNode request, String region) {
        User spec = new User();
        spec.setName(text(request, "UserName"));
        spec.setAccessString(text(request, "AccessString"));
        JsonNode authNode = request.path("AuthenticationMode");
        spec.setAuthMode(parseAuthMode(authNode));
        spec.setPasswords(parsePasswords(authNode.path("Passwords")));
        spec.setTags(parseTags(request.path("Tags")));
        User created = service.createUser(spec, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("User", userNode(created));
        return Response.ok(response).build();
    }

    private Response handleDescribeUsers(JsonNode request, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Users");
        Paging paging = paging(request);
        String name = text(request, "UserName");
        PaginatedResult<User> page = page("DescribeUsers", region, name, paging,
                service.describeUsers(name, region), User::getName);
        for (User user : page.items()) {
            arr.add(userNode(user));
        }
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleDeleteUser(JsonNode request, String region) {
        User deleted = service.deleteUser(text(request, "UserName"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("User", userNode(deleted));
        return Response.ok(response).build();
    }

    private Response handleCreateAcl(JsonNode request, String region) {
        Acl spec = new Acl();
        spec.setName(text(request, "ACLName"));
        spec.setUserNames(parseStringList(request.path("UserNames")));
        spec.setTags(parseTags(request.path("Tags")));
        Acl created = service.createAcl(spec, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ACL", aclNode(created));
        return Response.ok(response).build();
    }

    private Response handleDescribeAcls(JsonNode request, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("ACLs");
        Paging paging = paging(request);
        String name = text(request, "ACLName");
        PaginatedResult<Acl> page = page("DescribeACLs", region, name, paging,
                service.describeAcls(name, region), Acl::getName);
        for (Acl acl : page.items()) {
            arr.add(aclNode(acl));
        }
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleDeleteAcl(JsonNode request, String region) {
        Acl deleted = service.deleteAcl(text(request, "ACLName"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ACL", aclNode(deleted));
        return Response.ok(response).build();
    }

    private Response handleListTags(JsonNode request) {
        Map<String, String> tags = service.listTags(text(request, "ResourceArn"));
        return Response.ok(tagListResponse(tags)).build();
    }

    private Response handleTagResource(JsonNode request) {
        Map<String, String> tags = service.tagResource(text(request, "ResourceArn"),
                parseTags(request.path("Tags")));
        return Response.ok(tagListResponse(tags)).build();
    }

    private Response handleUntagResource(JsonNode request) {
        List<String> keys = new ArrayList<>();
        request.path("TagKeys").forEach(k -> keys.add(JsonNodes.asText(k)));
        Map<String, String> tags = service.untagResource(text(request, "ResourceArn"), keys);
        return Response.ok(tagListResponse(tags)).build();
    }

    // ──────────────────────────── Builders ────────────────────────────

    private ObjectNode clusterNode(Cluster cluster) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", cluster.getName());
        if (cluster.getDescription() != null) {
            node.put("Description", cluster.getDescription());
        }
        node.put("Status", cluster.getStatus().wireValue());
        node.put("NodeType", cluster.getNodeType());
        node.put("NumberOfShards", cluster.getNumberOfShards());
        node.put("Engine", cluster.getEngine());
        node.put("EngineVersion", cluster.getEngineVersion());
        node.put("ACLName", cluster.getAclName());
        node.put("TLSEnabled", cluster.isTlsEnabled());
        node.put("ARN", cluster.getArn());
        if (cluster.getClusterEndpoint() != null) {
            ObjectNode endpoint = node.putObject("ClusterEndpoint");
            endpoint.put("Address", cluster.getClusterEndpoint().address());
            endpoint.put("Port", cluster.getClusterEndpoint().port());
        }
        return node;
    }

    private ObjectNode userNode(User user) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", user.getName());
        node.put("Status", user.getStatus());
        if (user.getAccessString() != null) {
            node.put("AccessString", user.getAccessString());
        }
        if (user.getMinimumEngineVersion() != null) {
            node.put("MinimumEngineVersion", user.getMinimumEngineVersion());
        }
        ObjectNode authentication = node.putObject("Authentication");
        authentication.put("Type", user.getAuthMode().wireValue());
        if (user.getAuthMode() == AuthMode.PASSWORD) {
            authentication.put("PasswordCount", user.getPasswords() != null ? user.getPasswords().size() : 0);
        }
        ArrayNode aclNames = node.putArray("ACLNames");
        service.aclNamesForUser(user.getName(), user.getRegion()).forEach(aclNames::add);
        if (user.getArn() != null) {
            node.put("ARN", user.getArn());
        }
        return node;
    }

    private ObjectNode aclNode(Acl acl) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", acl.getName());
        node.put("Status", acl.getStatus());
        ArrayNode userNames = node.putArray("UserNames");
        acl.getUserNames().forEach(userNames::add);
        if (acl.getMinimumEngineVersion() != null) {
            node.put("MinimumEngineVersion", acl.getMinimumEngineVersion());
        }
        ArrayNode clustersArr = node.putArray("Clusters");
        service.clustersUsingAcl(acl.getName(), acl.getRegion()).forEach(clustersArr::add);
        if (acl.getArn() != null) {
            node.put("ARN", acl.getArn());
        }
        return node;
    }

    private ObjectNode tagListResponse(Map<String, String> tags) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("TagList");
        tags.forEach((k, v) -> {
            ObjectNode tag = objectMapper.createObjectNode();
            tag.put("Key", k);
            tag.put("Value", v);
            arr.add(tag);
        });
        return response;
    }

    // ──────────────────────────── Parsing ────────────────────────────

    private AuthMode parseAuthMode(JsonNode authNode) {
        String type = JsonNodes.asText(authNode.path("Type"), null);
        if (type == null || type.isBlank()) {
            return null;
        }
        try {
            return AuthMode.fromWire(type);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterValueException", e.getMessage(), 400);
        }
    }

    private List<String> parsePasswords(JsonNode passwordsNode) {
        return parseStringList(passwordsNode);
    }

    private List<String> parseStringList(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(n -> {
                String value = JsonNodes.asText(n, null);
                if (value != null) {
                    values.add(value);
                }
            });
        }
        return values;
    }

    private Map<String, String> parseTags(JsonNode tagsNode) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = JsonNodes.asText(tag.path("Key"), null);
                if (key != null) {
                    tags.put(key, JsonNodes.asText(tag.path("Value"), null));
                }
            }
        }
        return tags;
    }

    private String text(JsonNode request, String field) {
        JsonNode node = request.path(field);
        return node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node, null);
    }
}
