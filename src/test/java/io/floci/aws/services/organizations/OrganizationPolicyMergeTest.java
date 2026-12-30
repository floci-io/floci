package io.floci.aws.services.organizations;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The inheritance examples of the Organizations user guide, and what follows from its rules beside them. */
class OrganizationPolicyMergeTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ROOT = costCenter("""
            "tag_value": {"@@assign": ["Development", "Support"]}""");

    @Test
    void aChildAssignsOverTheInheritedValuesAndAddsASetting() {
        assertEffective(effectiveCostCenter("""
                "tag_value": ["Sandbox"], "enforced_for": ["redshift:*", "dynamodb:table"]"""),
                List.of(ROOT), List.of(costCenter("""
                        "tag_value": {"@@assign": ["Sandbox"]},
                        "enforced_for": {"@@assign": ["redshift:*", "dynamodb:table"]}""")));
    }

    @Test
    void valuesAreAppendedThenRemoved() {
        String append = costCenter("""
                "tag_value": {"@@append": ["Marketing", "Support"]}, "enforced_for": {"@@append": ["redshift:*"]}""");
        assertEffective(effectiveCostCenter("""
                "tag_value": ["Development", "Support", "Marketing"], "enforced_for": ["redshift:*"]"""),
                List.of(ROOT), List.of(append));
        assertEffective(effectiveCostCenter("\"tag_value\": [\"Support\"]"), List.of(ROOT), List.of(append),
                List.of(costCenter("""
                        "tag_value": {"@@remove": ["Development", "Marketing"]},
                        "enforced_for": {"@@remove": ["redshift:*", "dynamodb:table"]}""")));
    }

    @Test
    void aParentRestrictsTheOperatorsOfEveryLevelBelow() {
        String parent = project("""
                "tag_key": {"@@operators_allowed_for_child_policies": ["@@none"], "@@assign": "Project"},
                "tag_value": {"@@operators_allowed_for_child_policies": ["@@append"],
                              "@@assign": ["Maintenance", "Escalations"]}""");
        String child = project("""
                "tag_key": {"@@assign": "PROJECT"},
                "tag_value": {"@@operators_allowed_for_child_policies": ["@@all"], "@@append": ["Research"]}""");
        String grandchild = project("\"tag_value\": {\"@@assign\": [\"Other\"], \"@@remove\": [\"Maintenance\"]}");
        assertEffective(project("""
                "tag_key": "Project", "tag_value": ["Maintenance", "Escalations", "Research"]"""),
                List.of(parent), List.of(child), List.of(grandchild));
    }

    @Test
    void controlsOfOneLevelLeaveWhatBothAllow() {
        String appendOnly = project("""
                "tag_value": {"@@operators_allowed_for_child_policies": ["@@append"], "@@assign": ["Maintenance"]}""");
        String appendAndRemove = project("""
                "tag_value": {"@@operators_allowed_for_child_policies": ["@@append", "@@remove"]}""");
        assertEffective(project("\"tag_value\": [\"Maintenance\", \"Research\"]"),
                List.of(appendOnly, appendAndRemove), List.of(project("""
                        "tag_value": {"@@append": ["Research"], "@@remove": ["Maintenance"]}""")));
    }

    @Test
    void theFirstPolicyOfALevelAssignsASetting() {
        assertEffective(project("\"tag_key\": \"PROJECT\", \"tag_value\": [\"Maintenance\"]"), List.of(
                project("\"tag_key\": {\"@@assign\": \"PROJECT\"}, \"tag_value\": {\"@@append\": [\"Maintenance\"]}"),
                project("\"tag_key\": {\"@@assign\": \"project\"}")));
    }

    @Test
    void aControlOnAKeyDecidesWhetherItTakesMoreKeys() {
        String locked = """
                {"services": {"@@operators_allowed_for_child_policies": ["@@none"],
                  "default": {"opt_out_policy": {"@@assign": "optOut"}}}}""";
        String child = """
                {"services": {"lex": {"opt_out_policy": {"@@assign": "optIn"}},
                  "default": {"opt_out_policy": {"@@assign": "optIn"}}}}""";
        assertEffective("{\"services\": {\"default\": {\"opt_out_policy\": \"optIn\"}}}",
                List.of(locked), List.of(child));
        assertEffective("""
                {"services": {"default": {"opt_out_policy": "optIn"}, "lex": {"opt_out_policy": "optIn"}}}""",
                List.of(locked.replace("@@none", "@@append")), List.of(child));
    }

    @Test
    void tagPolicyKeysAreComparedWithoutRegardToCase() {
        assertEffective(effectiveCostCenter("\"tag_value\": [\"Sandbox\"]"), List.of(ROOT), List.of("""
                {"tags": {"COSTCENTER": {"tag_value": {"@@assign": ["Sandbox"]}}}}"""));
    }

    @Test
    void anAssignedEmptyListStaysAndARemovalFromNothingLeavesNothing() {
        assertEffective("{\"regions\": {\"disabled\": []}}", List.of("""
                {"regions": {"disabled": {"@@assign": []}, "enabled": {"@@remove": ["us-east-1"]}}}"""));
        assertEffective("{}", List.of("{}"));
        assertEffective("{}", List.of("{\"regions\": {\"enabled\": {\"@@remove\": [\"us-east-1\"]}}}"));
    }

    @Test
    void aMemberWithoutAnOperatorIsAssigned() {
        assertEffective("{\"mode\": \"child\", \"kept\": true}", List.of("{\"mode\": \"parent\", \"kept\": true}"),
                List.of("{\"mode\": \"child\"}"));
    }

    @SafeVarargs
    private static void assertEffective(String expected, List<String>... levels) {
        OrganizationPolicyMerge merge = new OrganizationPolicyMerge();
        Arrays.stream(levels).forEach(level -> merge.addLevel(level.stream()
                .map(policy -> (ObjectNode) MAPPER.readTree(policy)).toList()));
        assertEquals(MAPPER.readTree(expected), merge.effectivePolicy());
    }

    private static String costCenter(String settings) {
        return "{\"tags\": {\"costcenter\": {\"tag_key\": {\"@@assign\": \"CostCenter\"}, " + settings + "}}}";
    }

    private static String effectiveCostCenter(String settings) {
        return "{\"tags\": {\"costcenter\": {\"tag_key\": \"CostCenter\", " + settings + "}}}";
    }

    private static String project(String settings) {
        return "{\"tags\": {\"project\": {" + settings + "}}}";
    }
}
