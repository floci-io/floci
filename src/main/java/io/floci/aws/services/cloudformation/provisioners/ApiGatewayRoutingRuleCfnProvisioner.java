package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsArnUtils.Arn;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.RoutingRule;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** API Gateway routing rules addressed by their registry primary identifier, RoutingRuleArn. */
@ApplicationScoped
public class ApiGatewayRoutingRuleCfnProvisioner implements CfnSnapshotUndo {

    public static final String TYPE = "AWS::ApiGatewayV2::RoutingRule";
    private static final String SNAPSHOT = "__FlociApiGatewayRoutingRuleUpdateSnapshot";
    private static final Pattern DOMAIN_RESOURCE = Pattern.compile("/domainnames/([^/+]+)(?:\\+([^/+]+))?");
    private static final Pattern RULE_RESOURCE = Pattern.compile("(/domainnames/[^/]+)/routingrules/([^/]+)");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<Map<String, Object>> BODY = new TypeReference<>() {};

    private final ApiGatewayService apiGateway;

    @Inject
    public ApiGatewayRoutingRuleCfnProvisioner(ApiGatewayService apiGateway) {
        this.apiGateway = apiGateway;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        CfnExceptions.refuseReadOnly(properties, List.of("RoutingRuleArn", "RoutingRuleId"));
        String region = ctx.region();
        String domainNameArn = ctx.resolveRequired(properties, "DomainNameArn", TYPE);
        Arn arn = apiGatewayArn(region, domainNameArn);
        if (!arn.accountId().isEmpty() && !ctx.accountId().equals(arn.accountId())) {
            throw new AwsException("InvalidRequest", "DomainNameArn belongs to another account.", 400);
        }
        Domain domain = domainResource(arn.resource());

        ObjectNode body = MAPPER.createObjectNode();
        Integer priority = ctx.resolveOptionalInt(properties, "Priority");
        if (priority == null) {
            throw new AwsException("InvalidRequest", "Priority is required.", 400);
        }
        body.put("priority", priority);
        body.set("actions", convertKeys(ctx.resolvedProperty(properties, "Actions"), false));
        body.set("conditions", convertKeys(ctx.resolvedProperty(properties, "Conditions"), false));

        String id = null;
        RoutingRule before = null;
        String prior = ctx.priorPhysicalId();
        resource.getAttributes().remove(SNAPSHOT);
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(prior, resource.getAttributes())
                && domainNameArn.equals(resource.getAttributes().get("DomainNameArn"))) {
            id = address(region, prior).id();
            before = apiGateway.getRoutingRule(region, domain.name(), domain.id(), id);
        }
        RoutingRule rule = apiGateway.putRoutingRule(region, domain.name(), domain.id(), id,
                MAPPER.convertValue(body, BODY));
        if (before != null) {
            resource.getAttributes().put(SNAPSHOT, snapshot(region, before));
        }
        resource.setPhysicalId(rule.routingRuleArn());
        resource.getAttributes().put("RoutingRuleArn", rule.routingRuleArn());
        resource.getAttributes().put("RoutingRuleId", rule.routingRuleId());
        resource.getAttributes().put("DomainNameArn", domainNameArn);
    }

    private static String snapshot(String region, RoutingRule rule) {
        ObjectNode state = MAPPER.createObjectNode().put("region", region).put("arn", rule.routingRuleArn());
        ObjectNode body = state.putObject("body").put("priority", rule.priority());
        body.set("actions", MAPPER.valueToTree(rule.actions()));
        body.set("conditions", MAPPER.valueToTree(rule.conditions()));
        return state.toString();
    }

    public static String resourceModel(String domainArn, RoutingRule rule) {
        ObjectNode model = (ObjectNode) convertKeys(MAPPER.valueToTree(rule), true);
        return model.put("DomainNameArn", domainArn).toString();
    }

    private static JsonNode convertKeys(JsonNode node, boolean upper) {
        if (node == null) {
            return MAPPER.getNodeFactory().nullNode();
        }
        if (node.isArray()) {
            ArrayNode array = MAPPER.createArrayNode();
            node.forEach(value -> array.add(convertKeys(value, upper)));
            return array;
        }
        if (node.isObject()) {
            ObjectNode object = MAPPER.createObjectNode();
            node.properties().forEach(entry -> {
                String key = entry.getKey();
                if (!key.isEmpty()) {
                    char first = key.charAt(0);
                    key = (upper ? Character.toUpperCase(first) : Character.toLowerCase(first)) + key.substring(1);
                }
                object.set(key, convertKeys(entry.getValue(), upper));
            });
            return object;
        }
        return node;
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = snapshot.path("region").stringValue();
        Address address = address(region, snapshot.path("arn").stringValue());
        apiGateway.putRoutingRule(region, address.domain().name(), address.domain().id(), address.id(),
                MAPPER.convertValue(snapshot.path("body"), BODY));
    }

    @Override
    public void delete(StackResource resource, String region) {
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        Address address = address(region, physicalId);
        CfnDeletes.safeDelete("API Gateway routing rule", physicalId,
                () -> apiGateway.deleteRoutingRule(region, address.domain().name(), address.domain().id(), address.id()),
                "NotFoundException");
    }

    private static Domain domainResource(String resource) {
        Matcher match = DOMAIN_RESOURCE.matcher(resource);
        if (!match.matches()) {
            throw new AwsException("InvalidRequest", "Invalid API Gateway domain name resource: " + resource, 400);
        }
        return new Domain(match.group(1), match.group(2));
    }

    /** Path members used by API Gateway's IAM resource resolver. */
    public static Map<String, String> requestMembers(String region, String domainArn, String ruleArn) {
        if (ruleArn != null) {
            Address rule = address(region, ruleArn);
            return Map.of("DomainName", domainKey(rule.domain()), "RoutingRuleId", rule.id());
        }
        return domainArn == null ? Map.of()
                : Map.of("DomainName", domainKey(domainResource(apiGatewayArn(region, domainArn).resource())));
    }

    private static String domainKey(Domain domain) {
        return domain.id() == null ? domain.name() : domain.name() + "+" + domain.id();
    }

    private static Address address(String region, String ruleArn) {
        Matcher match = RULE_RESOURCE.matcher(apiGatewayArn(region, ruleArn).resource());
        if (!match.matches()) {
            throw new AwsException("InvalidRequest", "Invalid RoutingRuleArn: " + ruleArn, 400);
        }
        return new Address(domainResource(match.group(1)), match.group(2));
    }

    private static Arn apiGatewayArn(String region, String value) {
        Arn arn = AwsArnUtils.parseOrThrow(value,
                () -> new AwsException("InvalidRequest", "Invalid API Gateway ARN: " + value, 400));
        if (!"apigateway".equals(arn.service()) || !region.equals(arn.region())
                || !AwsRegions.partitionFor(region).equals(arn.partition())) {
            throw new AwsException("InvalidRequest", "Invalid API Gateway ARN: " + value, 400);
        }
        return arn;
    }

    private record Domain(String name, String id) {
    }

    private record Address(Domain domain, String id) {
    }
}
