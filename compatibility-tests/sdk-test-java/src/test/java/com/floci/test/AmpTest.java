package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.amp.AmpClient;
import software.amazon.awssdk.services.amp.model.AlertManagerDefinitionDescription;
import software.amazon.awssdk.services.amp.model.AlertManagerDefinitionStatusCode;
import software.amazon.awssdk.services.amp.model.CloudWatchLogDestination;
import software.amazon.awssdk.services.amp.model.ConflictException;
import software.amazon.awssdk.services.amp.model.CreateRuleGroupsNamespaceResponse;
import software.amazon.awssdk.services.amp.model.CreateWorkspaceResponse;
import software.amazon.awssdk.services.amp.model.DescribeResourcePolicyResponse;
import software.amazon.awssdk.services.amp.model.DescribeRuleGroupsNamespaceResponse;
import software.amazon.awssdk.services.amp.model.DescribeWorkspaceResponse;
import software.amazon.awssdk.services.amp.model.LimitsPerLabelSet;
import software.amazon.awssdk.services.amp.model.ListRuleGroupsNamespacesResponse;
import software.amazon.awssdk.services.amp.model.ListWorkspacesResponse;
import software.amazon.awssdk.services.amp.model.LoggingConfigurationMetadata;
import software.amazon.awssdk.services.amp.model.LoggingConfigurationStatus;
import software.amazon.awssdk.services.amp.model.LoggingConfigurationStatusCode;
import software.amazon.awssdk.services.amp.model.LoggingDestination;
import software.amazon.awssdk.services.amp.model.LoggingFilter;
import software.amazon.awssdk.services.amp.model.PutResourcePolicyResponse;
import software.amazon.awssdk.services.amp.model.QueryLoggingConfigurationMetadata;
import software.amazon.awssdk.services.amp.model.QueryLoggingConfigurationStatusCode;
import software.amazon.awssdk.services.amp.model.ResourceNotFoundException;
import software.amazon.awssdk.services.amp.model.RuleGroupsNamespaceStatusCode;
import software.amazon.awssdk.services.amp.model.ServiceQuotaExceededException;
import software.amazon.awssdk.services.amp.model.ValidationException;
import software.amazon.awssdk.services.amp.model.ValidationExceptionField;
import software.amazon.awssdk.services.amp.model.ValidationExceptionReason;
import software.amazon.awssdk.services.amp.model.WorkspaceConfigurationDescription;
import software.amazon.awssdk.services.amp.model.WorkspaceConfigurationStatusCode;
import software.amazon.awssdk.services.amp.model.WorkspacePolicyStatusCode;
import software.amazon.awssdk.services.amp.model.WorkspaceStatusCode;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Managed Prometheus (AMP)")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AmpTest {

    private static AmpClient amp;
    private static String alias;
    private static String workspaceId;
    private static String workspaceArn;

    @BeforeAll
    static void setup() {
        amp = TestFixtures.ampClient();
        alias = "sdk-test-workspace-" + System.currentTimeMillis();
    }

    @AfterAll
    static void cleanup() {
        if (amp != null) {
            if (workspaceId != null) {
                try {
                    amp.deleteWorkspace(r -> r.workspaceId(workspaceId));
                } catch (Exception ignored) {}
            }
            amp.close();
        }
    }

    @Test
    @Order(1)
    void createWorkspace() {
        CreateWorkspaceResponse response = amp.createWorkspace(r -> r
                .alias(alias)
                .tags(Map.of("team", "devops")));

        workspaceId = response.workspaceId();
        workspaceArn = response.arn();

        assertThat(workspaceId).startsWith("ws-");
        assertThat(workspaceArn).contains(":aps:").contains(":workspace/" + workspaceId);
        assertThat(response.status().statusCode()).isEqualTo(WorkspaceStatusCode.ACTIVE);
        assertThat(response.tags()).containsEntry("team", "devops");
    }

    @Test
    @Order(2)
    void describeWorkspace() {
        DescribeWorkspaceResponse response = amp.describeWorkspace(r -> r.workspaceId(workspaceId));

        assertThat(response.workspace().workspaceId()).isEqualTo(workspaceId);
        assertThat(response.workspace().alias()).isEqualTo(alias);
        assertThat(response.workspace().arn()).isEqualTo(workspaceArn);
        assertThat(response.workspace().status().statusCode()).isEqualTo(WorkspaceStatusCode.ACTIVE);
        assertThat(response.workspace().prometheusEndpoint()).contains("/workspaces/" + workspaceId);
        // Proves the wire timestamp is restJson1 epoch-seconds: an ISO string here fails SDK
        // deserialization before any assertion runs.
        assertThat(response.workspace().createdAt()).isNotNull();
        assertThat(response.workspace().tags()).containsEntry("team", "devops");
    }

    @Test
    @Order(3)
    void listWorkspacesByAliasPrefix() {
        ListWorkspacesResponse response = amp.listWorkspaces(r -> r.alias("sdk-test-workspace-"));

        assertThat(response.workspaces())
                .anySatisfy(w -> assertThat(w.workspaceId()).isEqualTo(workspaceId));
    }

    @Test
    @Order(4)
    void updateWorkspaceAlias() {
        amp.updateWorkspaceAlias(r -> r.workspaceId(workspaceId).alias(alias + "-renamed"));

        assertThat(amp.describeWorkspace(r -> r.workspaceId(workspaceId)).workspace().alias())
                .isEqualTo(alias + "-renamed");
    }

    @Test
    @Order(5)
    void tagResourceRoundTrip() {
        amp.tagResource(r -> r.resourceArn(workspaceArn).tags(Map.of("env", "test")));

        assertThat(amp.listTagsForResource(r -> r.resourceArn(workspaceArn)).tags())
                .containsEntry("team", "devops")
                .containsEntry("env", "test");

        amp.untagResource(r -> r.resourceArn(workspaceArn).tagKeys("env"));

        assertThat(amp.listTagsForResource(r -> r.resourceArn(workspaceArn)).tags())
                .containsEntry("team", "devops")
                .doesNotContainKey("env");
    }

    @Test
    @Order(6)
    void ruleGroupsNamespaceLifecycle() {
        // Cortex, which runs a namespace's rules, refuses a group without any.
        SdkBytes rules = SdkBytes.fromUtf8String(
                "groups:\n- name: alerts\n  rules:\n  - record: job:up:sum\n    expr: sum by (job) (up)\n");

        CreateRuleGroupsNamespaceResponse created = amp.createRuleGroupsNamespace(r -> r
                .workspaceId(workspaceId)
                .name("alerts")
                .data(rules)
                .tags(Map.of("team", "devops")));

        assertThat(created.name()).isEqualTo("alerts");
        assertThat(created.arn()).contains(":rulegroupsnamespace/" + workspaceId + "/alerts");
        assertThat(created.status().statusCode()).isEqualTo(RuleGroupsNamespaceStatusCode.ACTIVE);
        assertThat(created.tags()).containsEntry("team", "devops");

        DescribeRuleGroupsNamespaceResponse described = amp.describeRuleGroupsNamespace(r -> r
                .workspaceId(workspaceId).name("alerts"));

        assertThat(described.ruleGroupsNamespace().arn()).isEqualTo(created.arn());
        assertThat(described.ruleGroupsNamespace().data()).isEqualTo(rules);
        assertThat(described.ruleGroupsNamespace().createdAt()).isNotNull();
        assertThat(described.ruleGroupsNamespace().modifiedAt()).isNotNull();

        ListRuleGroupsNamespacesResponse listed = amp.listRuleGroupsNamespaces(r -> r
                .workspaceId(workspaceId).name("ale"));
        assertThat(listed.ruleGroupsNamespaces())
                .anySatisfy(n -> assertThat(n.name()).isEqualTo("alerts"));

        SdkBytes updated = SdkBytes.fromUtf8String(
                "groups:\n- name: updated\n  rules:\n  - alert: Down\n    expr: up == 0\n");
        amp.putRuleGroupsNamespace(r -> r.workspaceId(workspaceId).name("alerts").data(updated));

        assertThat(amp.describeRuleGroupsNamespace(r -> r.workspaceId(workspaceId).name("alerts"))
                .ruleGroupsNamespace().data()).isEqualTo(updated);

        amp.deleteRuleGroupsNamespace(r -> r.workspaceId(workspaceId).name("alerts"));

        assertThatThrownBy(() -> amp.describeRuleGroupsNamespace(r -> r
                .workspaceId(workspaceId).name("alerts")))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @Order(7)
    void alertManagerDefinitionLifecycle() {
        SdkBytes definition = SdkBytes.fromUtf8String("""
                alertmanager_config: |
                  route:
                    receiver: default
                  receivers:
                    - name: default
                      sns_configs:
                        - topic_arn: arn:aws:sns:us-east-1:000000000000:amp-alerts
                          sigv4:
                            region: us-east-1
                """);

        assertThat(amp.createAlertManagerDefinition(r -> r.workspaceId(workspaceId).data(definition))
                .status().statusCode()).isEqualTo(AlertManagerDefinitionStatusCode.ACTIVE);
        assertThatThrownBy(() -> amp.createAlertManagerDefinition(r -> r.workspaceId(workspaceId).data(definition)))
                .isInstanceOf(ConflictException.class);

        AlertManagerDefinitionDescription described = amp.describeAlertManagerDefinition(r -> r
                .workspaceId(workspaceId)).alertManagerDefinition();
        assertThat(described.data()).isEqualTo(definition);
        assertThat(described.status().statusCode()).isEqualTo(AlertManagerDefinitionStatusCode.ACTIVE);
        assertThat(described.createdAt()).isNotNull();
        assertThat(described.modifiedAt()).isNotNull();

        assertThat(amp.putAlertManagerDefinition(r -> r.workspaceId(workspaceId).data(definition))
                .status().statusCode()).isEqualTo(AlertManagerDefinitionStatusCode.ACTIVE);

        amp.deleteAlertManagerDefinition(r -> r.workspaceId(workspaceId));

        assertThatThrownBy(() -> amp.describeAlertManagerDefinition(r -> r.workspaceId(workspaceId)))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @Order(8)
    void workspaceConfigurationRoundTrip() {
        WorkspaceConfigurationDescription defaults = amp.describeWorkspaceConfiguration(r -> r
                .workspaceId(workspaceId)).workspaceConfiguration();
        assertThat(defaults.status().statusCode()).isEqualTo(WorkspaceConfigurationStatusCode.ACTIVE);
        assertThat(defaults.retentionPeriodInDays()).isEqualTo(150);

        amp.updateWorkspaceConfiguration(r -> r.workspaceId(workspaceId)
                .retentionPeriodInDays(30)
                .limitsPerLabelSet(LimitsPerLabelSet.builder()
                        .labelSet(Map.of("team", "metrics"))
                        .limits(limits -> limits.maxSeries(1000L))
                        .build()));

        WorkspaceConfigurationDescription updated = amp.describeWorkspaceConfiguration(r -> r
                .workspaceId(workspaceId)).workspaceConfiguration();
        assertThat(updated.retentionPeriodInDays()).isEqualTo(30);
        assertThat(updated.limitsPerLabelSet()).singleElement().satisfies(limit -> {
            assertThat(limit.labelSet()).containsEntry("team", "metrics");
            assertThat(limit.limits().maxSeries()).isEqualTo(1000L);
        });

        assertThatThrownBy(() -> amp.updateWorkspaceConfiguration(r -> r.workspaceId(workspaceId)
                .outOfOrderTimeWindowInSeconds(601)))
                .isInstanceOfSatisfying(ServiceQuotaExceededException.class,
                        e -> assertThat(e.quotaCode()).isEqualTo("L-719BEE64"));
    }

    @Test
    @Order(9)
    void loggingConfigurationLifecycle() {
        String logGroupArn = createLogGroup("/aws/vendedlogs/sdk-test-amp-" + System.currentTimeMillis());

        assertThat(amp.createLoggingConfiguration(r -> r.workspaceId(workspaceId).logGroupArn(logGroupArn))
                .status().statusCode()).isEqualTo(LoggingConfigurationStatusCode.ACTIVE);

        LoggingConfigurationMetadata described = amp.describeLoggingConfiguration(r -> r.workspaceId(workspaceId))
                .loggingConfiguration();
        assertThat(described.workspace()).isEqualTo(workspaceId);
        assertThat(described.logGroupArn()).isEqualTo(logGroupArn);
        assertThat(described.createdAt()).isNotNull();

        // The log group must exist first, as AWS requires; the provider's waiter reports the reason.
        LoggingConfigurationStatus failed = amp.updateLoggingConfiguration(r -> r.workspaceId(workspaceId)
                .logGroupArn(logGroupArn.replace("sdk-test-amp-", "sdk-test-missing-"))).status();
        assertThat(failed.statusCode()).isEqualTo(LoggingConfigurationStatusCode.UPDATE_FAILED);
        assertThat(failed.statusReason()).startsWith("Destination log group").endsWith("does not exist.");

        // The SDK reads the reason the model requires and the member that failed.
        assertThatThrownBy(() -> amp.createLoggingConfiguration(r -> r.workspaceId(workspaceId)
                .logGroupArn(logGroupArn.substring(0, logGroupArn.length() - 2))))
                .isInstanceOfSatisfying(ValidationException.class, refused -> {
                    assertThat(refused.reason()).isEqualTo(ValidationExceptionReason.FIELD_VALIDATION_FAILED);
                    assertThat(refused.fieldList()).extracting(ValidationExceptionField::name)
                            .containsExactly("logGroupArn");
                });

        amp.deleteLoggingConfiguration(r -> r.workspaceId(workspaceId));
        assertThatThrownBy(() -> amp.describeLoggingConfiguration(r -> r.workspaceId(workspaceId)))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @Order(10)
    void queryLoggingConfigurationLifecycle() {
        String logGroupArn = createLogGroup("/aws/vendedlogs/sdk-test-amp-queries-" + System.currentTimeMillis());
        LoggingDestination destination = LoggingDestination.builder()
                .cloudWatchLogs(CloudWatchLogDestination.builder().logGroupArn(logGroupArn).build())
                .filters(LoggingFilter.builder().qspThreshold(1000L).build())
                .build();

        assertThat(amp.createQueryLoggingConfiguration(r -> r.workspaceId(workspaceId).destinations(destination))
                .status().statusCode()).isEqualTo(QueryLoggingConfigurationStatusCode.ACTIVE);

        QueryLoggingConfigurationMetadata described = amp.describeQueryLoggingConfiguration(r -> r
                .workspaceId(workspaceId)).queryLoggingConfiguration();
        assertThat(described.workspace()).isEqualTo(workspaceId);
        assertThat(described.destinations()).singleElement().satisfies(d -> {
            assertThat(d.cloudWatchLogs().logGroupArn()).isEqualTo(logGroupArn);
            assertThat(d.filters().qspThreshold()).isEqualTo(1000L);
        });

        amp.deleteQueryLoggingConfiguration(r -> r.workspaceId(workspaceId));
        assertThatThrownBy(() -> amp.describeQueryLoggingConfiguration(r -> r.workspaceId(workspaceId)))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @Order(11)
    void resourcePolicyRevisions() {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

        PutResourcePolicyResponse first = amp.putResourcePolicy(r -> r.workspaceId(workspaceId)
                .policyDocument(policy).revisionId("NO_POLICY"));
        assertThat(first.policyStatus()).isEqualTo(WorkspacePolicyStatusCode.ACTIVE);

        DescribeResourcePolicyResponse described = amp.describeResourcePolicy(r -> r.workspaceId(workspaceId));
        assertThat(described.policyDocument()).isEqualTo(policy);
        assertThat(described.revisionId()).isEqualTo(first.revisionId());

        String second = amp.putResourcePolicy(r -> r.workspaceId(workspaceId).policyDocument(policy)
                .revisionId(first.revisionId())).revisionId();
        assertThatThrownBy(() -> amp.deleteResourcePolicy(r -> r.workspaceId(workspaceId)
                .revisionId(first.revisionId())))
                .isInstanceOf(ConflictException.class);

        amp.deleteResourcePolicy(r -> r.workspaceId(workspaceId).revisionId(second));
        assertThatThrownBy(() -> amp.describeResourcePolicy(r -> r.workspaceId(workspaceId)))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @Order(12)
    void deleteWorkspaceThenDescribeThrowsResourceNotFound() {
        amp.deleteWorkspace(r -> r.workspaceId(workspaceId));

        // The terraform/pulumi provider's delete waiter matches this typed exception
        // (errs.IsA[*types.ResourceNotFoundException]) to treat the workspace as gone.
        assertThatThrownBy(() -> amp.describeWorkspace(r -> r.workspaceId(workspaceId)))
                .isInstanceOf(ResourceNotFoundException.class);

        workspaceId = null;
    }

    /** Creates the log group and returns its ARN as DescribeLogGroups gives it, naming its streams. */
    private static String createLogGroup(String name) {
        try (CloudWatchLogsClient logs = TestFixtures.cloudWatchLogsClient()) {
            logs.createLogGroup(r -> r.logGroupName(name));
            return logs.describeLogGroups(r -> r.logGroupNamePrefix(name)).logGroups().get(0).arn();
        }
    }
}
