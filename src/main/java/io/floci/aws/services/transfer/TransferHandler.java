package io.floci.aws.services.transfer;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.transfer.model.HomeDirectoryMapping;
import io.floci.aws.services.transfer.model.Server;
import io.floci.aws.services.transfer.model.SshPublicKey;
import io.floci.aws.services.transfer.model.User;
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
import java.util.List;
import java.util.Map;

@ApplicationScoped
public class TransferHandler {

    private final TransferService service;
    private final ObjectMapper objectMapper;

    @Inject
    public TransferHandler(TransferService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        try {
            return switch (action) {
                case "CreateServer"       -> createServer(request, region);
                case "DescribeServer"     -> describeServer(request);
                case "DeleteServer"       -> deleteServer(request);
                case "ListServers"        -> listServers(request);
                case "StartServer"        -> startServer(request);
                case "StopServer"         -> stopServer(request);
                case "UpdateServer"       -> updateServer(request);
                case "CreateUser"         -> createUser(request, region);
                case "DescribeUser"       -> describeUser(request);
                case "DeleteUser"         -> deleteUser(request);
                case "ListUsers"          -> listUsers(request);
                case "UpdateUser"         -> updateUser(request);
                case "ImportSshPublicKey" -> importSshPublicKey(request);
                case "DeleteSshPublicKey" -> deleteSshPublicKey(request);
                case "TagResource"        -> tagResource(request);
                case "UntagResource"      -> untagResource(request);
                case "ListTagsForResource" -> listTagsForResource(request);
                default -> JsonErrorResponseUtils.createUnknownOperationErrorResponse("AmazonTransfer." + action);
            };
        } catch (AwsException e) {
            return JsonErrorResponseUtils.createErrorResponse(e);
        } catch (Exception e) {
            return JsonErrorResponseUtils.createErrorResponse(e);
        }
    }

    // ── Server handlers ───────────────────────────────────────────────────────

    private Response createServer(JsonNode req, String region) {
        String domain = textOrNull(req, "Domain");
        List<String> protocols = jsonStringList(req.path("Protocols"));
        String endpointType = textOrNull(req, "EndpointType");
        Map<String, Object> endpointDetails = jsonObjectMap(req.path("EndpointDetails"));
        String identityProviderType = textOrNull(req, "IdentityProviderType");
        Map<String, String> identityProviderDetails = jsonStringMap(req.path("IdentityProviderDetails"));
        String loggingRole = textOrNull(req, "LoggingRole");
        String securityPolicyName = textOrNull(req, "SecurityPolicyName");
        Map<String, String> tags = parseTags(req.path("Tags"));

        Server server = service.createServer(region, domain, protocols, endpointType, endpointDetails,
                identityProviderType, identityProviderDetails, loggingRole, securityPolicyName, tags);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("ServerId", server.getServerId());
        return Response.ok(resp).build();
    }

    private Response describeServer(JsonNode req) {
        String serverId = JsonNodes.asText(req.path("ServerId"));
        Server server = service.getServer(serverId);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("Server", buildServerNode(server));
        return Response.ok(resp).build();
    }

