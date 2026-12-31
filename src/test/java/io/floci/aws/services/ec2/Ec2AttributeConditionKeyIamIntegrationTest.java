package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AttributeValue;
import software.amazon.awssdk.services.ec2.model.InstanceAttributeName;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.VpcAttributeName;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The EC2 user guide's {@code ec2:Attribute} condition keys: a request is checked on the attribute its
 * {@code Attribute} property names, and on the value of each property it sets under {@code ec2:Attribute/} the name it
 * is sent under, an object's {@code Value} for one holding only that; its own dry run is no attribute. Where AWS's
 * managed policies compare {@code ec2:Attribute} to the names of an action's properties, it holds the name of each
 * property the request sets.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2AttributeConditionKeyIamIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aVpcAttributeChangeIsCheckedOnTheValueItSets() throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"ec2:ModifyVpcAttribute","Resource":"*"},
                {"Effect":"Deny","Action":"ec2:ModifyVpcAttribute","Resource":"*",
                "Condition":{"StringEquals":{"ec2:Attribute/EnableDnsHostnames":"true"}}}]}
                """;
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
                SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "vpc-attribute-", "attribute", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String vpcId = admin.createVpc(r -> r.cidrBlock("10.42.0.0/16")).vpc().vpcId();
            try {
                assertAwsError("UnauthorizedOperation", 403, () -> caller.modifyVpcAttribute(
                        r -> r.vpcId(vpcId).enableDnsHostnames(v -> v.value(true))));
                caller.modifyVpcAttribute(r -> r.vpcId(vpcId).enableDnsHostnames(v -> v.value(false)));
                // A request setting another property holds no value for this one.
                caller.modifyVpcAttribute(r -> r.vpcId(vpcId).enableDnsSupport(v -> v.value(true)));
            } finally {
                admin.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    @Test
    void anInstanceAttributeChangeIsCheckedOnTheAttributeItNamesAndTheValueItSets() throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"ec2:ModifyInstanceAttribute","Resource":"*"},
                {"Effect":"Deny","Action":"ec2:ModifyInstanceAttribute","Resource":"*",
                "Condition":{"StringEquals":{"ec2:Attribute":"disableApiTermination"}}},
                {"Effect":"Deny","Action":"ec2:ModifyInstanceAttribute","Resource":"*",
                "Condition":{"StringEquals":{"ec2:Attribute/InstanceType":"t3.large"}}}]}
                """;
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
                SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "instance-attribute-", "attribute",
                        policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String instanceId = admin.runInstances(r -> r.imageId("ami-1234567890abcdef0")
                    .instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1)).instances().get(0).instanceId();
            try {
                await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100))
                        .untilAsserted(() -> assertEquals("running", admin.describeInstances(
                                r -> r.instanceIds(instanceId)).reservations().get(0).instances().get(0).state()
                                .nameAsString()));
                assertAwsError("UnauthorizedOperation", 403, () -> caller.modifyInstanceAttribute(r -> r
                        .instanceId(instanceId).attribute(InstanceAttributeName.DISABLE_API_TERMINATION).value("true")
                        .dryRun(true)));
                assertAwsError("DryRunOperation", 412, () -> caller.modifyInstanceAttribute(r -> r
                        .instanceId(instanceId).attribute(InstanceAttributeName.INSTANCE_INITIATED_SHUTDOWN_BEHAVIOR)
                        .value("stop").dryRun(true)));
                assertAwsError("UnauthorizedOperation", 403, () -> caller.modifyInstanceAttribute(r -> r
                        .instanceId(instanceId).instanceType(AttributeValue.builder().value("t3.large").build())
                        .dryRun(true)));
                assertAwsError("DryRunOperation", 412, () -> caller.modifyInstanceAttribute(r -> r
                        .instanceId(instanceId).instanceType(AttributeValue.builder().value("t3.small").build())
                        .dryRun(true)));
            } finally {
                admin.terminateInstances(r -> r.instanceIds(instanceId));
            }
        }
    }

    /**
     * AWS-SSM-RemediationAutomation-ExecutionRolePolicy's statement allowing ModifyVpcAttribute where
     * {@code ec2:Attribute} is {@code EnableDnsSupport} or {@code EnableDnsHostnames}: a change of either goes through,
     * and a change of another of the VPC's properties is refused.
     */
    @Test
    void theRemediationPolicyLetsAVpcsDnsPropertiesChangeAndNoOther() throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":["ec2:ModifyVpcAttribute"],"Resource":"*",
                "Condition":{"StringEquals":{"ec2:Attribute":["EnableDnsSupport","EnableDnsHostnames"]}}}]}
                """;
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
                SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "vpc-dns-", "attribute", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String vpcId = admin.createVpc(r -> r.cidrBlock("10.43.0.0/16")).vpc().vpcId();
            try {
                caller.modifyVpcAttribute(r -> r.vpcId(vpcId).enableDnsSupport(v -> v.value(true)));
                caller.modifyVpcAttribute(r -> r.vpcId(vpcId).enableDnsHostnames(v -> v.value(false)));
                assertAwsError("UnauthorizedOperation", 403, () -> caller.modifyVpcAttribute(
                        r -> r.vpcId(vpcId).enableNetworkAddressUsageMetrics(v -> v.value(true))));
                // AWS refuses the two DNS properties in one request, so neither changes.
                assertAwsError("InvalidParameterCombination", 400, () -> caller.modifyVpcAttribute(r -> r
                        .vpcId(vpcId).enableDnsHostnames(v -> v.value(true)).enableDnsSupport(v -> v.value(false))));
                assertEquals(Boolean.TRUE, admin.describeVpcAttribute(r -> r.vpcId(vpcId)
                        .attribute(VpcAttributeName.ENABLE_DNS_SUPPORT)).enableDnsSupport().value());
                assertEquals(Boolean.FALSE, admin.describeVpcAttribute(r -> r.vpcId(vpcId)
                        .attribute(VpcAttributeName.ENABLE_DNS_HOSTNAMES)).enableDnsHostnames().value());
            } finally {
                admin.deleteVpc(r -> r.vpcId(vpcId));
            }
        }
    }

    /**
     * AmazonRDSCustomServiceRolePolicy's statement allowing ModifyInstanceAttribute on an RDS Custom for SQL Server
     * instance where {@code ec2:Attribute} is {@code InstanceType}: a change of the instance's type goes through, and
     * one of another of its properties is refused.
     */
    @Test
    void theRdsCustomPolicyLetsAnInstancesTypeChangeAndNoOtherProperty() throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":["ec2:ModifyInstanceAttribute"],"Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/AWSRDSCustom":["custom-sqlserver"],
                "ec2:Attribute":"InstanceType"}}}]}
                """;
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
                SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "rds-custom-", "attribute", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String instanceId = admin.runInstances(r -> r.imageId("ami-1234567890abcdef0")
                    .instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1)
                    .tagSpecifications(t -> t.resourceType(ResourceType.INSTANCE)
                            .tags(tag -> tag.key("AWSRDSCustom").value("custom-sqlserver"))))
                    .instances().get(0).instanceId();
            try {
                await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100))
                        .untilAsserted(() -> assertEquals("running", admin.describeInstances(
                                r -> r.instanceIds(instanceId)).reservations().get(0).instances().get(0).state()
                                .nameAsString()));
                assertAwsError("DryRunOperation", 412, () -> caller.modifyInstanceAttribute(r -> r
                        .instanceId(instanceId).instanceType(AttributeValue.builder().value("t3.small").build())
                        .dryRun(true)));
                assertAwsError("UnauthorizedOperation", 403, () -> caller.modifyInstanceAttribute(r -> r
                        .instanceId(instanceId).disableApiTermination(v -> v.value(true)).dryRun(true)));
                // The user data gives the key no name, so the check sees the type alone; AWS takes one attribute at a
                // time, so the type beside the user data is refused, and neither changes.
                assertAwsError("InvalidParameterCombination", 400, () -> caller.modifyInstanceAttribute(r -> r
                        .instanceId(instanceId).instanceType(AttributeValue.builder().value("t3.small").build())
                        .userData(v -> v.value(SdkBytes.fromUtf8String("echo changed")))));
                assertEquals("t3.micro", admin.describeInstances(r -> r.instanceIds(instanceId)).reservations()
                        .get(0).instances().get(0).instanceTypeAsString());
            } finally {
                admin.terminateInstances(r -> r.instanceIds(instanceId));
            }
        }
    }

    /**
     * A key the Service Reference lists in one resource type's row is in the check of a resource of that type alone
     * ("Pay close attention to whether the key is in the same row as a specific resource type"): {@code ec2:Attribute}
     * is in ModifyInstanceAttribute's {@code instance} row, so a grant on the attribute it names covers the instance
     * and none of the security groups the request puts it in.
     */
    @Test
    void anInstanceAttributeKeyIsInTheInstancesCheckAndNotInItsSecurityGroups() throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String allowed = admin.createSecurityGroup(r -> r.groupName("attribute-allowed-" + UUID.randomUUID())
                    .description("attribute")).groupId();
            try {
                String other = admin.createSecurityGroup(r -> r.groupName("attribute-other-" + UUID.randomUUID())
                        .description("attribute")).groupId();
                try {
                    checkAttributeKeyOnTheInstanceAlone(admin, allowed, other);
                } finally {
                    admin.deleteSecurityGroup(r -> r.groupId(other));
                }
            } finally {
                admin.deleteSecurityGroup(r -> r.groupId(allowed));
            }
        }
    }

    private void checkAttributeKeyOnTheInstanceAlone(Ec2Client admin, String allowed, String other) throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"ec2:ModifyInstanceAttribute","Resource":"*",
                "Condition":{"StringEquals":{"ec2:Attribute":"groupSet"}}},
                {"Effect":"Allow","Action":"ec2:ModifyInstanceAttribute",
                "Resource":"arn:aws:ec2:*:*:security-group/%s"}]}
                """.formatted(allowed);
        String instanceId = admin.runInstances(r -> r.imageId("ami-1234567890abcdef0")
                .instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1)).instances().get(0).instanceId();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "attribute-row-", "attribute", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100))
                    .untilAsserted(() -> assertEquals("running", admin.describeInstances(
                            r -> r.instanceIds(instanceId)).reservations().get(0).instances().get(0).state()
                            .nameAsString()));
            assertAwsError("UnauthorizedOperation", 403, () -> caller.modifyInstanceAttribute(r -> r
                    .instanceId(instanceId).attribute(InstanceAttributeName.GROUP_SET).groups(other)
                    .dryRun(true)));
            assertAwsError("DryRunOperation", 412, () -> caller.modifyInstanceAttribute(r -> r
                    .instanceId(instanceId).attribute(InstanceAttributeName.GROUP_SET).groups(allowed)
                    .dryRun(true)));
        } finally {
            admin.terminateInstances(r -> r.instanceIds(instanceId));
        }
    }

    @Test
    void aLaunchTemplateChangeIsCheckedOnTheDefaultVersionItSetsAndNotOnItsDryRun() throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"ec2:ModifyLaunchTemplate","Resource":"*"},
                {"Effect":"Deny","Action":"ec2:ModifyLaunchTemplate","Resource":"*",
                "Condition":{"StringEquals":{"ec2:Attribute/SetDefaultVersion":"2"}}},
                {"Effect":"Deny","Action":"ec2:ModifyLaunchTemplate","Resource":"*",
                "Condition":{"Bool":{"ec2:Attribute/DryRun":"true"}}}]}
                """;
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
                SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "template-attribute-", "attribute",
                        policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String templateId = admin.createLaunchTemplate(r -> r.launchTemplateName("attribute-default-version")
                    .launchTemplateData(d -> d.imageId("ami-1234567890abcdef0"))).launchTemplate().launchTemplateId();
            try {
                admin.createLaunchTemplateVersion(r -> r.launchTemplateId(templateId)
                        .launchTemplateData(d -> d.instanceType(InstanceType.T3_SMALL)));
                // The SDK's DefaultVersion is sent as SetDefaultVersion, the name the key is read under.
                assertAwsError("UnauthorizedOperation", 403, () -> caller.modifyLaunchTemplate(
                        r -> r.launchTemplateId(templateId).defaultVersion("2").dryRun(true)));
                assertAwsError("DryRunOperation", 412, () -> caller.modifyLaunchTemplate(
                        r -> r.launchTemplateId(templateId).defaultVersion("1").dryRun(true)));
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(templateId));
            }
        }
    }
}
