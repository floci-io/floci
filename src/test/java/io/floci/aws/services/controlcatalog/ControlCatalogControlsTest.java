package io.floci.aws.services.controlcatalog;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ControlCatalogControlsTest {

    private static final String CONTROL = "arn:aws:controlcatalog:::control/";
    private static final String COGNITO_CONFIG = CONTROL + "1038h7d21e6g8i10g6v3xsssi";
    private static final String ENCRYPTED_VOLUMES = CONTROL + "503uicglhjkokaajywfpt6ros";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void aControlIsAnsweredWithItsRecordedRegionsAndParameters() {
        JsonNode control = get(COGNITO_CONFIG, "aws");
        assertEquals("CONFIG.COGNITO-IDP.DT.1", control.at("/Aliases/0").asString());
        assertEquals("COGNITO_USER_POOL_ADVANCED_SECURITY_ENABLED", control.at("/Implementation/Identifier").asString());
        assertEquals(20, control.at("/RegionConfiguration/DeployableRegions").size());
        assertEquals("SecurityMode", control.at("/Parameters/0/Name").asString());
    }

    @Test
    void aControlWithoutRecordedDetailsIsDeployableWhereItIsAskedForAndNamesNoParameters() {
        JsonNode control = get(ENCRYPTED_VOLUMES, "aws");
        assertEquals("Enable encryption for EBS volumes attached to EC2 instances", control.path("Name").asString());
        assertEquals("[\"us-east-1\"]", control.at("/RegionConfiguration/DeployableRegions").toString());
        assertEquals("OPTIONAL", control.path("ParameterRequirementSummary").asString());
        assertFalse(control.has("Parameters"));
    }

    @Test
    void aControlTowerArnNamesTheControlByItsAlias() {
        String arn = "arn:aws:controltower:us-east-1::control/AWS-GR_ENCRYPTED_VOLUMES";
        JsonNode control = get(arn, "aws");
        assertEquals(arn, control.path("Arn").asString());
        assertEquals("ENCRYPTED_VOLUMES", control.at("/Implementation/Identifier").asString());
    }

    @Test
    void controlsAreInThePartitionOfTheRequest() {
        assertThrows(AwsException.class, () -> get(COGNITO_CONFIG, "aws-cn"));
        String arn = COGNITO_CONFIG.replace("arn:aws:", "arn:aws-cn:");
        assertEquals(arn, get(arn, "aws-cn").path("Arn").asString());
        JsonNode mappings = mappings("{\"Filter\":{\"ControlArns\":[\"" + arn + "\"]}}", "aws-cn").path("ControlMappings");
        assertEquals(33, mappings.size());
        assertFalse(mappings.toString().contains("arn:aws:"));
    }

    @Test
    void everyControlIsListedOnceAcrossPages() {
        Set<String> arns = new HashSet<>();
        int listed = 0;
        String token = null;
        do {
            JsonNode page = list("{\"MaxResults\":100" + (token == null ? "" : ",\"NextToken\":\"" + token + "\"") + "}");
            for (JsonNode control : page.path("Controls")) {
                assertFalse(control.has("Parameters") || control.has("RegionConfiguration"));
                arns.add(control.path("Arn").asString());
                listed++;
            }
            token = page.path("NextToken").stringValue(null);
        } while (token != null);
        assertEquals(1319, listed);
        assertEquals(listed, arns.size());
    }

    @Test
    void controlsAreFilteredByWhatImplementsThem() {
        JsonNode found = list("{\"Filter\":{\"Implementations\":{\"Types\":[\"AWS::SecurityHub::SecurityControl\"],"
                + "\"Identifiers\":[\"Cognito.3\"]},\"GovernedProviders\":[\"AWS\"]}}").path("Controls");
        assertEquals(1, found.size());
        assertEquals("SH.COGNITO-IDP.DT.5", found.at("/0/Aliases/0").asString());
        assertEquals(0, list("{\"Filter\":{\"GovernedProviders\":[\"AZURE\"]}}").path("Controls").size());
        JsonNode policy = list("{\"Filter\":{\"Implementations\":{\"Types\":"
                + "[\"AWS::Organizations::Policy::RESOURCE_CONTROL_POLICY\"]}}}").path("Controls");
        assertEquals(5, policy.size());
        assertFalse(policy.at("/0/Implementation").has("Identifier"));
    }

    @Test
    void mappingsAreFilteredByControlCommonControlAndType() {
        String control = "{\"Filter\":{\"ControlArns\":[\"" + COGNITO_CONFIG + "\"]";
        assertEquals(33, mappings(control + "}}", "aws").path("ControlMappings").size());
        JsonNode common = mappings(control + ",\"MappingTypes\":[\"COMMON_CONTROL\"]}}", "aws").path("ControlMappings");
        assertFalse(common.isEmpty());
        String arn = common.at("/0/Mapping/CommonControl/CommonControlArn").asString();

        JsonNode back = mappings("{\"Filter\":{\"CommonControlArns\":[\"" + arn + "\"]}}", "aws").path("ControlMappings");
        List<String> controls = back.valueStream().map(each -> each.path("ControlArn").asString()).toList();
        assertTrue(controls.contains(COGNITO_CONFIG));
        back.forEach(each -> assertEquals(arn, each.at("/Mapping/CommonControl/CommonControlArn").asString()));
        assertEquals(0, mappings("{\"Filter\":{\"ControlArns\":[\"" + CONTROL + "unknown\"]}}", "aws")
                .path("ControlMappings").size());
    }

    @Test
    void aSecurityHubControlWithoutRecordedMappingsHasThoseOfItsGuide() {
        String arn = list("{\"Filter\":{\"Implementations\":{\"Identifiers\":[\"MSK.2\"]}}}")
                .at("/Controls/0/Arn").asString();
        JsonNode found = mappings("{\"Filter\":{\"ControlArns\":[\"" + arn + "\"]}}", "aws").path("ControlMappings");
        assertEquals(4, found.size());
        found.forEach(each -> assertEquals("CRI-Profile-v2.2", each.at("/Mapping/Framework/Name").asString()));
    }

    @Test
    void everyMappingIsListedOnceAcrossPages() {
        JsonNode first = mappings("{}", "aws");
        JsonNode second = mappings("{\"NextToken\":\"" + first.path("NextToken").asString() + "\"}", "aws");
        assertEquals(1000, first.path("ControlMappings").size());
        assertFalse(second.has("NextToken"));
        Set<JsonNode> all = new HashSet<>();
        first.path("ControlMappings").forEach(all::add);
        second.path("ControlMappings").forEach(all::add);
        assertEquals(1000 + second.path("ControlMappings").size(), all.size());
        all.forEach(each -> get(JsonNodes.asText(each.path("ControlArn")), "aws"));
    }

    @Test
    void theRegionsOfARecordedControlAreRegions() {
        for (String control : List.of(CONTROL + "39o509cq5imkyls30q7qc6ynd", COGNITO_CONFIG)) {
            List<String> regions = JsonNodes.asTexts(get(control, "aws")
                    .path("RegionConfiguration").path("DeployableRegions"));
            assertTrue(regions.contains("us-west-2"), regions.toString());
            assertTrue(regions.stream().allMatch(AwsRegions::isRegionId), regions.toString());
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "ListControlMappings ; {\"MaxResults\":1001} ; maxResults' failed to satisfy constraint: Member must have value less than or equal to 1000",
            "ListControlMappings ; {\"Filter\":{\"MappingTypes\":[\"OTHER\"]}} ; filter.mappingTypes' failed to satisfy constraint: Member must satisfy constraint: [Member must satisfy enum value set: [RELATED_CONTROL, COMMON_CONTROL, FRAMEWORK]]",
            "ListControlMappings ; {\"Filter\":{\"ControlArns\":[\"arn:aws:controlcatalog:::control/aaaaaaaaa\",\"arn:aws:controlcatalog:::control/bbbbbbbbb\"]}} ; filter.controlArns' failed to satisfy constraint: Member must have length less than or equal to 1",
            "ListControls ; {\"MaxResults\":101} ; maxResults' failed to satisfy constraint: Member must have value less than or equal to 100",
            "ListControls ; {\"Filter\":{\"GovernedProviders\":[\"aws\"]}} ; filter.governedProviders' failed to satisfy constraint: Member must satisfy constraint: [Member must have length less than or equal to 64, Member must have length greater than or equal to 2, Member must satisfy regular expression pattern: [A-Z]{2,64}]",
            "GetControl ; {\"ControlArn\":\"arn:aws:controlcatalog:::domain/d4msesd9vvmzmmuvlv06m92uq\"} ; controlArn' failed to satisfy constraint: Member must satisfy regular expression pattern: arn:(aws(?:[-a-z]*)?):(controlcatalog|controltower):[a-zA-Z0-9-]*::control/[0-9a-zA-Z_\\-]+"})
    void aRequestOutOfBoundsIsRefusedAsAwsWordsIt(String operation, String body, String message) {
        JsonNode request = mapper.readTree(body);
        AwsException refused = assertThrows(AwsException.class, () -> {
            switch (operation) {
                case "GetControl" -> ControlCatalogControls.getControl(request, "aws", "us-east-1");
                case "ListControls" -> ControlCatalogControls.listControls(request, "aws");
                default -> ControlCatalogControls.listControlMappings(request, "aws");
            }
        });
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("1 validation error detected: Value at '" + message, refused.getMessage());
    }

    private JsonNode get(String arn, String partition) {
        return ControlCatalogControls.getControl(mapper.createObjectNode().put("ControlArn", arn), partition, "us-east-1");
    }

    private JsonNode list(String request) {
        return ControlCatalogControls.listControls(mapper.readTree(request), "aws");
    }

    private JsonNode mappings(String request, String partition) {
        return ControlCatalogControls.listControlMappings(mapper.readTree(request), partition);
    }
}
