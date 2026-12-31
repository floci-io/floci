package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.RegistryScanningConfiguration;
import software.amazon.awssdk.services.ecr.model.ReplicationRule;
import software.amazon.awssdk.services.ecr.model.ScanFrequency;
import software.amazon.awssdk.services.ecr.model.ScanType;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The ECR registry types through a stack in an account of its own, read back with ECR's client. */
@QuarkusTest
class CloudFormationEcrRegistryIntegrationTest {

    private static final String STACK = "cfn-ecr-registry";

    private record Settings(String name, ScanType scanType, ScanFrequency frequency, String destination,
                            boolean deletions) {
    }

    private static final Settings FIRST =
            new Settings("first", ScanType.ENHANCED, ScanFrequency.CONTINUOUS_SCAN, "us-west-2", true);
    private static final Settings SECOND =
            new Settings("second", ScanType.BASIC, ScanFrequency.SCAN_ON_PUSH, "eu-west-1", false);

    private final String account = TestAccounts.randomId();
    private CloudFormationClient cfn;
    private EcrClient ecr;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
        ecr = AwsTestClients.create(EcrClient.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        cfn.deleteStack(request -> request.stackName(STACK));
        ecr.close();
        cfn.close();
    }

    @Test
    void theRegistryHasWhatTheStackSetsUntilItIsDeleted() {
        Stack created = CfnStackWaits.createStack(cfn, STACK, template(FIRST, ""), "CREATE_COMPLETE");
        for (String id : List.of("Scanning", "ScanningId", "Replication", "ReplicationId")) {
            assertEquals(account, output(created, id), id);
        }
        assertEquals(principal("first"), output(created, "Exclusion"));
        assertRegistry(FIRST);

        update(template(SECOND, CfnStackWaits.failingResourceAfter("Exclusion")), "UPDATE_ROLLBACK_COMPLETE");
        assertRegistry(FIRST);
        update(template(SECOND, ""), "UPDATE_COMPLETE");
        assertRegistry(SECOND);
        update(template(FIRST, CfnStackWaits.failingResourceAfter("Exclusion")), "UPDATE_ROLLBACK_COMPLETE");
        assertRegistry(SECOND);

        assertTheDeletedStackLeavesTheDefaults();
    }

    @Test
    void theSettingsStayUnderAnotherLogicalId() {
        CfnStackWaits.createStack(cfn, STACK, template(FIRST, ""), "CREATE_COMPLETE");

        update(renamed(template(SECOND, CfnStackWaits.failingResourceAfter("Exclusion"))), "UPDATE_ROLLBACK_COMPLETE");
        assertRegistry(FIRST);
        update(renamed(template(SECOND, "")), "UPDATE_COMPLETE");
        assertRegistry(SECOND);

        assertTheDeletedStackLeavesTheDefaults();
    }

    /** {@code template} with another logical ID for the scanning configuration. */
    private static String renamed(String template) {
        return template.replace("\"Scanning", "\"Renamed");
    }

    private void assertTheDeletedStackLeavesTheDefaults() {
        CfnStackWaits.deleteStack(cfn, STACK);
        assertEquals(RegistryScanningConfiguration.builder().scanType(ScanType.BASIC).rules(List.of()).build(),
                scanning());
        assertEquals(List.of(), replication());
        assertEquals(List.of(), principals());
    }

    private void update(String template, String status) {
        CfnStackWaits.updateStack(cfn, STACK, template, status);
    }

    private void assertRegistry(Settings settings) {
        RegistryScanningConfiguration scanning = scanning();
        assertEquals(settings.scanType(), scanning.scanType());
        assertEquals(settings.frequency(), scanning.rules().getFirst().scanFrequency());
        assertEquals(settings.name() + "*", scanning.rules().getFirst().repositoryFilters().getFirst().filter());
        ReplicationRule rule = replication().getFirst();
        assertEquals(settings.destination(), rule.destinations().getFirst().region());
        assertEquals(account, rule.destinations().getFirst().registryId());
        assertEquals(settings.name(), rule.repositoryFilters().getFirst().filter());
        assertEquals(settings.deletions(), rule.deleteReplication().enabled());
        assertEquals(List.of(principal(settings.name())), principals());
    }

    private RegistryScanningConfiguration scanning() {
        return ecr.getRegistryScanningConfiguration(request -> { }).scanningConfiguration();
    }

    private List<ReplicationRule> replication() {
        return ecr.describeRegistry(request -> { }).replicationConfiguration().rules();
    }

    private List<String> principals() {
        return ecr.listPullTimeUpdateExclusions(request -> { }).pullTimeUpdateExclusions();
    }

    private String principal(String name) {
        return "arn:aws:iam::" + account + ":role/" + name;
    }

    /** {@code more} comes after the exclusion, which comes after the other two. */
    private static String template(Settings settings, String more) {
        return """
                {"Resources": {
                  "Scanning": {"Type": "AWS::ECR::RegistryScanningConfiguration", "Properties": {
                    "ScanType": "%2$s", "Rules": [{"ScanFrequency": "%3$s",
                      "RepositoryFilters": [{"Filter": "%1$s*", "FilterType": "WILDCARD"}]}]}},
                  "Replication": {"Type": "AWS::ECR::ReplicationConfiguration", "Properties": {
                    "ReplicationConfiguration": {"Rules": [{
                      "Destinations": [{"Region": "%4$s", "RegistryId": {"Ref": "AWS::AccountId"}}],
                      "RepositoryFilters": [{"Filter": "%1$s", "FilterType": "PREFIX_MATCH"}],
                      "DeleteReplication": {"Enabled": "%5$s"}}]}}},
                  "Exclusion": {"Type": "AWS::ECR::PullTimeUpdateExclusion",
                    "DependsOn": ["Scanning", "Replication"],
                    "Properties": {"PrincipalArn": {"Fn::Sub": "arn:aws:iam::${AWS::AccountId}:role/%1$s"}}}%6$s},
                 "Outputs": {
                  "Scanning": {"Value": {"Ref": "Scanning"}},
                  "ScanningId": {"Value": {"Fn::GetAtt": "Scanning.RegistryId"}},
                  "Replication": {"Value": {"Ref": "Replication"}},
                  "ReplicationId": {"Value": {"Fn::GetAtt": "Replication.RegistryId"}},
                  "Exclusion": {"Value": {"Ref": "Exclusion"}}}}"""
                .formatted(settings.name(), settings.scanType(), settings.frequency(), settings.destination(),
                        settings.deletions(), more);
    }
}
