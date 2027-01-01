package io.floci.aws.services.redshift;

import io.floci.aws.core.common.XmlParser;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static io.floci.aws.services.redshift.RedshiftCalls.body;
import static io.floci.aws.services.redshift.RedshiftCalls.errorCode;
import static io.floci.aws.services.redshift.RedshiftCalls.params;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The endpoint access actions on the Query wire: the members a request carries and the XML an SDK reads back. */
class RedshiftEndpointAccessQueryTest {

    private static final List<String> ENDPOINT_MEMBERS = List.of("ClusterIdentifier", "ResourceOwner",
            "SubnetGroupName", "EndpointStatus", "EndpointName", "EndpointCreateTime", "Port", "Address",
            "VpcSecurityGroups", "VpcEndpoint");
    private static final List<String> AUTHORIZATION_MEMBERS = List.of("Grantor", "Grantee", "ClusterIdentifier",
            "AuthorizeTime", "ClusterStatus", "Status", "AllowedAllVPCs", "AllowedVPCs", "EndpointCount");
    private static final String GRANTEE_ID = "222222222222";

    private RedshiftEndpointAccessFixture fixture;
    private RedshiftQueryHandler handler;

    @BeforeEach
    void setUp() {
        fixture = new RedshiftEndpointAccessFixture();
        handler = new RedshiftQueryHandlerBuilder().service(fixture.redshift())
                .regionResolver(fixture.regionResolver()).endpointAccess(fixture.service()).build();
    }

