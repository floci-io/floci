package io.floci.aws.services.configservice;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.configservice.model.AccountAggregationSource;
import io.floci.aws.services.configservice.model.AggregationAuthorization;
import io.floci.aws.services.configservice.model.ComplianceByConfigRule;
import io.floci.aws.services.configservice.model.ComplianceByResource;
import io.floci.aws.services.configservice.model.ConfigEvaluation;
import io.floci.aws.services.configservice.model.ConfigRule;
import io.floci.aws.services.configservice.model.ConfigRuleEvaluationStatus;
import io.floci.aws.services.configservice.model.ConfigurationAggregator;
import io.floci.aws.services.configservice.model.ConfigurationRecorder;
import io.floci.aws.services.configservice.model.ConfigurationRecorderStatus;
import io.floci.aws.services.configservice.model.ConformancePack;
import io.floci.aws.services.configservice.model.ConformancePackInputParameter;
import io.floci.aws.services.configservice.model.ConformancePackStatusDetail;
import io.floci.aws.services.configservice.model.DeliveryChannel;
import io.floci.aws.services.configservice.model.EvaluationResult;
import io.floci.aws.services.configservice.model.OrganizationAggregationSource;
import io.floci.aws.services.configservice.model.OrganizationConfigRule;
import io.floci.aws.services.configservice.model.OrganizationConfigRuleStatus;
import io.floci.aws.services.configservice.model.RetentionConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

@ApplicationScoped
public class ConfigServiceJsonHandler {

    private final AwsConfigService service;
    private final ObjectMapper mapper;

