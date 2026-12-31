package io.floci.aws.services.controlcatalog;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.Set;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ControlCatalogOntologyTest {

    private static final String ASSETS = "arn:aws:controlcatalog:::domain/d4msesd9vvmzmmuvlv06m92uq";
    private static final String INVENTORY = "arn:aws:controlcatalog:::objective/ad11p1961s8erra9m185wa1nn";

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void everyPageTogetherGivesTheWholeCatalogOnce() {
        assertEquals(13, everyArn(ControlCatalogOntology::listDomains, "Domains", 5));
        assertEquals(54, everyArn(ControlCatalogOntology::listObjectives, "Objectives", 20));
        assertEquals(222, everyArn(ControlCatalogOntology::listCommonControls, "CommonControls", 100));
    }

    @Test
    void aRequestWhoseMembersAreNullIsTheFirstPageOfEverything() {
        ObjectNode request = mapper.createObjectNode().putNull("MaxResults").putNull("NextToken")
                .putNull("CommonControlFilter");
        assertEquals(100, ControlCatalogOntology.listCommonControls(request, "aws").path("CommonControls").size());
    }

    @Test
    void aFilterGivesOnlyWhatBelongsToIt() {
        JsonNode objectives = objectives("[{\"Arn\": \"" + ASSETS + "\"}]").path("Objectives");
        assertFalse(objectives.isEmpty());
        for (JsonNode objective : objectives) {
            assertEquals(ASSETS, objective.path("Domain").path("Arn").stringValue());
            assertEquals("Asset management", objective.path("Domain").path("Name").stringValue());
        }
        JsonNode controls = commonControls("[{\"Arn\": \"" + INVENTORY + "\"}]", "aws").path("CommonControls");
        assertFalse(controls.isEmpty());
        for (JsonNode control : controls) {
            assertEquals(INVENTORY, control.path("Objective").path("Arn").stringValue());
        }
        assertTrue(objectives("[{\"Arn\": \"arn:aws:controlcatalog:::domain/unknown\"}]").path("Objectives").isEmpty());
    }

    @Test
    void everyArnIsInThePartitionOfTheRequest() {
        String objective = INVENTORY.replace("arn:aws:", "arn:aws-cn:");
        JsonNode control = commonControls("[{\"Arn\": \"" + objective + "\"}]", "aws-cn").path("CommonControls").path(0);
        assertTrue(control.path("Arn").stringValue().startsWith("arn:aws-cn:controlcatalog:::common-control/"));
        assertEquals(ASSETS.replace("arn:aws:", "arn:aws-cn:"), control.path("Domain").path("Arn").stringValue());
        assertEquals(objective, control.path("Objective").path("Arn").stringValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[{\"Arn\": \"arn:aws:controlcatalog:::domain/aaaa\"}, {\"Arn\": \"arn:aws:controlcatalog:::domain/bbbb\"}]",
            "[{}]", "[{\"Arn\": null}]"})
    void aFilterNotNamingOneDomainIsRefused(String domains) {
        AwsException refused = assertThrows(AwsException.class, () -> objectives(domains));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("The provided filter is not valid. Ensure that each part of the filter is valid, and try again.",
                refused.getMessage());
    }

    @Test
    void aValueOutsideItsConstraintIsRefusedWithoutBeingQuoted() {
        ObjectNode request = mapper.createObjectNode().put("MaxResults", 101);
        AwsException refused = assertThrows(AwsException.class,
                () -> ControlCatalogOntology.listDomains(request, "aws"));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("1 validation error detected: Value at 'maxResults' failed to satisfy constraint: "
                + "Member must have value less than or equal to 100", refused.getMessage());
    }

    @Test
    void aTokenOfAnotherListIsRefused() {
        ObjectNode request = mapper.createObjectNode().put("MaxResults", 1);
        String token = ControlCatalogOntology.listDomains(request, "aws").path("NextToken").stringValue();
        request.put("NextToken", token);
        AwsException refused = assertThrows(AwsException.class,
                () -> ControlCatalogOntology.listObjectives(request, "aws"));
        assertEquals("The NextToken parameter is not valid or expired.", refused.getMessage());
    }

    private int everyArn(BiFunction<JsonNode, String, ObjectNode> list, String member, int pageSize) {
        Set<String> arns = new HashSet<>();
        int listed = 0;
        ObjectNode request = mapper.createObjectNode().put("MaxResults", pageSize);
        JsonNode page = list.apply(request, "aws");
        while (true) {
            assertTrue(page.path(member).size() <= pageSize);
            for (JsonNode item : page.path(member)) {
                arns.add(item.path("Arn").stringValue());
                listed++;
            }
            if (!page.has("NextToken")) {
                break;
            }
            request.put("NextToken", page.path("NextToken").stringValue());
            page = list.apply(request, "aws");
        }
        assertEquals(listed, arns.size());
        return listed;
    }

    private JsonNode objectives(String domains) {
        return ControlCatalogOntology.listObjectives(
                mapper.readTree("{\"ObjectiveFilter\": {\"Domains\": " + domains + "}}"), "aws");
    }

    private JsonNode commonControls(String objectives, String partition) {
        return ControlCatalogOntology.listCommonControls(
                mapper.readTree("{\"CommonControlFilter\": {\"Objectives\": " + objectives + "}}"), partition);
    }
}
