package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.auth.LocalAwsSigningSession;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.EndpointType;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.quarkus.vertx.http.HttpServer;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/** Regional, same-account REST API requests under the state machine's IAM execution role. */
@ApplicationScoped
public class ApiGatewayTaskInvoker {
    private static final Set<String> RESERVED_HEADERS = Set.of(
            "authorization", "connection", "content-md5", "expect", "host", "max-forwards",
            "proxy-authenticate", "server", "te", "transfer-encoding", "trailer", "upgrade", "via",
            "www-authenticate");
    private final ApiGatewayService apiGateway;
    private final IamService iam;
    private final AssumeRolePolicyEvaluator trust;
    private final LambdaTaskAuthorizer authorizer;
    private final EmulatorConfig config;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final HttpServer httpServer;

    @Inject
    public ApiGatewayTaskInvoker(ApiGatewayService apiGateway, IamService iam,
                                 AssumeRolePolicyEvaluator trust, LambdaTaskAuthorizer authorizer, EmulatorConfig config,
                                 ObjectMapper mapper, HttpServer httpServer) {
        this.apiGateway = apiGateway;
        this.iam = iam;
        this.trust = trust;
        this.authorizer = authorizer;
        this.config = config;
        this.mapper = mapper;
        this.httpServer = httpServer;
    }

    @PreDestroy
    void close() {
        http.close();
    }