    private static MultivaluedMap<String, String> createParams(String endpointName) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("EndpointName", endpointName);
        params.add("ClusterIdentifier", "analytics");
        params.add("SubnetGroupName", "private");
        return params;
    }

    private String create(String endpointName) {
        return body(handler.handle("CreateEndpointAccess", createParams(endpointName)));
    }

    @Test
    void createReturnsTheEndpointMembersDirectlyInTheResult() {
        MultivaluedMap<String, String> params = createParams("reporting-vpc");
        params.add("ResourceOwner", RedshiftEndpointAccessFixture.ACCOUNT_ID);
        params.add("VpcSecurityGroupIds.VpcSecurityGroupId.1", "sg-1");
        params.add("VpcSecurityGroupIds.VpcSecurityGroupId.2", "sg-2");

        String xml = body(handler.handle("CreateEndpointAccess", params));

        assertEquals("CreateEndpointAccessResponse", XmlParser.rootElementName(xml));
        assertEquals(ENDPOINT_MEMBERS, XmlParser.childElementNames(xml, "CreateEndpointAccessResult"));
        assertEquals("analytics", XmlParser.extractFirst(xml, "ClusterIdentifier", null));
        assertEquals(RedshiftEndpointAccessFixture.ACCOUNT_ID, XmlParser.extractFirst(xml, "ResourceOwner", null));
        assertEquals("private", XmlParser.extractFirst(xml, "SubnetGroupName", null));
        assertEquals("active", XmlParser.extractFirst(xml, "EndpointStatus", null));
        assertEquals("reporting-vpc", XmlParser.extractFirst(xml, "EndpointName", null));
        assertNotNull(Instant.parse(XmlParser.extractFirst(xml, "EndpointCreateTime", null)));
        assertEquals(String.valueOf(RedshiftEndpointAccessFixture.PORT), XmlParser.extractFirst(xml, "Port", null));
        assertEquals(RedshiftEndpointAccessFixture.ADDRESS, XmlParser.extractFirst(xml, "Address", null));
    }

    @Test
    void createListsEachSecurityGroupAsAnActiveMembership() {
        MultivaluedMap<String, String> params = createParams("reporting-vpc");
        params.add("VpcSecurityGroupIds.VpcSecurityGroupId.1", "sg-1");
        params.add("VpcSecurityGroupIds.VpcSecurityGroupId.2", "sg-2");

        String xml = body(handler.handle("CreateEndpointAccess", params));

        assertEquals(List.of("VpcSecurityGroup", "VpcSecurityGroup"),
                XmlParser.childElementNames(xml, "VpcSecurityGroups"));
        assertEquals(List.of("VpcSecurityGroupId", "Status"), XmlParser.childElementNames(xml, "VpcSecurityGroup"));
        assertEquals(List.of("sg-1", "sg-2"), XmlParser.extractAll(xml, "VpcSecurityGroupId"));
        assertEquals(List.of("active", "active"), XmlParser.extractAll(xml, "Status"));
    }

    @Test
    void createDescribesTheVpcEndpointWithItsVpcAndOneNetworkInterface() {
        String xml = create("reporting-vpc");

        assertEquals(List.of("VpcEndpointId", "VpcId", "NetworkInterfaces"),
                XmlParser.childElementNames(xml, "VpcEndpoint"));
        assertTrue(XmlParser.extractFirst(xml, "VpcEndpointId", "").startsWith("vpce-"), xml);
        assertEquals(RedshiftEndpointAccessFixture.VPC_ID, XmlParser.extractFirst(xml, "VpcId", null));
        assertEquals(List.of("NetworkInterface"), XmlParser.childElementNames(xml, "NetworkInterfaces"));
        assertEquals(List.of("NetworkInterfaceId", "SubnetId", "AvailabilityZone"),
                XmlParser.childElementNames(xml, "NetworkInterface"));
        assertEquals(RedshiftEndpointAccessFixture.SUBNETS.getFirst(), XmlParser.extractFirst(xml, "SubnetId", null));
        assertEquals(RedshiftEndpointAccessFixture.FIRST_SUBNET_ZONE,
                XmlParser.extractFirst(xml, "AvailabilityZone", null));
        assertTrue(XmlParser.childElementNames(xml, "VpcSecurityGroups").isEmpty(), xml);
    }

    @Test
    void createRefusesAMissingMemberAndAnotherAccountsCluster() {
        for (String required : List.of("EndpointName", "ClusterIdentifier", "SubnetGroupName")) {
            MultivaluedMap<String, String> params = createParams("reporting-vpc");
            params.remove(required);

            assertEquals("InvalidParameterValue", errorCode(handler, "CreateEndpointAccess", params), required);
        }
        assertEquals("InvalidParameterValue", errorCode(handler, "CreateEndpointAccess", createParams("9-lives")));
        MultivaluedMap<String, String> crossAccount = createParams("reporting-vpc");
        crossAccount.add("ResourceOwner", "999999999999");
        assertEquals("AccessToClusterDenied", errorCode(handler, "CreateEndpointAccess", crossAccount));
        create("reporting-vpc");
        assertEquals("EndpointAlreadyExists", errorCode(handler, "CreateEndpointAccess", createParams("reporting-vpc")));
    }

    @Test
    void describeListsTheEndpointsAsMembersAndFiltersThem() {
        create("b-endpoint");
        create("a-endpoint");

        String all = body(handler.handle("DescribeEndpointAccess", new MultivaluedHashMap<>()));
        assertEquals("DescribeEndpointAccessResponse", XmlParser.rootElementName(all));
        assertEquals(List.of("EndpointAccessList"), XmlParser.childElementNames(all, "DescribeEndpointAccessResult"));
        assertEquals(List.of("member", "member"), XmlParser.childElementNames(all, "EndpointAccessList"));
        assertEquals(ENDPOINT_MEMBERS, XmlParser.childElementNames(all, "member"));
        assertEquals(List.of("a-endpoint", "b-endpoint"), XmlParser.extractAll(all, "EndpointName"));

        assertEquals(List.of("b-endpoint"), XmlParser.extractAll(
                body(handler.handle("DescribeEndpointAccess", params("EndpointName", "b-endpoint"))),
                "EndpointName"));
        assertEquals(2, XmlParser.extractAll(
                body(handler.handle("DescribeEndpointAccess", params("ClusterIdentifier", "analytics"))),
                "EndpointName").size());
        assertEquals(2, XmlParser.extractAll(body(handler.handle("DescribeEndpointAccess",
                params("VpcId", RedshiftEndpointAccessFixture.VPC_ID))), "EndpointName").size());
        assertTrue(XmlParser.extractAll(
                body(handler.handle("DescribeEndpointAccess", params("VpcId", "vpc-other"))),
                "EndpointName").isEmpty());
        assertTrue(XmlParser.extractAll(
                body(handler.handle("DescribeEndpointAccess", params("ResourceOwner", "999999999999"))),
                "EndpointName").isEmpty());
        assertEquals("EndpointNotFound", errorCode(handler, "DescribeEndpointAccess", params("EndpointName", "absent")));
        assertEquals("InvalidParameterValue", errorCode(handler, "DescribeEndpointAccess", params("MaxRecords", "5")));
    }

    @Test
    void describeReturnsAMarkerOnlyWhileMorePagesRemain() {
        for (int index = 1; index <= 21; index++) {
            create("endpoint-" + index);
        }

        String first = body(handler.handle("DescribeEndpointAccess", params("MaxRecords", "20")));
        String marker = XmlParser.extractFirst(first, "Marker", null);
        MultivaluedMap<String, String> next = params("MaxRecords", "20");
        next.add("Marker", marker);
        String second = body(handler.handle("DescribeEndpointAccess", next));

        assertEquals(20, XmlParser.extractAll(first, "EndpointName").size());
        assertEquals(1, XmlParser.extractAll(second, "EndpointName").size());
        assertFalse(XmlParser.childElementNames(second, "DescribeEndpointAccessResult").contains("Marker"), second);
    }

    @Test
    void modifyReturnsTheEndpointWithItsNewSecurityGroups() {
        create("reporting-vpc");
        MultivaluedMap<String, String> modify = params("EndpointName", "reporting-vpc");
        modify.add("VpcSecurityGroupIds.VpcSecurityGroupId.1", "sg-9");

        String xml = body(handler.handle("ModifyEndpointAccess", modify));

        assertEquals("ModifyEndpointAccessResponse", XmlParser.rootElementName(xml));
        assertEquals(ENDPOINT_MEMBERS, XmlParser.childElementNames(xml, "ModifyEndpointAccessResult"));
        assertEquals(List.of("sg-9"), XmlParser.extractAll(xml, "VpcSecurityGroupId"));
        assertEquals("active", XmlParser.extractFirst(xml, "EndpointStatus", null));
        assertEquals("InvalidParameterValue", errorCode(handler, "ModifyEndpointAccess", new MultivaluedHashMap<>()));
        assertEquals("EndpointNotFound", errorCode(handler, "ModifyEndpointAccess", params("EndpointName", "absent")));
    }

    @Test
    void deleteReturnsTheEndpointAsDeletingAndRemovesIt() {
        create("reporting-vpc");

        String xml = body(handler.handle("DeleteEndpointAccess", params("EndpointName", "reporting-vpc")));

        assertEquals("DeleteEndpointAccessResponse", XmlParser.rootElementName(xml));
        assertEquals(ENDPOINT_MEMBERS, XmlParser.childElementNames(xml, "DeleteEndpointAccessResult"));
        assertEquals("deleting", XmlParser.extractFirst(xml, "EndpointStatus", null));
        assertEquals("EndpointNotFound", errorCode(handler, "DeleteEndpointAccess", params("EndpointName", "reporting-vpc")));
        assertEquals("EndpointNotFound", errorCode(handler, "DescribeEndpointAccess", params("EndpointName", "reporting-vpc")));
        assertEquals("InvalidParameterValue", errorCode(handler, "DeleteEndpointAccess", new MultivaluedHashMap<>()));
    }

    @Test
    void authorizeDescribeAndRevokeEndpointAuthorizationWireFormat() {
        MultivaluedMap<String, String> authParams = params("ClusterIdentifier", "analytics");
        authParams.add("Account", GRANTEE_ID);
        authParams.add("VpcIds.VpcIdentifier.1", RedshiftEndpointAccessFixture.VPC_ID);
        authParams.add("VpcIds.VpcIdentifier.2", "vpc-second");

        String authXml = body(handler.handle("AuthorizeEndpointAccess", authParams));
        assertEquals("AuthorizeEndpointAccessResponse", XmlParser.rootElementName(authXml));
        assertEquals(AUTHORIZATION_MEMBERS, XmlParser.childElementNames(authXml, "AuthorizeEndpointAccessResult"));
        assertEquals(RedshiftEndpointAccessFixture.ACCOUNT_ID, XmlParser.extractFirst(authXml, "Grantor", null));
        assertEquals(GRANTEE_ID, XmlParser.extractFirst(authXml, "Grantee", null));
        assertEquals("analytics", XmlParser.extractFirst(authXml, "ClusterIdentifier", null));
        assertNotNull(Instant.parse(XmlParser.extractFirst(authXml, "AuthorizeTime", null)));
        assertEquals("available", XmlParser.extractFirst(authXml, "ClusterStatus", null));
        assertEquals("Authorized", XmlParser.extractFirst(authXml, "Status", null));
        assertEquals("false", XmlParser.extractFirst(authXml, "AllowedAllVPCs", null));
        assertEquals(List.of("VpcIdentifier", "VpcIdentifier"), XmlParser.childElementNames(authXml, "AllowedVPCs"));
        assertEquals(List.of(RedshiftEndpointAccessFixture.VPC_ID, "vpc-second"),
                XmlParser.extractAll(authXml, "VpcIdentifier"));
        assertEquals("0", XmlParser.extractFirst(authXml, "EndpointCount", null));

        String listXml = body(handler.handle("DescribeEndpointAuthorization", params("ClusterIdentifier", "analytics")));
        assertEquals("DescribeEndpointAuthorizationResponse", XmlParser.rootElementName(listXml));
        assertEquals(List.of("EndpointAuthorizationList"),
                XmlParser.childElementNames(listXml, "DescribeEndpointAuthorizationResult"));
        assertEquals(List.of("member"), XmlParser.childElementNames(listXml, "EndpointAuthorizationList"));
        assertEquals(AUTHORIZATION_MEMBERS, XmlParser.childElementNames(listXml, "member"));
        assertFalse(XmlParser.childElementNames(listXml, "DescribeEndpointAuthorizationResult").contains("Marker"));

        MultivaluedMap<String, String> revokeParams = params("ClusterIdentifier", "analytics");
        revokeParams.add("Account", GRANTEE_ID);
        revokeParams.add("Force", "true");
        String revokeXml = body(handler.handle("RevokeEndpointAccess", revokeParams));
        assertEquals("RevokeEndpointAccessResponse", XmlParser.rootElementName(revokeXml));
        assertEquals(AUTHORIZATION_MEMBERS, XmlParser.childElementNames(revokeXml, "RevokeEndpointAccessResult"));
        assertEquals("Revoking", XmlParser.extractFirst(revokeXml, "Status", null));

        assertEquals("EndpointAuthorizationNotFound", errorCode(handler, "RevokeEndpointAccess", revokeParams));
        assertEquals("InvalidParameterValue", errorCode(handler, "AuthorizeEndpointAccess",
                params("ClusterIdentifier", "analytics")));
        assertEquals("InvalidParameterValue", errorCode(handler, "RevokeEndpointAccess",
                params("ClusterIdentifier", "analytics")));
    }

    @Test
    void blankVpcIdsAreRejectedOnAuthorizeAndRevoke() {
        MultivaluedMap<String, String> blankAuthorize = params("ClusterIdentifier", "analytics");
        blankAuthorize.add("Account", GRANTEE_ID);
        blankAuthorize.add("VpcIds.VpcIdentifier.1", "");
        assertEquals("InvalidParameterValue", errorCode(handler, "AuthorizeEndpointAccess", blankAuthorize));
        assertTrue(XmlParser.extractAll(body(handler.handle("DescribeEndpointAuthorization",
                params("ClusterIdentifier", "analytics"))), "Grantee").isEmpty());

        MultivaluedMap<String, String> validAuthorize = params("ClusterIdentifier", "analytics");
        validAuthorize.add("Account", GRANTEE_ID);
        validAuthorize.add("VpcIds.VpcIdentifier.1", RedshiftEndpointAccessFixture.VPC_ID);
        handler.handle("AuthorizeEndpointAccess", validAuthorize);

        MultivaluedMap<String, String> blankRevoke = params("ClusterIdentifier", "analytics");
        blankRevoke.add("Account", GRANTEE_ID);
        blankRevoke.add("VpcIds.VpcIdentifier.1", "   ");
        assertEquals("InvalidParameterValue", errorCode(handler, "RevokeEndpointAccess", blankRevoke));

        String remainingXml = body(handler.handle("DescribeEndpointAuthorization",
                params("ClusterIdentifier", "analytics")));
        assertEquals("Authorized", XmlParser.extractFirst(remainingXml, "Status", null));
        assertEquals(List.of(RedshiftEndpointAccessFixture.VPC_ID),
                XmlParser.extractAll(remainingXml, "VpcIdentifier"));
    }
}
