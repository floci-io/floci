package io.floci.aws.services.controlcatalog;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The controls of the catalog and what each maps to, read once from the vendored {@code aws/control-catalog.json}. The
 * preventive controls Floci serves besides have no recorded answer to copy, so their texts are its own.
 */
final class ControlCatalogControls {

    private static final int CONTROLS_PAGE_SIZE = 100;
    private static final int MAPPINGS_PAGE_SIZE = 1000;
    private static final String ARN = "Arn";
    private static final String ALIASES = "Aliases";
    private static final String IMPLEMENTATION = "Implementation";
    private static final String IDENTIFIER = "Identifier";
    private static final String REGION_CONFIGURATION = "RegionConfiguration";
    private static final String REQUIREMENT_SUMMARY = "ParameterRequirementSummary";
    private static final String PARAMETERS = "Parameters";
    private static final String SCP = "AWS::Organizations::Policy::SERVICE_CONTROL_POLICY";
    private static final String RCP = "AWS::Organizations::Policy::RESOURCE_CONTROL_POLICY";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final List<JsonNode> CONTROLS = Stream.concat(ControlCatalogOntology.items("controls").stream(),
                    organizationControls().stream())
            .sorted(Comparator.comparing(ControlCatalogControls::arn)).toList();
    private static final Map<String, JsonNode> BY_NAME = byName();
    private static final List<JsonNode> MAPPINGS = ControlCatalogOntology.items("controlMappings").stream()
            .sorted(Comparator.comparing(ControlCatalogControls::mappingCursor)).toList();

    private ControlCatalogControls() {
    }

    /** The control an ARN names by its identifier or, as Control Tower's own ARNs do, by its alias. */
    static ObjectNode getControl(JsonNode request, String partition, String region) {
        ControlCatalogRequestShapes.check("GetControl", request);
        String requested = JsonNodes.asText(request.path("ControlArn"));
        JsonNode control = find(requested, partition);
        if (control == null) {
            throw new AwsException("ResourceNotFoundException",
                    "AWS Control Tower cannot find a control with the ControlArn value that you provided.", 404);
        }
        ObjectNode response = (ObjectNode) ControlCatalogOntology.inPartition(control, partition);
        response.put(ARN, requested);
        if (!response.has(REGION_CONFIGURATION)) {
            response.putObject(REGION_CONFIGURATION).put("Scope", "REGIONAL").putArray("DeployableRegions").add(region);
        }
        if (!response.has(PARAMETERS) && "NONE".equals(JsonNodes.asText(response.path(REQUIREMENT_SUMMARY)))) {
            response.putArray(PARAMETERS);
        }
        return response;
    }

    static ObjectNode listControls(JsonNode request, String partition) {
        ControlCatalogRequestShapes.check("ListControls", request);
        JsonNode filter = request.path("Filter");
        String type = only(filter.path("Implementations").path("Types"));
        String identifier = only(filter.path("Implementations").path("Identifiers"));
        String provider = only(filter.path("GovernedProviders"));
        List<JsonNode> controls = CONTROLS.stream()
                .filter(control -> AwsArnUtils.isArnFor(arn(control), "controlcatalog"))
                .filter(control -> matches(type, control.path(IMPLEMENTATION).path("Type")))
                .filter(control -> matches(identifier, control.path(IMPLEMENTATION).path(IDENTIFIER)))
                .filter(control -> provider == null
                        || JsonNodes.asTexts(control.path("GovernedProviders")).contains(provider))
                .map(ControlCatalogControls::summary)
                .toList();
        return ControlCatalogOntology.page("Controls", controls, ControlCatalogControls::arn, request,
                CONTROLS_PAGE_SIZE, type + ":" + identifier + ":" + provider, partition);
    }

    static ObjectNode listControlMappings(JsonNode request, String partition) {
        ControlCatalogRequestShapes.check("ListControlMappings", request);
        JsonNode filter = request.path("Filter");
        String control = only(filter.path("ControlArns"));
        String commonControl = only(filter.path("CommonControlArns"));
        Set<String> types = Set.copyOf(JsonNodes.asTexts(filter.path("MappingTypes")));
        JsonNode found = control == null ? null : find(control, partition);
        String controlArn = found == null ? control : arn(found);
        List<JsonNode> mappings = MAPPINGS.stream()
                .filter(mapping -> matches(controlArn, mapping.path("ControlArn")))
                .filter(mapping -> commonControl == null || commonControl.equals(JsonNodes.asText(ControlCatalogOntology
                        .inPartition(mapping.path("Mapping").path("CommonControl"), partition)
                        .path("CommonControlArn"))))
                .filter(mapping -> types.isEmpty() || types.contains(JsonNodes.asText(mapping.path("MappingType"))))
                .toList();
        return ControlCatalogOntology.page("ControlMappings", mappings, ControlCatalogControls::mappingCursor, request,
                MAPPINGS_PAGE_SIZE,
                control + ":" + commonControl + ":" + types.stream().sorted().collect(Collectors.joining(",")),
                partition);
    }