    public JsonNode invoke(JsonNode input, StateMachine machine, String credentialsRoleArn) throws Exception {
        if (!"IAM_ROLE".equals(JsonNodes.asText(input.path("AuthType")))
                || !"POST".equals(JsonNodes.asText(input.path("Method")))
                || input.has("QueryParameters") || input.has("AllowNullValues")) {
            throw unsupported("only REST POST with IAM_ROLE and JSON request body is supported");
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(machine.getStateMachineArn());
        String endpoint = JsonNodes.asText(input.path("ApiEndpoint"));
        int separator = endpoint.indexOf('.');
        String apiId = separator < 0 ? "" : endpoint.substring(0, separator);
        if (!apiId.matches("[a-z0-9]+")
                || !endpoint.equals(AwsEndpoints.executeApiHost(apiId, owner.region()))) {
            throw unsupported("endpoint must be a regional execute-api hostname in the execution region");
        }
        ApiGatewayService.ApiOwner apiOwner = apiGateway.findRestApiOwner(apiId)
                .orElseThrow(() -> failure(404, "API does not exist"));
        if (!owner.accountId().equals(apiOwner.accountId()) || !owner.region().equals(apiOwner.region())) {
            throw failure(403, "API belongs to a different account or region");
        }
        RestApi api = apiGateway.getRestApi(owner.region(), apiId);
        if (api.getEndpointConfiguration() != null
                && api.getEndpointConfiguration().getTypes().contains(EndpointType.PRIVATE)) {
            throw unsupported("private APIs are not supported by this integration");
        }
        if (api.getPolicy() != null && !api.getPolicy().isBlank()) {
            throw unsupported("API resource policies are not supported by this integration");
        }
        String stage = JsonNodes.asText(input.path("Stage"));
        String path = JsonNodes.asText(input.path("Path"));
        if (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (!stage.matches("[A-Za-z0-9_-]+") || path.isBlank()
                || List.of(path.split("/", -1)).stream().anyMatch(part -> part.isEmpty()
                    || part.equals(".") || part.equals(".."))) {
            throw unsupported("a named stage and non-empty resource path are required");
        }
        String roleArn = credentialsRoleArn == null ? machine.getRoleArn() : credentialsRoleArn;
        authorize(machine, owner, credentialsRoleArn);
        AwsArnUtils.Arn roleId = AwsArnUtils.parse(roleArn);
        String roleName = roleId.resource().substring(roleId.resource().lastIndexOf('/') + 1);
        String principalId = iam.findRole(roleId.accountId(), roleName).map(IamRole::getRoleId).orElse(roleName);
        Map<String, List<String>> headers = requestHeaders(input.path("Headers"));
        headers.putIfAbsent("content-type", List.of("application/json"));
        JsonNode body = input.path("RequestBody");
        if (!body.isObject() || containsNull(body)) {
            throw unsupported("request body must be a JSON object without null values");
        }
        byte[] payload = mapper.writeValueAsBytes(body);
        List<String> length = headers.remove("content-length");
        if (length != null && !length.equals(List.of(Integer.toString(payload.length)))) {
            throw unsupported("Content-Length must match the serialized request body");
        }
        URI listener = httpServer.getLocalBaseUri();
        if (listener == null) {
            throw new AslExecutor.FailStateException("ApiGateway.IllegalStateException", "API listener is not ready");
        }
        String encodedPath = List.of(path.split("/", -1)).stream()
                .map(SigV4Canonicalization::uriEncode).collect(Collectors.joining("/"));
        URI uri = listener.resolve("/restapis/" + apiId + "/" + stage + "/_user_request_/" + encodedPath);
        String sessionName = "StepFunctions-" + UUID.randomUUID();
        try (LocalAwsSigningSession session = LocalAwsSigningSession.assumedRole(iam, roleId.accountId(), roleArn,
                sessionName, principalId + ":" + sessionName)) {
            Map<String, List<String>> signed = session.sign("POST", uri, payload, owner.region(), "execute-api", headers);
            HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
            signed.forEach((name, value) -> {
                if (!"host".equals(name)) {
                    value.forEach(item -> request.header(name, item));
                }
            });
            HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            String text = new String(response.body(), StandardCharsets.UTF_8);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw failure(response.statusCode(), text);
            }
            ObjectNode result = mapper.createObjectNode();
            result.put("StatusCode", response.statusCode());
            Response.Status status = Response.Status.fromStatusCode(response.statusCode());
            result.put("StatusText", status == null ? "" : status.getReasonPhrase());
            result.set("Headers", mapper.valueToTree(response.headers().map()));
            try {
                result.set("ResponseBody", mapper.readTree(text));
            } catch (JacksonException ignored) {
                result.put("ResponseBody", text);
            }
            return result;
        } catch (JacksonException | IOException error) {
            throw new AslExecutor.FailStateException("ApiGateway." + error.getClass().getSimpleName(),
                    "API request could not complete");
        }
    }

    /**
     * The checks Step Functions makes before it calls the API: the execution role has to be the state machine
     * account's, exist and trust Step Functions, and may have to assume the role the task's {@code Credentials} name.
     * Whether that role may invoke the API is API Gateway's to decide, on the request the task signs as it: "Step
     * Functions assumes the role of the state machine, signs the request with Signature Version 4 (SigV4), then calls
     * the API", which an {@code AWS_IAM} method authorizes as any signed request.
     */
    private void authorize(StateMachine machine, AwsArnUtils.Arn owner, String credentialsRoleArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        AwsArnUtils.Arn executionRole = AwsArnUtils.parse(machine.getRoleArn());
        if (!"iam".equals(executionRole.service()) || !executionRole.region().isEmpty()
                || !executionRole.resource().startsWith("role/")
                || !executionRole.accountId().equals(owner.accountId())
                || !executionRole.partition().equals(owner.partition())) {
            throw failure(403, "Execution role must belong to the state machine account");
        }
        String name = executionRole.resource().substring(executionRole.resource().lastIndexOf('/') + 1);
        IamRole role = iam.findRole(executionRole.accountId(), name)
                .filter(found -> IamService.roleArnMatches(machine.getRoleArn(), found))
                .orElseThrow(() -> failure(403, "Execution role does not exist"));
        if (!trust.allowsService(role, ServicePrincipals.of("states"),
                machine.getStateMachineArn(), owner.accountId())) {
            throw failure(403, "Execution role does not trust Step Functions");
        }
        if (credentialsRoleArn != null) {
            authorizer.assumeRefusal(machine.getRoleArn(), credentialsRoleArn, machine.getStateMachineArn())
                    .ifPresent(reason -> { throw new AslExecutor.FailStateException("States.Permissions", reason); });
        }
    }

    private static boolean containsNull(JsonNode value) {
        if (value.isNull()) {
            return true;
        }
        for (JsonNode child : value) {
            if (containsNull(child)) {
                return true;
            }
        }
        return false;
    }

    private static TreeMap<String, List<String>> requestHeaders(JsonNode input) {
        TreeMap<String, List<String>> result = new TreeMap<>();
        if (input.isMissingNode()) {
            return result;
        }
        if (!input.isObject()) {
            throw unsupported("headers must be an object of string arrays");
        }
        input.properties().forEach(entry -> {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            JsonNode values = entry.getValue();
            if (!entry.getKey().matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+") || isReservedDefinitionHeader(name)
                    || !values.isArray() || values.isEmpty() || result.containsKey(name)) {
                throw unsupported("header name or value is not supported");
            }
            List<String> strings = new ArrayList<>();
            for (JsonNode value : values) {
                if (!value.isString() || JsonNodes.asText(value).chars().anyMatch(ch -> ch < 32 && ch != '\t' || ch == 127 || ch > 255)) {
                    throw unsupported("header name or value is not supported");
                }
                strings.add(JsonNodes.asText(value));
            }
            result.put(name, strings);
        });
        return result;
    }

    static boolean isReservedDefinitionHeader(String lowerName) {
        return RESERVED_HEADERS.contains(lowerName) || lowerName.startsWith("x-amz-")
                || lowerName.startsWith("x-amzn-") || lowerName.startsWith("x-forwarded-");
    }

    private static AslExecutor.FailStateException failure(int status, String cause) {
        return new AslExecutor.FailStateException("ApiGateway." + status, cause);
    }

    private static AslExecutor.FailStateException unsupported(String feature) {
        return new AslExecutor.FailStateException("States.TaskFailed", "Unsupported apigateway:invoke feature: " + feature);
    }
}
