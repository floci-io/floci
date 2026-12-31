package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.IpPermission;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The condition keys the request-resources table reads from the record of an EC2 resource a request names, which hold
 * what EC2 holds for that resource: the EC2 user guide's policy changing the rules of the security groups of one VPC
 * alone, the EBS user guide's snapshotting only an encrypted volume under 20 GiB, the type of an instance a request
 * stops, and the placement group of a Capacity Reservation a request cancels; and from the volume a request makes, as
 * EC2 will hold it: the EBS user guide's creating only an encrypted volume under 20 GiB.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2RecordKeysIamIntegrationTest {

    private static final String ARN = "arn:aws:ec2:us-east-1:000000000000:";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /**
     * The EC2 user guide's policy that "grants users permission to add and remove inbound and outbound rules for any
     * security group" and "uses the ec2:Vpc condition key to specify that these actions can only be performed on
     * security groups in a specific VPC": a group of that VPC takes a rule, and one of another VPC is refused.
     */
    @Test
    void theGuidesPolicyChangesTheRulesOfTheGroupsOfOneVpcAlone() throws Exception {
        Ec2Client admin = admin();
        String vpc = vpc(admin, "10.207.0.0/16");
        String otherVpc = vpc(admin, "10.208.0.0/16");
        String group = group(admin, vpc);
        String other = group(admin, otherVpc);
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Action":["ec2:AuthorizeSecurityGroupIngress","ec2:AuthorizeSecurityGroupEgress",
                "ec2:RevokeSecurityGroupIngress","ec2:RevokeSecurityGroupEgress"],
                "Resource":"%ssecurity-group/*",
                "Condition":{"StringEquals":{"ec2:Vpc":"%svpc/%s"}}}]}
                """.formatted(ARN, ARN, vpc);
        IpPermission ssh = IpPermission.builder().ipProtocol("tcp").fromPort(22).toPort(22)
                .ipRanges(range -> range.cidrIp("10.0.0.0/8")).build();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "held-group-", "held", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            caller.authorizeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(ssh));
            caller.revokeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(ssh));
            assertAwsError("UnauthorizedOperation", 403,
                    () -> caller.authorizeSecurityGroupIngress(r -> r.groupId(other).ipPermissions(ssh)));
        }
    }

    /**
     * The EBS user guide's Create a snapshot policy: "The customer can create snapshots only if the volume is encrypted
     * and only if the volume size is less than 20 GiB", by {@code NumericLessThan} {@code ec2:VolumeSize} 20 and
     * {@code Bool} {@code ec2:Encrypted} true on {@code volume/*}.
     */
    @Test
    void theGuidesSnapshotPolicySnapshotsOnlyASmallEncryptedVolume() throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"ec2:CreateSnapshot","Resource":"arn:aws:ec2:us-east-1::snapshot/*"},
                {"Effect":"Allow","Action":"ec2:CreateSnapshot","Resource":"%svolume/*",
                "Condition":{"NumericLessThan":{"ec2:VolumeSize":"20"},"Bool":{"ec2:Encrypted":"true"}}}]}
                """.formatted(ARN);
        Ec2Client admin = admin();
        String small = volume(admin, 10, true);
        String large = volume(admin, 30, true);
        String plain = volume(admin, 10, false);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "held-volume-", "held", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            assertAwsError("DryRunOperation", 412,
                    () -> caller.createSnapshot(r -> r.volumeId(small).dryRun(true)));
            assertAwsError("UnauthorizedOperation", 403,
                    () -> caller.createSnapshot(r -> r.volumeId(large).dryRun(true)));
            assertAwsError("UnauthorizedOperation", 403,
                    () -> caller.createSnapshot(r -> r.volumeId(plain).dryRun(true)));
        }
    }

    /**
     * The EBS user guide's Create a volume policy: "The user is allowed to create a volume only if the volume is
     * encrypted and only if the volume size is less than 20 GiB", by {@code NumericLessThan} {@code ec2:VolumeSize} 20
     * and {@code Bool} {@code ec2:Encrypted} true on {@code volume/*}, read from the volume the request makes: a small
     * encrypted one is made, and a large or an unencrypted one is refused.
     */
    @Test
    void theGuidesCreateVolumePolicyMakesOnlyASmallEncryptedVolume() throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CreateVolume",
                "Resource":"%svolume/*",
                "Condition":{"NumericLessThan":{"ec2:VolumeSize":"20"},"Bool":{"ec2:Encrypted":"true"}}}]}
                """.formatted(ARN);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "made-volume-", "made", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            assertAwsError("DryRunOperation", 412, () -> caller.createVolume(r -> r.availabilityZone("us-east-1a")
                    .size(10).encrypted(true).dryRun(true)));
            assertAwsError("UnauthorizedOperation", 403, () -> caller.createVolume(r -> r.availabilityZone("us-east-1a")
                    .size(30).encrypted(true).dryRun(true)));
            assertAwsError("UnauthorizedOperation", 403, () -> caller.createVolume(r -> r.availabilityZone("us-east-1a")
                    .size(10).dryRun(true)));
        }
    }

    /**
     * An instance's {@code ec2:InstanceType}, a key of the {@code instance} type the Service Reference gives
     * StopInstances, is the type of the instance the request stops: a grant on one type stops an instance of it and
     * refuses one of another.
     */
    @Test
    void aStopIsCheckedOnTheTypeOfTheInstanceItStops() throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:StopInstances",
                "Resource":"%sinstance/*","Condition":{"StringEquals":{"ec2:InstanceType":"t3.micro"}}}]}
                """.formatted(ARN);
        Ec2Client admin = admin();
        String micro = launch(admin, InstanceType.T3_MICRO);
        String small = launch(admin, InstanceType.T3_SMALL);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "held-instance-", "held", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            assertAwsError("DryRunOperation", 412,
                    () -> caller.stopInstances(r -> r.instanceIds(micro).dryRun(true)));
            assertAwsError("UnauthorizedOperation", 403,
                    () -> caller.stopInstances(r -> r.instanceIds(small).dryRun(true)));
        }
    }

    /**
     * A Capacity Reservation's {@code ec2:PlacementGroup}, "the ARN of the placement group" in the Service
     * Authorization Reference, is the {@code PlacementGroupArn} it was created in: a grant on one placement group
     * cancels a reservation in it and refuses one in another.
     */
    @Test
    void aCancelIsCheckedOnThePlacementGroupOfTheReservationItCancels() throws Exception {
        String group = ARN + "placement-group/held-a";
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CancelCapacityReservation",
                "Resource":"%scapacity-reservation/*","Condition":{"ArnEquals":{"ec2:PlacementGroup":"%s"}}}]}
                """.formatted(ARN, group);
        Ec2Client admin = admin();
        String inGroup = reservation(admin, group);
        String inOther = reservation(admin, ARN + "placement-group/held-b");
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "held-reservation-", "held", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            assertAwsError("DryRunOperation", 412,
                    () -> caller.cancelCapacityReservation(r -> r.capacityReservationId(inGroup).dryRun(true)));
            assertAwsError("UnauthorizedOperation", 403,
                    () -> caller.cancelCapacityReservation(r -> r.capacityReservationId(inOther).dryRun(true)));
        }
    }

    /** The administrator's client, closed after everything the test made with it is deleted. */
    private Ec2Client admin() {
        Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
        cleanup.register(admin::close);
        return admin;
    }

    private String vpc(Ec2Client admin, String cidr) {
        String vpc = admin.createVpc(r -> r.cidrBlock(cidr)).vpc().vpcId();
        cleanup.register(() -> admin.deleteVpc(r -> r.vpcId(vpc)));
        return vpc;
    }

    private String group(Ec2Client admin, String vpc) {
        String group = admin.createSecurityGroup(r -> r.groupName("held-" + UUID.randomUUID()).description("held")
                .vpcId(vpc)).groupId();
        cleanup.register(() -> admin.deleteSecurityGroup(r -> r.groupId(group)));
        return group;
    }

    private String volume(Ec2Client admin, int size, boolean encrypted) {
        String volume = admin.createVolume(r -> r.availabilityZone("us-east-1a").size(size).encrypted(encrypted))
                .volumeId();
        cleanup.register(() -> admin.deleteVolume(r -> r.volumeId(volume)));
        return volume;
    }

    /** A Capacity Reservation in the placement group, cancelled after the test. */
    private String reservation(Ec2Client admin, String placementGroup) {
        String reservation = admin.createCapacityReservation(r -> r.instanceType("t3.micro")
                .instancePlatform("Linux/UNIX").instanceCount(1).availabilityZone("us-east-1a")
                .placementGroupArn(placementGroup)).capacityReservation().capacityReservationId();
        cleanup.register(() -> admin.cancelCapacityReservation(r -> r.capacityReservationId(reservation)));
        return reservation;
    }

    /** An instance of the type, running, terminated after the test. */
    private String launch(Ec2Client admin, InstanceType type) {
        String instanceId = admin.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType(type)
                .minCount(1).maxCount(1)).instances().get(0).instanceId();
        cleanup.register(() -> admin.terminateInstances(r -> r.instanceIds(instanceId)));
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertEquals("running", admin.describeInstances(r -> r.instanceIds(instanceId))
                        .reservations().get(0).instances().get(0).state().nameAsString()));
        return instanceId;
    }
}
