package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RunInstances creates one EBS volume for each device of the AMI's block device mapping with the
 * launch's own entries over it, field by field, and DescribeInstances lists the volumes an
 * instance has. Termination then keeps or deletes each one as its DeleteOnTermination says.
 *
 * @see <a href="https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/instance-block-device-mapping.html">Add block device mappings to Amazon EC2 instance</a>
 */
@QuarkusTest
class Ec2LaunchBlockDeviceMappingsIntegrationTest {

    /** Each test works in an account of its own, so no other test's volumes show up in its answers. */
    private static final AtomicLong ACCOUNTS = new AtomicLong(724600000000L);
    private static final String INSTANCE = "DescribeInstancesResponse.reservationSet.item.instancesSet.item";
    private static final String SNAPSHOT = "snap-0a1b2c3d4e5f60718";

    @Test
    void aLaunchCreatesTheAmiDevicesWithItsOwnEntriesOverThem() {
        String account = account();
        String image = registerImage(account);

        String instance = launch(account, image,
                "BlockDeviceMapping.1.DeviceName", "/dev/sda1",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "20",
                "BlockDeviceMapping.1.Ebs.DeleteOnTermination", "false",
                "BlockDeviceMapping.2.DeviceName", "/dev/sdg",
                "BlockDeviceMapping.2.Ebs.VolumeSize", "5",
                "BlockDeviceMapping.2.Ebs.VolumeType", "gp3");

        XmlPath described = ec2(account, "DescribeInstances", "InstanceId.1", instance);
        assertEquals("/dev/sda1", described.getString(INSTANCE + ".rootDeviceName"));
        assertEquals(List.of("/dev/sda1", "/dev/sdf", "/dev/sdg"),
                described.getList(INSTANCE + ".blockDeviceMapping.item.deviceName", String.class));
        assertEquals(List.of("false", "false", "true"),
                described.getList(INSTANCE + ".blockDeviceMapping.item.ebs.deleteOnTermination", String.class));
        assertEquals(List.of("attached", "attached", "attached"),
                described.getList(INSTANCE + ".blockDeviceMapping.item.ebs.status", String.class));

        // The resized root keeps the AMI's snapshot and gp2, where a root mapping nothing would be
        // gp3; the AMI's data device comes as it maps it.
        volume(account, deviceVolume(account, instance, "/dev/sda1"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("20"))
                .body("DescribeVolumesResponse.volumeSet.item.snapshotId", equalTo(SNAPSHOT))
                .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("gp2"));
        volume(account, deviceVolume(account, instance, "/dev/sdf"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("125"))
                .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("st1"))
                .body("DescribeVolumesResponse.volumeSet.item.attachmentSet.item.deleteOnTermination",
                        equalTo("false"));
        volume(account, deviceVolume(account, instance, "/dev/sdg"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("5"))
                .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("gp3"));
        assertEquals(described.getString(INSTANCE + ".blockDeviceMapping.item[0].ebs.volumeId"),
                deviceVolume(account, instance, "/dev/sda1"));

        // The launch's entries change only this instance, never the AMI it came from.
        XmlPath amiAfter = ec2(account, "DescribeImages", "ImageId.1", image);
        assertEquals(List.of("16", "125"),
                amiAfter.getList("DescribeImagesResponse.imagesSet.item.blockDeviceMapping.item.ebs.volumeSize",
                        String.class));
    }

    @Test
    void terminationKeepsOrDeletesEachVolumeAsItsDeleteOnTerminationSays() {
        String account = account();
        String image = registerImage(account);
        String instance = launch(account, image,
                "BlockDeviceMapping.1.DeviceName", "/dev/sda1",
                "BlockDeviceMapping.1.Ebs.DeleteOnTermination", "false",
                "BlockDeviceMapping.2.DeviceName", "/dev/sdg",
                "BlockDeviceMapping.2.Ebs.VolumeSize", "5");
        String root = deviceVolume(account, instance, "/dev/sda1");
        String data = deviceVolume(account, instance, "/dev/sdf");

        ec2(account, "TerminateInstances", "InstanceId.1", instance);

        // The root and /dev/sdf asked to be kept, /dev/sdg took the launch default and is deleted.
        assertEquals(List.of(root, data).stream().sorted().toList(), volumeIds(account));
        for (String kept : List.of(root, data)) {
            volume(account, kept).body("DescribeVolumesResponse.volumeSet.item.status", equalTo("available"));
            assertTrue(ec2(account, "DescribeVolumes", "VolumeId.1", kept)
                    .getList("DescribeVolumesResponse.volumeSet.item.attachmentSet.item").isEmpty());
        }
        assertTrue(ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getList(INSTANCE + ".blockDeviceMapping.item").isEmpty());
    }

