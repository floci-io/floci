package io.floci.aws.services.cloudformation;

import io.floci.aws.services.redshift.RedshiftScheduledActionService;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RedshiftContainerMocks;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.Cluster;
import software.amazon.awssdk.services.redshift.model.DescribeResizeResponse;
import software.amazon.awssdk.services.redshift.model.ScheduledAction;
import software.amazon.awssdk.services.redshift.model.ScheduledActionNotFoundException;
import software.amazon.awssdk.services.redshift.model.ScheduledActionState;

import java.time.Instant;
import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Provisions {@code AWS::Redshift::ScheduledAction} through a stack and reads it back through Redshift:
 * {@code Ref}, {@code State} and {@code NextInvocations} describe the action, an update changes it in place
 * and keeps a property the template drops, a later resource's failure puts it back, a new
 * {@code ScheduledActionName} replaces it, and deleting the stack removes it. The cluster's container is
 * mocked, so the test needs no Docker.
 */
@QuarkusTest
class RedshiftScheduledActionCfnIntegrationTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/scheduler";
    private static final String ONCE = "at(2099-01-01T00:00:00)";

    @InjectMock
    RedshiftContainerManager containers;

    @InjectMock
    RedshiftProxyManager proxies;

    @Inject
    RedshiftScheduledActionService scheduledActions;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("rs-scheduled-cfn-it");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void prepareRuntime() {
        RedshiftContainerMocks.startWithoutDocker(containers);
    }

    @Test
    void createModifyRollBackReplaceAndDeleteScheduledAction() {
        String cluster = stack.name() + "-wh";
        String name = stack.name() + "-pause";
        String renamed = name + "-2";
        RedshiftClient redshift = stack.client(RedshiftClient.builder());
        redshift.createCluster(request -> request.clusterIdentifier(cluster).nodeType("ra3.large")
                .masterUsername("admin").masterUserPassword("Scheduled123"));
        try {
            Stack created = stack.create(template(name, cluster, ONCE, "pause once", true, false));
            assertEquals(name, output(created, "Ref"));
            assertEquals("ACTIVE", output(created, "State"));
            assertEquals("2099-01-01T00:00:00Z", output(created, "NextInvocations"));
            ScheduledAction action = actions(redshift, name).getFirst();
            assertEquals(cluster, action.targetAction().pauseCluster().clusterIdentifier());
            assertEquals(ROLE, action.iamRole());
            assertEquals(ONCE, action.schedule());
            assertEquals("pause once", action.scheduledActionDescription());
            assertEquals(ScheduledActionState.ACTIVE, action.state());

            // ModifyScheduledAction leaves an omitted member as it was, so the dropped description stays.
            Stack disabled = stack.update(template(name, cluster, ONCE, null, false, false), "UPDATE_COMPLETE");
            assertEquals(name, output(disabled, "Ref"));
            assertEquals("DISABLED", output(disabled, "State"));
            assertEquals("", output(disabled, "NextInvocations"));
            ScheduledAction modified = actions(redshift, name).getFirst();
            assertEquals(ScheduledActionState.DISABLED, modified.state());
            assertEquals("pause once", modified.scheduledActionDescription());

            stack.update(template(name, cluster, "cron(0 6 * * ? *)", "changed", true, true),
                    "UPDATE_ROLLBACK_COMPLETE");
            ScheduledAction restored = actions(redshift, name).getFirst();
            assertEquals(ONCE, restored.schedule());
            assertEquals("pause once", restored.scheduledActionDescription());
            assertEquals(ScheduledActionState.DISABLED, restored.state());

            // ScheduledActionName is create-only: a new one makes a new action, and the commit deletes the old one.
            Stack replaced = stack.update(template(renamed, cluster, ONCE, "pause once", true, false),
                    "UPDATE_COMPLETE");
            assertEquals(renamed, output(replaced, "Ref"));
            assertEquals("ACTIVE", output(replaced, "State"));
            assertEquals(renamed, actions(redshift, renamed).getFirst().scheduledActionName());
            assertThrows(ScheduledActionNotFoundException.class, () -> actions(redshift, name));

            CfnStackWaits.deleteStack(stack.name());

            assertThrows(ScheduledActionNotFoundException.class, () -> actions(redshift, renamed));
        } finally {
            redshift.deleteCluster(request -> request.clusterIdentifier(cluster).skipFinalClusterSnapshot(true));
        }
    }

    @Test
    void resizeClusterTargetRoundTripsUpdatesRollsBackAndExecutesAgainstRealRedshiftService() {
        String cluster = stack.name() + "-resize-wh";
        String name = stack.name() + "-resize";
        RedshiftClient redshift = stack.client(RedshiftClient.builder());
        redshift.createCluster(request -> request.clusterIdentifier(cluster).nodeType("ra3.large")
                .masterUsername("admin").masterUserPassword("Scheduled123"));
        try {
            Stack created = stack.create(resizeTemplate(name, cluster, "multi-node", "ra3.xlplus", 4, null, false));
            assertEquals(name, output(created, "Ref"));
            assertEquals("ACTIVE", output(created, "State"));

            ScheduledAction action = actions(redshift, name).getFirst();
            assertEquals(cluster, action.targetAction().resizeCluster().clusterIdentifier());
            assertEquals("multi-node", action.targetAction().resizeCluster().clusterType());
            assertEquals("ra3.xlplus", action.targetAction().resizeCluster().nodeType());
            assertEquals(4, action.targetAction().resizeCluster().numberOfNodes());
            assertNull(action.targetAction().resizeCluster().classic());

            stack.update(resizeTemplate(name, cluster, "multi-node", "ra3.4xlarge", 2, Boolean.FALSE, false),
                    "UPDATE_COMPLETE");
            ScheduledAction updated = actions(redshift, name).getFirst();
            assertEquals("ra3.4xlarge", updated.targetAction().resizeCluster().nodeType());
            assertEquals(2, updated.targetAction().resizeCluster().numberOfNodes());
            assertEquals(false, updated.targetAction().resizeCluster().classic());

            stack.update(resizeTemplate(name, cluster, "multi-node", "dc2.8xlarge", 8, Boolean.TRUE, true),
                    "UPDATE_ROLLBACK_COMPLETE");
            ScheduledAction rolledBack = actions(redshift, name).getFirst();
            assertEquals("ra3.4xlarge", rolledBack.targetAction().resizeCluster().nodeType());
            assertEquals(2, rolledBack.targetAction().resizeCluster().numberOfNodes());
            assertEquals(false, rolledBack.targetAction().resizeCluster().classic());

            scheduledActions.runScheduledActions(Instant.parse("2099-01-01T00:05:00Z"));
            Cluster resized = redshift.describeClusters(r -> r.clusterIdentifier(cluster)).clusters().getFirst();
            assertEquals("ra3.4xlarge", resized.nodeType());
            assertEquals(2, resized.numberOfNodes());
            DescribeResizeResponse resizeStatus = redshift.describeResize(r -> r.clusterIdentifier(cluster));
            assertEquals("SUCCEEDED", resizeStatus.status());
            assertEquals("ra3.4xlarge", resizeStatus.targetNodeType());
            assertEquals(2, resizeStatus.targetNumberOfNodes());

            CfnStackWaits.deleteStack(stack.name());
            assertThrows(ScheduledActionNotFoundException.class, () -> actions(redshift, name));
        } finally {
            redshift.deleteCluster(request -> request.clusterIdentifier(cluster).skipFinalClusterSnapshot(true));
        }
    }

    private static String resizeTemplate(String name, String cluster, String clusterType, String nodeType,
                                         int numberOfNodes, Boolean classic, boolean laterFails) {
        String classicValue = classic == null ? "{\"Ref\": \"AWS::NoValue\"}" : classic.toString();
        return """
                {
                  "Resources": {
                    "ScaleUp": {
                      "Type": "AWS::Redshift::ScheduledAction",
                      "Properties": {
                        "ScheduledActionName": "%s",
                        "TargetAction": {
                          "ResizeCluster": {
                            "ClusterIdentifier": "%s",
                            "ClusterType": "%s",
                            "NodeType": "%s",
                            "NumberOfNodes": %d,
                            "Classic": %s
                          }
                        },
                        "Schedule": "%s",
                        "IamRole": "%s"
                      }
                    }%s
                  },
                  "Outputs": {
                    "Ref": {"Value": {"Ref": "ScaleUp"}},
                    "State": {"Value": {"Fn::GetAtt": ["ScaleUp", "State"]}}
                  }
                }
                """.formatted(name, cluster, clusterType, nodeType, numberOfNodes, classicValue, ONCE, ROLE,
                laterFails ? CfnStackWaits.failingResourceAfter("ScaleUp") : "");
    }

    private static List<ScheduledAction> actions(RedshiftClient redshift, String name) {
        return redshift.describeScheduledActions(request -> request.scheduledActionName(name)).scheduledActions();
    }

    private static String template(String name, String cluster, String schedule, String description,
                                   boolean enable, boolean laterFails) {
        return """
            {
              "Resources": {
                "Nightly": {
                  "Type": "AWS::Redshift::ScheduledAction",
                  "Properties": {
                    "ScheduledActionName": "%s",
                    "TargetAction": {"PauseCluster": {"ClusterIdentifier": "%s"}},
                    "Schedule": "%s",
                    "IamRole": "%s",%s
                    "Enable": %s
                  }
                }%s
              },
              "Outputs": {
                "Ref": {"Value": {"Ref": "Nightly"}},
                "State": {"Value": {"Fn::GetAtt": ["Nightly", "State"]}},
                "NextInvocations": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Nightly", "NextInvocations"]}]}}
              }
            }
            """.formatted(name, cluster, schedule, ROLE,
                description == null ? "" : "\n        \"ScheduledActionDescription\": \"" + description + "\",",
                enable, laterFails ? CfnStackWaits.failingResourceAfter("Nightly") : "");
    }
}