    private static JsonNode find(String arn, String partition) {
        AwsArnUtils.Arn named = AwsArnUtils.parse(arn);
        return partition.equals(named.partition()) ? BY_NAME.get(named.resourceAfterType()) : null;
    }

    private static Map<String, JsonNode> byName() {
        Map<String, JsonNode> named = new HashMap<>();
        for (JsonNode control : CONTROLS) {
            named.put(AwsArnUtils.parse(arn(control)).resourceAfterType(), control);
            JsonNodes.asTexts(control.path(ALIASES)).forEach(alias -> named.putIfAbsent(alias, control));
        }
        return Map.copyOf(named);
    }

    /** What ListControls answers of a control: all but its Regions and parameters. */
    private static JsonNode summary(JsonNode control) {
        ObjectNode summary = (ObjectNode) control.deepCopy();
        summary.remove(REGION_CONFIGURATION);
        summary.remove(PARAMETERS);
        return summary;
    }

    /** The one value a filter gives, or null when the request does not filter by it. */
    private static String only(JsonNode values) {
        return values.isEmpty() ? null : JsonNodes.asText(values.path(0));
    }

    private static boolean matches(String wanted, JsonNode value) {
        return wanted == null || wanted.equals(JsonNodes.asText(value));
    }

    private static String arn(JsonNode control) {
        return JsonNodes.asText(control.path(ARN));
    }

    private static String mappingCursor(JsonNode mapping) {
        return JsonNodes.asText(mapping.path("ControlArn")) + " " + mapping.path("Mapping");
    }

    private static List<JsonNode> organizationControls() {
        List<JsonNode> controls = new ArrayList<>();
        controls.add(catalogRcp("7oo9e9bcs8ilm6ekoxu322yb3", "CT.S3.PV.4",
                "Require organization-only access to Amazon S3 resources",
                "Requires Amazon S3 resources in the organization to be accessed only by principals in the organization "
                        + "or AWS services."));
        controls.add(catalogRcp("7mo7a2h2ebsq71l8k6uzr96ou", "CT.S3.PV.5",
                "Require encryption in transit for Amazon S3",
                "Requires calls to Amazon S3 resources to use secure transport."));
        controls.add(catalogRcp("dvhe47fxg5o6lryqrq9g6sxg4", "CT.SECRETSMANAGER.PV.1",
                "Require organization-only access to AWS Secrets Manager resources",
                "Requires AWS Secrets Manager resources to be accessed only by principals in the organization or AWS "
                        + "services."));
        controls.add(catalogRcp("eolw7feyvr8b4l2lfhp3bneou", "CT.KMS.PV.7",
                "Require organization-only access to AWS KMS resources",
                "Requires AWS KMS resources to be accessed only by principals in the organization or AWS services."));
        controls.add(catalogRcp("aqnqv7jjgi2dtl6r1v12xglio", "CT.STS.PV.1",
                "Require organization-only access to AWS STS resources",
                "Requires supported AWS STS resources to be accessed only by principals in the organization or AWS "
                        + "services."));
        controls.add(preventive("controltower", "AWS-GR_RESTRICT_ROOT_USER_ACCESS_KEYS",
                "AWS-GR_RESTRICT_ROOT_USER_ACCESS_KEYS", "Disallow creation of access keys for the root user",
                "Disallow creation of access keys for the root user.", SCP, "ExemptedPrincipalArns"));
        controls.add(preventive("controltower", "AWS-GR_RESTRICT_ROOT_USER", "AWS-GR_RESTRICT_ROOT_USER",
                "Disallow actions as the root user", "Disallow actions as the root user.", SCP,
                "ExemptedPrincipalArns", "ExemptAssumeRoot"));
        return controls;
    }

    private static JsonNode catalogRcp(String identifier, String alias, String name, String description) {
        return preventive("controlcatalog", identifier, alias, name, description, RCP, "ExemptedPrincipalArns");
    }

    private static JsonNode preventive(String service, String identifier, String alias, String name,
                                       String description, String implementation, String... parameters) {
        ObjectNode control = MAPPER.createObjectNode();
        control.put(ARN, AwsArnUtils.Arn.global("aws", service, "", "control/" + identifier).toString());
        control.putArray(ALIASES).add(alias);
        control.put("Name", name).put("Description", description).put("Behavior", "PREVENTIVE").put("Severity", "HIGH");
        control.putObject(REGION_CONFIGURATION).put("Scope", "GLOBAL");
        control.putObject(IMPLEMENTATION).put("Type", implementation);
        control.put(REQUIREMENT_SUMMARY, "OPTIONAL");
        ArrayNode named = control.putArray(PARAMETERS);
        for (String parameter : parameters) {
            named.addObject().put("Name", parameter).put("Requirement", "OPTIONAL");
        }
        control.putArray("GovernedResources");
        control.putArray("GovernedProviders").add("AWS");
        return control;
    }
}
