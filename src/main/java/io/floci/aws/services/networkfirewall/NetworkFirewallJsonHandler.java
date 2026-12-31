package io.floci.aws.services.networkfirewall;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.Pagination;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;

@ApplicationScoped
public class NetworkFirewallJsonHandler {

    private final NetworkFirewallService service;

    @Inject
    public NetworkFirewallJsonHandler(NetworkFirewallService service) {
        this.service = service;
    }

    public Response handle(String action, JsonNode request, String region, String accountId) {
        return switch (action) {
            case "CreateRuleGroup" -> ok(service.createRuleGroup(request, region, accountId));
            case "DescribeRuleGroup" -> ok(service.describeRuleGroup(
                    textOrNull(request, "RuleGroupArn"), textOrNull(request, "RuleGroupName"), region));
            case "UpdateRuleGroup" -> ok(service.updateRuleGroup(request, region));
            case "DeleteRuleGroup" -> ok(service.deleteRuleGroup(
                    textOrNull(request, "RuleGroupArn"), textOrNull(request, "RuleGroupName"), region));
            case "ListRuleGroups" -> ok(service.listRuleGroups(textOrNull(request, "Type"), region));
            case "CreateFirewallPolicy" -> ok(service.createFirewallPolicy(request, region, accountId));
            case "DescribeFirewallPolicy" -> ok(service.describeFirewallPolicy(
                    textOrNull(request, "FirewallPolicyArn"), textOrNull(request, "FirewallPolicyName"), region));
            case "UpdateFirewallPolicy" -> ok(service.updateFirewallPolicy(request, region));
            case "DeleteFirewallPolicy" -> ok(service.deleteFirewallPolicy(
                    textOrNull(request, "FirewallPolicyArn"), textOrNull(request, "FirewallPolicyName"), region));
            case "ListFirewallPolicies" -> ok(service.listFirewallPolicies(region));
            case "CreateFirewall" -> ok(service.createFirewall(request, region, accountId));
            case "DescribeFirewall" -> Response.ok(service.describeFirewall(
                    textOrNull(request, "FirewallArn"),
                    textOrNull(request, "FirewallName"),
                    region,
                    accountId)).build();
            case "DeleteFirewall" -> ok(service.deleteFirewall(
                    textOrNull(request, "FirewallArn"), textOrNull(request, "FirewallName"), region));
            case "ListFirewalls" -> ok(service.listFirewalls(request, region));
            case "UpdateFirewallDeleteProtection", "UpdateFirewallPolicyChangeProtection",
                 "UpdateSubnetChangeProtection", "UpdateAvailabilityZoneChangeProtection",
                 "UpdateFirewallDescription", "UpdateFirewallAnalysisSettings"
                    -> ok(service.updateFirewall(action, request, region, accountId));
            case "AssociateSubnets" -> ok(service.associateSubnets(request, region));
            case "DisassociateSubnets" -> ok(service.disassociateSubnets(request, region));
            case "AssociateAvailabilityZones" -> ok(service.associateAvailabilityZones(request, region));
            case "DisassociateAvailabilityZones" -> ok(service.disassociateAvailabilityZones(request, region));
            case "UpdateLoggingConfiguration" -> ok(service.putLoggingConfiguration(request, region));
            case "DescribeLoggingConfiguration" -> ok(service.describeLoggingConfiguration(
                    textOrNull(request, "FirewallArn"), textOrNull(request, "FirewallName"), region));
            case "AssociateFirewallPolicy" -> ok(service.associateFirewallPolicy(request, region, accountId));
            case "UpdateFirewallEncryptionConfiguration", "DescribeFirewallMetadata", "DescribeRuleGroupMetadata",
                 "DescribeRuleGroupSummary", "PutResourcePolicy", "DescribeResourcePolicy", "DeleteResourcePolicy"
                    -> ok(checked(action, request, region, accountId));
            case "TagResource" -> ok(service.tagResource(
                    textOrNull(request, "ResourceArn"), request.get("Tags"), region));
            case "UntagResource" -> ok(service.untagResource(
                    textOrNull(request, "ResourceArn"), request.get("TagKeys"), region));
            case "ListTagsForResource" -> ok(listTags(request, region));
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnknownOperationException",
                            "Unknown operation: NetworkFirewall_20201112." + action))
                    .build();
        };
    }

    /** The operations whose requests are checked against the vendored model first. */
    private JsonNode checked(String action, JsonNode request, String region, String accountId) {
        NetworkFirewallRequestShapes.check(action, request);
        String resourceArn = textOrNull(request, "ResourceArn");
        String ruleGroupArn = textOrNull(request, "RuleGroupArn");
        String ruleGroupName = textOrNull(request, "RuleGroupName");
        return switch (action) {
            case "UpdateFirewallEncryptionConfiguration" -> service.updateFirewall(action, request, region, accountId);
            case "DescribeFirewallMetadata" -> service.describeFirewallMetadata(
                    textOrNull(request, "FirewallArn"), region);
            case "DescribeRuleGroupMetadata" -> service.describeRuleGroupMetadata(ruleGroupArn, ruleGroupName, region);
            case "DescribeRuleGroupSummary" -> service.describeRuleGroupSummary(
                    ruleGroupArn, ruleGroupName, textOrNull(request, "Type"), region);
            case "PutResourcePolicy" -> service.putResourcePolicy(resourceArn, textOrNull(request, "Policy"), region);
            case "DescribeResourcePolicy" -> service.describeResourcePolicy(resourceArn, region);
            case "DeleteResourcePolicy" -> service.deleteResourcePolicy(resourceArn, region);
            default -> throw new IllegalStateException("No checked operation " + action);
        };
    }

    private JsonNode listTags(JsonNode request, String region) {
        NetworkFirewallRequestShapes.checkListTagsForResource(request);
        return service.listTagsForResource(textOrNull(request, "ResourceArn"),
                Pagination.parseMaxResults(request, "MaxResults", "InvalidRequestException"),
                Pagination.parseNextToken(request, "NextToken", "InvalidRequestException"), region);
    }

    private static Response ok(JsonNode entity) {
        return Response.ok(entity).build();
    }

    private static String textOrNull(JsonNode request, String field) {
        JsonNode value = request == null ? null : request.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }
}