    @Inject
    public ConfigServiceJsonHandler(AwsConfigService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    public Response handle(String action, JsonNode request, String region) throws Exception {
        Callable<Response> operation = switch (action) {
            case "PutConfigRule" -> () -> putConfigRule(request, region);
            case "DeleteConfigRule" -> () -> deleteConfigRule(request, region);
            case "DescribeConfigRules" -> () -> describeConfigRules(request, region);
            case "DescribeComplianceByConfigRule" -> () -> describeComplianceByConfigRule(request, region);
            case "DescribeComplianceByResource" -> () -> describeComplianceByResource(request, region);
            case "DescribeConfigRuleEvaluationStatus" -> () -> describeConfigRuleEvaluationStatus(request, region);
            case "StartConfigRulesEvaluation" -> () -> startConfigRulesEvaluation(request, region);
            case "PutEvaluations" -> () -> putEvaluations(request, region);
            case "PutExternalEvaluation" -> () -> putExternalEvaluation(request, region);
            case "DeleteEvaluationResults" -> () -> deleteEvaluationResults(request, region);
            case "GetComplianceDetailsByConfigRule" -> () -> getComplianceDetailsByConfigRule(request, region);
            case "GetComplianceDetailsByResource" -> () -> getComplianceDetailsByResource(request, region);
            case "GetComplianceSummaryByConfigRule" -> () -> getComplianceSummaryByConfigRule(region);
            case "GetComplianceSummaryByResourceType" -> () -> getComplianceSummaryByResourceType(request, region);
            case "PutConformancePack" -> () -> putConformancePack(request, region);
            case "DeleteConformancePack" -> () -> deleteConformancePack(request, region);
            case "DescribeConformancePacks" -> () -> describeConformancePacks(request, region);
            case "DescribeConformancePackStatus" -> () -> describeConformancePackStatus(request, region);
            case "PutOrganizationConfigRule" -> () -> putOrganizationConfigRule(request, region);
            case "DeleteOrganizationConfigRule" -> () -> deleteOrganizationConfigRule(request, region);
            case "DescribeOrganizationConfigRules" -> () -> describeOrganizationConfigRules(request, region);
            case "DescribeOrganizationConfigRuleStatuses" -> () -> describeOrganizationConfigRuleStatuses(request, region);
            case "PutConfigurationRecorder" -> () -> putConfigurationRecorder(request, region);
            case "DescribeConfigurationRecorders" -> () -> describeConfigurationRecorders(request, region);
            case "DeleteConfigurationRecorder" -> () -> deleteConfigurationRecorder(request, region);
            case "StartConfigurationRecorder" -> () -> startConfigurationRecorder(request, region);
            case "StopConfigurationRecorder" -> () -> stopConfigurationRecorder(request, region);
            case "DescribeConfigurationRecorderStatus" -> () -> describeConfigurationRecorderStatus(request, region);
            case "PutDeliveryChannel" -> () -> putDeliveryChannel(request, region);
            case "DescribeDeliveryChannels" -> () -> describeDeliveryChannels(request, region);
            case "DeleteDeliveryChannel" -> () -> deleteDeliveryChannel(request, region);
            case "PutRetentionConfiguration" -> () -> putRetentionConfiguration(request, region);
            case "DescribeRetentionConfigurations" -> () -> describeRetentionConfigurations(request, region);
            case "DeleteRetentionConfiguration" -> () -> deleteRetentionConfiguration(request, region);
            case "PutAggregationAuthorization" -> () -> putAggregationAuthorization(request, region);
            case "DescribeAggregationAuthorizations" -> () -> describeAggregationAuthorizations(request, region);
            case "DeleteAggregationAuthorization" -> () -> deleteAggregationAuthorization(request, region);
            case "PutConfigurationAggregator" -> () -> putConfigurationAggregator(request, region);
            case "DescribeConfigurationAggregators" -> () -> describeConfigurationAggregators(request, region);
            case "DeleteConfigurationAggregator" -> () -> deleteConfigurationAggregator(request, region);
            case "TagResource" -> () -> tagResource(request, region);
            case "UntagResource" -> () -> untagResource(request, region);
            case "ListTagsForResource" -> () -> listTagsForResource(request, region);
            default -> throw new AwsException(
                    "InvalidAction", "Could not find operation " + action, 400);
        };
        ConfigRequestShapes.check(action, request);
        return operation.call();
    }

    // --- Config Rules ---

    private Response putConfigRule(JsonNode req, String region) throws Exception {
        JsonNode ruleNode = req.path("ConfigRule");
        ConfigRule rule = ruleNode.isObject() ? mapper.treeToValue(ruleNode, ConfigRule.class) : null;
        service.putConfigRule(region, rule, extractCreationTags(req, "InvalidParameterValueException"));
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response deleteConfigRule(JsonNode req, String region) {
        String ruleName = JsonNodes.asText(req.path("ConfigRuleName"), null);
        service.deleteConfigRule(region, ruleName);
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response describeConfigRules(JsonNode req, String region) {
        AwsConfigService.Paged<ConfigRule> page = service.describeConfigRulesPaged(region,
                extractStringList(req, "ConfigRuleNames"), extractNextToken(req));
        return Response.ok(pagedResponse("ConfigRules", page)).build();
    }

    private Response describeComplianceByConfigRule(JsonNode req, String region) {
        AwsConfigService.Paged<ComplianceByConfigRule> page = service.describeComplianceByConfigRule(region,
                extractStringList(req, "ConfigRuleNames"),
                extractStringList(req, "ComplianceTypes"),
                extractNextToken(req));
        return Response.ok(pagedResponse("ComplianceByConfigRules", page)).build();
    }

    private Response describeComplianceByResource(JsonNode req, String region) {
        AwsConfigService.Paged<ComplianceByResource> page = service.describeComplianceByResource(region,
                JsonNodes.asText(req.path("ResourceType"), null),
                JsonNodes.asText(req.path("ResourceId"), null),
                extractStringList(req, "ComplianceTypes"),
                extractLimit(req, "Limit"), extractNextToken(req));
        return Response.ok(pagedResponse("ComplianceByResources", page)).build();
    }

    private Response describeConfigRuleEvaluationStatus(JsonNode req, String region) {
        AwsConfigService.Paged<ConfigRuleEvaluationStatus> page = service.describeConfigRuleEvaluationStatus(region,
                extractStringList(req, "ConfigRuleNames"),
                extractLimit(req, "Limit"), extractNextToken(req));
        return Response.ok(pagedResponse("ConfigRulesEvaluationStatus", page)).build();
    }

    private Response startConfigRulesEvaluation(JsonNode req, String region) {
        List<String> ruleNames = extractStringList(req, "ConfigRuleNames");
        service.startConfigRulesEvaluation(region, ruleNames);
        return Response.ok(mapper.createObjectNode()).build();
    }

    // --- Evaluations ---

    private Response putEvaluations(JsonNode req, String region) throws Exception {
        JsonNode evaluationsNode = req.path("Evaluations");
        List<ConfigEvaluation> evaluations = evaluationsNode.isArray()
                ? Arrays.asList(mapper.treeToValue(evaluationsNode, ConfigEvaluation[].class))
                : List.of();
        service.putEvaluations(region,
                JsonNodes.asText(req.path("ResultToken"), null),
                evaluations,
                JsonNodes.asBoolean(req.path("TestMode"), false));
        ObjectNode resp = mapper.createObjectNode();
        resp.putArray("FailedEvaluations");
        return Response.ok(resp).build();
    }

    private Response putExternalEvaluation(JsonNode req, String region) throws Exception {
        JsonNode evaluationNode = req.path("ExternalEvaluation");
        ConfigEvaluation evaluation = evaluationNode.isObject()
                ? mapper.treeToValue(evaluationNode, ConfigEvaluation.class)
                : null;
        service.putExternalEvaluation(region, JsonNodes.asText(req.path("ConfigRuleName"), null), evaluation);
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response deleteEvaluationResults(JsonNode req, String region) {
        service.deleteEvaluationResults(region, JsonNodes.asText(req.path("ConfigRuleName"), null));
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response getComplianceDetailsByConfigRule(JsonNode req, String region) {
        AwsConfigService.Paged<EvaluationResult> page = service.getComplianceDetailsByConfigRule(region,
                JsonNodes.asText(req.path("ConfigRuleName"), null),
                extractStringList(req, "ComplianceTypes"),
                extractLimit(req, "Limit"), extractNextToken(req));
        return Response.ok(pagedResponse("EvaluationResults", page)).build();
    }

    private Response getComplianceDetailsByResource(JsonNode req, String region) {
        AwsConfigService.Paged<EvaluationResult> page = service.getComplianceDetailsByResource(region,
                JsonNodes.asText(req.path("ResourceType"), null),
                JsonNodes.asText(req.path("ResourceId"), null),
                extractStringList(req, "ComplianceTypes"),
                extractNextToken(req));
        return Response.ok(pagedResponse("EvaluationResults", page)).build();
    }

    private Response getComplianceSummaryByConfigRule(String region) {
        ObjectNode resp = mapper.createObjectNode();
        resp.set("ComplianceSummary", mapper.valueToTree(service.getComplianceSummaryByConfigRule(region)));
        return Response.ok(resp).build();
    }

    private Response getComplianceSummaryByResourceType(JsonNode req, String region) {
        ObjectNode resp = mapper.createObjectNode();
        resp.set("ComplianceSummariesByResourceType", mapper.valueToTree(
                service.getComplianceSummaryByResourceType(region, extractStringList(req, "ResourceTypes"))));
        return Response.ok(resp).build();
    }

    // --- Configuration Recorder ---

    private Response putConfigurationRecorder(JsonNode req, String region) throws Exception {
        ConfigurationRecorder recorder = mapper.treeToValue(req.path("ConfigurationRecorder"), ConfigurationRecorder.class);
        service.putConfigurationRecorder(region, recorder, extractCreationTags(req, "ValidationException"));
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response describeConfigurationRecorders(JsonNode req, String region) {
        List<String> names = extractStringList(req, "ConfigurationRecorderNames");
        String arn = JsonNodes.asText(req.path("Arn"), null);
        List<ConfigurationRecorder> recorders = service.describeConfigurationRecorders(region, names, arn);
        ObjectNode resp = mapper.createObjectNode();
        resp.set("ConfigurationRecorders", mapper.valueToTree(recorders));
        return Response.ok(resp).build();
    }

    private Response deleteConfigurationRecorder(JsonNode req, String region) {
        service.deleteConfigurationRecorder(region, JsonNodes.asText(req.path("ConfigurationRecorderName"), null));
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response startConfigurationRecorder(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("ConfigurationRecorderName"), null);
        service.startConfigurationRecorder(region, name);
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response stopConfigurationRecorder(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("ConfigurationRecorderName"), null);
        service.stopConfigurationRecorder(region, name);
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response describeConfigurationRecorderStatus(JsonNode req, String region) {
        List<String> names = extractStringList(req, "ConfigurationRecorderNames");
        String arn = JsonNodes.asText(req.path("Arn"), null);
        List<ConfigurationRecorderStatus> statuses = service.describeConfigurationRecorderStatus(region, names, arn);
        ObjectNode resp = mapper.createObjectNode();
        resp.set("ConfigurationRecordersStatus", mapper.valueToTree(statuses));
        return Response.ok(resp).build();
    }

    // --- Delivery Channel ---

    private Response putDeliveryChannel(JsonNode req, String region) throws Exception {
        DeliveryChannel channel = mapper.treeToValue(req.path("DeliveryChannel"), DeliveryChannel.class);
        service.putDeliveryChannel(region, channel);
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response describeDeliveryChannels(JsonNode req, String region) {
        List<String> names = extractStringList(req, "DeliveryChannelNames");
        List<DeliveryChannel> channels = service.describeDeliveryChannels(region, names);
        ObjectNode resp = mapper.createObjectNode();
        resp.set("DeliveryChannels", mapper.valueToTree(channels));
        return Response.ok(resp).build();
    }

    private Response deleteDeliveryChannel(JsonNode req, String region) {
        service.deleteDeliveryChannel(region, JsonNodes.asText(req.path("DeliveryChannelName"), null));
        return Response.ok(mapper.createObjectNode()).build();
    }

    // --- Retention Configuration ---

    private Response putRetentionConfiguration(JsonNode req, String region) {
        Integer days = req.hasNonNull("RetentionPeriodInDays") ? JsonNodes.asInt(req.path("RetentionPeriodInDays"), 0) : null;
        RetentionConfiguration configuration = service.putRetentionConfiguration(region, days);
        ObjectNode resp = mapper.createObjectNode();
        resp.set("RetentionConfiguration", mapper.valueToTree(configuration));
        return Response.ok(resp).build();
    }

    private Response describeRetentionConfigurations(JsonNode req, String region) {
        List<RetentionConfiguration> configurations = service.describeRetentionConfigurations(region,
                extractStringList(req, "RetentionConfigurationNames"));
        ObjectNode resp = mapper.createObjectNode();
        resp.set("RetentionConfigurations", mapper.valueToTree(configurations));
        return Response.ok(resp).build();
    }

    private Response deleteRetentionConfiguration(JsonNode req, String region) {
        service.deleteRetentionConfiguration(region, JsonNodes.asText(req.path("RetentionConfigurationName"), null));
        return Response.ok(mapper.createObjectNode()).build();
    }

    // --- Conformance Packs ---

    private Response putConformancePack(JsonNode req, String region) {
        String packName = JsonNodes.asText(req.path("ConformancePackName"), null);
        String templateS3Uri = req.has("TemplateS3Uri") ? JsonNodes.asText(req.path("TemplateS3Uri"), null) : null;
        String templateBody = req.has("TemplateBody") ? JsonNodes.asText(req.path("TemplateBody"), null) : null;
        JsonNode parameters = req.path("ConformancePackInputParameters");
        ConformancePack requested = new ConformancePack(packName, null, null, templateS3Uri, templateBody,
                JsonNodes.asText(req.path("DeliveryS3Bucket"), null),
                JsonNodes.asText(req.path("DeliveryS3KeyPrefix"), null),
                parameters.isArray()
                        ? Arrays.asList(mapper.treeToValue(parameters, ConformancePackInputParameter[].class))
                        : null);
        ConformancePack pack = service.putConformancePack(region, requested,
                extractCreationTags(req, "InvalidParameterValueException"));
        ObjectNode resp = mapper.createObjectNode();
        resp.put("ConformancePackArn", pack.conformancePackArn());
        return Response.ok(resp).build();
    }

    private Response deleteConformancePack(JsonNode req, String region) {
        String packName = JsonNodes.asText(req.path("ConformancePackName"), null);
        service.deleteConformancePack(region, packName);
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response describeConformancePacks(JsonNode req, String region) {
        AwsConfigService.Paged<ConformancePack> page = service.describeConformancePacksPaged(region,
                extractStringList(req, "ConformancePackNames"),
                extractLimit(req, "Limit"), extractNextToken(req));
        return Response.ok(pagedResponse("ConformancePackDetails", page)).build();
    }

    private Response describeConformancePackStatus(JsonNode req, String region) {
        AwsConfigService.Paged<ConformancePackStatusDetail> page = service.describeConformancePackStatus(region,
                extractStringList(req, "ConformancePackNames"),
                extractLimit(req, "Limit"), extractNextToken(req));
        return Response.ok(pagedResponse("ConformancePackStatusDetails", page)).build();
    }

    // --- Organization Config Rules ---

    private Response putOrganizationConfigRule(JsonNode req, String region) {
        OrganizationConfigRule rule = service.putOrganizationConfigRule(region,
                JsonNodes.asText(req.path("OrganizationConfigRuleName"), null),
                req.get("OrganizationManagedRuleMetadata"),
                req.get("OrganizationCustomRuleMetadata"),
                req.get("OrganizationCustomPolicyRuleMetadata"),
                req.has("ExcludedAccounts") ? extractStringList(req, "ExcludedAccounts") : null,
                extractCreationTags(req, "InvalidParameterValueException"));
        ObjectNode resp = mapper.createObjectNode();
        resp.put("OrganizationConfigRuleArn", rule.organizationConfigRuleArn());
        return Response.ok(resp).build();
    }

    private Response deleteOrganizationConfigRule(JsonNode req, String region) {
        service.deleteOrganizationConfigRule(region, JsonNodes.asText(req.path("OrganizationConfigRuleName"), null));
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response describeOrganizationConfigRules(JsonNode req, String region) {
        AwsConfigService.Paged<OrganizationConfigRule> page = service.describeOrganizationConfigRulesPaged(region,
                extractStringList(req, "OrganizationConfigRuleNames"),
                extractLimit(req, "Limit"), extractNextToken(req));
        return Response.ok(pagedResponse("OrganizationConfigRules", page)).build();
    }

    private Response describeOrganizationConfigRuleStatuses(JsonNode req, String region) {
        AwsConfigService.Paged<OrganizationConfigRuleStatus> page = service.describeOrganizationConfigRuleStatuses(
                region, extractStringList(req, "OrganizationConfigRuleNames"),
                extractLimit(req, "Limit"), extractNextToken(req));
        return Response.ok(pagedResponse("OrganizationConfigRuleStatuses", page)).build();
    }

    // --- Aggregation Authorizations ---

    private Response putAggregationAuthorization(JsonNode req, String region) {
        AggregationAuthorization authorization = service.putAggregationAuthorization(region,
                JsonNodes.asText(req.path("AuthorizedAccountId"), null),
                JsonNodes.asText(req.path("AuthorizedAwsRegion"), null),
                extractCreationTags(req, "InvalidParameterValueException"));
        ObjectNode resp = mapper.createObjectNode();
        resp.set("AggregationAuthorization", mapper.valueToTree(authorization));
        return Response.ok(resp).build();
    }

    private Response describeAggregationAuthorizations(JsonNode req, String region) {
        AwsConfigService.Paged<AggregationAuthorization> page = service.describeAggregationAuthorizations(region,
                extractLimit(req, "Limit"), extractNextToken(req));
        return Response.ok(pagedResponse("AggregationAuthorizations", page)).build();
    }

    private Response deleteAggregationAuthorization(JsonNode req, String region) {
        service.deleteAggregationAuthorization(region,
                JsonNodes.asText(req.path("AuthorizedAccountId"), null),
                JsonNodes.asText(req.path("AuthorizedAwsRegion"), null));
        return Response.ok(mapper.createObjectNode()).build();
    }

    // --- Configuration Aggregators ---

    private Response putConfigurationAggregator(JsonNode req, String region) throws Exception {
        JsonNode accounts = req.path("AccountAggregationSources");
        JsonNode org = req.path("OrganizationAggregationSource");
        ConfigurationAggregator aggregator = service.putConfigurationAggregator(region,
                JsonNodes.asText(req.path("ConfigurationAggregatorName"), null),
                accounts.isArray() ? Arrays.asList(mapper.treeToValue(accounts, AccountAggregationSource[].class)) : null,
                org.isObject() ? mapper.treeToValue(org, OrganizationAggregationSource.class) : null,
                extractCreationTags(req, "InvalidParameterValueException"),
                req.path("AggregatorFilters").isObject() ? req.path("AggregatorFilters") : null);
        ObjectNode resp = mapper.createObjectNode();
        resp.set("ConfigurationAggregator", mapper.valueToTree(aggregator));
        return Response.ok(resp).build();
    }

    private Response describeConfigurationAggregators(JsonNode req, String region) {
        return Response.ok(pagedResponse("ConfigurationAggregators", service.describeConfigurationAggregators(region,
                extractStringList(req, "ConfigurationAggregatorNames"),
                extractLimit(req, "Limit"), extractNextToken(req)))).build();
    }

    private Response deleteConfigurationAggregator(JsonNode req, String region) {
        service.deleteConfigurationAggregator(region, JsonNodes.asText(req.path("ConfigurationAggregatorName"), null));
        return Response.ok(mapper.createObjectNode()).build();
    }

    // --- Tagging ---

    private Response tagResource(JsonNode req, String region) {
        String arn = JsonNodes.asText(req.path("ResourceArn"), null);
        service.tagResource(region, arn, extractTags(req));
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response untagResource(JsonNode req, String region) {
        String arn = JsonNodes.asText(req.path("ResourceArn"), null);
        List<String> tagKeys = new ArrayList<>();
        req.path("TagKeys").forEach(k -> tagKeys.add(JsonNodes.asText(k)));
        service.untagResource(region, arn, tagKeys);
        return Response.ok(mapper.createObjectNode()).build();
    }

    private Response listTagsForResource(JsonNode req, String region) {
        String arn = JsonNodes.asText(req.path("ResourceArn"), null);
        List<Map<String, String>> tagList = service.listTagsForResource(region, arn);
        ObjectNode resp = mapper.createObjectNode();
        resp.set("Tags", mapper.valueToTree(tagList));
        return Response.ok(resp).build();
    }

    // --- Helpers ---

    private List<Map<String, String>> extractTags(JsonNode req) {
        List<Map<String, String>> tagList = new ArrayList<>();
        req.path("Tags").forEach(t -> tagList.add(Map.of(
                "Key", JsonNodes.asText(t.path("Key")),
                "Value", JsonNodes.asText(t.path("Value")))));
        return tagList;
    }

    /** PutConfigRule, PutAggregationAuthorization, PutConformancePack and PutConfigurationRecorder take a
     *  {@code TagsList}, whose count and Key and Value lengths ConfigRequestShapes has checked.
     *  The model leaves a tag's Key optional, so a tag without one is refused here, with the
     *  operation's modelled parameter error, before the service stores anything. An absent Value
     *  is optional in the model and is stored as the empty string. */
    private List<Map<String, String>> extractCreationTags(JsonNode req, String errorCode) {
        for (JsonNode tag : req.path("Tags")) {
            if (!tag.path("Key").isString()) {
                throw new AwsException(errorCode,
                        "Each tag needs a Key of 1-128 characters and a Value of at most 256 characters.", 400);
            }
        }
        return extractTags(req);
    }

    private List<String> extractStringList(JsonNode req, String fieldName) {
        List<String> result = new ArrayList<>();
        if (req.has(fieldName)) {
            req.path(fieldName).forEach(n -> result.add(JsonNodes.asText(n)));
        }
        return result;
    }

    private Integer extractLimit(JsonNode req) {
        return extractLimit(req, "MaxResults");
    }

    private Integer extractLimit(JsonNode req, String fieldName) {
        return req.hasNonNull(fieldName) ? JsonNodes.asInt(req.path(fieldName), 0) : null;
    }

    private String extractNextToken(JsonNode req) {
        return req.hasNonNull("NextToken") ? JsonNodes.asText(req.path("NextToken")) : null;
    }

    private ObjectNode pagedResponse(String fieldName, AwsConfigService.Paged<?> page) {
        ObjectNode resp = mapper.createObjectNode();
        resp.set(fieldName, mapper.valueToTree(page.items()));
        if (page.nextToken() != null) {
            resp.put("NextToken", page.nextToken());
        }
        return resp;
    }
}