    private Response deleteServer(JsonNode req) {
        service.deleteServer(JsonNodes.asText(req.path("ServerId")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response listServers(JsonNode req) {
        String nextToken = textOrNull(req, "NextToken");
        int maxResults = JsonNodes.asInt(req.path("MaxResults"), 100);
        requirePageSize(maxResults);
        PaginatedResult<Server> page = service.listServers(nextToken, maxResults);

        ObjectNode resp = objectMapper.createObjectNode();
        ArrayNode arr = resp.putArray("Servers");
        for (Server s : page.items()) {
            arr.add(buildServerListEntry(s));
        }
        if (page.nextToken() != null) {
            resp.put("NextToken", page.nextToken());
        }
        return Response.ok(resp).build();
    }

    private Response startServer(JsonNode req) {
        service.startServer(JsonNodes.asText(req.path("ServerId")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response stopServer(JsonNode req) {
        service.stopServer(JsonNodes.asText(req.path("ServerId")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response updateServer(JsonNode req) {
        String serverId = JsonNodes.asText(req.path("ServerId"));
        List<String> protocols = jsonStringList(req.path("Protocols"));
        String endpointType = textOrNull(req, "EndpointType");
        Map<String, Object> endpointDetails = jsonObjectMap(req.path("EndpointDetails"));
        Map<String, String> identityProviderDetails = jsonStringMap(req.path("IdentityProviderDetails"));
        String loggingRole = textOrNull(req, "LoggingRole");
        String securityPolicyName = textOrNull(req, "SecurityPolicyName");

        Server server = service.updateServer(serverId, protocols, endpointType, endpointDetails,
                identityProviderDetails, loggingRole, securityPolicyName);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("ServerId", server.getServerId());
        return Response.ok(resp).build();
    }

    // ── User handlers ─────────────────────────────────────────────────────────

    private Response createUser(JsonNode req, String region) {
        String serverId = JsonNodes.asText(req.path("ServerId"));
        String userName = JsonNodes.asText(req.path("UserName"));
        String role = textOrNull(req, "Role");
        String homeDirectory = textOrNull(req, "HomeDirectory");
        String homeDirectoryType = textOrNull(req, "HomeDirectoryType");
        List<HomeDirectoryMapping> mappings = parseHomeDirectoryMappings(req.path("HomeDirectoryMappings"));
        String sshPublicKeyBody = textOrNull(req, "SshPublicKeyBody");
        Map<String, String> tags = parseTags(req.path("Tags"));

        if (userName == null || userName.isEmpty()) {
            throw new AwsException("InvalidRequestException", "UserName is required.", 400);
        }
        if (role == null || role.isEmpty()) {
            throw new AwsException("InvalidRequestException", "Role is required.", 400);
        }

        if (sshPublicKeyBody != null && sshPublicKeyBody.isBlank()) {
            throw new AwsException("InvalidRequestException",
                    "SshPublicKeyBody must not be blank.", 400);
        }

        // AWS stores the key given at creation; without this the 200 response
        // silently drops it and DescribeUser reports no keys (#11966). The
        // service attaches it before the first write, so a failed creation
        // cannot leave a keyless user blocking a retry.
        User user = service.createUser(serverId, region, userName, role, homeDirectory,
                homeDirectoryType, mappings, tags, sshPublicKeyBody);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("ServerId", serverId);
        resp.put("UserName", user.getUserName());
        return Response.ok(resp).build();
    }

    private Response describeUser(JsonNode req) {
        String serverId = JsonNodes.asText(req.path("ServerId"));
        String userName = JsonNodes.asText(req.path("UserName"));
        User user = service.getUser(serverId, userName);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("ServerId", serverId);
        resp.set("User", buildUserNode(user));
        return Response.ok(resp).build();
    }

    private Response deleteUser(JsonNode req) {
        service.deleteUser(JsonNodes.asText(req.path("ServerId")), JsonNodes.asText(req.path("UserName")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response listUsers(JsonNode req) {
        String serverId = JsonNodes.asText(req.path("ServerId"));
        String nextToken = textOrNull(req, "NextToken");
        int maxResults = JsonNodes.asInt(req.path("MaxResults"), 100);
        requirePageSize(maxResults);
        PaginatedResult<User> page = service.listUsers(serverId, nextToken, maxResults);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("ServerId", serverId);
        ArrayNode arr = resp.putArray("Users");
        for (User u : page.items()) {
            arr.add(buildUserListEntry(u));
        }
        if (page.nextToken() != null) {
            resp.put("NextToken", page.nextToken());
        }
        return Response.ok(resp).build();
    }

    private static void requirePageSize(int maxResults) {
        if (maxResults < 1 || maxResults > 1000) {
            throw new AwsException("InvalidRequestException", "MaxResults must be between 1 and 1000", 400);
        }
    }

    private Response updateUser(JsonNode req) {
        String serverId = JsonNodes.asText(req.path("ServerId"));
        String userName = JsonNodes.asText(req.path("UserName"));
        String role = textOrNull(req, "Role");
        String homeDirectory = textOrNull(req, "HomeDirectory");
        String homeDirectoryType = textOrNull(req, "HomeDirectoryType");
        List<HomeDirectoryMapping> mappings = parseHomeDirectoryMappings(req.path("HomeDirectoryMappings"));

        User user = service.updateUser(serverId, userName, role, homeDirectory, homeDirectoryType,
                mappings.isEmpty() ? null : mappings);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("ServerId", serverId);
        resp.put("UserName", user.getUserName());
        return Response.ok(resp).build();
    }

    // ── SSH key handlers ──────────────────────────────────────────────────────

    private Response importSshPublicKey(JsonNode req) {
        String serverId = JsonNodes.asText(req.path("ServerId"));
        String userName = JsonNodes.asText(req.path("UserName"));
        String body = JsonNodes.asText(req.path("SshPublicKeyBody"));

        SshPublicKey key = service.importSshPublicKey(serverId, userName, body);

        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("ServerId", serverId);
        resp.put("SshPublicKeyId", key.getSshPublicKeyId());
        resp.put("UserName", userName);
        return Response.ok(resp).build();
    }

    private Response deleteSshPublicKey(JsonNode req) {
        service.deleteSshPublicKey(
                JsonNodes.asText(req.path("ServerId")),
                JsonNodes.asText(req.path("UserName")),
                JsonNodes.asText(req.path("SshPublicKeyId")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    // ── Tag handlers ──────────────────────────────────────────────────────────

    private Response tagResource(JsonNode req) {
        String arn = JsonNodes.asText(req.path("Arn"));
        Map<String, String> tags = parseTags(req.path("Tags"));
        service.tagResource(arn, tags);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response untagResource(JsonNode req) {
        String arn = JsonNodes.asText(req.path("Arn"));
        List<String> keys = new ArrayList<>();
        req.path("TagKeys").forEach(n -> keys.add(JsonNodes.asText(n)));
        service.untagResource(arn, keys);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response listTagsForResource(JsonNode req) {
        String arn = JsonNodes.asText(req.path("Arn"));
        Map<String, String> tags = service.listTagsForResource(arn);
        ObjectNode resp = objectMapper.createObjectNode();
        resp.put("Arn", arn);
        ArrayNode arr = resp.putArray("Tags");
        tags.forEach((k, v) -> {
            ObjectNode tag = objectMapper.createObjectNode();
            tag.put("Key", k);
            tag.put("Value", v);
            arr.add(tag);
        });
        return Response.ok(resp).build();
    }

    // ── JSON builders ─────────────────────────────────────────────────────────

    private ObjectNode buildServerNode(Server s) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ServerId", s.getServerId());
        node.put("Arn", s.getArn());
        node.put("State", s.getState());
        node.put("Domain", s.getDomain());
        node.put("EndpointType", s.getEndpointType());
        node.put("IdentityProviderType", s.getIdentityProviderType());
        node.put("SecurityPolicyName", s.getSecurityPolicyName());
        node.put("HostKeyFingerprint", s.getHostKeyFingerprint());
        node.put("UserCount", service.countUsers(s.getServerId()));
        if (s.getLoggingRole() != null) {
            node.put("LoggingRole", s.getLoggingRole());
        }
        if (s.getProtocols() != null) {
            ArrayNode protocols = node.putArray("Protocols");
            s.getProtocols().forEach(protocols::add);
        }
        if (s.getEndpointDetails() != null) {
            ObjectNode endpointDetails = objectMapper.valueToTree(s.getEndpointDetails());
            endpointDetails.remove("SecurityGroupIds");
            if (s.getVpcEndpointId() != null) {
                endpointDetails.put("VpcEndpointId", s.getVpcEndpointId());
            }
            node.set("EndpointDetails", endpointDetails);
        }
        if (s.getIdentityProviderDetails() != null) {
            node.set("IdentityProviderDetails", objectMapper.valueToTree(s.getIdentityProviderDetails()));
        }
        if (s.getTags() != null && !s.getTags().isEmpty()) {
            ArrayNode tags = node.putArray("Tags");
            s.getTags().forEach((k, v) -> {
                ObjectNode tag = objectMapper.createObjectNode();
                tag.put("Key", k);
                tag.put("Value", v);
                tags.add(tag);
            });
        }
        return node;
    }

    private ObjectNode buildServerListEntry(Server s) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Arn", s.getArn());
        node.put("Domain", s.getDomain());
        node.put("EndpointType", s.getEndpointType());
        node.put("IdentityProviderType", s.getIdentityProviderType());
        node.put("ServerId", s.getServerId());
        node.put("State", s.getState());
        node.put("UserCount", service.countUsers(s.getServerId()));
        if (s.getLoggingRole() != null) {
            node.put("LoggingRole", s.getLoggingRole());
        }
        return node;
    }

    private ObjectNode buildUserNode(User u) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("UserName", u.getUserName());
        node.put("Arn", u.getArn());
        node.put("HomeDirectory", u.getHomeDirectory());
        node.put("HomeDirectoryType", u.getHomeDirectoryType());
        if (u.getRole() != null) node.put("Role", u.getRole());
        if (u.getHomeDirectoryMappings() != null && !u.getHomeDirectoryMappings().isEmpty()) {
            ArrayNode arr = node.putArray("HomeDirectoryMappings");
            for (HomeDirectoryMapping m : u.getHomeDirectoryMappings()) {
                ObjectNode entry = objectMapper.createObjectNode();
                entry.put("Entry", m.getEntry());
                entry.put("Target", m.getTarget());
                arr.add(entry);
            }
        }
        ArrayNode keys = node.putArray("SshPublicKeys");
        if (u.getSshPublicKeys() != null) {
            for (SshPublicKey k : u.getSshPublicKeys()) {
                ObjectNode kNode = objectMapper.createObjectNode();
                kNode.put("SshPublicKeyId", k.getSshPublicKeyId());
                kNode.put("SshPublicKeyBody", k.getSshPublicKeyBody());
                if (k.getDateImported() != null) {
                    kNode.put("DateImported", EpochSeconds.fromInstant(k.getDateImported()));
                }
                keys.add(kNode);
            }
        }
        if (u.getTags() != null && !u.getTags().isEmpty()) {
            ArrayNode tags = node.putArray("Tags");
            u.getTags().forEach((k, v) -> {
                ObjectNode tag = objectMapper.createObjectNode();
                tag.put("Key", k);
                tag.put("Value", v);
                tags.add(tag);
            });
        }
        return node;
    }

    private ObjectNode buildUserListEntry(User u) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("UserName", u.getUserName());
        node.put("Arn", u.getArn());
        node.put("HomeDirectory", u.getHomeDirectory());
        node.put("HomeDirectoryType", u.getHomeDirectoryType());
        if (u.getRole() != null) node.put("Role", u.getRole());
        node.put("SshPublicKeyCount", u.getSshPublicKeys() != null ? u.getSshPublicKeys().size() : 0);
        return node;
    }

    // ── Parsing helpers ───────────────────────────────────────────────────────

    private String textOrNull(JsonNode node, String field) {
        JsonNode child = node.path(field);
        return child.isMissingNode() || child.isNull() ? null : JsonNodes.asText(child);
    }

    private List<String> jsonStringList(JsonNode node) {
        List<String> list = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(n -> list.add(JsonNodes.asText(n)));
        }
        return list;
    }

    private Map<String, String> jsonStringMap(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        Map<String, String> map = new HashMap<>();
        if (node.isObject()) {
            node.properties().iterator().forEachRemaining(e -> map.put(e.getKey(), JsonNodes.asText(e.getValue())));
        }
        return map;
    }

    private Map<String, Object> jsonObjectMap(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            return new HashMap<>();
        }
        return objectMapper.convertValue(node, new TypeReference<Map<String, Object>>() {});
    }

    private Map<String, String> parseTags(JsonNode node) {
        Map<String, String> tags = new HashMap<>();
        if (node != null && node.isArray()) {
            node.forEach(t -> {
                String key = JsonNodes.asText(t.path("Key"), null);
                String value = JsonNodes.asText(t.path("Value"), "");
                if (key != null) tags.put(key, value);
            });
        }
        return tags;
    }

    private List<HomeDirectoryMapping> parseHomeDirectoryMappings(JsonNode node) {
        List<HomeDirectoryMapping> list = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(m -> {
                String entry = JsonNodes.asText(m.path("Entry"), null);
                String target = JsonNodes.asText(m.path("Target"), null);
                if (entry != null && target != null) {
                    list.add(new HomeDirectoryMapping(entry, target));
                }
            });
        }
        return list;
    }
}
