package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Change;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetType;
import software.amazon.awssdk.services.cloudformation.model.Replacement;
import software.amazon.awssdk.services.cloudformation.model.RequiresRecreation;
import software.amazon.awssdk.services.cloudformation.model.ResourceChange;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.BlockDeviceMapping;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.IamInstanceProfile;
import software.amazon.awssdk.services.ec2.model.InstanceBlockDeviceMapping;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateBlockDeviceMappingRequest;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateInstanceNetworkInterfaceSpecificationRequest;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.Reservation;
import software.amazon.awssdk.services.ec2.model.Volume;
import software.amazon.awssdk.services.ec2.model.VolumeType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * End-to-end check that CloudFormation provisions a real EC2 instance (into Ec2Service) rather than
 * stubbing it, so the exported instance id is visible to describe-instances. EC2 instances are
 * emulated as metadata (no container), so this stays Docker-free. Isolated to ap-southeast-2 so it
 * doesn't pollute the shared in-memory Ec2Service state asserted by us-east-1 EC2 tests.
 */
@QuarkusTest
class CloudFormationEc2InstanceIntegrationTest {

    @InjectSpy
    Ec2Service ec2;

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/ap-southeast-2/cloudformation/aws4_request";
    private static final String REGION = "ap-southeast-2";
    private static final String EC2_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/ap-southeast-2/ec2/aws4_request";
    private static final String IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/iam/aws4_request";
    private static final String USER_DATA_STACK = """
            {
              "Resources": {
                "Server": {
                  "Type": "AWS::EC2::Instance",
                  "Properties": {"ImageId": "ami-12345678", "InstanceType": "t3.micro", "UserData": "%s"}
                }
              },
              "Outputs": {
                "InstanceId": {"Value": {"Ref": "Server"}}
              }
            }
            """;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void extraEbsVolumeMatchesRunInstances(boolean viaStack) {
        String stackName = "cfn-ec2-ebs-" + Long.toString(System.nanoTime(), 36);
        String template = volumeStack(37, false, false);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.of(REGION));
             Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(REGION))) {
            String id = viaStack
                    ? CfnStackWaits.output(CfnStackWaits.createStack(cfn, stackName, template, "CREATE_COMPLETE"),
                            "InstanceId")
                    : client.runInstances(r -> r.imageId("ami-12345678").instanceType("t3.micro").minCount(1).maxCount(1)
                            .blockDeviceMappings(BlockDeviceMapping.builder().deviceName("/dev/sdf")
                                    .ebs(e -> e.volumeSize(37).volumeType(VolumeType.GP3).deleteOnTermination(false))
                                    .build())).instances().getFirst().instanceId();
            List<String> retained = List.of();
            try {
                List<InstanceBlockDeviceMapping> devices = client.describeInstances(r -> r.instanceIds(id))
                        .reservations().getFirst().instances().getFirst().blockDeviceMappings();
                retained = devices.stream()
                        .filter(d -> d.ebs() != null && Boolean.FALSE.equals(d.ebs().deleteOnTermination()))
                        .map(d -> d.ebs().volumeId()).toList();
                assertEquals(2, devices.size(), devices.toString());
                InstanceBlockDeviceMapping data = devices.stream().filter(d -> "/dev/sdf".equals(d.deviceName()))
                        .findFirst().orElseThrow();
                assertFalse(data.ebs().deleteOnTermination());
                Volume volume = client.describeVolumes(r -> r.volumeIds(data.ebs().volumeId())).volumes().getFirst();
                assertEquals(37, volume.size());
                assertEquals(VolumeType.GP3, volume.volumeType());
                assertEquals(1, volume.attachments().size());
                assertEquals(id, volume.attachments().getFirst().instanceId());
                assertEquals("/dev/sdf", volume.attachments().getFirst().device());
                assertFalse(volume.attachments().getFirst().deleteOnTermination());
            } finally {
                if (viaStack) {
                    CfnStackWaits.deleteStack(cfn, stackName);
                } else {
                    client.terminateInstances(r -> r.instanceIds(id));
                }
                for (String volumeId : retained) {
                    client.deleteVolume(r -> r.volumeId(volumeId));
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"8, false", "16, true"})
    void updateStackChangesOnlyDeleteOnTerminationInPlace(int size, boolean delete) {
        String stackName = "cfn-ec2-mapping-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.of(REGION));
             Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(REGION))) {
            Stack created = CfnStackWaits.createStack(cfn, stackName, volumeStack(8, true, false), "CREATE_COMPLETE");
            String retained = null;
            try {
                String id = CfnStackWaits.output(created, "InstanceId");
                Volume original = dataVolume(attachedVolumes(client, id));
                assertEquals(8, original.size());
                assertTrue(original.attachments().getFirst().deleteOnTermination());

                Stack updated = CfnStackWaits.updateStack(cfn, stackName, volumeStack(size, delete, false),
                        "UPDATE_COMPLETE");
                String current = CfnStackWaits.output(updated, "InstanceId");
                Volume volume = dataVolume(attachedVolumes(client, current));
                if (size != original.size()) {
                    assertNotEquals(id, current);
                    assertNotEquals(original.volumeId(), volume.volumeId());
                    assertTrue(client.describeVolumes(r -> r.filters(f -> f.name("volume-id")
                            .values(original.volumeId()))).volumes().isEmpty());
                } else {
                    retained = volume.attachments().getFirst().deleteOnTermination() ? null : volume.volumeId();
                    assertEquals(id, current);
                    assertEquals(original.volumeId(), volume.volumeId());
                }
                assertEquals(size, volume.size());
                assertEquals(delete, volume.attachments().getFirst().deleteOnTermination());

                Stack rollback = CfnStackWaits.updateStack(cfn, stackName, volumeStack(8, true, true),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(current, CfnStackWaits.output(rollback, "InstanceId"));
                Volume restored = dataVolume(attachedVolumes(client, current));
                assertEquals(volume.volumeId(), restored.volumeId());
                assertEquals(delete, restored.attachments().getFirst().deleteOnTermination());
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
                if (retained != null) {
                    String volumeId = retained;
                    client.deleteVolume(r -> r.volumeId(volumeId));
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"8, false", "16, true"})
    void changeSetReportsAMappingChangeAsAConditionalReplacement(int size, boolean delete) {
        String stackName = "cfn-ec2-mapping-preview-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.of(REGION));
             Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(REGION))) {
            Stack created = CfnStackWaits.createStack(cfn, stackName, volumeStack(8, true, false), "CREATE_COMPLETE");
            String retained = null;
            try {
                String id = CfnStackWaits.output(created, "InstanceId");
                cfn.createChangeSet(r -> r.stackName(stackName).changeSetName("preview")
                        .changeSetType(ChangeSetType.UPDATE).templateBody(volumeStack(size, delete, false)));
                cfn.waiter().waitUntilChangeSetCreateComplete(r -> r.stackName(stackName).changeSetName("preview"));
                List<Change> changes = cfn.describeChangeSet(r -> r.stackName(stackName).changeSetName("preview"))
                        .changes();
                assertEquals(1, changes.size(), changes.toString());
                ResourceChange change = changes.getFirst().resourceChange();
                assertEquals(Replacement.CONDITIONAL, change.replacement());
                assertEquals(1, change.details().size(), change.details().toString());
                assertEquals("BlockDeviceMappings", change.details().getFirst().target().name());
                assertEquals(RequiresRecreation.CONDITIONALLY,
                        change.details().getFirst().target().requiresRecreation());

                cfn.executeChangeSet(r -> r.stackName(stackName).changeSetName("preview"));
                Stack updated = CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
                String current = CfnStackWaits.output(updated, "InstanceId");
                retained = delete ? null : dataVolume(attachedVolumes(client, current)).volumeId();
                assertEquals(size != 8, !id.equals(current));
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
                if (retained != null) {
                    String volumeId = retained;
                    client.deleteVolume(r -> r.volumeId(volumeId));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", """
            [{"DeviceName":"xvda","Ebs":{"DeleteOnTermination":false}}]"""})
    void updateStackKeepsTheImplicitRootVolume(String mappings) {
        String name = "cfn-ec2-root-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Resources":{"Server":{"Type":"AWS::EC2::Instance","Properties":{
                  "ImageId":"ami-12345678","InstanceType":"t3.micro"%s
                }}}, "Outputs":{"InstanceId":{"Value":{"Ref":"Server"}}}}
                """;
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.of(REGION));
             Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(REGION))) {
            Stack created = CfnStackWaits.createStack(cfn, name, template.formatted(""), "CREATE_COMPLETE");
            try {
                String id = CfnStackWaits.output(created, "InstanceId");
                Volume root = attachedVolumes(client, id).getFirst();
                Stack changed = CfnStackWaits.updateStack(cfn, name,
                        template.formatted(",\"BlockDeviceMappings\":" + mappings), "UPDATE_COMPLETE");
                assertEquals(id, CfnStackWaits.output(changed, "InstanceId"));
                Volume updated = attachedVolumes(client, id).getFirst();
                assertEquals(root.volumeId(), updated.volumeId());
                assertEquals("[]".equals(mappings), updated.attachments().getFirst().deleteOnTermination());

                Stack cleared = CfnStackWaits.updateStack(cfn, name, template.formatted(""), "UPDATE_COMPLETE");
                assertEquals(id, CfnStackWaits.output(cleared, "InstanceId"));
                assertTrue(attachedVolumes(client, id).getFirst().attachments().getFirst().deleteOnTermination());
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
    }

    private static List<Volume> attachedVolumes(Ec2Client client, String id) {
        return client.describeVolumes(r -> r.filters(f -> f.name("attachment.instance-id").values(id))).volumes();
    }

    private static Volume dataVolume(List<Volume> volumes) {
        return volumes.stream().filter(v -> "/dev/sdf".equals(v.attachments().getFirst().device()))
                .findFirst().orElseThrow();
    }

    private static String volumeStack(int size, boolean delete, boolean laterFails) {
        return """
                {"Resources":{"Server":{"Type":"AWS::EC2::Instance","Properties":{
                  "ImageId":"ami-12345678","InstanceType":"t3.micro",
                  "BlockDeviceMappings":[{"DeviceName":"/dev/sdf","Ebs":{
                    "VolumeSize":%d,"VolumeType":"gp3","DeleteOnTermination":%s}}]
                }}%s}, "Outputs":{"InstanceId":{"Value":{"Ref":"Server"}}}}
                """.formatted(size, delete, laterFails ? CfnStackWaits.failingResourceAfter("Server") : "");
    }

    @Test
    void stackOverridesOneLaunchTemplateVolumeAndSuppressesAnother() {
        String name = "cfn-ec2-devices-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Resources":{"Server":{"Type":"AWS::EC2::Instance","Properties":{
                  %s,
                  "BlockDeviceMappings":[
                    {"DeviceName":"/dev/sdf","Ebs":{"VolumeSize":45}},
                    {"DeviceName":"/dev/sdg","NoDevice":{}}]
                }}}, "Outputs":{"InstanceId":{"Value":{"Ref":"Server"}}}}
                """;
        String launch = """
                "LaunchTemplate":{"LaunchTemplateName":"%s","Version":"1"}""".formatted(name);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.of(REGION));
             Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(REGION))) {
            client.createLaunchTemplate(r -> r.launchTemplateName(name).launchTemplateData(t -> t
                    .imageId("ami-12345678").instanceType("t3.micro").blockDeviceMappings(
                            LaunchTemplateBlockDeviceMappingRequest.builder().deviceName("/dev/sdf")
                                    .ebs(e -> e.volumeSize(23).volumeType(VolumeType.GP2).deleteOnTermination(true)).build(),
                            LaunchTemplateBlockDeviceMappingRequest.builder().deviceName("/dev/sdg")
                                    .ebs(e -> e.volumeSize(31).deleteOnTermination(true)).build())));
            try {
                cfn.createStack(r -> r.stackName(name).templateBody(template.formatted(launch)));
                try {
                    Stack stack = CfnStackWaits.awaitStatus(cfn, name, "CREATE_COMPLETE");
                    String id = CfnStackWaits.output(stack, "InstanceId");
                    List<Volume> volumes = attachedVolumes(client, id);
                    assertEquals(List.of("/dev/sdf", "/dev/xvda"), volumes.stream()
                            .map(v -> v.attachments().getFirst().device()).sorted().toList());
                    Volume data = dataVolume(volumes);
                    assertEquals(45, data.size());
                    assertEquals(VolumeType.GP2, data.volumeType());

                    Stack updated = CfnStackWaits.updateStack(cfn, name,
                            template.formatted(launch + ",\"InstanceType\":\"t3.small\""),
                            "UPDATE_COMPLETE");
                    assertEquals(id, CfnStackWaits.output(updated, "InstanceId"));
                    assertEquals(data.volumeId(), dataVolume(attachedVolumes(client, id)).volumeId());

                    String withoutTemplate = template.formatted("""
                            "ImageId":"ami-12345678","InstanceType":"t3.small" """);
                    Stack removed = CfnStackWaits.updateStack(cfn, name, withoutTemplate, "UPDATE_COMPLETE");
                    String replacement = CfnStackWaits.output(removed, "InstanceId");
                    assertNotEquals(id, replacement);
                    assertEquals(45, dataVolume(attachedVolumes(client, replacement)).size());
                    Stack added = CfnStackWaits.updateStack(cfn, name, template.formatted(launch), "UPDATE_COMPLETE");
                    String restored = CfnStackWaits.output(added, "InstanceId");
                    assertNotEquals(replacement, restored);
                    assertEquals(VolumeType.GP2, dataVolume(attachedVolumes(client, restored)).volumeType());
                } finally {
                    CfnStackWaits.deleteStack(cfn, name);
                }
            } finally {
                client.deleteLaunchTemplate(r -> r.launchTemplateName(name));
            }
        }
    }

    @Test
    void tagUpdatesPreserveServiceOwnedInstanceAndSubnetTags() {
        String region = "ap-southeast-2";
        String stackName = "cfn-ec2-owned-tags-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.193.0.0/16"}},
                  "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.193.1.0/24", "Tags": %s}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                    "ImageId": "ami-12345678", "InstanceType": "t3.micro",
                    "SubnetId": {"Ref": "Subnet"}, "Tags": %s}}
                }, "Outputs": {
                  "InstanceId": {"Value": {"Ref": "Server"}},
                  "SubnetId": {"Value": {"Ref": "Subnet"}}
                }}
                """;
        String original = """
                [{"Key": "Name", "Value": "before"}, {"Key": "Removed", "Value": "before"}]
                """;
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "CreateStack").formParam("StackName", stackName)
                .formParam("TemplateBody", template.formatted(original, original))
                .when().post("/").then().statusCode(200);
        try {
            awaitStackStatus(stackName, "CREATE_COMPLETE");
            String stack = given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                    .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
                    .when().post("/").then().statusCode(200)
                    .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>")).extract().asString();
            List<String> ids = List.of(output(stack, "InstanceId"), output(stack, "SubnetId"));
            Map<String, String> managed = Map.of("aws:autoscaling:groupName", "attached-group",
                    "aws:cloudformation:stack-id", stackName, "AWS:service", "owner");
            ec2.createSystemTags(region, ids, managed.entrySet().stream()
                    .map(entry -> new Tag(entry.getKey(), entry.getValue())).toList());

            for (String desired : List.of("""
                    [{"Key": "Name", "Value": "after"}, {"Key": "Added", "Value": "after"}]
                    """, "[]")) {
                given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                        .formParam("Action", "UpdateStack").formParam("StackName", stackName)
                        .formParam("TemplateBody", template.formatted(desired, desired))
                        .when().post("/").then().statusCode(200);
                awaitStackStatus(stackName, "UPDATE_COMPLETE");
                String updated = given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                        .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
                        .when().post("/").then().statusCode(200)
                        .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>")).extract().asString();
                assertEquals(ids, List.of(output(updated, "InstanceId"), output(updated, "SubnetId")));
                Map<String, String> expected = new HashMap<>(managed);
                if (!"[]".equals(desired)) {
                    expected.put("Name", "after");
                    expected.put("Added", "after");
                }
                for (String id : ids) {
                    Map<String, String> observed = new HashMap<>();
                    ec2.describeTags(region, Map.of("resource-id", List.of(id)))
                            .forEach(tag -> observed.put(tag.get("key"), tag.get("value")));
                    assertEquals(expected, observed);
                }
            }
        } finally {
            given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                    .formParam("Action", "DeleteStack").formParam("StackName", stackName)
                    .when().post("/").then().statusCode(200);
        }
    }

    @Test
    void createStackProvisionsRealEc2Instance() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-ec2-instance-" + suffix;

        String template = """
                {
                  "Resources": {
                    "Server": {
                      "Type": "AWS::EC2::Instance",
                      "Properties": {"ImageId": "ami-12345678", "InstanceType": "t3.micro"}
                    }
                  },
                  "Outputs": {
                    "InstanceId": {"Value": {"Ref": "Server"}},
                    "StateName": {"Value": {"Fn::GetAtt": ["Server", "State.Name"]}},
                    "StateCode": {"Value": {"Fn::GetAtt": "Server.State.Code"}}
                  }
                }
                """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        awaitStackStatus(stackName, "CREATE_COMPLETE");
        String describeStacks = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .extract().asString();

        // Ref(Server) exports a real instance id (i-...), not the stub shape.
        Matcher m = Pattern.compile("<OutputValue>(i-[0-9a-fA-F]+)</OutputValue>").matcher(describeStacks);
        assertTrue(m.find(), "expected an instance id in the stack outputs");
        String instanceId = m.group(1);

        // The instance really exists in EC2.
        String describeInstances = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", EC2_AUTH)
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", instanceId)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(instanceId))
            .extract().asString();

        // The schema's State is a nested object, so Fn::GetAtt exposes State.Code and State.Name:
        // the state the launch settled to, as DescribeInstances reports it, in both GetAtt forms.
        Matcher state = Pattern.compile("<instanceState>\\s*<code>(\\d+)</code>\\s*<name>([a-z-]+)</name>")
                .matcher(describeInstances);
        assertTrue(state.find(), "expected an instance state in DescribeInstances");
        assertEquals("running", state.group(2));
        assertEquals(state.group(2), output(describeStacks, "StateName"));
        assertEquals(state.group(1), output(describeStacks, "StateCode"));
    }

    private static String output(String describeStacks, String key) {
        Matcher m = Pattern.compile("<OutputKey>" + key + "</OutputKey>\\s*<OutputValue>([^<]*)</OutputValue>")
                .matcher(describeStacks);
        assertTrue(m.find(), "expected output " + key + " in " + describeStacks);
        return m.group(1);
    }

    @Test
    void updateStackResizesInstanceTypeInPlaceWithoutReplacingTheInstance() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-ec2-resize-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Server": {
                      "Type": "AWS::EC2::Instance",
                      "Properties": {"ImageId": "ami-12345678", "InstanceType": "%s"}
                    }
                  },
                  "Outputs": {
                    "InstanceId": {"Value": {"Ref": "Server"}}
                  }
                }
                """;

        cfn("CreateStack", stackName, template.formatted("t3.micro"));
        String createXml = describeStacks(stackName, "CREATE_COMPLETE");
        Matcher m = Pattern.compile("<OutputValue>(i-[0-9a-fA-F]+)</OutputValue>").matcher(createXml);
        assertTrue(m.find(), "expected an instance id in the stack outputs");
        String instanceId = m.group(1);

        cfn("UpdateStack", stackName, template.formatted("t3.small"));
        String updateXml = describeStacks(stackName, "UPDATE_COMPLETE");

        // Ref is unchanged: InstanceType is mutable, so the instance was resized in place rather
        // than replaced with a new one.
        assertTrue(updateXml.contains("<OutputValue>" + instanceId + "</OutputValue>"),
                "instance id changed on update, so it was replaced not resized: " + updateXml);

        // DescribeInstances reports the new type on the same instance.
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", EC2_AUTH)
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", instanceId)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<instanceType>t3.small</instanceType>"));
    }

    @Test
    void updateStackAppliesUserDataAndIamInstanceProfileInPlace() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-ec2-inplace-" + suffix;
        String firstProfile = "cfn-inplace-" + suffix;
        String secondProfile = "cfn-inplace-v2-" + suffix;
        String firstArn = createInstanceProfile(firstProfile);
        String secondArn = createInstanceProfile(secondProfile);
        String template = """
                {
                  "Resources": {
                    "Server": {
                      "Type": "AWS::EC2::Instance",
                      "Properties": {"ImageId": "ami-12345678", "InstanceType": "t3.micro",
                                     "UserData": "%s", "IamInstanceProfile": "%s"}
                    }
                  },
                  "Outputs": {
                    "InstanceId": {"Value": {"Ref": "Server"}}
                  }
                }
                """;
        try {
            cfn("CreateStack", stackName, template.formatted("first boot", firstProfile));
            String instanceId = instanceIdFrom(describeStacks(stackName, "CREATE_COMPLETE"));
            assertUserData(instanceId, "Zmlyc3QgYm9vdA==");
            assertInstanceProfile(instanceId, firstArn);

            cfn("UpdateStack", stackName, template.formatted("second boot", secondProfile));
            String updateXml = describeStacks(stackName, "UPDATE_COMPLETE");

            // Both properties are mutable: the same instance carries the new values.
            assertTrue(updateXml.contains("<OutputValue>" + instanceId + "</OutputValue>"),
                    "instance id changed on update, so it was replaced not updated in place: " + updateXml);
            assertUserData(instanceId, "c2Vjb25kIGJvb3Q=");
            assertInstanceProfile(instanceId, secondArn);
            given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", EC2_AUTH)
                .formParam("Action", "DescribeInstances")
                .formParam("InstanceId.1", instanceId)
            .when().post("/").then().statusCode(200)
                .body(containsString("<name>running</name>"));
        } finally {
            deleteInstanceProfile(firstProfile);
            deleteInstanceProfile(secondProfile);
        }
    }

    @Test
    void updateStackThatDropsUserDataClearsItAndLeavesTheInstanceRunning() {
        String stackName = "cfn-ec2-userdata-drop-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {
                  "Conditions": {"Off": {"Fn::Equals": ["a", "a"]}},
                  "Resources": {
                    "Server": {
                      "Type": "AWS::EC2::Instance",
                      "Properties": {"ImageId": "ami-12345678", "InstanceType": "t3.micro"%s}
                    }
                  },
                  "Outputs": {
                    "InstanceId": {"Value": {"Ref": "Server"}}
                  }
                }
                """;
        String withUserData = ", \"UserData\": \"first boot\"";
        String noValue = ", \"UserData\": {\"Fn::If\": [\"Off\", {\"Ref\": \"AWS::NoValue\"}, \"first boot\"]}";
        try {
            cfn("CreateStack", stackName, template.formatted(withUserData));
            String instanceId = instanceIdFrom(describeStacks(stackName, "CREATE_COMPLETE"));
            assertUserData(instanceId, "Zmlyc3QgYm9vdA==");

            cfn("UpdateStack", stackName, template.formatted(""));
            String dropped = describeStacks(stackName, "UPDATE_COMPLETE");
            assertEquals(instanceId, instanceIdFrom(dropped));
            assertNoUserData(instanceId);
            assertInstanceRunning(instanceId);

            cfn("UpdateStack", stackName, template.formatted(withUserData));
            describeStacks(stackName, "UPDATE_COMPLETE");
            assertUserData(instanceId, "Zmlyc3QgYm9vdA==");

            cfn("UpdateStack", stackName, template.formatted(noValue));
            describeStacks(stackName, "UPDATE_COMPLETE");
            assertNoUserData(instanceId);
            assertInstanceRunning(instanceId);
        } finally {
            deleteStack(stackName);
        }
    }

    /** A failed start leaves the instance stopped: the rollback starts it, or else the update that is tried again. */
    @ParameterizedTest
    @CsvSource({"false, 1, UPDATE_ROLLBACK_COMPLETE, running", "true, 2, UPDATE_FAILED, stopped"})
    void anUpdateTriedAgainAfterAFailedRestartLeavesTheInstanceRunning(
            boolean disableRollback, int failedStarts, String statusBetween, String stateBetween) {
        String stackName = "cfn-ec2-restart-retry-" + Long.toString(System.nanoTime(), 36);
        try {
            cfn("CreateStack", stackName, USER_DATA_STACK.formatted("first boot"));
            String instanceId = instanceIdFrom(describeStacks(stackName, "CREATE_COMPLETE"));
            failStarts(instanceId, failedStarts);

            updateUserData(stackName, "second boot", disableRollback);
            awaitStackStatus(stackName, statusBetween);
            assertInstanceState(instanceId, stateBetween);
            assertUserData(instanceId, "Zmlyc3QgYm9vdA==");

            updateUserData(stackName, "second boot", disableRollback);
            assertEquals(instanceId, instanceIdFrom(describeStacks(stackName, "UPDATE_COMPLETE")));
            assertInstanceState(instanceId, "running");
            assertUserData(instanceId, "c2Vjb25kIGJvb3Q=");
        } finally {
            deleteStack(stackName);
        }
    }

    @ParameterizedTest
    @CsvSource({"false, UPDATE_ROLLBACK_FAILED, ContinueUpdateRollback", "true, UPDATE_FAILED, RollbackStack"})
    void aRollbackAfterAFailedRestartStartsTheInstanceWithItsFormerUserData(
            boolean disableRollback, String failedStatus, String rollback) {
        String stackName = "cfn-ec2-restart-rollback-" + Long.toString(System.nanoTime(), 36);
        try {
            cfn("CreateStack", stackName, USER_DATA_STACK.formatted("first boot"));
            String instanceId = instanceIdFrom(describeStacks(stackName, "CREATE_COMPLETE"));
            failStarts(instanceId, 2);
            updateUserData(stackName, "second boot", disableRollback);
            awaitStackStatus(stackName, failedStatus);
            assertInstanceState(instanceId, "stopped");

            CfnRequests.cfn(rollback, stackName).header("Authorization", CFN_AUTH)
                    .when().post("/").then().statusCode(200);

            awaitStackStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
            assertInstanceState(instanceId, "running");
            assertUserData(instanceId, "Zmlyc3QgYm9vdA==");
        } finally {
            deleteStack(stackName);
        }
    }

    /** The next {@code failures} starts of the instance leave it stopped, as a container that does not start does. */
    private void failStarts(String instanceId, int failures) {
        AtomicInteger left = new AtomicInteger(failures);
        doAnswer(call -> left.getAndDecrement() > 0 ? List.of() : call.callRealMethod())
                .when(ec2).startInstances(REGION, List.of(instanceId));
        doAnswer(call -> {
            Instance started = call.getArgument(0);
            if ("stopped".equals(started.getState().getName())) {
                throw new AwsException("InternalError", "EC2 instance " + instanceId + " failed to start", 500);
            }
            return call.callRealMethod();
        }).when(ec2).awaitContainerStart(any());
    }

    private static void updateUserData(String stackName, String userData, boolean disableRollback) {
        CfnRequests.cfn("UpdateStack", stackName).header("Authorization", CFN_AUTH)
                .formParam("TemplateBody", USER_DATA_STACK.formatted(userData))
                .formParam("DisableRollback", disableRollback)
                .when().post("/").then().statusCode(200);
    }

    @Test
    void userDataSetOutsideTheStackSurvivesAnUpdateThatNeverDeclaredIt() {
        String stackName = "cfn-ec2-userdata-outside-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {
                  "Resources": {
                    "Server": {
                      "Type": "AWS::EC2::Instance",
                      "Properties": {"ImageId": "ami-12345678", "InstanceType": "%s"}
                    }
                  },
                  "Outputs": {
                    "InstanceId": {"Value": {"Ref": "Server"}}
                  }
                }
                """;
        try {
            cfn("CreateStack", stackName, template.formatted("t3.micro"));
            String instanceId = instanceIdFrom(describeStacks(stackName, "CREATE_COMPLETE"));
            ec2.stopInstances(REGION, List.of(instanceId));
            ec2.modifyInstanceUserData(REGION, instanceId, "outside");
            ec2.startInstances(REGION, List.of(instanceId));
            assertUserData(instanceId, "b3V0c2lkZQ==");

            cfn("UpdateStack", stackName, template.formatted("t3.small"));
            assertEquals(instanceId, instanceIdFrom(describeStacks(stackName, "UPDATE_COMPLETE")));

            assertUserData(instanceId, "b3V0c2lkZQ==");
        } finally {
            deleteStack(stackName);
        }
    }

    private void assertNoUserData(String instanceId) {
        Instance instance = ec2.describeInstances(REGION, List.of(instanceId), null).get(0).getInstances().get(0);
        assertNull(instance.getUserData(), "expected no user data");
        assertNull(instance.getEncodedUserData(), "expected no encoded user data");
    }

    private void assertInstanceRunning(String instanceId) {
        assertInstanceState(instanceId, "running");
    }

    private void assertInstanceState(String instanceId, String state) {
        Instance instance = ec2.describeInstances(REGION, List.of(instanceId), null).get(0).getInstances().get(0);
        assertEquals(state, instance.getState().getName());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void instanceInheritsLaunchTemplateSecurityGroupsUnlessOverridden(boolean override) {
        String stackName = "cfn-ec2-lt-groups-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.42.0.0/16"}},
                  "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.42.1.0/24"}},
                  "TemplateGroup": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "GroupDescription": "Template group"}},
                  "InstanceGroup": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "GroupDescription": "Instance group"}},
                  "Lt": {"Type": "AWS::EC2::LaunchTemplate", "Properties": {"LaunchTemplateData": {
                    "ImageId": "ami-12345678", "InstanceType": "t3.micro",
                    "SecurityGroupIds": [{"Fn::GetAtt": ["TemplateGroup", "GroupId"]}]}}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                    "SubnetId": {"Ref": "Subnet"}, %s
                    "LaunchTemplate": {"LaunchTemplateId": {"Ref": "Lt"}, "Version": "1"}}}
                }, "Outputs": {
                  "InstanceId": {"Value": {"Ref": "Server"}},
                  "SubnetId": {"Value": {"Ref": "Subnet"}},
                  "GroupId": {"Value": {"Fn::GetAtt": ["%s", "GroupId"]}}
                }}
                """.formatted(override ? """
                "SecurityGroupIds": [{"Fn::GetAtt": ["InstanceGroup", "GroupId"]}],
                """ : "", override ? "InstanceGroup" : "TemplateGroup");
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.of(REGION));
             Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(REGION))) {
            Stack stack = CfnStackWaits.createStack(cfn, stackName, template, "CREATE_COMPLETE");
            assertInstanceNetwork(client, stack, CfnStackWaits.output(stack, "SubnetId"),
                    List.of(CfnStackWaits.output(stack, "GroupId")));
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    @Test
    void instanceInheritsLaunchTemplateNetworkInterfaceGroups() {
        String name = "cfn-ec2-lt-interface-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.of(REGION));
             Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(REGION))) {
            String groupId = client.createSecurityGroup(r -> r.groupName(name).description(name)).groupId();
            try {
                assertInterfaceLaunch(cfn, client, name, List.of(LaunchTemplateInstanceNetworkInterfaceSpecificationRequest
                        .builder().deviceIndex(0).groups(groupId).associatePublicIpAddress(false).build()), "",
                        Ec2Service.defaultSubnetId(REGION, "a", "000000000000"), groupId, false, null);
            } finally {
                client.deleteSecurityGroup(r -> r.groupId(groupId));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"inherit", "public", "override", "selected", "instanceGroups"})
    void instanceUsesPrimaryNetworkInterfacePlacementAndGroups(String scenario) {
        String name = "cfn-ec2-placement-" + Long.toString(System.nanoTime(), 36);
        String network = """
                {"Resources":{
                  "Vpc":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.81.0.0/16"}},
                  "First":{"Type":"AWS::EC2::Subnet","Properties":{
                    "VpcId":{"Ref":"Vpc"},"CidrBlock":"10.81.1.0/24"}},
                  "Second":{"Type":"AWS::EC2::Subnet","Properties":{
                    "VpcId":{"Ref":"Vpc"},"CidrBlock":"10.81.2.0/24"}},
                  "TemplateGroup":{"Type":"AWS::EC2::SecurityGroup","Properties":{
                    "VpcId":{"Ref":"Vpc"},"GroupDescription":"Template group"}},
                  "InstanceGroup":{"Type":"AWS::EC2::SecurityGroup","Properties":{
                    "VpcId":{"Ref":"Vpc"},"GroupDescription":"Instance group"}}
                },"Outputs":{
                  "First":{"Value":{"Ref":"First"}},"Second":{"Value":{"Ref":"Second"}},
                  "TemplateGroup":{"Value":{"Fn::GetAtt":["TemplateGroup","GroupId"]}},
                  "InstanceGroup":{"Value":{"Fn::GetAtt":["InstanceGroup","GroupId"]}}
                }}
                """;
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.of(REGION));
             Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(REGION))) {
            String networkName = name + "-network";
            cfn.createStack(r -> r.stackName(networkName).templateBody(network));
            try {
                Stack stack = CfnStackWaits.awaitStatus(cfn, networkName, "CREATE_COMPLETE");
                String first = CfnStackWaits.output(stack, "First");
                String second = CfnStackWaits.output(stack, "Second");
                String templateGroup = CfnStackWaits.output(stack, "TemplateGroup");
                String instanceGroup = CfnStackWaits.output(stack, "InstanceGroup");
                boolean publicIp = scenario.equals("public");
                List<LaunchTemplateInstanceNetworkInterfaceSpecificationRequest> interfaces = new ArrayList<>();
                if (!publicIp) {
                    interfaces.add(LaunchTemplateInstanceNetworkInterfaceSpecificationRequest.builder()
                            .deviceIndex(1).subnetId(second).build());
                }
                interfaces.add(LaunchTemplateInstanceNetworkInterfaceSpecificationRequest.builder()
                        .deviceIndex(0).subnetId(first).groups(templateGroup).privateIpAddress("10.81.1.50")
                        .associatePublicIpAddress(publicIp ? true : null).build());
                String override = """
                        [{"DeviceIndex":"1","SubnetId":"%s","GroupSet":["%s"]},
                          {"DeviceIndex":"0","SubnetId":"%s","GroupSet":["%s"],"PrivateIpAddress":"10.81.2.51"}]
                        """.formatted(first, templateGroup, second, instanceGroup);
                String properties = switch (scenario) {
                    case "selected" -> ",\"NetworkInterfaces\":[{\"Fn::Select\":[1," + override + "]}]";
                    case "override" -> ",\"NetworkInterfaces\":" + override;
                    case "instanceGroups" -> ",\"SecurityGroupIds\":[\"" + instanceGroup + "\"]";
                    default -> "";
                };
                boolean templatePlacement = !properties.contains("NetworkInterfaces");
                assertInterfaceLaunch(cfn, client, name, interfaces, properties,
                        templatePlacement ? first : second, properties.isEmpty() ? templateGroup : instanceGroup,
                        publicIp, templatePlacement ? "10.81.1.50" : "10.81.2.51");
            } finally {
                CfnStackWaits.deleteStack(cfn, networkName);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"[\"%s\"]", "{\"Ref\":\"Groups\"}"})
    void instanceGroupsBesideInterfaceGroupsRollTheStackBack(String instanceGroups) {
        String name = "cfn-ec2-group-conflict-" + Long.toString(System.nanoTime(), 36);
        String interfaceGroup = name + "-interface";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.of(REGION));
             Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(REGION))) {
            String groupId = client.createSecurityGroup(r -> r.groupName(name).description(name)).groupId();
            try {
                String template = """
                        {"Parameters":{"Groups":{"Type":"List<AWS::EC2::SecurityGroup::Id>","Default":"%s"}},
                         "Resources":{
                          "InterfaceGroup":{"Type":"AWS::EC2::SecurityGroup","Properties":{
                            "GroupName":"%s","GroupDescription":"Interface group"}},
                          "Server":{"Type":"AWS::EC2::Instance","Properties":{
                            "ImageId":"ami-12345678","Tags":[{"Key":"Name","Value":"%s"}],
                            "SecurityGroupIds":%s,"NetworkInterfaces":[
                              {"DeviceIndex":"0","GroupSet":[{"Fn::GetAtt":["InterfaceGroup","GroupId"]}]}]}}
                        }}
                        """.formatted(groupId, interfaceGroup, name, instanceGroups.formatted(groupId));
                cfn.createStack(r -> r.stackName(name).templateBody(template));
                try {
                    CfnStackWaits.awaitStatus(cfn, name, "ROLLBACK_COMPLETE");
                    String reason = CfnStackWaits.failedResourceReason(name, CFN_AUTH);
                    assertTrue(reason.contains("Network interfaces and an instance-level security groups may not be "
                            + "specified on the same request"), reason);
                    assertTrue(client.describeInstances(r -> r.filters(f -> f.name("tag:Name")
                            .values(name))).reservations().isEmpty());
                    assertTrue(client.describeSecurityGroups(r -> r.filters(f -> f.name("group-name")
                            .values(interfaceGroup))).securityGroups().isEmpty());
                } finally {
                    CfnStackWaits.deleteStack(cfn, name);
                }
            } finally {
                client.deleteSecurityGroup(r -> r.groupId(groupId));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"instance", "template", "selectedTemplate", "rollback"})
    void existingPrimaryInterfaceReturnsToItsOwner(String scenario) {
        String name = "cfn-ec2-eni-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.of(REGION));
             Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(REGION))) {
            String subnet = Ec2Service.defaultSubnetId(REGION, "a", "000000000000");
            NetworkInterface eni = client.createNetworkInterface(r -> r.subnetId(subnet)).networkInterface();
            String id = eni.networkInterfaceId();
            try {
                String existing = """
                        "NetworkInterfaces":[{"DeviceIndex":0,"NetworkInterfaceId":"%s"}]
                        """.formatted(id);
                boolean direct = scenario.equals("instance");
                boolean rollback = scenario.equals("rollback");
                String launchData = """
                        {"ImageId":"ami-12345678",%s}
                        """.formatted(direct ? """
                                "NetworkInterfaces":[{"DeviceIndex":0,"SubnetId":"%s","PrivateIpAddress":"172.31.0.80"}]
                                """.formatted(subnet) : existing);
                if (scenario.equals("selectedTemplate")) {
                    launchData = """
                            {"Fn::Select":[0,[%s]]}
                            """.formatted(launchData);
                }
                String duplicate = rollback ? """
                        ,"Duplicate":{"Type":"AWS::EC2::Instance","DependsOn":"Server","Properties":{
                          "ImageId":"ami-12345678",%s}}
                        """.formatted(existing) : "";
                String template = """
                        {"Resources":{
                          "Launch":{"Type":"AWS::EC2::LaunchTemplate","Properties":{"LaunchTemplateData":%s}},
                          "Server":{"Type":"AWS::EC2::Instance","Properties":{
                            "LaunchTemplate":{"LaunchTemplateId":{"Ref":"Launch"},"Version":"1"}%s}}
                          %s
                        },"Outputs":{"Id":{"Value":{"Ref":"Server"}},"Ip":{"Value":{"Fn::GetAtt":["Server","PrivateIp"]}}}}
                        """.formatted(launchData, direct ? "," + existing : "", duplicate);
                cfn.createStack(r -> r.stackName(name).templateBody(template));
                try {
                    if (rollback) {
                        CfnStackWaits.awaitStatus(cfn, name, "ROLLBACK_COMPLETE");
                        assertTrue(cfn.describeStackEvents(r -> r.stackName(name)).stackEvents().stream()
                                .anyMatch(event -> "Duplicate".equals(event.logicalResourceId())
                                        && "CREATE_FAILED".equals(event.resourceStatusAsString())
                                        && event.resourceStatusReason().contains("Interface: '" + id + "' is currently in use.")));
                    } else {
                        Stack stack = CfnStackWaits.awaitStatus(cfn, name, "CREATE_COMPLETE");
                        assertEquals(eni.privateIpAddress(), CfnStackWaits.output(stack, "Ip"));
                        NetworkInterface attached = client.describeNetworkInterfaces(r -> r.networkInterfaceIds(id))
                                .networkInterfaces().getFirst();
                        assertEquals(CfnStackWaits.output(stack, "Id"), attached.attachment().instanceId());
                        assertEquals(0, attached.attachment().deviceIndex());
                        assertFalse(attached.attachment().deleteOnTermination());
                    }
                } finally {
                    CfnStackWaits.deleteStack(cfn, name);
                }
                NetworkInterface released = client.describeNetworkInterfaces(r -> r.networkInterfaceIds(id))
                        .networkInterfaces().getFirst();
                assertEquals("available", released.statusAsString());
                assertNull(released.attachment());
                assertEquals(eni.privateIpAddress(), released.privateIpAddress());
            } finally {
                client.deleteNetworkInterface(r -> r.networkInterfaceId(id));
            }
        }
    }

    private void assertInterfaceLaunch(CloudFormationClient cfn, Ec2Client client, String name,
            List<LaunchTemplateInstanceNetworkInterfaceSpecificationRequest> interfaces, String properties,
            String expectedSubnet, String expectedGroup, boolean expectPublicIp, String expectedIp) {
        String template = """
                {"Resources":{"Server":{"Type":"AWS::EC2::Instance","Properties":{
                  "LaunchTemplate":{"LaunchTemplateName":"%s","Version":"1"}%s
                }}}, "Outputs":{"InstanceId":{"Value":{"Ref":"Server"}}}}
                """.formatted(name, properties);
        client.createLaunchTemplate(r -> r.launchTemplateName(name).launchTemplateData(t -> t
                .imageId("ami-12345678").instanceType("t3.micro").networkInterfaces(interfaces)));
        try {
            cfn.createStack(r -> r.stackName(name).templateBody(template));
            try {
                Stack stack = CfnStackWaits.awaitStatus(cfn, name, "CREATE_COMPLETE");
                assertInstanceNetwork(client, stack, expectedSubnet, List.of(expectedGroup));
                // Mock mode can suppress addresses even when the launch requested one.
                String id = CfnStackWaits.output(stack, "InstanceId");
                Instance launched = ec2.describeInstances(REGION, List.of(id), null).getFirst().getInstances().getFirst();
                assertEquals(expectPublicIp, launched.isAssociatePublicIp());
                if (expectedIp != null) {
                    assertEquals(expectedIp, launched.getPrivateIpAddress());
                }
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        } finally {
            client.deleteLaunchTemplate(r -> r.launchTemplateName(name));
        }
    }

    private static void assertInstanceNetwork(Ec2Client client, Stack stack, String subnet, List<String> expected) {
        String id = CfnStackWaits.output(stack, "InstanceId");
        Reservation reservation = client.describeInstances(r -> r.instanceIds(id)).reservations().getFirst();
        assertEquals(expected, reservation.instances().getFirst().securityGroups().stream()
                .map(GroupIdentifier::groupId).toList());
        assertEquals(subnet, reservation.instances().getFirst().subnetId());
    }

    @Test
    void anInstanceTakesItsLaunchTemplatesInstanceProfileOnCreateUpdateAndRollback() {
        String stackName = "cfn-ec2-lt-profile-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), "test",
                Region.of(REGION))) {
            Stack created = CfnStackWaits.createStack(cloudFormation, stackName,
                    launchTemplateProfileStack("First", false), "CREATE_COMPLETE");
            String instanceId = CfnStackWaits.output(created, "InstanceId");
            assertInstanceProfile(instanceId, CfnStackWaits.output(created, "FirstArn"));

            // A template version naming another profile gives the same instance that profile, a
            // failed update puts it back, and a version naming none leaves the instance without one.
            Stack changed = CfnStackWaits.updateStack(cloudFormation, stackName,
                    launchTemplateProfileStack("Second", false), "UPDATE_COMPLETE");
            assertEquals(instanceId, CfnStackWaits.output(changed, "InstanceId"));
            assertInstanceProfile(instanceId, CfnStackWaits.output(changed, "SecondArn"));
            Stack rolledBack = CfnStackWaits.updateStack(cloudFormation, stackName,
                    launchTemplateProfileStack("First", true), "UPDATE_ROLLBACK_COMPLETE");
            assertInstanceProfile(instanceId, CfnStackWaits.output(rolledBack, "SecondArn"));
            Stack cleared = CfnStackWaits.updateStack(cloudFormation, stackName,
                    launchTemplateProfileStack(null, false), "UPDATE_COMPLETE");
            assertEquals(instanceId, CfnStackWaits.output(cleared, "InstanceId"));
            assertInstanceProfile(instanceId, null);
        } finally {
            CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        }
    }

    /**
     * An instance launched from a launch template whose IamInstanceProfile names the stack's profile
     * {@code profile}, First or Second, or no profile when it is null. With {@code laterFails}, a
     * second instance that names a missing launch template fails after the first is updated.
     */
    private static String launchTemplateProfileStack(String profile, boolean laterFails) {
        String member = profile == null ? "" : """
                , "IamInstanceProfile": {"Name": {"Ref": "%s"}}""".formatted(profile);
        String later = laterFails ? CfnStackWaits.failingResourceAfter("Server") : "";
        return """
                {"Resources": {
                  "Role": {"Type": "AWS::IAM::Role", "Properties": {"AssumeRolePolicyDocument": {
                    "Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                      "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]}}},
                  "First": {"Type": "AWS::IAM::InstanceProfile", "Properties": {"Roles": [{"Ref": "Role"}]}},
                  "Second": {"Type": "AWS::IAM::InstanceProfile", "Properties": {"Roles": [{"Ref": "Role"}]}},
                  "Lt": {"Type": "AWS::EC2::LaunchTemplate", "Properties": {"LaunchTemplateData": {
                    "ImageId": "ami-12345678", "InstanceType": "t3.micro"%s}}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {"LaunchTemplate": {
                    "LaunchTemplateId": {"Ref": "Lt"}, "Version": {"Fn::GetAtt": ["Lt", "LatestVersionNumber"]}}}}%s
                }, "Outputs": {
                  "InstanceId": {"Value": {"Ref": "Server"}},
                  "FirstArn": {"Value": {"Fn::GetAtt": ["First", "Arn"]}},
                  "SecondArn": {"Value": {"Fn::GetAtt": ["Second", "Arn"]}}
                }}
                """.formatted(member, later);
    }

    private static void assertUserData(String instanceId, String encoded) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", EC2_AUTH)
            .formParam("Action", "DescribeInstanceAttribute")
            .formParam("InstanceId", instanceId)
            .formParam("Attribute", "userData")
        .when().post("/").then().statusCode(200)
            .body(containsString("<value>" + encoded + "</value>"));
    }

    /** DescribeInstances, through the SDK, reports the profile {@code arn} on the instance, or none when it is null. */
    private static void assertInstanceProfile(String instanceId, String arn) {
        try (Ec2Client ec2Client = AwsTestClients.create(Ec2Client.builder(), "test", Region.of(REGION))) {
            IamInstanceProfile profile = ec2Client.describeInstances(request -> request.instanceIds(instanceId))
                    .reservations().get(0).instances().get(0).iamInstanceProfile();
            assertEquals(arn, profile == null ? null : profile.arn());
        }
    }

    private static String createInstanceProfile(String name) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "CreateInstanceProfile")
            .formParam("InstanceProfileName", name)
        .when().post("/").then().statusCode(200)
            .extract().path("CreateInstanceProfileResponse.CreateInstanceProfileResult.InstanceProfile.Arn");
    }

    private static void deleteInstanceProfile(String name) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "DeleteInstanceProfile")
            .formParam("InstanceProfileName", name)
        .when().post("/").then().statusCode(200);
    }

    @Test
    void createStackLaunchesTheInstanceAtItsDeclaredPrivateIpAddress() {
        String stackName = "cfn-ec2-private-ip-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.194.0.0/16"}},
                  "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.194.1.0/24"}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                    "ImageId": "ami-12345678", "InstanceType": "t3.micro",
                    "SubnetId": {"Ref": "Subnet"}, "PrivateIpAddress": "10.194.1.50"}}
                }, "Outputs": {
                  "InstanceId": {"Value": {"Ref": "Server"}},
                  "PrivateIp": {"Value": {"Fn::GetAtt": ["Server", "PrivateIp"]}}
                }}
                """;
        cfn("CreateStack", stackName, template);
        try {
            String stack = describeStacks(stackName, "CREATE_COMPLETE");
            assertEquals("10.194.1.50", output(stack, "PrivateIp"));
            assertPrivateIpAddress(output(stack, "InstanceId"), "10.194.1.50");
        } finally {
            deleteStack(stackName);
        }
    }

    @Test
    void changingPrivateIpAddressReplacesTheInstance() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-ec2-replace-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.195.0.0/16"}},
                    "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {
                      "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.195.1.0/24"}},
                    "Server": {
                      "Type": "AWS::EC2::Instance",
                      "Properties": {"ImageId": "ami-12345678", "InstanceType": "t3.micro",
                                     "SubnetId": {"Ref": "Subnet"}, "PrivateIpAddress": "%s"}
                    }
                  },
                  "Outputs": {
                    "InstanceId": {"Value": {"Ref": "Server"}}
                  }
                }
                """;

        cfn("CreateStack", stackName, template.formatted("10.195.1.50"));
        String firstId = instanceIdFrom(describeStacks(stackName, "CREATE_COMPLETE"));

        // PrivateIpAddress is createOnly, so changing it replaces the instance rather than reusing it.
        cfn("UpdateStack", stackName, template.formatted("10.195.1.60"));
        String secondId = instanceIdFrom(describeStacks(stackName, "UPDATE_COMPLETE"));

        assertNotEquals(firstId, secondId, "PrivateIpAddress changed, so the instance must be replaced");

        // The replacement instance really exists in EC2, at the new address.
        assertPrivateIpAddress(secondId, "10.195.1.60");
    }

    @Test
    void replacingAnInstanceThatKeepsItsPrivateIpAddressRollsTheUpdateBack() {
        String stackName = "cfn-ec2-keep-ip-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.196.0.0/16"}},
                  "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.196.1.0/24"}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                    "ImageId": "%s", "InstanceType": "t3.micro",
                    "SubnetId": {"Ref": "Subnet"}, "PrivateIpAddress": "10.196.1.50"}}
                }, "Outputs": {
                  "InstanceId": {"Value": {"Ref": "Server"}}
                }}
                """;
        cfn("CreateStack", stackName, template.formatted("ami-12345678"));
        try {
            String firstId = instanceIdFrom(describeStacks(stackName, "CREATE_COMPLETE"));

            // A changed ImageId replaces the instance, and CloudFormation creates the replacement
            // before it deletes the original, so the address is still in use, as on AWS.
            cfn("UpdateStack", stackName, template.formatted("ami-87654321"));
            String rolledBack = describeStacks(stackName, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(firstId, instanceIdFrom(rolledBack));
            assertPrivateIpAddress(firstId, "10.196.1.50");
            given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStackEvents")
                .formParam("StackName", stackName)
            .when().post("/").then().statusCode(200)
                .body(containsString("Address 10.196.1.50 is in use."));
        } finally {
            deleteStack(stackName);
        }
    }

    /** Every address DescribeInstances reports for the instance and its interface is {@code expected}. */
    private static void assertPrivateIpAddress(String instanceId, String expected) {
        String describeInstances = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", EC2_AUTH)
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", instanceId)
        .when().post("/").then().statusCode(200)
            .body(containsString(instanceId))
            .extract().asString();
        Matcher m = Pattern.compile("<privateIpAddress>([^<]*)</privateIpAddress>").matcher(describeInstances);
        List<String> reported = new ArrayList<>();
        while (m.find()) {
            reported.add(m.group(1));
        }
        assertFalse(reported.isEmpty(), "expected a private address in " + describeInstances);
        assertTrue(reported.stream().allMatch(expected::equals),
                "expected every reported private address to be " + expected + ", got " + reported);
    }

    private static void cfn(String action, String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when().post("/").then().statusCode(200);
    }

    private static void deleteStack(String stackName) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stackName)
        .when().post("/").then().statusCode(200);
    }

    private static String describeStacks(String stackName, String expectedStatus) {
        awaitStackStatus(stackName, expectedStatus);
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>" + expectedStatus + "</StackStatus>"))
            .extract().asString();
    }

    private static void awaitStackStatus(String stackName, String expectedStatus) {
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName, CFN_AUTH);
        assertEquals(expectedStatus, state.status(), state.reason());
    }

    private static String instanceIdFrom(String stackXml) {
        Matcher m = Pattern.compile("<OutputValue>(i-[0-9a-fA-F]+)</OutputValue>").matcher(stackXml);
        assertTrue(m.find(), "expected an instance id in the stack outputs: " + stackXml);
        return m.group(1);
    }
}
