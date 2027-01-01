package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.cidrCountRefusal;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** When a stack operation refuses the count of a {@code Fn::Cidr}, and what it leaves behind. */
class CloudFormationCidrCountServiceTest {

    private static final String REGION = "us-east-1";
    private static final String STACK = "cidr-count";
    /** A type whose previous properties a rollback applies again. */
    private static final String TYPE = "AWS::CloudWatch::Alarm";
    private static final String COUNT_FROM_PARAMETER = "{\"Ref\": \"Count\"}";

    private final Map<String, String> values = new HashMap<>();
    private final CloudFormationService service = CloudFormationServiceFixture.create(new StoresValues());

    /** Stores the property Value, and reads the one before an update as some provisioners do. */
    private final class StoresValues implements CfnResourceProvisioner {
        @Override
        public Set<String> resourceTypes() {
            return Set.of(TYPE);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            if (ctx.isUpdate()) {
                ctx.priorEngine().resolve(ctx.priorProperties().get("Value"));
            }
            values.put(resource.getLogicalId(), ctx.resolveOptional(properties, "Value"));
            resource.setPhysicalId(resource.getLogicalId());
            resource.getAttributes().put("Value", values.get(resource.getLogicalId()));
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
            values.remove(physicalId);
        }
    }

    @AfterEach
    void stopService() {
        service.stop();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "257", "many"})
    void aCreateIsRefusedAndLeavesNoStack(String count) {
        assertRefused(count, () -> deploy("CREATE", template(COUNT_FROM_PARAMETER, ""), count));

        AwsException missing = assertThrows(AwsException.class, this::stack);
        assertEquals("Stack with id " + STACK + " does not exist", missing.getMessage());
    }

    @Test
    void aCountInAnOutputIsRefusedToo() {
        String output = """
                , "Outputs": {"Blocks": {"Value": {"Fn::Join": [",", {"Fn::Cidr": ["fd00::/48", 300, 64]}]}}}""";

        assertRefused("300", () -> deploy("CREATE", template("1", output), "1"));
    }

    @Test
    void anUpdateIsRefusedWhenOnlyTheParameterPassesTheLimit() throws Exception {
        String template = template(COUNT_FROM_PARAMETER, "");
        deploy("CREATE", template, "255");
        assertEquals("CREATE_COMPLETE", stack().getStatus());
        deploy("UPDATE", template, "256");
        assertEquals("UPDATE_COMPLETE", stack().getStatus());
        assertEquals(256, values.get("Blocks").split(",").length);

        assertRefused("257", () -> deploy("UPDATE", template, "257"));

        assertEquals("UPDATE_COMPLETE", stack().getStatus());
        assertEquals(256, values.get("Blocks").split(",").length);
    }

    /** The request's check has no value for these; the resource fails with the same message. */
    @Test
    void aCountReadFromAResourceFailsTheStackWhenItIsKnown() throws Exception {
        deploy("CREATE", template("{\"Fn::GetAtt\": [\"Source\", \"Value\"]}", ""), "257");

        assertEquals("ROLLBACK_COMPLETE", stack().getStatus());
        assertEquals(cidrCountRefusal("257"), failureOfBlocks("CREATE_FAILED"));
    }

    @Test
    void aCountReadFromAResourceFailsTheUpdateAndRollsBack() throws Exception {
        String template = template("{\"Fn::GetAtt\": [\"Source\", \"Value\"]}", "");
        deploy("CREATE", template, "2");

        deploy("UPDATE", template, "257");

        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack().getStatus());
        assertEquals(cidrCountRefusal("257"), failureOfBlocks("UPDATE_FAILED"));
        assertEquals("10.0.0.0/24,10.0.1.0/24", values.get("Blocks"));
    }

    @Test
    void aCountReadFromAResourceWithinTheLimitDeploys() throws Exception {
        deploy("CREATE", template("{\"Fn::GetAtt\": [\"Source\", \"Value\"]}", ""), "2");

        assertEquals("CREATE_COMPLETE", stack().getStatus());
        assertEquals("10.0.0.0/24,10.0.1.0/24", values.get("Blocks"));
    }

    /** The parameter holds the name of the Parameter Store value until the stack is deployed. */
    @Test
    void aCountReadFromParameterStoreIsNotRefusedByTheRequest() {
        String template = template(COUNT_FROM_PARAMETER, "")
                .replace("{\"Type\": \"String\"}", "{\"Type\": \"AWS::SSM::Parameter::Value<String>\"}");

        assertEquals("CREATE_COMPLETE", service.createChangeSet(STACK, "from-store", "CREATE", template, null,
                Map.of("Count", "/blocks"), List.of(), Map.of(), REGION).getStatus());
    }

    @Test
    void aCountThatNoConditionChoosesIsNotRefused() throws Exception {
        String unused = """
                , "Unused": {"Type": "%s", "Condition": "Never",
                    "Properties": {"Value": {"Fn::Cidr": ["10.0.0.0/8", 300, 8]}}}""".formatted(TYPE);
        deploy("CREATE", """
                {"Conditions": {"Never": {"Fn::Equals": ["a", "b"]}},
                 "Resources": {"Blocks": {"Type": "%s", "Properties": {"Value": {"Fn::If": ["Never",
                    {"Fn::Cidr": ["10.0.0.0/8", 300, 8]}, "chosen"]}}}%s}}
                """.formatted(TYPE, unused), "1");

        assertEquals("CREATE_COMPLETE", stack().getStatus());
        assertEquals(Map.of("Blocks", "chosen"), values);
    }

    /** A Floci that did not limit the count may have created the stack; the update that corrects it still works. */
    @Test
    void aStackDeployedWithACountPastTheLimitCanBeUpdated() throws Exception {
        deploy("CREATE", template("1", ""), "1");
        stack().setTemplateBody(template("300", ""));

        deploy("UPDATE", template("2", ""), "1");

        assertEquals("UPDATE_COMPLETE", stack().getStatus());
        assertEquals("10.0.0.0/24,10.0.1.0/24", values.get("Blocks"));
    }

    /** The old template still compares as what it resolved to, so a changed mapping reaches the resource that reads it. */
    @Test
    void correctingACountPastTheLimitStillAppliesAChangedMapping() throws Exception {
        deploy("CREATE", templateWithMapping("1", "before"), "1");
        stack().setTemplateBody(templateWithMapping("300", "before"));

        deploy("UPDATE", templateWithMapping("2", "after"), "1");

        assertEquals("UPDATE_COMPLETE", stack().getStatus());
        assertEquals("10.0.0.0/24,10.0.1.0/24", values.get("Blocks"));
        assertEquals("after", values.get("Mapped"));
    }

    /** What the branch that is not chosen reads does not put the check off until the deployment. */
    @Test
    void aChosenCountIsRefusedBesideABranchThatReadsAnExport() {
        String template = template("{\"Fn::If\": [\"Never\", {\"Fn::ImportValue\": \"blocks\"}, 300]}",
                ", \"Conditions\": {\"Never\": {\"Fn::Equals\": [\"a\", \"b\"]}}");

        assertRefused("300", () -> deploy("CREATE", template, "1"));
    }

    @Test
    void aStackDeployedWithACountPastTheLimitCanBeDeleted() throws Exception {
        deploy("CREATE", template("1", ""), "1");
        stack().setTemplateBody(template("300", ""));

        service.deleteStack(STACK, REGION, "000000000000").get(30, TimeUnit.SECONDS);

        assertEquals(Map.of(), values);
    }

    private String failureOfBlocks(String status) {
        return service.describeStackEvents(STACK, REGION).stream()
                .filter(event -> "Blocks".equals(event.getLogicalResourceId())
                        && status.equals(event.getResourceStatus()))
                .findFirst().orElseThrow().getResourceStatusReason();
    }

    private static void assertRefused(String count, Executable deployment) {
        AwsException refused = assertThrows(AwsException.class, deployment);
        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(cidrCountRefusal(count), refused.getMessage());
    }

    private static String template(String count, String more) {
        return """
                {"Parameters": {"Count": {"Type": "String"}},
                 "Resources": {
                   "Source": {"Type": "%1$s", "Properties": {"Value": {"Ref": "Count"}}},
                   "Blocks": {"Type": "%1$s", "Properties": {"Value": {"Fn::Cidr": ["10.0.0.0/8", %2$s, 8]}}}
                 }%3$s}
                """.formatted(TYPE, count, more);
    }

    private static String templateWithMapping(String count, String mapped) {
        return template(count, ", \"Mappings\": {\"Names\": {\"all\": {\"name\": \"" + mapped + "\"}}}")
                .replace("\"Resources\": {", """
                        "Resources": {
                           "Mapped": {"Type": "%s", "Properties": {"Value": {"Fn::FindInMap": ["Names", "all", "name"]}}},
                        """.formatted(TYPE));
    }

    private void deploy(String type, String template, String count) throws Exception {
        CloudFormationServiceFixture.deploy(service, STACK, type, template, Map.of("Count", count));
    }

    private Stack stack() {
        return CloudFormationServiceFixture.stack(service, STACK);
    }
}
