package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeStateMachineAliasResponse;
import software.amazon.awssdk.services.sfn.model.RoutingConfigurationListItem;
import software.amazon.awssdk.services.sfn.model.StateMachineVersionListItem;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stack's {@code AWS::StepFunctions::StateMachineVersion} and {@code AWS::StepFunctions::StateMachineAlias}. */
@QuarkusTest
class StepFunctionsVersionAliasCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sfn-alias");

    @Test
    void aNewRevisionReplacesTheVersionAndTheAliasFollowsItInPlace() {
        Stack created = stack.create(template("Red", "first", routing(), ""));
        String machine = output(created, "Machine");
        String version = output(created, "VersionRef");
        String alias = output(created, "AliasRef");
        assertEquals(machine + ":1", version);
        assertEquals(version, output(created, "VersionArn"));
        assertEquals(machine + ":live", alias);
        assertEquals(alias, output(created, "AliasArn"));
        assertEquals("INITIAL", output(created, "Revision"));
        assertRouted(alias, "first", version);

        Stack updated = stack.update(template("Blue", "second", routing(), ""), "UPDATE_COMPLETE");

        String next = output(updated, "VersionRef");
        assertEquals(machine + ":2", next);
        assertEquals(sfn().describeStateMachine(request -> request.stateMachineArn(machine)).revisionId(),
                output(updated, "Revision"));
        assertEquals(alias, output(updated, "AliasRef"));
        assertRouted(alias, "second", next);
        assertEquals(List.of(next), versions(machine));

        CfnStackWaits.deleteStack(stack.name());
        AwsSdkErrors.assertAwsError("ResourceNotFound", 400,
                () -> sfn().describeStateMachineAlias(request -> request.stateMachineAliasArn(alias)));
        AwsSdkErrors.assertAwsError("StateMachineDoesNotExist", 400,
                () -> sfn().describeStateMachine(request -> request.stateMachineArn(next)));
    }

    @Test
    void aFailedUpdatePutsTheAliasBackOnItsVersion() {
        Stack created = stack.create(template("Red", "before", preference("ALL_AT_ONCE"), ""));
        String version = output(created, "VersionRef");
        String alias = output(created, "AliasRef");
        assertRouted(alias, "before", version);

        stack.update(template("Blue", "after", preference("CANARY"), CfnStackWaits.failingResourceAfter("Alias")),
                "UPDATE_ROLLBACK_COMPLETE");

        // The alias moved before the stack failed, so there was something to put back.
        List<StackEvent> events = stack.client(CloudFormationClient.builder())
                .describeStackEvents(request -> request.stackName(stack.name())).stackEvents();
        String moved = "CANARY shift over 90 minutes not emulated: "
                + "the alias points at its version with all traffic at once";
        assertTrue(events.stream().anyMatch(event -> "Alias".equals(event.logicalResourceId())
                && moved.equals(event.resourceStatusReason())), events.toString());
        assertRouted(alias, "before", version);
        assertEquals(List.of(version), versions(output(created, "Machine")));
    }

    private void assertRouted(String alias, String description, String version) {
        DescribeStateMachineAliasResponse described =
                sfn().describeStateMachineAlias(request -> request.stateMachineAliasArn(alias));
        assertEquals(description, described.description());
        assertEquals(1, described.routingConfiguration().size());
        RoutingConfigurationListItem route = described.routingConfiguration().getFirst();
        assertEquals(version, route.stateMachineVersionArn());
        assertEquals(100, route.weight());
    }

    private List<String> versions(String machine) {
        return sfn().listStateMachineVersions(request -> request.stateMachineArn(machine)).stateMachineVersions()
                .stream().map(StateMachineVersionListItem::stateMachineVersionArn).toList();
    }

    private SfnClient sfn() {
        return stack.client(SfnClient.builder());
    }

    private static String routing() {
        return """
                "RoutingConfiguration":[{"StateMachineVersionArn":{"Ref":"Version"},"Weight":100}]""";
    }

    private static String preference(String type) {
        String shift = "ALL_AT_ONCE".equals(type) ? "" : ",\"Percentage\":30,\"Interval\":90";
        return """
                "DeploymentPreference":{"StateMachineVersionArn":{"Ref":"Version"},"Type":"%s"%s}"""
                .formatted(type, shift);
    }

    /** A machine whose only state is {@code state}, its version, pinned to its revision, and the alias on it. */
    private static String template(String state, String description, String routing, String more) {
        return """
                {
                  "Resources":{
                    "Role":{"Type":"AWS::IAM::Role","Properties":{
                      "AssumeRolePolicyDocument":{"Version":"2012-10-17","Statement":[{
                        "Effect":"Allow","Principal":{"Service":"states.amazonaws.com"},
                        "Action":"sts:AssumeRole"}]}}},
                    "Machine":{"Type":"AWS::StepFunctions::StateMachine","Properties":{
                      "RoleArn":{"Fn::GetAtt":["Role","Arn"]},
                      "Definition":{"StartAt":"%1$s","States":{"%1$s":{"Type":"Succeed"}}}}},
                    "Version":{"Type":"AWS::StepFunctions::StateMachineVersion","Properties":{
                      "StateMachineArn":{"Ref":"Machine"},
                      "StateMachineRevisionId":{"Fn::GetAtt":["Machine","StateMachineRevisionId"]}}},
                    "Alias":{"Type":"AWS::StepFunctions::StateMachineAlias","Properties":{
                      "Name":"live","Description":"%2$s",%3$s}}%4$s
                  },
                  "Outputs":{
                    "Machine":{"Value":{"Ref":"Machine"}},
                    "Revision":{"Value":{"Fn::GetAtt":["Machine","StateMachineRevisionId"]}},
                    "VersionRef":{"Value":{"Ref":"Version"}},
                    "VersionArn":{"Value":{"Fn::GetAtt":["Version","Arn"]}},
                    "AliasRef":{"Value":{"Ref":"Alias"}},
                    "AliasArn":{"Value":{"Fn::GetAtt":["Alias","Arn"]}}
                  }
                }
                """.formatted(state, description, routing, more);
    }
}
