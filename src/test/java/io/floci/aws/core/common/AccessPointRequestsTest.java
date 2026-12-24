package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccessPointRequestsTest {

    private static final String POINT = "arn:aws:s3:us-east-1:111111111111:accesspoint/reports";
    private static final String BUCKET = "arn:aws:s3:::reports-bucket";

    @Test
    void anObjectReadThroughAnAccessPointIsCheckedOnTheObjectThroughItBeforeTheObject() {
        assertEquals(List.of(POINT + "/object/q1/sales.csv", BUCKET + "/q1/sales.csv"),
                AccessPointRequests.through("s3:GetObject", List.of(BUCKET + "/q1/sales.csv"), POINT));
    }

    /** An object key may hold a line break, as any character, and its object is checked through the access point. */
    @Test
    void anObjectWhoseKeyHoldsALineBreakIsCheckedThroughTheAccessPoint() {
        for (String key : new String[] {"line\nbreak.txt", "carriage\r\nreturn.txt", "\n"}) {
            assertEquals(List.of(POINT + "/object/" + key, BUCKET + "/" + key),
                    AccessPointRequests.through("s3:PutObject", List.of(BUCKET + "/" + key), POINT), key);
            assertEquals(POINT, AccessPointRequests.accessPointOf(POINT + "/object/" + key), key);
        }
    }

    @Test
    void aBucketReadThroughAnAccessPointIsCheckedOnTheAccessPointBeforeTheBucket() {
        assertEquals(List.of(POINT, BUCKET), AccessPointRequests.through("s3:ListObjectsV2", List.of(BUCKET), POINT));
    }

    /**
     * A read of a missing key checks s3:ListBucket on the bucket, which GetObject pairs with no access point type; the
     * operations authorized as s3:ListBucket (HeadBucket, ListObjects, ListObjectsV2) pair the bucket with the access
     * point, so the check is made on it first, as a listing through it is.
     */
    @Test
    void aCheckOfAnotherActionIsPairedAsTheOperationsOfThatActionPairItsResource() {
        assertEquals(List.of(BUCKET), AccessPointRequests.through("s3:GetObject", List.of(BUCKET), POINT));
        assertEquals(List.of(POINT, BUCKET),
                AccessPointRequests.through("s3:GetObject", "s3:ListBucket", List.of(BUCKET), POINT));
        // The operation's own pairing holds for its own resource whatever the action checked on it.
        assertEquals(List.of(POINT + "/object/a.txt", BUCKET + "/a.txt"), AccessPointRequests.through(
                "s3:GetObject", "s3:GetObjectVersion", List.of(BUCKET + "/a.txt"), POINT));
        // s3:ListBucketMultipartUploads is the action of no operation served through an access point.
        assertEquals(List.of(BUCKET), AccessPointRequests.through("s3:GetObject", "s3:ListBucketMultipartUploads",
                List.of(BUCKET), POINT));
        assertEquals(List.of(BUCKET), AccessPointRequests.through("s3:GetObject", "s3:ListBucket", List.of(BUCKET),
                null));
    }

    @Test
    void aRequestThroughNoAccessPointOrOfAnOperationPairingNoTypeIsCheckedOnItsOwnResourcesAlone() {
        List<String> bucket = List.of(BUCKET);
        assertEquals(bucket, AccessPointRequests.through("s3:ListObjectsV2", bucket, null));
        // s3:ListBucketMultipartUploads acts on no access point type.
        assertEquals(bucket, AccessPointRequests.through("s3:ListMultipartUploads", bucket, POINT));
        assertEquals(bucket, AccessPointRequests.through("s3:ListObjectsV2", bucket, BUCKET));
    }

    @Test
    void onlyTheOperationsTheTableGivesMayBeMadeThroughAnAccessPoint() {
        assertTrue(AccessPointRequests.servedThrough("s3:GetObject"));
        assertTrue(AccessPointRequests.servedThrough("s3:ListObjectsV2"));
        assertFalse(AccessPointRequests.servedThrough("s3:PutBucketPolicy"));
        assertFalse(AccessPointRequests.servedThrough("s3:DeleteBucket"));
        assertFalse(AccessPointRequests.servedThrough(null));
    }

    @Test
    void anAccessPointOrAnObjectThroughOneNamesThatAccessPoint() {
        assertEquals(POINT, AccessPointRequests.accessPointOf(POINT));
        assertEquals(POINT, AccessPointRequests.accessPointOf(POINT + "/object/a/b.txt"));
        assertNull(AccessPointRequests.accessPointOf(BUCKET + "/a"));
        assertNull(AccessPointRequests.accessPointOf("reports-bucket"));
    }

    @Test
    void theKeysOfAnAccessPointAreItsArnItsOwnersAccountAndItsRecordedNetworkOrigin() {
        Map<String, List<String>> keys = AccessPointRequests.keys("s3:GetObject", POINT,
                (arn, members) -> Map.of("NetworkOrigin", List.of("VPC")), member -> false);
        assertEquals(Map.of("s3:DataAccessPointArn", List.of(POINT),
                "s3:DataAccessPointAccount", List.of("111111111111"),
                "s3:AccessPointNetworkOrigin", List.of("VPC")), keys);
        assertEquals(Map.of(), AccessPointRequests.keys("s3:GetObject", "reports", (arn, members) -> Map.of(),
                member -> false));
    }

    @Test
    void anAccessPointBeingCreatedHoldsTheNetworkOriginItsRequestSpecifies() {
        assertEquals(List.of("VPC"), AccessPointRequests.keys("s3:CreateAccessPoint", POINT,
                (arn, members) -> Map.of(), "VpcConfiguration"::equals).get("s3:AccessPointNetworkOrigin"));
        assertEquals(List.of("Internet"), AccessPointRequests.keys("s3:CreateAccessPoint", POINT,
                (arn, members) -> Map.of(), member -> false).get("s3:AccessPointNetworkOrigin"));
    }

    @Test
    void aVpcConfinedAccessPointAllowsOnlyConnectionsFromItsVpc() {
        BiFunction<String, Collection<String>, Map<String, List<String>>> confined = (arn, members) ->
                members.contains("VpcConfiguration.VpcId")
                        ? Map.of("VpcConfiguration.VpcId", List.of("vpc-0a1b2c")) : Map.of();
        assertTrue(AccessPointRequests.allows(POINT, "vpc-0a1b2c", confined));
        assertFalse(AccessPointRequests.allows(POINT, "vpc-9z8y7x", confined));
        assertFalse(AccessPointRequests.allows(POINT, null, confined));
        assertTrue(AccessPointRequests.allows(POINT, null, (arn, members) -> Map.of()));
    }
}