    @Test
    void noDeviceKeepsAnAmiDeviceFromBeingCreatedButNotTheRoot() {
        String account = account();
        String image = registerImage(account);

        String instance = launch(account, image,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.NoDevice", "",
                "BlockDeviceMapping.2.DeviceName", "/dev/sda1",
                "BlockDeviceMapping.2.NoDevice", "");

        assertEquals(List.of("/dev/sda1"), ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getList(INSTANCE + ".blockDeviceMapping.item.deviceName", String.class));
        assertEquals(1, volumeIds(account).size());
        // The root stays, as the AMI maps it.
        volume(account, deviceVolume(account, instance, "/dev/sda1"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("16"))
                .body("DescribeVolumesResponse.volumeSet.item.snapshotId", equalTo(SNAPSHOT));
    }

    @Test
    void aVolumeFromASnapshotTakesTheSnapshotsSizeWhenItsEntryNamesNone() {
        String account = account();
        String image = registerImage(account);

        String instance = launch(account, image,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdh",
                "BlockDeviceMapping.1.Ebs.SnapshotId", SNAPSHOT);

        volume(account, deviceVolume(account, instance, "/dev/sdh"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("16"))
                .body("DescribeVolumesResponse.volumeSet.item.snapshotId", equalTo(SNAPSHOT))
                .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("gp2"));
    }

    @Test
    void aRootEntryNamingOnlyASnapshotTakesTheSnapshotsSizeWhenTheAmiMapsNoRoot() {
        String account = account();
        registerImage(account); // records the 16 GiB snapshot
        String image = ec2(account, "RegisterImage", "Name", "no-root-mapping-" + account,
                "RootDeviceName", "/dev/xvda")
                .getString("RegisterImageResponse.imageId");

        String instance = launch(account, image,
                "BlockDeviceMapping.1.DeviceName", "/dev/xvda",
                "BlockDeviceMapping.1.Ebs.SnapshotId", SNAPSHOT);

        volume(account, deviceVolume(account, instance, "/dev/xvda"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("16"))
                .body("DescribeVolumesResponse.volumeSet.item.snapshotId", equalTo(SNAPSHOT));
    }

    @Test
    void aLaunchTemplateDeviceKeepsItsSettingsUnderARequestEntryThatChangesItsType() {
        String account = account();
        String template = ec2(account, "CreateLaunchTemplate",
                "LaunchTemplateName", "launch-volumes-" + account,
                "LaunchTemplateData.ImageId", "ami-0abcdef1234567890",
                "LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeSize", "12",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeType", "gp3",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.Iops", "4000",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.Throughput", "250",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.Encrypted", "true")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        String asTemplated = launch(account, null, "LaunchTemplate.LaunchTemplateId", template);
        volume(account, deviceVolume(account, asTemplated, "/dev/sdf"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("12"))
                .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("gp3"))
                .body("DescribeVolumesResponse.volumeSet.item.iops", equalTo("4000"))
                .body("DescribeVolumesResponse.volumeSet.item.throughput", equalTo("250"))
                .body("DescribeVolumesResponse.volumeSet.item.encrypted", equalTo("true"));

        // The device keeps the template's Iops and Throughput under a request entry changing only its type, which gp2
        // takes neither of: the launch is refused, the Iops first (measured).
        refused(account, null, "LaunchTemplate.LaunchTemplateId", template,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.Ebs.VolumeType", "gp2")
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterCombination"))
                .body("Response.Errors.Error.Message", equalTo("The parameter iops is not supported for gp2 volumes."));
    }

    @Test
    void aVolumeAttachedAfterLaunchIsPartOfTheInstancesBlockDeviceMapping() {
        String account = account();
        String instance = launch(account, "ami-0abcdef1234567890");
        String zone = ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getString(INSTANCE + ".placement.availabilityZone");
        String attached = ec2(account, "CreateVolume", "Size", "4", "AvailabilityZone", zone)
                .getString("CreateVolumeResponse.volumeId");

        ec2(account, "AttachVolume", "VolumeId", attached, "InstanceId", instance, "Device", "/dev/sdj");

        XmlPath described = ec2(account, "DescribeInstances", "InstanceId.1", instance);
        assertEquals(List.of("/dev/xvda", "/dev/sdj"),
                described.getList(INSTANCE + ".blockDeviceMapping.item.deviceName", String.class));
        assertEquals(attached, described.getString(INSTANCE + ".blockDeviceMapping.item[1].ebs.volumeId"));
        assertEquals("false", described.getString(INSTANCE + ".blockDeviceMapping.item[1].ebs.deleteOnTermination"));
    }

    @Test
    void modifyInstanceAttributeChangesAnAttachedVolumesDeleteOnTermination() {
        String account = account();
        String instance = launch(account, "ami-0abcdef1234567890");
        String zone = ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getString(INSTANCE + ".placement.availabilityZone");
        String attached = ec2(account, "CreateVolume", "Size", "4", "AvailabilityZone", zone)
                .getString("CreateVolumeResponse.volumeId");
        ec2(account, "AttachVolume", "VolumeId", attached, "InstanceId", instance, "Device", "/dev/sdj");

        assertEquals("false", ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getString(INSTANCE + ".blockDeviceMapping.item[1].ebs.deleteOnTermination"));

        String rootVolume = deviceVolume(account, instance, "/dev/xvda");
        request(account, "ModifyInstanceAttribute", "InstanceId", instance,
                "BlockDeviceMapping.", "bad")
                .post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
        request(account, "ModifyInstanceAttribute", "InstanceId", instance,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdj",
                "BlockDeviceMapping.1.Ebs.VolumeId", rootVolume,
                "BlockDeviceMapping.1.Ebs.DeleteOnTermination", "true")
                .post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
        assertEquals("t3.micro", ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getString(INSTANCE + ".instanceType"));

        request(account, "ModifyInstanceAttribute", "InstanceId", instance,
                "InstanceType.Value", "t3.small",
                "BlockDeviceMapping.1.DeviceName", "/dev/sdj",
                "BlockDeviceMapping.1.Ebs.DeleteOnTermination", "true")
                .post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterCombination"));
        assertEquals("t3.micro", ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getString(INSTANCE + ".instanceType"));

        for (String unsupported : List.of("NoDevice", "VirtualName", "Ebs.VolumeSize")) {
            request(account, "ModifyInstanceAttribute", "InstanceId", instance,
                    "BlockDeviceMapping.1.DeviceName", "/dev/sdj",
                    "BlockDeviceMapping.1." + unsupported, "ephemeral0")
                    .post("/").then().statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
        }
        assertEquals("false", ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getString(INSTANCE + ".blockDeviceMapping.item[1].ebs.deleteOnTermination"));

        request(account, "ModifyInstanceAttribute", "InstanceId", instance,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdj",
                "BlockDeviceMapping.1.Ebs.VolumeId", attached,
                "BlockDeviceMapping.1.Ebs.DeleteOnTermination", "true", "DryRun", "true")
                .post("/").then().statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
        assertEquals("false", ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getString(INSTANCE + ".blockDeviceMapping.item[1].ebs.deleteOnTermination"));

        ec2(account, "ModifyInstanceAttribute", "InstanceId", instance,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdj",
                "BlockDeviceMapping.1.Ebs.DeleteOnTermination", "true");

        assertEquals("true", ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getString(INSTANCE + ".blockDeviceMapping.item[1].ebs.deleteOnTermination"));
        assertEquals("true", ec2(account, "DescribeInstanceAttribute", "InstanceId", instance,
                "Attribute", "blockDeviceMapping")
                .getString("DescribeInstanceAttributeResponse.blockDeviceMapping.item[1].ebs.deleteOnTermination"));

        ec2(account, "ModifyInstanceAttribute", "InstanceId", instance,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdj",
                "BlockDeviceMapping.1.Ebs.DeleteOnTermination", "false");
        assertEquals("false", ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getString(INSTANCE + ".blockDeviceMapping.item[1].ebs.deleteOnTermination"));
        ec2(account, "ModifyInstanceAttribute", "InstanceId", instance,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdj");
        assertEquals("true", ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getString(INSTANCE + ".blockDeviceMapping.item[1].ebs.deleteOnTermination"));

        ec2(account, "TerminateInstances", "InstanceId.1", instance);
        assertTrue(volumeIds(account).isEmpty());
    }

    @Test
    void modifyInstanceAttributeAcceptsVolumeIdAloneAndCanKeepTheRootVolume() {
        String account = account();
        String instance = launch(account, "ami-0abcdef1234567890");
        String rootVolume = deviceVolume(account, instance, "/dev/xvda");

        assertEquals("true", ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getString(INSTANCE + ".blockDeviceMapping.item[0].ebs.deleteOnTermination"));

        ec2(account, "ModifyInstanceAttribute", "InstanceId", instance,
                "BlockDeviceMapping.1.Ebs.VolumeId", rootVolume,
                "BlockDeviceMapping.1.Ebs.DeleteOnTermination", "false");

        volume(account, rootVolume)
                .body("DescribeVolumesResponse.volumeSet.item.attachmentSet.item.deleteOnTermination",
                        equalTo("false"));
        ec2(account, "TerminateInstances", "InstanceId.1", instance);
        assertEquals(List.of(rootVolume), volumeIds(account));
    }

    @Test
    void anAmiEntryWithoutAnEbsBlockCreatesNoVolume() {
        String account = account();
        String image = ec2(account, "RegisterImage", "Name", "instance-store-" + account,
                "RootDeviceName", "/dev/xvda",
                "BlockDeviceMapping.1.DeviceName", "/dev/xvda",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "8",
                "BlockDeviceMapping.2.DeviceName", "/dev/sdb",
                "BlockDeviceMapping.2.VirtualName", "ephemeral0",
                "BlockDeviceMapping.3.DeviceName", "/dev/sdc",
                "BlockDeviceMapping.3.NoDevice", "")
                .getString("RegisterImageResponse.imageId");

        String instance = launch(account, image);

        assertEquals(List.of("/dev/xvda"), ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getList(INSTANCE + ".blockDeviceMapping.item.deviceName", String.class));
        assertEquals(1, volumeIds(account).size());
    }

    @Test
    void aDeviceNameTheRootAlsoAnswersToChangesTheRoot() {
        String account = account();

        String instance = launch(account, "ami-0abcdef1234567890",
                "BlockDeviceMapping.1.DeviceName", "xvda",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "30");

        assertEquals(List.of("/dev/xvda"), ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getList(INSTANCE + ".blockDeviceMapping.item.deviceName", String.class));
        volume(account, deviceVolume(account, instance, "/dev/xvda"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("30"));
    }

    @Test
    void anAmiRootMappedUnderAnotherSpellingIsTheRoot() {
        String account = account();
        String image = ec2(account, "RegisterImage", "Name", "aliased-root-" + account,
                "RootDeviceName", "/dev/xvda",
                "BlockDeviceMapping.1.DeviceName", "xvda",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "30",
                "BlockDeviceMapping.1.Ebs.VolumeType", "gp2")
                .getString("RegisterImageResponse.imageId");

        String asMapped = launch(account, image);
        String resized = launch(account, image,
                "BlockDeviceMapping.1.DeviceName", "/dev/xvda",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "40");

        for (String instance : List.of(asMapped, resized)) {
            assertEquals(List.of("/dev/xvda"), ec2(account, "DescribeInstances", "InstanceId.1", instance)
                    .getList(INSTANCE + ".blockDeviceMapping.item.deviceName", String.class));
        }
        assertEquals(2, volumeIds(account).size());
        volume(account, deviceVolume(account, asMapped, "/dev/xvda"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("30"))
                .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("gp2"));
        volume(account, deviceVolume(account, resized, "/dev/xvda"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("40"))
                .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("gp2"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(nullValues = "-", value = {
        "io1,  400,  -",
        "io2,  4000, -",
        "io2a, 4000, -",
        "gp3,  4000, 250",
        "gp3a, 4000, 250",
    })
    void aLaunchKeepsTheIopsAndThroughputOfEveryTypeThatTakesThem(String volumeType, String iops, String throughput) {
        String account = account();
        List<String> params = new ArrayList<>(List.of(
                "BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "10",
                "BlockDeviceMapping.1.Ebs.VolumeType", volumeType,
                "BlockDeviceMapping.1.Ebs.Iops", iops));
        if (throughput != null) {
            params.addAll(List.of("BlockDeviceMapping.1.Ebs.Throughput", throughput));
        }

        String instance = launch(account, "ami-0abcdef1234567890", params.toArray(String[]::new));

        XmlPath volume = ec2(account, "DescribeVolumes", "VolumeId.1", deviceVolume(account, instance, "/dev/sdf"));
        assertEquals(volumeType, volume.getString("DescribeVolumesResponse.volumeSet.item.volumeType"));
        assertEquals(iops, volume.getString("DescribeVolumesResponse.volumeSet.item.iops"));
        assertEquals(throughput != null ? throughput : "",
                volume.getString("DescribeVolumesResponse.volumeSet.item.throughput"));
    }

    /**
     * A launch gives gp3 and gp3a mappings asking under 3000 IOPS or 125 MiB/s, or naming neither, 3000 IOPS and
     * 125 MiB/s, as CreateVolume does (measured with a real RunInstances on 1 GiB mappings).
     */
    @Test
    void aLaunchGivesGp3MappingsUnderTheBaselineTheBaseline() {
        String account = account();

        String instance = launch(account, "ami-0abcdef1234567890",
                "BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "1",
                "BlockDeviceMapping.1.Ebs.VolumeType", "gp3",
                "BlockDeviceMapping.1.Ebs.Iops", "100",
                "BlockDeviceMapping.2.DeviceName", "/dev/sdg",
                "BlockDeviceMapping.2.Ebs.VolumeSize", "1",
                "BlockDeviceMapping.2.Ebs.VolumeType", "gp3",
                "BlockDeviceMapping.2.Ebs.Throughput", "124",
                "BlockDeviceMapping.3.DeviceName", "/dev/sdi",
                "BlockDeviceMapping.3.Ebs.VolumeSize", "1",
                "BlockDeviceMapping.3.Ebs.VolumeType", "gp3a");

        for (String device : List.of("/dev/sdf", "/dev/sdg", "/dev/sdi")) {
            XmlPath volume = ec2(account, "DescribeVolumes", "VolumeId.1", deviceVolume(account, instance, device));
            assertEquals("3000", volume.getString("DescribeVolumesResponse.volumeSet.item.iops"), device);
            assertEquals("125", volume.getString("DescribeVolumesResponse.volumeSet.item.throughput"), device);
        }
    }

    @Test
    void aRequestEntrySpellingATemplateDeviceDifferentlyChangesThatDevice() {
        String account = account();
        String template = ec2(account, "CreateLaunchTemplate",
                "LaunchTemplateName", "spelled-" + account,
                "LaunchTemplateData.ImageId", "ami-0abcdef1234567890",
                "LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/xvdf",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeSize", "10",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeType", "io1",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.Iops", "400")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        String instance = launch(account, null, "LaunchTemplate.LaunchTemplateId", template,
                "BlockDeviceMapping.1.DeviceName", "xvdf",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "20");

        assertEquals(List.of("/dev/xvda", "/dev/xvdf"), ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getList(INSTANCE + ".blockDeviceMapping.item.deviceName", String.class));
        volume(account, deviceVolume(account, instance, "/dev/xvdf"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("20"))
                .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("io1"))
                .body("DescribeVolumesResponse.volumeSet.item.iops", equalTo("400"));
    }

    @Test
    void anEntryNamingAnInstanceStoreVolumeTakesAnAmiDeviceOverButNotTheRoot() {
        String account = account();
        String image = registerImage(account);

        String instance = launch(account, image,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.VirtualName", "ephemeral0",
                "BlockDeviceMapping.2.DeviceName", "/dev/sda1",
                "BlockDeviceMapping.2.VirtualName", "ephemeral1");

        assertEquals(List.of("/dev/sda1"), ec2(account, "DescribeInstances", "InstanceId.1", instance)
                .getList(INSTANCE + ".blockDeviceMapping.item.deviceName", String.class));
        assertEquals(1, volumeIds(account).size());
        volume(account, deviceVolume(account, instance, "/dev/sda1"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("16"))
                .body("DescribeVolumesResponse.volumeSet.item.snapshotId", equalTo(SNAPSHOT));
    }

    @Test
    void aRequestEntryOfAnotherKindReplacesTheTemplatesForItsDevice() {
        String account = account();
        String image = registerImage(account);
        String template = ec2(account, "CreateLaunchTemplate",
                "LaunchTemplateName", "kinds-" + account,
                "LaunchTemplateData.ImageId", image,
                "LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/sdb",
                "LaunchTemplateData.BlockDeviceMapping.1.VirtualName", "ephemeral0",
                "LaunchTemplateData.BlockDeviceMapping.2.DeviceName", "/dev/sdf",
                "LaunchTemplateData.BlockDeviceMapping.2.NoDevice", "")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        // The template makes /dev/sdb an instance store volume and suppresses the AMI's /dev/sdf;
        // the request asks for EBS volumes at both, and names an empty VirtualName at /dev/sdc.
        String instance = launch(account, null, "LaunchTemplate.LaunchTemplateId", template,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdb",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "100",
                "BlockDeviceMapping.2.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.2.Ebs.VolumeSize", "150",
                "BlockDeviceMapping.3.DeviceName", "/dev/sdc",
                "BlockDeviceMapping.3.VirtualName", "",
                "BlockDeviceMapping.3.Ebs.VolumeSize", "7");

        assertEquals(List.of("/dev/sda1", "/dev/sdb", "/dev/sdc", "/dev/sdf"),
                ec2(account, "DescribeInstances", "InstanceId.1", instance)
                        .getList(INSTANCE + ".blockDeviceMapping.item.deviceName", String.class));
        volume(account, deviceVolume(account, instance, "/dev/sdb"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("100"));
        // /dev/sdf still merges into the AMI's device, so it keeps the AMI's type.
        volume(account, deviceVolume(account, instance, "/dev/sdf"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("150"))
                .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("st1"));
    }

    @Test
    void aRootEntryWithAnEmptyVirtualNameOrOverATemplatesNoDeviceStillResizesTheRoot() {
        String account = account();
        String template = ec2(account, "CreateLaunchTemplate",
                "LaunchTemplateName", "root-kinds-" + account,
                "LaunchTemplateData.ImageId", "ami-0abcdef1234567890",
                "LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/xvda",
                "LaunchTemplateData.BlockDeviceMapping.1.NoDevice", "")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        String blank = launch(account, "ami-0abcdef1234567890",
                "BlockDeviceMapping.1.DeviceName", "/dev/xvda",
                "BlockDeviceMapping.1.VirtualName", "",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "50");
        String overNoDevice = launch(account, null, "LaunchTemplate.LaunchTemplateId", template,
                "BlockDeviceMapping.1.DeviceName", "/dev/xvda",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "40");

        volume(account, deviceVolume(account, blank, "/dev/xvda"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("50"));
        volume(account, deviceVolume(account, overNoDevice, "/dev/xvda"))
                .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("40"));
    }

    @Test
    void eachInstanceOfALaunchGetsVolumesOfItsOwn() {
        String account = account();

        XmlPath launched = request(account, "RunInstances", "ImageId", "ami-0abcdef1234567890",
                "InstanceType", "t3.micro", "MinCount", "2", "MaxCount", "2",
                "BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "4")
                .post("/").then().statusCode(200).extract().xmlPath();
        List<String> instances = launched.getList("RunInstancesResponse.instancesSet.item.instanceId", String.class);

        assertEquals(2, instances.size());
        assertEquals(4, volumeIds(account).size());
        assertNotEquals(deviceVolume(account, instances.get(0), "/dev/sdf"),
                deviceVolume(account, instances.get(1), "/dev/sdf"));
    }

    @Test
    void aDeviceNamedTwiceIsRefusedWithALaunchTemplateToo() {
        String account = account();
        String template = ec2(account, "CreateLaunchTemplate",
                "LaunchTemplateName", "twice-" + account,
                "LaunchTemplateData.ImageId", "ami-0abcdef1234567890",
                "LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/sdh",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeSize", "5")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
        String twiceInTemplate = ec2(account, "CreateLaunchTemplate",
                "LaunchTemplateName", "twice-in-template-" + account,
                "LaunchTemplateData.ImageId", "ami-0abcdef1234567890",
                "LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/sdh",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeSize", "5",
                "LaunchTemplateData.BlockDeviceMapping.2.DeviceName", "sdh",
                "LaunchTemplateData.BlockDeviceMapping.2.Ebs.VolumeSize", "6")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        refused(account, null, "LaunchTemplate.LaunchTemplateId", template,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdj",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "5",
                "BlockDeviceMapping.2.DeviceName", "/dev/sdj",
                "BlockDeviceMapping.2.Ebs.VolumeSize", "6")
                .body("Response.Errors.Error.Code", equalTo("InvalidBlockDeviceMapping"))
                .body("Response.Errors.Error.Message", equalTo("/dev/sdj is being assigned to multiple times."));
        refused(account, null, "LaunchTemplate.LaunchTemplateId", twiceInTemplate)
                .body("Response.Errors.Error.Code", equalTo("InvalidBlockDeviceMapping"))
                .body("Response.Errors.Error.Message", equalTo("sdh is being assigned to multiple times."));
        assertNothingLaunched(account);
    }

    /**
     * Rows measured with dry-run launches on AWS, each from the request's own mapping and from a launch template's:
     * the type must be one AWS knows, in lower case; io2 needs Iops, and gp2 refuses it, as does a mapping naming no
     * type (measured from the request alone); the IOPS range is not checked at launch.
     */
    @ParameterizedTest(name = "{0} Iops {1}")
    @CsvSource(nullValues = "-", value = {
        "GP3A,    -,    UnknownVolumeType,           Unsupported volume type 'GP3A' for volume creation.",
        "Gp3,     -,    UnknownVolumeType,           Unsupported volume type 'Gp3' for volume creation.",
        "unknown, -,    UnknownVolumeType,           Unsupported volume type 'unknown' for volume creation.",
        "io2,     -,    InvalidParameterCombination, The parameter iops must be specified for io2 volumes.",
        "gp2,     300,  InvalidParameterCombination, The parameter iops is not supported for gp2 volumes.",
        "-,       300,  InvalidParameterCombination, The parameter iops is not supported for standard volumes.",
        "gp3a,    -,    DryRunOperation,             -",
        "gp3,     5001, DryRunOperation,             -"
    })
    void aLaunchRefusesTheMappingsAwsRefusesFromTheRequestAndFromATemplate(String volumeType, String iops,
                                                                          String code, String message) {
        assertLaunchAnswers(mapping("/dev/sdh", "10", volumeType, iops, null), code, message);
    }

    /**
     * Rows measured with dry-run launches on AWS from the request's own mapping: {@code Throughput} on a mapping whose
     * type isn't gp3, or that names none, is refused naming the device as the request writes it, after the
     * {@code Iops} check; gp3 takes it. A template version's mapping answers the same (measured for gp2 and no type).
     */
    @ParameterizedTest(name = "{0} {1} {2} Iops {3}")
    @CsvSource(nullValues = "-", value = {
        "/dev/sdf, -,        10,  -,    InvalidBlockDeviceMapping,   throughput cannot be specified with the "
                + "volumeType of device '/dev/sdf'",
        "xvdf,     -,        10,  -,    InvalidBlockDeviceMapping,   throughput cannot be specified with the "
                + "volumeType of device 'xvdf'",
        "/dev/sdf, gp2,      10,  -,    InvalidBlockDeviceMapping,   throughput cannot be specified with the "
                + "volumeType of device '/dev/sdf'",
        "/dev/sdf, st1,      125, -,    InvalidBlockDeviceMapping,   throughput cannot be specified with the "
                + "volumeType of device '/dev/sdf'",
        "/dev/sdf, io1,      10,  100,  InvalidBlockDeviceMapping,   throughput cannot be specified with the "
                + "volumeType of device '/dev/sdf'",
        "/dev/sdf, standard, 10,  -,    InvalidBlockDeviceMapping,   throughput cannot be specified with the "
                + "volumeType of device '/dev/sdf'",
        "/dev/sdf, -,        10,  3000, InvalidParameterCombination, The parameter iops is not supported for "
                + "standard volumes.",
        "/dev/sdf, gp3,      10,  -,    DryRunOperation,             -"
    })
    void aLaunchRefusesThroughputOnAMappingWhoseTypeTakesNone(String device, String volumeType, String size,
                                                              String iops, String code, String message) {
        assertLaunchAnswers(mapping(device, size, volumeType, iops, "200"), code, message);
    }

    /** One mapping's members, without the {@code BlockDeviceMapping.N.} prefix; a null value leaves its member out. */
    private static List<String> mapping(String device, String size, String volumeType, String iops,
                                        String throughput) {
        List<String> mapping = new ArrayList<>(List.of("DeviceName", device, "Ebs.VolumeSize", size));
        for (String[] member : new String[][] {{"Ebs.VolumeType", volumeType}, {"Ebs.Iops", iops},
            {"Ebs.Throughput", throughput}}) {
            if (member[1] != null) {
                mapping.addAll(List.of(member[0], member[1]));
            }
        }
        return mapping;
    }

    /**
     * Launches {@code mapping} from the request and from a launch template, as dry runs answering {@code code} and,
     * for a refusal ({@code message} not null), as real launches that leave nothing behind.
     */
    private void assertLaunchAnswers(List<String> mapping, String code, String message) {
        String account = account();
        List<String> fromRequest = new ArrayList<>();
        List<String> inTemplate = new ArrayList<>(List.of("LaunchTemplateName", "mapping-" + account,
                "LaunchTemplateData.ImageId", "ami-0abcdef1234567890"));
        for (int i = 0; i < mapping.size(); i += 2) {
            fromRequest.addAll(List.of("BlockDeviceMapping.1." + mapping.get(i), mapping.get(i + 1)));
            inTemplate.addAll(List.of("LaunchTemplateData.BlockDeviceMapping.1." + mapping.get(i), mapping.get(i + 1)));
        }
        // The template stores the mapping unchecked, as AWS's does (measured).
        String template = ec2(account, "CreateLaunchTemplate", inTemplate.toArray(String[]::new))
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
        List<RequestSpecification> launches = List.of(
                launchRequest(account, "ami-0abcdef1234567890", fromRequest.toArray(String[]::new)),
                launchRequest(account, null, "LaunchTemplate.LaunchTemplateId", template));

        for (RequestSpecification launch : launches) {
            ValidatableResponse dryRun = launch.formParam("DryRun", "true").post("/").then()
                    .body("Response.Errors.Error.Code", equalTo(code));
            if (message != null) {
                dryRun.statusCode(400).body("Response.Errors.Error.Message", equalTo(message));
            }
        }
        if (message != null) {
            refused(account, "ami-0abcdef1234567890", fromRequest.toArray(String[]::new))
                    .body("Response.Errors.Error.Code", equalTo(code))
                    .body("Response.Errors.Error.Message", equalTo(message));
            refused(account, null, "LaunchTemplate.LaunchTemplateId", template)
                    .body("Response.Errors.Error.Code", equalTo(code))
                    .body("Response.Errors.Error.Message", equalTo(message));
            assertNothingLaunched(account);
        }
    }

    /**
     * Rows measured with dry-run launches on AWS from a template version mapping {@code /dev/sdf} and a request entry
     * for the same device: the launch checks the device as merged, member by member, so the template's {@code Iops}
     * and {@code Throughput} stay under an entry changing only the type, and an entry's own count under the template's
     * type. A refused row launches nothing; an accepted one launches.
     */
    @ParameterizedTest(name = "template {0} Iops {1} Throughput {2}, request {3} Iops {4} Throughput {5}")
    @CsvSource(nullValues = "-", value = {
        "gp2, -,    -,   -,   -,   200, InvalidBlockDeviceMapping,   throughput cannot be specified with the "
                + "volumeType of device '/dev/sdf'",
        "gp3, -,    -,   -,   -,   200, -,                           -",
        "gp2, -,    -,   -,   300, -,   InvalidParameterCombination, The parameter iops is not supported for gp2 "
                + "volumes.",
        "io1, 100,  -,   -,   200, -,   -,                           -",
        "gp3, -,    200, gp2, -,   -,   InvalidBlockDeviceMapping,   throughput cannot be specified with the "
                + "volumeType of device '/dev/sdf'",
        "gp3, 4000, -,   gp2, -,   -,   InvalidParameterCombination, The parameter iops is not supported for gp2 "
                + "volumes.",
        "gp3, 4000, -,   io1, -,   -,   -,                           -"
    })
    void aRequestEntryMergingIntoATemplateDeviceIsCheckedAsMerged(String templateType, String templateIops,
                                                                 String templateThroughput, String requestType,
                                                                 String requestIops, String requestThroughput,
                                                                 String code, String message) {
        String account = account();
        List<String> inTemplate = new ArrayList<>(List.of("LaunchTemplateName", "merged-" + account,
                "LaunchTemplateData.ImageId", "ami-0abcdef1234567890"));
        List<String> mapping = mapping("/dev/sdf", "10", templateType, templateIops, templateThroughput);
        for (int i = 0; i < mapping.size(); i += 2) {
            inTemplate.addAll(List.of("LaunchTemplateData.BlockDeviceMapping.1." + mapping.get(i), mapping.get(i + 1)));
        }
        String template = ec2(account, "CreateLaunchTemplate", inTemplate.toArray(String[]::new))
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
        List<String> launch = new ArrayList<>(List.of("LaunchTemplate.LaunchTemplateId", template));
        for (String[] member : new String[][] {{"DeviceName", "/dev/sdf"}, {"Ebs.VolumeType", requestType},
            {"Ebs.Iops", requestIops}, {"Ebs.Throughput", requestThroughput}}) {
            if (member[1] != null) {
                launch.addAll(List.of("BlockDeviceMapping.1." + member[0], member[1]));
            }
        }

        if (code == null) {
            launch(account, null, launch.toArray(String[]::new));
            return;
        }
        refused(account, null, launch.toArray(String[]::new))
                .body("Response.Errors.Error.Code", equalTo(code))
                .body("Response.Errors.Error.Message", equalTo(message));
        assertNothingLaunched(account);
    }

    @Test
    void aRequestEntryChangingOnlyTheIopsOfATemplateDeviceLaunches() {
        String account = account();
        String template = ec2(account, "CreateLaunchTemplate",
                "LaunchTemplateName", "iops-" + account,
                "LaunchTemplateData.ImageId", "ami-0abcdef1234567890",
                "LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/sdh",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeSize", "10",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeType", "io1",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.Iops", "100")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        // The entry names no type of its own: it takes the template's io1, which takes the Iops it sets.
        String instance = launch(account, null, "LaunchTemplate.LaunchTemplateId", template,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdh",
                "BlockDeviceMapping.1.Ebs.Iops", "200");
        volume(account, deviceVolume(account, instance, "/dev/sdh"))
                .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("io1"))
                .body("DescribeVolumesResponse.volumeSet.item.iops", equalTo("200"));
    }

    @Test
    void aRequestEntryNamingNoTypeForADeviceTheTemplateDoesNotMapIsRefusedItsIops() {
        String account = account();
        String template = ec2(account, "CreateLaunchTemplate",
                "LaunchTemplateName", "new-device-" + account,
                "LaunchTemplateData.ImageId", "ami-0abcdef1234567890",
                "LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/sdh",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeSize", "10",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeType", "io1",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.Iops", "100")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        // The entry merges into no template device, so it is checked as it would be without a template.
        refused(account, null, "LaunchTemplate.LaunchTemplateId", template,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdz",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "10",
                "BlockDeviceMapping.1.Ebs.Iops", "300")
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterCombination"))
                .body("Response.Errors.Error.Message",
                        equalTo("The parameter iops is not supported for standard volumes."));
        assertNothingLaunched(account);
    }

    @Test
    void aDeviceNameAttachVolumeWouldRefuseIsRefused() {
        String account = account();

        refused(account, "ami-0abcdef1234567890",
                "BlockDeviceMapping.1.DeviceName", "/dev/sd;f",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "5")
                .body("Response.Errors.Error.Code", equalTo("InvalidBlockDeviceMapping"))
                .body("Response.Errors.Error.Message", equalTo("Invalid device name /dev/sd;f"));
        assertNothingLaunched(account);
    }

    @Test
    void aRootSmallerThanItsSnapshotIsRefusedWithNothingLeftBehind() {
        String account = account();
        String image = registerImage(account);

        refused(account, image, "BlockDeviceMapping.1.DeviceName", "/dev/sda1",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "8")
                .body("Response.Errors.Error.Code", equalTo("InvalidBlockDeviceMapping"))
                .body("Response.Errors.Error.Message", equalTo(
                        "Volume of size 8GB is smaller than snapshot '" + SNAPSHOT + "', expect size>= 16GB"));
        assertNothingLaunched(account);
    }

    @Test
    void anEntryNamingASnapshotThatDoesNotExistIsRefusedWithNothingLeftBehind() {
        String account = account();
        String image = registerImage(account);

        refused(account, image, "BlockDeviceMapping.1.DeviceName", "/dev/sdh",
                "BlockDeviceMapping.1.Ebs.SnapshotId", "snap-0fffffffffffffff1")
                .body("Response.Errors.Error.Code", equalTo("InvalidSnapshot.NotFound"))
                .body("Response.Errors.Error.Message", equalTo("The snapshot 'snap-0fffffffffffffff1' does not exist."));
        assertNothingLaunched(account);
    }

    @Test
    void aDeviceNamedTwiceIsRefusedWithNothingLeftBehind() {
        String account = account();

        refused(account, "ami-0abcdef1234567890",
                "BlockDeviceMapping.1.DeviceName", "/dev/sdh",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "5",
                "BlockDeviceMapping.2.DeviceName", "/dev/sdh",
                "BlockDeviceMapping.2.Ebs.VolumeSize", "6")
                .body("Response.Errors.Error.Code", equalTo("InvalidBlockDeviceMapping"))
                .body("Response.Errors.Error.Message", equalTo("/dev/sdh is being assigned to multiple times."));
        assertNothingLaunched(account);
    }

    @Test
    void anEntryWithoutADeviceNameIsRefusedWithNothingLeftBehind() {
        String account = account();

        refused(account, "ami-0abcdef1234567890", "BlockDeviceMapping.1.Ebs.VolumeSize", "5")
                .body("Response.Errors.Error.Code", equalTo("InvalidBlockDeviceMapping"))
                .body("Response.Errors.Error.Message", equalTo("Missing device name"));
        assertNothingLaunched(account);
    }

    @Test
    void aFleetRolledBackAfterALaunchLeavesNoVolumeOfThatLaunchBehind() {
        String account = account();
        String image = registerImage(account);
        String reservation = ec2(account, "CreateCapacityReservation",
                "InstanceType", "t3.micro", "InstancePlatform", "Linux/UNIX",
                "AvailabilityZone", "us-east-1a", "InstanceCount", "1", "InstanceMatchCriteria", "targeted")
                .getString("CreateCapacityReservationResponse.capacityReservation.capacityReservationId");
        String template = ec2(account, "CreateLaunchTemplate",
                "LaunchTemplateName", "launch-volumes-" + account,
                "LaunchTemplateData.ImageId", image,
                "LaunchTemplateData.InstanceType", "t3.micro",
                "LaunchTemplateData.Placement.AvailabilityZone", "us-east-1a",
                "LaunchTemplateData.CapacityReservationSpecification.CapacityReservationTarget.CapacityReservationId",
                reservation,
                "LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/sdg",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeSize", "5",
                "LaunchTemplateData.BlockDeviceMapping.1.Ebs.DeleteOnTermination", "false")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        // The first launch takes the reservation's one slot and creates a root that is deleted on
        // termination and two devices that are not; the second finds no capacity left, so the
        // fleet undoes the first.
        request(account, "CreateFleet", "Type", "instant",
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "TargetCapacitySpecification.TotalTargetCapacity", "2",
                "TargetCapacitySpecification.DefaultTargetCapacityType", "on-demand")
                .post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("ReservationCapacityExceeded"));

        assertTrue(volumeIds(account).isEmpty());
    }

    /**
     * A RegisterImage AMI rooted at /dev/sda1 on a 16 GiB gp2 snapshot, with an empty 125 GiB st1
     * data device at /dev/sdf that is kept when an instance terminates.
     */
    private static String registerImage(String account) {
        return ec2(account, "RegisterImage", "Name", "launch-volumes-" + account,
                "RootDeviceName", "/dev/sda1",
                "BlockDeviceMapping.1.DeviceName", "/dev/sda1",
                "BlockDeviceMapping.1.Ebs.SnapshotId", SNAPSHOT,
                "BlockDeviceMapping.1.Ebs.VolumeSize", "16",
                "BlockDeviceMapping.1.Ebs.VolumeType", "gp2",
                "BlockDeviceMapping.2.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.2.Ebs.VolumeSize", "125",
                "BlockDeviceMapping.2.Ebs.VolumeType", "st1",
                "BlockDeviceMapping.2.Ebs.DeleteOnTermination", "false")
                .getString("RegisterImageResponse.imageId");
    }

    private static String launch(String account, String image, String... params) {
        return launchRequest(account, image, params).post("/").then().statusCode(200).extract()
                .path("RunInstancesResponse.instancesSet.item.instanceId");
    }

    private static ValidatableResponse refused(String account, String image, String... params) {
        return launchRequest(account, image, params).post("/").then().statusCode(400);
    }

    private static RequestSpecification launchRequest(String account, String image, String... params) {
        RequestSpecification request = request(account, "RunInstances", params)
                .formParam("InstanceType", "t3.micro").formParam("MinCount", "1").formParam("MaxCount", "1");
        return image == null ? request : request.formParam("ImageId", image);
    }

    private static void assertNothingLaunched(String account) {
        assertTrue(ec2(account, "DescribeInstances").getList(INSTANCE + ".instanceId").isEmpty());
        assertTrue(volumeIds(account).isEmpty());
        assertTrue(ec2(account, "DescribeNetworkInterfaces")
                .getList("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.networkInterfaceId").isEmpty());
    }

    private static String deviceVolume(String account, String instance, String device) {
        return ec2(account, "DescribeInstances", "InstanceId.1", instance).getString(
                INSTANCE + ".blockDeviceMapping.item.find { it.deviceName == '" + device + "' }.ebs.volumeId");
    }

    private static ValidatableResponse volume(String account, String volumeId) {
        return request(account, "DescribeVolumes", "VolumeId.1", volumeId).post("/").then().statusCode(200);
    }

    private static List<String> volumeIds(String account) {
        return ec2(account, "DescribeVolumes").getList("DescribeVolumesResponse.volumeSet.item.volumeId", String.class)
                .stream().sorted().toList();
    }

    private static String account() {
        return Long.toString(ACCOUNTS.incrementAndGet());
    }

    private static XmlPath ec2(String account, String action, String... params) {
        return request(account, action, params).post("/").then().statusCode(200).extract().xmlPath();
    }

    private static RequestSpecification request(String account, String action, String... params) {
        return QueryRequests.request(account, "ec2", action, params);
    }
}
