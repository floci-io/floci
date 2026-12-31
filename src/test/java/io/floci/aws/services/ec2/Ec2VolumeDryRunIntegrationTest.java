package io.floci.aws.services.ec2;

import io.floci.aws.testing.ClassFixturePort;
import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * DryRun on the volume and tag calls the EBS CSI driver makes is answered as AWS answers it (measured in
 * us-east-1): with DryRunOperation and HTTP 412 once the request is well formed and names resources that exist,
 * without the checks of their state the real call makes (a volume in use or attached), and it changes nothing:
 * no volume is created or deleted, no attachment made or ended, no tag written or removed, and no backing device
 * touched. The driver's controller sends a dry run CreateVolume each time it starts.
 *
 * <p>No case changes the fixture, so every case shares one, built once for the class. It is built before
 * the first case installs its mock block device manager, so each case's mock sees only that case's calls.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Ec2VolumeDryRunIntegrationTest {

    /** The class works in an account of its own, so DescribeVolumes lists only the fixture's volumes. */
    private static final String ACCOUNT = "726100000001";
    private static final String MISSING_VOLUME = "vol-0123456789abcdef0";
    private static final String VOLUME = "DescribeVolumesResponse.volumeSet.item";
    private static final String INSTANCE = "DescribeInstancesResponse.reservationSet.item.instancesSet.item";

    @InjectMock
    Ec2VolumeBlockDeviceManager blockDevices;

    private static String instanceId;
    private static String zone;
    /** Attached to the instance at /dev/xvdf. */
    private static String attachedVolumeId;
    /** Not attached, tagged team=storage. */
    private static String availableVolumeId;

    /** RestAssured's port before {@link ClassFixturePort#pin}, put back once the class is done. */
    private static int previousPort;

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeAll
    void launchAnInstanceWithAnAttachedAndAnAvailableVolume() {
        previousPort = ClassFixturePort.pin(baseUri);
        XmlPath launched = ec2(ACCOUNT, "RunInstances", "ImageId", "ami-1234567890abcdef0", "InstanceType", "t3.micro",
                "MinCount", "1", "MaxCount", "1");
        instanceId = launched.getString("RunInstancesResponse.instancesSet.item.instanceId");
        zone = launched.getString("RunInstancesResponse.instancesSet.item.placement.availabilityZone");
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertEquals("running", ec2(ACCOUNT, "DescribeInstances", "InstanceId.1", instanceId)
                        .getString(INSTANCE + ".instanceState.name")));

        attachedVolumeId = createVolume();
        ec2(ACCOUNT, "AttachVolume", "VolumeId", attachedVolumeId, "InstanceId", instanceId, "Device", "/dev/xvdf");
        availableVolumeId = createVolume();
        ec2(ACCOUNT, "CreateTags", "ResourceId.1", availableVolumeId, "Tag.1.Key", "team", "Tag.1.Value", "storage");
    }

    @AfterAll
    void deleteTheVolumesAndTerminateTheInstance() {
        try {
            ec2(ACCOUNT, "DetachVolume", "VolumeId", attachedVolumeId, "InstanceId", instanceId);
            ec2(ACCOUNT, "DeleteVolume", "VolumeId", attachedVolumeId);
            ec2(ACCOUNT, "DeleteVolume", "VolumeId", availableVolumeId);
            ec2(ACCOUNT, "TerminateInstances", "InstanceId.1", instanceId);
        } finally {
            ClassFixturePort.restore(previousPort);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateVolume", "DeleteVolume", "AttachVolume", "DetachVolume", "CreateTags", "DeleteTags"})
    void aDryRunIsAnsweredWithDryRunOperationAndChangesNothing(String action) {
        List<String> before = volumes();

        dryRunnable(action).formParam("DryRun", "true").post("/").then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"))
                .body("Response.Errors.Error.Message",
                        equalTo("Request would have succeeded, but DryRun flag is set."));

        assertEquals(before, volumes());
        verifyNoBlockDeviceChange();
    }

    /**
     * A dry run the real call would refuse keeps the real call's error, and changes nothing either: a malformed
     * request, or a volume or zone that doesn't exist, as AWS refuses them on a dry run (measured).
     */
    @ParameterizedTest
    @CsvSource({
            "delete-missing-volume, InvalidVolume.NotFound",
            "delete-malformed-volume, InvalidParameterValue",
            "create-volume-in-a-missing-zone, InvalidZone.NotFound",
            "create-volume-in-a-bare-hyphen-zone, InvalidZone.NotFound",
            "create-volume-in-a-non-ascii-zone, InvalidZone.NotFound",
            "detach-available-volume, InvalidVolume.NotAttached",
            "create-volume-with-reserved-tag, InvalidParameterValue",
            "tag-missing-volume, InvalidVolume.NotFound",
            "untag-reserved-key, InvalidParameterValue"
    })
    void aDryRunTheRealCallWouldRefuseKeepsItsError(String request, String errorCode) {
        List<String> before = volumes();

        refused(request).formParam("DryRun", "true").post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(errorCode));
        refused(request).post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(errorCode));

        assertEquals(before, volumes());
        verifyNoBlockDeviceChange();
    }

    /**
     * A zone name of the Region's shape is not refused as a missing zone, whether or not Floci models it: AWS has
     * zones past the three Floci models ({@code us-east-1f}), Local Zones ({@code us-east-1-bos-1a}) and Wavelength
     * Zones in both forms AWS names them ({@code us-east-1-wl1-bos-wlz-1}, {@code eu-west-3-cmn-wlz-1a}).
     */
    @ParameterizedTest
    @ValueSource(strings = {"f", "-bos-1a", "-wl1-bos-wlz-1", "-cmn-wlz-1a"})
    void aDryRunCreateVolumeInAZoneNameOfTheRegionsShapeIsAnsweredWithDryRunOperation(String suffix) {
        List<String> before = volumes();
        String region = zone.substring(0, zone.length() - 1);

        request("CreateVolume", "AvailabilityZone", region + suffix, "Size", "1").formParam("DryRun", "true")
                .post("/").then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));

        assertEquals(before, volumes());
        verifyNoBlockDeviceChange();
    }

    /**
     * A dry run the real call would refuse for the state of a volume it names is answered with DryRunOperation
     * all the same, as AWS answers it (measured): deleting an attached volume, attaching one in use. Nothing
     * changes.
     */
    @ParameterizedTest
    @CsvSource({
            "delete-attached-volume, VolumeInUse",
            "attach-volume-in-use, VolumeInUse"
    })
    void aDryRunTheRealCallWouldRefuseForAVolumesStateIsAnsweredWithDryRunOperation(String request,
                                                                                   String realCallsError) {
        List<String> before = volumes();

        refused(request).formParam("DryRun", "true").post("/").then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
        refused(request).post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(realCallsError));

        assertEquals(before, volumes());
        verifyNoBlockDeviceChange();
    }

    /** No volume's backing device was created, deleted, attached or detached. */
    private void verifyNoBlockDeviceChange() {
        verify(blockDevices, never()).createVolume(anyString(), anyInt());
        verify(blockDevices, never()).deleteVolume(anyString());
        verify(blockDevices, never()).attachVolume(any(), any(), anyString());
        verify(blockDevices, never()).detachVolume(any(), any(), anyString());
    }

    /** A DryRun value that is not a boolean is refused as one, and the request changes nothing. */
    @ParameterizedTest
    @CsvSource({
            "CreateVolume, maybe", "CreateVolume, ''",
            "DeleteVolume, maybe", "DeleteVolume, ''",
            "AttachVolume, maybe", "AttachVolume, ''",
            "DetachVolume, maybe", "DetachVolume, ''",
            "CreateTags, maybe", "CreateTags, ''",
            "DeleteTags, maybe", "DeleteTags, ''"
    })
    void aDryRunValueThatIsNotABooleanIsRefused(String action, String value) {
        List<String> before = volumes();

        dryRunnable(action).formParam("DryRun", value).post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                .body("Response.Errors.Error.Message", equalTo("DryRun is not a valid boolean."));

        assertEquals(before, volumes());
    }

    /** A request for {@code action} that would succeed against the fixture. */
    private RequestSpecification dryRunnable(String action) {
        return switch (action) {
            // Tagged as the EBS CSI driver tags its 4 GiB IOPS limit probe, with the most IOPS a 4 GiB io2 volume
            // takes: the probe's own IOPS are refused, as AWS refuses them (Ec2CreateVolumeIopsThroughputTest).
            case "CreateVolume" -> request(action, "AvailabilityZone", zone, "VolumeType", "io2", "Size", "4",
                    "Iops", "4000", "TagSpecification.1.ResourceType", "volume",
                    "TagSpecification.1.Tag.1.Key", "CSIVolumeName",
                    "TagSpecification.1.Tag.1.Value", "IopsLimitDryRun");
            case "DeleteVolume" -> request(action, "VolumeId", availableVolumeId);
            case "AttachVolume" -> request(action, "VolumeId", availableVolumeId, "InstanceId", instanceId,
                    "Device", "/dev/xvdg");
            case "DetachVolume" -> request(action, "VolumeId", attachedVolumeId, "InstanceId", instanceId);
            case "CreateTags" -> request(action, "ResourceId.1", availableVolumeId,
                    "Tag.1.Key", "team", "Tag.1.Value", "compute", "Tag.2.Key", "owner", "Tag.2.Value", "csi");
            case "DeleteTags" -> request(action, "ResourceId.1", availableVolumeId, "Tag.1.Key", "team");
            default -> throw new IllegalArgumentException(action);
        };
    }

    /** The request named by {@code request}, which the real call refuses. */
    private RequestSpecification refused(String request) {
        return switch (request) {
            case "delete-attached-volume" -> request("DeleteVolume", "VolumeId", attachedVolumeId);
            case "delete-missing-volume" -> request("DeleteVolume", "VolumeId", MISSING_VOLUME);
            case "delete-malformed-volume" -> request("DeleteVolume", "VolumeId", "vol-xyz");
            case "create-volume-in-a-missing-zone" -> request("CreateVolume",
                    "AvailabilityZone", zone.substring(0, zone.length() - 1) + "zz", "Size", "1");
            case "create-volume-in-a-bare-hyphen-zone" -> request("CreateVolume",
                    "AvailabilityZone", zone.substring(0, zone.length() - 1) + "-", "Size", "1");
            case "create-volume-in-a-non-ascii-zone" -> request("CreateVolume",
                    "AvailabilityZone", zone.substring(0, zone.length() - 1) + "\u00e9", "Size", "1");
            case "attach-volume-in-use" -> request("AttachVolume", "VolumeId", attachedVolumeId,
                    "InstanceId", instanceId, "Device", "/dev/xvdh");
            case "detach-available-volume" -> request("DetachVolume", "VolumeId", availableVolumeId);
            case "create-volume-with-reserved-tag" -> request("CreateVolume", "AvailabilityZone", zone, "Size", "4",
                    "TagSpecification.1.ResourceType", "volume",
                    "TagSpecification.1.Tag.1.Key", "aws:reserved", "TagSpecification.1.Tag.1.Value", "x");
            case "tag-missing-volume" -> request("CreateTags", "ResourceId.1", MISSING_VOLUME,
                    "Tag.1.Key", "team", "Tag.1.Value", "compute");
            case "untag-reserved-key" -> request("DeleteTags", "ResourceId.1", availableVolumeId,
                    "Tag.1.Key", "aws:reserved");
            default -> throw new IllegalArgumentException(request);
        };
    }

    /** Every volume of the account with its state, attachments and tags, ordered by volume id. */
    private List<String> volumes() {
        XmlPath described = ec2(ACCOUNT, "DescribeVolumes");
        List<String> volumes = new ArrayList<>();
        for (String volumeId : described.getList(VOLUME + ".volumeId", String.class)) {
            String volume = VOLUME + ".find { it.volumeId == '" + volumeId + "' }";
            volumes.add(volumeId + " " + described.getString(volume + ".status")
                    + " attachments " + described.getList(volume + ".attachmentSet.item.collect { "
                            + "it.instanceId.text() + ' ' + it.device.text() + ' ' + it.status.text() }", String.class)
                    + " tags " + described.getList(volume + ".tagSet.item.collect { "
                            + "it.key.text() + '=' + it.value.text() }", String.class));
        }
        volumes.sort(null);
        return volumes;
    }

    private static String createVolume() {
        return ec2(ACCOUNT, "CreateVolume", "AvailabilityZone", zone, "Size", "1")
                .getString("CreateVolumeResponse.volumeId");
    }

    private static RequestSpecification request(String action, String... params) {
        return QueryRequests.request(ACCOUNT, "ec2", action, params);
    }
}
