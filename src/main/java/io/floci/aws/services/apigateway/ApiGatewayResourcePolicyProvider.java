package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;

/**
 * Supplies a REST API's resource policy to IAM policy evaluation for a call to one of its methods, owned by the
 * account the call's ARN names. API Gateway lets a policy name its own API's methods as
 * {@code execute-api:/stage/VERB/path} and writes the API's ARN in front when it attaches the policy; the stored
 * policy stays as its caller sent it, and each such {@code Resource} and {@code NotResource} is written out here, in
 * the partition, Region and account of the call being evaluated.
 *
 * <p>IoT's data plane is signed for {@code execute-api} as well, so the call has to name an {@code execute-api} ARN
 * too.
 */
@ApplicationScoped
public class ApiGatewayResourcePolicyProvider implements ResourcePolicyProvider {

    private static final Logger LOG = Logger.getLogger(ApiGatewayResourcePolicyProvider.class);
    private static final String SERVICE = "execute-api";
    private static final String SHORT_RESOURCE = SERVICE + ":/";
    private static final List<String> RESOURCE_MEMBERS = List.of("Resource", "NotResource");

    private final ApiGatewayService apiGatewayService;
    private final ObjectMapper objectMapper;

    @Inject
    public ApiGatewayResourcePolicyProvider(ApiGatewayService apiGatewayService, ObjectMapper objectMapper) {
        this.apiGatewayService = apiGatewayService;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        if (!SERVICE.equals(credentialScope)) {
            return List.of();
        }
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, SERVICE);
        if (parsed.isEmpty()) {
            return List.of();
        }
        AwsArnUtils.Arn arn = parsed.get();
        String apiId = arn.resource().split("/", 2)[0];
        return apiGatewayService.findRestApiPolicy(arn.accountId(), arn.region(), apiId)
                .map(policy -> ResourcePolicyProvider.attached(objectMapper, resourceArn, expanded(policy, arn, apiId)))
                .orElse(List.of());
    }

    /**
     * The policy with each {@code execute-api:/...} resource as the ARN it stands for under the API; the document as
     * it is when it holds none, or is no JSON the mapper reads.
     */
    private String expanded(String policy, AwsArnUtils.Arn call, String apiId) {
        try {
            JsonNode root = objectMapper.readTree(policy);
            JsonNode statements = root.path("Statement");
            boolean changed = false;
            for (JsonNode statement : statements.isArray() ? statements : List.of(statements)) {
                if (statement instanceof ObjectNode object) {
                    for (String member : RESOURCE_MEMBERS) {
                        changed |= expand(object, member, call, apiId);
                    }
                }
            }
            return changed ? objectMapper.writeValueAsString(root) : policy;
        } catch (JacksonException e) {
            LOG.debugv("The resource policy of REST API {0} in account {1}, Region {2} is no JSON the mapper reads,"
                    + " so it is evaluated as stored: {3}", apiId, call.accountId(), call.region(), e.getMessage());
            return policy;
        }
    }

    private static boolean expand(ObjectNode statement, String member, AwsArnUtils.Arn call, String apiId) {
        JsonNode value = statement.get(member);
        if (value == null) {
            return false;
        }
        if (value.isString()) {
            if (!value.asString().startsWith(SHORT_RESOURCE)) {
                return false;
            }
            statement.put(member, fullArn(value.asString(), call, apiId));
            return true;
        }
        boolean changed = false;
        if (value instanceof ArrayNode array) {
            for (int index = 0; index < array.size(); index++) {
                JsonNode entry = array.get(index);
                if (entry.isString() && entry.asString().startsWith(SHORT_RESOURCE)) {
                    array.set(index, fullArn(entry.asString(), call, apiId));
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static String fullArn(String shortResource, AwsArnUtils.Arn call, String apiId) {
        return new AwsArnUtils.Arn(call.partition(), SERVICE, call.region(), call.accountId(),
                apiId + "/" + shortResource.substring(SHORT_RESOURCE.length())).toString();
    }
}
