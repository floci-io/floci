package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.securityhub.model.SecurityHubAssociation;
import io.floci.aws.services.securityhub.model.SecurityHubAutomationRule;
import io.floci.aws.services.securityhub.model.SecurityHubInsight;
import io.floci.aws.services.securityhub.model.SecurityHubMember;
import io.floci.aws.services.securityhub.model.SecurityHubState;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class SecurityHubController {
    private final SecurityHubService securityHubService;
    private final SecurityHubFindingsService findingsService;
    private final InsightService insightService;
    private final ActionTargetService actionTargetService;
    private final AutomationRuleService automationRuleService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public SecurityHubController(SecurityHubService securityHubService, SecurityHubFindingsService findingsService,
                                 InsightService insightService, ActionTargetService actionTargetService,
                                 AutomationRuleService automationRuleService, RegionResolver regionResolver,
                                 ObjectMapper objectMapper) {
        this.securityHubService = securityHubService;
        this.findingsService = findingsService;
        this.insightService = insightService;
        this.actionTargetService = actionTargetService;
        this.automationRuleService = automationRuleService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @GET
    @Path("/organization/admin")
    public Response listOrganizationAdminAccounts(@Context HttpHeaders headers,
                                                  @QueryParam("Feature") String feature,
                                                  @QueryParam("MaxResults") String maxResultsValue,
                                                  @QueryParam("NextToken") String nextToken) {
        Integer maxResults = Pagination.parseMaxResults(maxResultsValue, "InvalidInputException");
        if (maxResults != null && maxResults > 10) {
            throw new AwsException("InvalidInputException", "MaxResults must be between 1 and 10.", 400);
        }
        if (nextToken != null && !nextToken.isBlank()) {
            throw new AwsException("InvalidInputException", "NextToken is invalid.", 400);
        }
        SecurityHubState state = securityHubService.organizationAdminState(region(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode accounts = response.putArray("AdminAccounts");
        String requestedFeature = securityHubService.normalizeFeature(feature);
        if (state.getAdminAccountId() != null && requestedFeature.equals(state.getAdminFeature())) {
            accounts.addObject()
                    .put("AccountId", state.getAdminAccountId())
                    .put("Status", "ENABLED");
        }
        response.put("Feature", requestedFeature);
        return Response.ok(response).build();
    }

    @POST
    @Path("/organization/admin/enable")
    public Response enableOrganizationAdminAccount(@Context HttpHeaders headers, String body) {
        JsonNode request = readTree(body);
        SecurityHubState state = securityHubService.enableOrganizationAdminAccount(
                region(headers), JsonNodes.asText(request.path("AdminAccountId"), null), JsonNodes.asText(request.path("Feature"), null));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("AdminAccountId", state.getAdminAccountId());
        response.put("Feature", state.getAdminFeature());
        return Response.ok(response).build();
    }

    @POST
    @Path("/organization/admin/disable")
    public Response disableOrganizationAdminAccount(@Context HttpHeaders headers, String body) {
        JsonNode request = readTree(body);
        securityHubService.disableOrganizationAdminAccount(
                region(headers), JsonNodes.asText(request.path("AdminAccountId"), null), JsonNodes.asText(request.path("Feature"), null));
        return empty();
    }

    /** CreateMembers. Macie serves POST /members too, so SecurityAdminController routes here by signing scope. */
    public Response createMembers(String region, String body) {
        List<SecurityHubService.UnprocessedAccount> unprocessed =
                securityHubService.createMembers(region, readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        unprocessedAccounts(response, unprocessed);
        return Response.ok(response).build();
    }

    /** ListMembers. Macie serves GET /members too, so SecurityAdminController routes here by signing scope. */
    public Response listMembers(String region, String onlyAssociated, String maxResults, String nextToken) {
        PaginatedResult<SecurityHubMember> page =
                securityHubService.memberPage(region, onlyAssociated, maxResults, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode members = response.putArray("Members");
        page.items().forEach(member -> members.add(member(member)));
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/members/get")
    public Response getMembers(@Context HttpHeaders headers, String body) {
        SecurityHubService.MemberLookup lookup = securityHubService.getMembers(region(headers), readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode members = response.putArray("Members");
        lookup.members().forEach(member -> members.add(member(member)));
        unprocessedAccounts(response, lookup.unprocessed());
        return Response.ok(response).build();
    }

    @POST
    @Path("/members/disassociate")
    public Response disassociateMembers(@Context HttpHeaders headers, String body) {
        securityHubService.disassociateMembers(region(headers), readTree(body));
        return empty();
    }

    @POST
    @Path("/members/delete")
    public Response deleteMembers(@Context HttpHeaders headers, String body) {
        List<SecurityHubService.UnprocessedAccount> unprocessed =
                securityHubService.deleteMembers(region(headers), readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        unprocessedAccounts(response, unprocessed);
        return Response.ok(response).build();
    }

    private ObjectNode member(SecurityHubMember member) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("AccountId", member.getAccountId());
        if (member.getEmail() != null) {
            node.put("Email", member.getEmail());
        }
        node.put("MasterId", member.getAdministratorId());
        node.put("AdministratorId", member.getAdministratorId());
        node.put("MemberStatus", member.getMemberStatus());
        if (member.getInvitedAt() != null) {
            node.put("InvitedAt", member.getInvitedAt());
        }
        node.put("UpdatedAt", member.getUpdatedAt());
        return node;
    }

    private static void unprocessedAccounts(ObjectNode response, List<SecurityHubService.UnprocessedAccount> accounts) {
        ArrayNode items = response.putArray("UnprocessedAccounts");
        for (SecurityHubService.UnprocessedAccount account : accounts) {
            items.addObject().put("AccountId", account.accountId()).put("ProcessingResult", account.processingResult());
        }
    }

    @GET
    @Path("/accounts")
    public Response describeHub(@Context HttpHeaders headers) {
        String region = region(headers);
        securityHubService.requireEnabled(region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("HubArn", securityHubService.hubArn(region));
        SecurityHubState state = securityHubService.state(region);
        response.put("AutoEnableControls", state.isAutoEnableControls());
        response.put("ControlFindingGenerator", state.getControlFindingGenerator());
        return Response.ok(response).build();
    }

    @POST
    @Path("/accounts")
    public Response enableSecurityHub(@Context HttpHeaders headers, String body) {
        securityHubService.enableSecurityHub(region(headers), readTree(body));
        return empty();
    }

    @PATCH
    @Path("/accounts")
    public Response updateSecurityHubConfiguration(@Context HttpHeaders headers, String body) {
        securityHubService.updateSecurityHubConfiguration(region(headers), readTree(body));
        return empty();
    }

    @GET
    @Path("/standards")
    public Response describeStandards(@Context HttpHeaders headers,
                                      @QueryParam("MaxResults") String maxResultsValue,
                                      @QueryParam("NextToken") String nextToken) {
        String region = region(headers);
        Integer maxResults = Pagination.parseMaxResults(maxResultsValue, "InvalidInputException");
        PaginatedResult<SecurityHubService.Standard> page =
                securityHubService.standardsPage(maxResults, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode standards = response.putArray("Standards");
        for (SecurityHubService.Standard standard : page.items()) {
            ObjectNode item = standards.addObject()
                    .put("StandardsArn", securityHubService.standardsArn(region, standard))
                    .put("Name", standard.name())
                    .put("Description", standard.name())
                    .put("EnabledByDefault", standard.enabledByDefault());
            item.putObject("StandardsManagedBy").put("Company", "AWS").put("Product", "Security Hub");
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/standards/register")
    public Response batchEnableStandards(@Context HttpHeaders headers, String body) {
        return subscriptions(securityHubService.enableStandards(region(headers), readTree(body)), "READY");
    }

    @POST
    @Path("/standards/deregister")
    public Response batchDisableStandards(@Context HttpHeaders headers, String body) {
        return subscriptions(securityHubService.disableStandards(region(headers), readTree(body)), "DELETING");
    }

    @POST
    @Path("/standards/get")
    public Response getEnabledStandards(@Context HttpHeaders headers, String body) {
        return subscriptions(securityHubService.enabledStandards(region(headers), readTree(body)), "READY");
    }

    @POST
    @Path("/findings/import")
    public Response batchImportFindings(@Context HttpHeaders headers, String body) {
        SecurityHubFindingsService.ImportResult imported = findingsService.batchImportFindings(
                region(headers), readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("SuccessCount", imported.successCount());
        response.put("FailedCount", imported.failedFindings().size());
        ArrayNode failed = response.putArray("FailedFindings");
        for (SecurityHubFindingsService.ImportFailure failure : imported.failedFindings()) {
            failed.addObject().put("Id", failure.id()).put("ErrorCode", failure.errorCode())
                    .put("ErrorMessage", failure.errorMessage());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/findings")
    public Response getFindings(@Context HttpHeaders headers, String body) {
        PaginatedResult<ObjectNode> page = findingsService.getFindings(region(headers), readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("Findings");
        page.items().forEach(items::add);
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/insights")
    public Response createInsight(@Context HttpHeaders headers, String body) {
        return named("InsightArn", insightService.create(region(headers), readTree(body)));
    }

    @POST
    @Path("/insights/get")
    public Response getInsights(@Context HttpHeaders headers, String body) {
        return page("Insights", insightService.insights(region(headers), readTree(body)),
                insight -> objectMapper.createObjectNode()
                        .put("InsightArn", insight.arn())
                        .put("Name", insight.name())
                        .put("GroupByAttribute", insight.groupByAttribute())
                        .set("Filters", insight.filters()));
    }

    @GET
    @Path("/insights/results/{insightArn: .+}")
    public Response getInsightResults(@Context HttpHeaders headers, @PathParam("insightArn") String insightArn) {
        String region = region(headers);
        SecurityHubInsight insight = insightService.forResults(region, insightArn);
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode results = response.putObject("InsightResults")
                .put("InsightArn", insight.arn())
                .put("GroupByAttribute", insight.groupByAttribute());
        ArrayNode values = results.putArray("ResultValues");
        insightService.results(region, insight).forEach(count -> values.addObject()
                .put("GroupByAttributeValue", count.value())
                .put("Count", count.findings()));
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/insights/{insightArn: .+}")
    public Response updateInsight(@Context HttpHeaders headers, @PathParam("insightArn") String insightArn,
                                  String body) {
        insightService.update(region(headers), insightArn, readTree(body));
        return emptyObject();
    }

    @DELETE
    @Path("/insights/{insightArn: .+}")
    public Response deleteInsight(@Context HttpHeaders headers, @PathParam("insightArn") String insightArn) {
        insightService.delete(region(headers), insightArn);
        return named("InsightArn", insightArn);
    }

    @POST
    @Path("/actionTargets")
    public Response createActionTarget(@Context HttpHeaders headers, String body) {
        return named("ActionTargetArn", actionTargetService.create(region(headers), readTree(body)));
    }

    @POST
    @Path("/actionTargets/get")
    public Response describeActionTargets(@Context HttpHeaders headers, String body) {
        return page("ActionTargets", actionTargetService.describe(region(headers), readTree(body)),
                target -> objectMapper.createObjectNode()
                        .put("ActionTargetArn", target.arn())
                        .put("Name", target.name())
                        .put("Description", target.description()));
    }

    @PATCH
    @Path("/actionTargets/{actionTargetArn: .+}")
    public Response updateActionTarget(@Context HttpHeaders headers,
                                       @PathParam("actionTargetArn") String actionTargetArn, String body) {
        actionTargetService.update(region(headers), actionTargetArn, readTree(body));
        return emptyObject();
    }

    @DELETE
    @Path("/actionTargets/{actionTargetArn: .+}")
    public Response deleteActionTarget(@Context HttpHeaders headers,
                                       @PathParam("actionTargetArn") String actionTargetArn) {
        actionTargetService.delete(region(headers), actionTargetArn);
        return named("ActionTargetArn", actionTargetArn);
    }

    @POST
    @Path("/automationrules/create")
    public Response createAutomationRule(@Context HttpHeaders headers, String body) {
        return named("RuleArn", automationRuleService.create(region(headers), readTree(body)));
    }

    @GET
    @Path("/automationrules/list")
    public Response listAutomationRules(@Context HttpHeaders headers, @QueryParam("MaxResults") String maxResults,
                                        @QueryParam("NextToken") String nextToken) {
        return page("AutomationRulesMetadata", automationRuleService.list(region(headers),
                Pagination.parseMaxResults(maxResults, "MaxResults", "InvalidInputException"), nextToken),
                this::automationRuleMetadata);
    }

    @POST
    @Path("/automationrules/get")
    public Response batchGetAutomationRules(@Context HttpHeaders headers, String body) {
        AutomationRuleService.Batch batch = automationRuleService.get(region(headers), readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode rules = response.putArray("Rules");
        for (SecurityHubAutomationRule rule : batch.rules()) {
            ObjectNode item = automationRuleMetadata(rule);
            item.set("Criteria", rule.criteria());
            item.set("Actions", rule.actions());
            rules.add(item);
        }
        return unprocessedRules(response, batch);
    }

    @PATCH
    @Path("/automationrules/update")
    public Response batchUpdateAutomationRules(@Context HttpHeaders headers, String body) {
        return processedRules(automationRuleService.update(region(headers), readTree(body)));
    }

    @POST
    @Path("/automationrules/delete")
    public Response batchDeleteAutomationRules(@Context HttpHeaders headers, String body) {
        return processedRules(automationRuleService.delete(region(headers), readTree(body)));
    }

    private ObjectNode automationRuleMetadata(SecurityHubAutomationRule rule) {
        return objectMapper.createObjectNode()
                .put("RuleArn", rule.arn())
                .put("RuleStatus", rule.status())
                .put("RuleOrder", rule.order())
                .put("RuleName", rule.name())
                .put("Description", rule.description())
                .put("IsTerminal", rule.terminal())
                .put("CreatedAt", rule.createdAt())
                .put("UpdatedAt", rule.updatedAt())
                .put("CreatedBy", rule.createdBy());
    }

    private Response processedRules(AutomationRuleService.Batch batch) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode processed = response.putArray("ProcessedAutomationRules");
        batch.rules().forEach(rule -> processed.add(rule.arn()));
        return unprocessedRules(response, batch);
    }

    private static Response unprocessedRules(ObjectNode response, AutomationRuleService.Batch batch) {
        ArrayNode unprocessed = response.putArray("UnprocessedAutomationRules");
        batch.unknown().forEach(arn -> unprocessed.addObject()
                .put("RuleArn", arn)
                .put("ErrorCode", 404)
                .put("ErrorMessage", "ResourceNotFoundException"));
        return Response.ok(response).build();
    }

    private Response named(String member, String arn) {
        return Response.ok(objectMapper.createObjectNode().put(member, arn)).build();
    }

    private Response emptyObject() {
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private <T> Response page(String member, PaginatedResult<T> page, Function<T, JsonNode> item) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray(member);
        page.items().forEach(entry -> items.add(item.apply(entry)));
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response subscriptions(Map<String, String> subscriptions, String status) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("StandardsSubscriptions");
        subscriptions.forEach((subscriptionArn, standardsArn) -> {
            ObjectNode item = items.addObject()
                    .put("StandardsSubscriptionArn", subscriptionArn)
                    .put("StandardsArn", standardsArn)
                    .put("StandardsStatus", status)
                    .put("StandardsControlsUpdatable", "READY_FOR_UPDATES");
            item.putObject("StandardsInput");
        });
        return Response.ok(response).build();
    }

    @GET
    @Path("/findingAggregator/list")
    public Response listFindingAggregators(@Context HttpHeaders headers,
                                           @QueryParam("MaxResults") String maxResultsValue,
                                           @QueryParam("NextToken") String nextToken) {
        Integer maxResults = Pagination.parseMaxResults(maxResultsValue, "InvalidInputException");
        if (maxResults != null && maxResults > 100) {
            throw new AwsException("InvalidInputException", "MaxResults must be between 1 and 100.", 400);
        }
        if (nextToken != null && !nextToken.isBlank()) {
            throw new AwsException("InvalidInputException", "NextToken is invalid.", 400);
        }
        SecurityHubState state = securityHubService.state(region(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("FindingAggregators");
        if (state.getAggregatorArn() != null) {
            items.addObject().put("FindingAggregatorArn", state.getAggregatorArn());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/findingAggregator/create")
    public Response createFindingAggregator(@Context HttpHeaders headers, String body) {
        String region = region(headers);
        return aggregator(securityHubService.createFindingAggregator(region, readTree(body)), region);
    }

    @GET
    @Path("/findingAggregator/get/{findingAggregatorArn: .+}")
    public Response getFindingAggregator(@Context HttpHeaders headers,
                                         @PathParam("findingAggregatorArn") String findingAggregatorArn) {
        String region = region(headers);
        return aggregator(securityHubService.getFindingAggregator(region, findingAggregatorArn), region);
    }

    @PATCH
    @Path("/findingAggregator/update")
    public Response updateFindingAggregator(@Context HttpHeaders headers, String body) {
        String region = region(headers);
        SecurityHubState state = securityHubService.updateFindingAggregator(region, readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("FindingAggregatorArn", state.getAggregatorArn());
        return Response.ok(response).build();
    }

    @GET
    @Path("/organization/configuration")
    public Response describeOrganizationConfiguration(@Context HttpHeaders headers) {
        SecurityHubState state = securityHubService.organizationConfiguration(region(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("AutoEnable", state.isAutoEnable());
        response.put("AutoEnableStandards", state.getAutoEnableStandards());
        response.put("MemberAccountLimitReached", false);
        ObjectNode configuration = response.putObject("OrganizationConfiguration");
        configuration.put("ConfigurationType", state.getOrganizationConfigurationType());
        configuration.put("Status", state.getOrganizationConfigurationStatus());
        return Response.ok(response).build();
    }

    @POST
    @Path("/organization/configuration")
    public Response updateOrganizationConfiguration(@Context HttpHeaders headers, String body) {
        securityHubService.updateOrganizationConfiguration(region(headers), readTree(body));
        return empty();
    }

    @GET
    @Path("/configurationPolicy/list")
    public Response listConfigurationPolicies(@Context HttpHeaders headers,
                                              @QueryParam("MaxResults") String maxResultsValue,
                                              @QueryParam("NextToken") String nextToken) {
        String region = region(headers);
        Integer maxResults = Pagination.parseMaxResults(maxResultsValue, "InvalidInputException");
        PaginatedResult<Map.Entry<String, JsonNode>> page =
                securityHubService.policyPage(region, maxResults, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("ConfigurationPolicySummaries");
        page.items().forEach(entry -> items.add(policySummary(region, entry.getKey(), entry.getValue())));
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/configurationPolicy/create")
    public Response createConfigurationPolicy(@Context HttpHeaders headers, String body) {
        String region = region(headers);
        JsonNode request = readTree(body);
        String id = securityHubService.createConfigurationPolicy(region, request);
        return Response.ok(policyDocument(region, id, request)).build();
    }

    @GET
    @Path("/configurationPolicy/get/{id: .+}")
    public Response getConfigurationPolicy(@Context HttpHeaders headers, @PathParam("id") String id) {
        String region = region(headers);
        return Response.ok(policyDocument(region, id, securityHubService.getConfigurationPolicy(region, id))).build();
    }

    @PATCH
    @Path("/configurationPolicy/{id: .+}")
    public Response updateConfigurationPolicy(@Context HttpHeaders headers, @PathParam("id") String id, String body) {
        String region = region(headers);
        return Response.ok(policyDocument(region, id,
                securityHubService.updateConfigurationPolicy(region, id, readTree(body)))).build();
    }

    @POST
    @Path("/configurationPolicyAssociation/get")
    public Response getConfigurationPolicyAssociation(@Context HttpHeaders headers, String body) {
        String region = region(headers);
        JsonNode request = readTree(body);
        return Response.ok(association(securityHubService.association(region, request))).build();
    }

    @POST
    @Path("/configurationPolicyAssociation/associate")
    public Response startConfigurationPolicyAssociation(@Context HttpHeaders headers, String body) {
        String region = region(headers);
        JsonNode request = readTree(body);
        return Response.ok(association(securityHubService.associate(region, request))).build();
    }

    @POST
    @Path("/configurationPolicyAssociation/disassociate")
    public Response startConfigurationPolicyDisassociation(@Context HttpHeaders headers, String body) {
        securityHubService.disassociate(region(headers), readTree(body));
        return empty();
    }

    @POST
    @Path("/configurationPolicyAssociation/list")
    public Response listConfigurationPolicyAssociations(@Context HttpHeaders headers, String body) {
        String region = region(headers);
        PaginatedResult<SecurityHubAssociation> page = securityHubService.associationPage(region, readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("ConfigurationPolicyAssociationSummaries");
        page.items().forEach(entry -> items.add(association(entry)));
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response aggregator(SecurityHubState state, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("FindingAggregatorArn", state.getAggregatorArn());
        response.put("FindingAggregationRegion", region);
        response.put("RegionLinkingMode", state.getRegionLinkingMode());
        if (state.getRegions() != null) {
            response.set("Regions", state.getRegions());
        }
        return Response.ok(response).build();
    }

    private ObjectNode policySummary(String region, String id, JsonNode policy) {
        int slash = id == null ? -1 : id.lastIndexOf('/');
        String policyId = slash >= 0 ? id.substring(slash + 1) : id;
        ObjectNode response = objectMapper.createObjectNode();
        response.put("Arn", securityHubService.policyArn(region, policyId));
        response.put("Id", policyId);
        response.put("Name", JsonNodes.asText(policy.path("Name")));
        if (policy.hasNonNull("Description")) {
            response.put("Description", JsonNodes.asText(policy.path("Description")));
        }
        JsonNode securityHub = policy.path("ConfigurationPolicy").path("SecurityHub");
        if (securityHub.path("ServiceEnabled").isBoolean()) {
            response.put("ServiceEnabled", JsonNodes.asBoolean(securityHub.path("ServiceEnabled"), false));
        }
        response.put("UpdatedAt", JsonNodes.asText(policy.path("UpdatedAt"), Instant.now().toString()));
        return response;
    }

    private ObjectNode policyDocument(String region, String id, JsonNode policy) {
        ObjectNode response = policySummary(region, id, policy);
        if (policy.has("ConfigurationPolicy")) {
            response.set("ConfigurationPolicy", policy.get("ConfigurationPolicy"));
        }
        response.put("CreatedAt", JsonNodes.asText(policy.path("CreatedAt"), Instant.now().toString()));
        return response;
    }

    private ObjectNode association(SecurityHubAssociation association) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("AssociationStatus", association.getStatus());
        if (association.getStatusMessage() != null) {
            response.put("AssociationStatusMessage", association.getStatusMessage());
        }
        response.put("AssociationType", "APPLIED");
        response.put("ConfigurationPolicyId", association.getPolicyId());
        response.put("TargetId", association.getTargetId());
        response.put("TargetType", association.getTargetType());
        response.put("UpdatedAt", association.getUpdatedAt());
        return response;
    }

    private String region(HttpHeaders headers) {
        return regionResolver.resolveRegion(headers);
    }

    private Response empty() {
        return Response.ok().build();
    }

    private JsonNode readTree(String body) {
        try {
            return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
    }
}
