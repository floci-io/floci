package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.CustomerGateway;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Ec2CustomerGatewayServiceTest {

    private static final String REGION = "us-east-1";

    private Ec2Service ec2;
    private Ec2CustomerGatewayService service;

    @BeforeEach
    void setUp() {
        ec2 = Ec2ServiceFixtures.mockModeService();
        service = new Ec2CustomerGatewayService(new InMemoryStorage<>(), ec2);
    }

    @Test
    void createRecordsTheGatewayAsGiven() {
        CustomerGateway created = service.create(REGION,
                request("198.51.100.7", 65010, null, "edge-1"), List.of());

        assertTrue(created.customerGatewayId().matches("cgw-[0-9a-f]{17}"), created.customerGatewayId());
        assertEquals("ipsec.1", created.type());
        assertEquals("198.51.100.7", created.ipAddress());
        assertEquals(65010, created.bgpAsn());
        assertNull(created.bgpAsnExtended());
        assertEquals("edge-1", created.deviceName());
        assertEquals(List.of(created), service.describe(REGION, List.of(created.customerGatewayId())));
    }

    @Test
    void anAsnDefaultsTo65000WhenNeitherIsGiven() {
        CustomerGateway created = service.create(REGION, request("198.51.100.7", null, null, null), List.of());

        assertEquals(Ec2CustomerGatewayService.DEFAULT_BGP_ASN, created.bgpAsn());
        assertNull(created.bgpAsnExtended());
    }

    @Test
    void anExtendedAsnLeavesBgpAsnUnset() {
        CustomerGateway created = service.create(REGION,
                request("198.51.100.7", null, 4_200_000_000L, null), List.of());

        assertNull(created.bgpAsn());
        assertEquals(4_200_000_000L, created.bgpAsnExtended());
    }

    @Test
    void anIdenticalRequestReturnsTheExistingGateway() {
        CustomerGateway first = service.create(REGION, request("198.51.100.7", 65010, null, null), List.of());

        assertEquals(first, service.create(REGION, request("198.51.100.7", 65010, null, null), List.of()));
        assertEquals(List.of(first), service.describe(REGION, List.of()));
    }

    @Test
    void anOmittedAsnMatchesAGatewayCreatedWithTheDefault() {
        CustomerGateway first = service.create(REGION, request("198.51.100.7", 65000, null, null), List.of());

        assertEquals(first, service.create(REGION, request("198.51.100.7", null, null, null), List.of()));
    }

    @Test
    void aDifferentDeviceNameCreatesASecondGateway() {
        CustomerGateway first = service.create(REGION, request("198.51.100.7", 65010, null, "edge-1"), List.of());
        CustomerGateway second = service.create(REGION, request("198.51.100.7", 65010, null, "edge-2"), List.of());

        assertNotEquals(first.customerGatewayId(), second.customerGatewayId());
        assertEquals(2, service.describe(REGION, List.of()).size());
    }

    @Test
    void gatewaysAreScopedToTheirRegion() {
        service.create(REGION, request("198.51.100.7", 65010, null, null), List.of());

        assertEquals(List.of(), service.describe("eu-west-1", List.of()));
    }

    @Test
    void createRefusesAMissingOrUnknownType() {
        assertError("MissingParameter", () -> service.create(REGION,
                new Ec2CustomerGatewayService.CreateRequest(null, "198.51.100.7", 65010, null, null, null), List.of()));
        assertError("InvalidParameterValue", () -> service.create(REGION,
                new Ec2CustomerGatewayService.CreateRequest("ipsec.2", "198.51.100.7", 65010, null, null, null),
                List.of()));
    }

    @Test
    void createRefusesBothAsnsTogether() {
        assertError("InvalidParameterCombination", () -> service.create(REGION,
                request("198.51.100.7", 65010, 4_200_000_000L, null), List.of()));
    }

    @Test
    void createRefusesAsnsOutsideTheirRanges() {
        AwsException zero = assertThrows(AwsException.class, () -> service.create(REGION,
                request("198.51.100.7", 0, null, null), List.of()));
        assertEquals("InvalidParameterValue", zero.getErrorCode());
        assertEquals("Value (0) for parameter bgpAsn is invalid. Invalid Format.", zero.getMessage());
        assertError("InvalidParameterValue", () -> service.create(REGION,
                request("198.51.100.7", null, 65010L, null), List.of()));
        assertError("InvalidParameterValue", () -> service.create(REGION,
                request("198.51.100.7", null, 4_294_967_296L, null), List.of()));
    }

    @Test
    void createRefusesAMissingOrMalformedAddress() {
        assertError("MissingParameter", () -> service.create(REGION, request(null, 65010, null, null), List.of()));
        assertError("InvalidParameterValue", () -> service.create(REGION,
                request("vpn.example.com", 65010, null, null), List.of()));
    }

    @Test
    void anIpv6AddressIsAccepted() {
        assertEquals("2001:db8::7", service.create(REGION, request("2001:db8::7", 65010, null, null), List.of())
                .ipAddress());
    }

    @Test
    void aCertificateStandsInForTheAddress() {
        String certificate = "arn:aws:acm:us-east-1:000000000000:certificate/abc";
        CustomerGateway created = service.create(REGION,
                new Ec2CustomerGatewayService.CreateRequest("ipsec.1", null, 65010, null, certificate, null),
                List.of());

        assertNull(created.ipAddress());
        assertEquals(certificate, created.certificateArn());
    }

    @Test
    void aBlankCertificateDoesNotStandInForTheAddress() {
        for (String blank : List.of("", "   ")) {
            assertError("MissingParameter", () -> service.create(REGION,
                    new Ec2CustomerGatewayService.CreateRequest("ipsec.1", null, 65010, null, blank, null),
                    List.of()));
        }
        assertEquals(List.of(), service.describe(REGION, List.of()));
    }

    @Test
    void aBlankCertificateBesideAnAddressIsNotStored() {
        CustomerGateway created = service.create(REGION,
                new Ec2CustomerGatewayService.CreateRequest("ipsec.1", "198.51.100.7", 65010, null, " ", null),
                List.of());

        assertNull(created.certificateArn());
    }

    @Test
    void aRefusedTagLeavesNoGatewayBehind() {
        assertThrows(AwsException.class, () -> service.create(REGION, request("198.51.100.7", 65010, null, null),
                List.of(new Tag("aws:reserved", "x"))));

        assertEquals(List.of(), service.describe(REGION, List.of()));
    }

    @Test
    void theGatewayIsTheResourceItsPrefixNames() {
        String id = service.create(REGION, request("198.51.100.7", 65010, null, null), List.of())
                .customerGatewayId();

        assertTrue(id.startsWith(service.resourceIdPrefix() + "-"), id);
        service.requireResource(REGION, id);
        assertError("InvalidCustomerGatewayID.NotFound", () -> service.requireResource("eu-west-1", id));
    }

    @Test
    void createRefusesADeviceNameOver255Characters() {
        assertError("InvalidParameterValue", () -> service.create(REGION,
                request("198.51.100.7", 65010, null, "d".repeat(256)), List.of()));
    }

    @Test
    void tagsAreAppliedOnCreateAndRemovedOnDelete() {
        CustomerGateway created = service.create(REGION, request("198.51.100.7", 65010, null, null),
                List.of(new Tag("Name", "branch-office")));
        assertEquals(List.of("Name=branch-office"), tags(created.customerGatewayId()));

        service.delete(REGION, created.customerGatewayId());

        assertEquals(List.of(), tags(created.customerGatewayId()));
    }

    @Test
    void aDeletedGatewayIsKeptInTheDeletedState() {
        CustomerGateway created = service.create(REGION, request("198.51.100.7", 65010, null, "edge-1"),
                List.of(new Tag("Name", "branch-office")));
        String id = created.customerGatewayId();
        assertEquals(CustomerGateway.AVAILABLE, created.state());

        service.delete(REGION, id);

        CustomerGateway deleted = created.asDeleted();
        assertEquals(CustomerGateway.DELETED, deleted.state());
        assertEquals(List.of(deleted), service.describe(REGION, List.of(id)));
        assertEquals(List.of(deleted), service.describe(REGION, List.of()));
        assertEquals(List.of(), tags(id));

        service.delete(REGION, id);
        assertEquals(List.of(deleted), service.describe(REGION, List.of(id)));
    }

    @Test
    void aDeletedGatewayCannotBeTaggedOrReused() {
        CustomerGateway created = service.create(REGION, request("198.51.100.7", 65010, null, null), List.of());
        service.delete(REGION, created.customerGatewayId());

        assertError("InvalidCustomerGatewayID.NotFound",
                () -> service.requireResource(REGION, created.customerGatewayId()));
        CustomerGateway again = service.create(REGION, request("198.51.100.7", 65010, null, null), List.of());
        assertNotEquals(created.customerGatewayId(), again.customerGatewayId());
        assertEquals(CustomerGateway.AVAILABLE, again.state());
    }

    private static Ec2CustomerGatewayService.CreateRequest request(String ipAddress, Integer bgpAsn,
                                                                   Long bgpAsnExtended, String deviceName) {
        return new Ec2CustomerGatewayService.CreateRequest("ipsec.1", ipAddress, bgpAsn, bgpAsnExtended, null,
                deviceName);
    }

    private List<String> tags(String resourceId) {
        return ec2.resourceTags(REGION, resourceId).stream()
                .map(tag -> tag.getKey() + "=" + tag.getValue())
                .toList();
    }

    private static void assertError(String code, Runnable call) {
        AwsException error = assertThrows(AwsException.class, call::run);
        assertEquals(code, error.getErrorCode());
    }
}
