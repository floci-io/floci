package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IamViaServiceContextTest {

    @Test
    void directCallerHasFalseWithoutMutatingInput() {
        Map<String, List<String>> input = Map.of("aws:SourceIp", List.of("127.0.0.1"));
        Map<String, List<String>> result = IamConditionContextResolver.withGlobalContext(
                input, "arn:aws:iam::000000000000:user/example", "us-east-1", "000000000000", "000000000000");
        assertEquals(List.of("false"), result.get("aws:ViaAWSService"));
        assertEquals(input.get("aws:SourceIp"), result.get("aws:SourceIp"));
        assertFalse(input.containsKey("aws:ViaAWSService"));
    }

    @Test
    void explicitForwardedContextIsPreserved() {
        Map<String, List<String>> result = IamConditionContextResolver.withGlobalContext(
                Map.of("aws:ViaAWSService", List.of("true")),
                "arn:aws:s3:::example", "us-east-1", "000000000000", "000000000000");
        assertEquals(List.of("true"), result.get("aws:ViaAWSService"));
    }

    @Test
    void theConnectionKeysAreTheRequestersButThoseTheGuideRedactsOnACallThroughAService() {
        Map<String, String> headerKeys = Map.of("aws:referer", "https://www.example.com/page.html");
        Map<String, List<String>> direct = new HashMap<>(Map.of("aws:ViaAWSService", List.of("false")));
        IamConditionContextResolver.putConnectionKeys(direct, new RequestConnection("192.0.2.10", true, headerKeys));
        assertEquals(List.of("192.0.2.10"), direct.get("aws:SourceIp"));
        assertEquals(List.of("true"), direct.get("aws:SecureTransport"));
        assertEquals(List.of("https://www.example.com/page.html"), direct.get("aws:referer"));

        Map<String, List<String>> plain = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(plain, new RequestConnection(null, false, Map.of()));
        assertEquals(Map.of("aws:SecureTransport", List.of("false")), plain);

        // The guide redacts aws:SourceIp, a network key, from a call a service makes, and no other key here.
        assertTrue(IamGlobalConditionKeys.redactedOnServiceCalls("aws:SourceIp"));
        Map<String, List<String>> forwarded = new HashMap<>(Map.of("aws:ViaAWSService", List.of("true")));
        IamConditionContextResolver.putConnectionKeys(forwarded, new RequestConnection("192.0.2.10", true, headerKeys));
        assertFalse(forwarded.containsKey("aws:SourceIp"));
        assertEquals(List.of("true"), forwarded.get("aws:SecureTransport"));
        assertEquals(List.of("https://www.example.com/page.html"), forwarded.get("aws:referer"));

        Map<String, List<String>> offRequest = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(offRequest, null);
        assertTrue(offRequest.isEmpty());

        Map<String, List<String>> given = new HashMap<>(Map.of("aws:SourceIp", List.of("198.51.100.7")));
        IamConditionContextResolver.putConnectionKeys(given, new RequestConnection("192.0.2.10", false, Map.of()));
        assertEquals(List.of("198.51.100.7"), given.get("aws:SourceIp"));
    }

    /**
     * The forward access sessions page: "A FAS request can occur after an initial request reaches a public AWS service
     * endpoint. In this case, subsequent FAS requests use the same aws:SourceIP condition key value", and "When a FAS
     * request is made after an initial request is made through a VPC endpoint, the condition key values for
     * aws:SourceVpce, aws:SourceVpc, and aws:VpcSourceIp from the initial request are not used in FAS requests". A
     * forwarded call carries the address of a request that reached a public endpoint, none of one made through a VPC
     * endpoint, and not the address of the connection it is decided on.
     */
    @Test
    void aForwardedCallCarriesTheAddressOfARequestToAPublicEndpointAndNoneOfTheConnectionItIsDecidedOn() {
        assertEquals(IamGlobalConditionKeys.ForwardedConnection.SAME,
                IamGlobalConditionKeys.forwardedCallConnections().get("aws:SourceIp"));
        for (String key : List.of("aws:SourceVpce", "aws:SourceVpc", "aws:VpcSourceIp")) {
            assertEquals(IamGlobalConditionKeys.ForwardedConnection.NOT_USED,
                    IamGlobalConditionKeys.forwardedCallConnections().get(key), key);
        }
        RequestEndpoint endpoint = new RequestEndpoint("vpce-0123456789abcdef0", "vpc-0a1b2c3d",
                "arn:aws:ec2:us-east-1:111111111111:vpc/vpc-0a1b2c3d", "10.0.1.15", "111111111111", null, null, null);
        Map<String, List<String>> publicRequest = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(publicRequest, new RequestConnection("192.0.2.10", true,
                Map.of()), "s3:GetObject");
        Map<String, List<String>> endpointRequest = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(endpointRequest, new RequestConnection("192.0.2.10", true,
                Map.of()).through(endpoint), "s3:GetObject");

        assertEquals(Map.of("aws:SourceIp", List.of("192.0.2.10")),
                IamConditionContextResolver.forwardedConnectionKeys(publicRequest));
        assertEquals(Map.of(), IamConditionContextResolver.forwardedConnectionKeys(endpointRequest));
        Map<String, List<String>> forwarded = new HashMap<>(Map.of("aws:ViaAWSService", List.of("true")));
        IamConditionContextResolver.putConnectionKeys(forwarded, new RequestConnection("198.51.100.7", true,
                Map.of()), "kms:Decrypt");
        assertFalse(forwarded.containsKey("aws:SourceIp"), forwarded.toString());
        forwarded.putAll(IamConditionContextResolver.forwardedConnectionKeys(publicRequest));
        IamConditionContextResolver.putConnectionKeys(forwarded, new RequestConnection("198.51.100.7", true,
                Map.of()), "kms:Decrypt");
        assertEquals(List.of("192.0.2.10"), forwarded.get("aws:SourceIp"));
    }

    @Test
    void aRequestThroughAVpcEndpointCarriesItsKeysForTheServicesSupportingThemAndNoSourceIp() {
        RequestEndpoint endpoint = new RequestEndpoint("vpce-0123456789abcdef0", "vpc-0a1b2c3d",
                "arn:aws:ec2:us-east-1:111111111111:vpc/vpc-0a1b2c3d", "10.0.1.15", "111111111111", "o-a1b2c3d4e5",
                "o-a1b2c3d4e5/r-ab12/", null);
        RequestConnection connection = new RequestConnection("192.0.2.10", true, Map.of()).through(endpoint);

        Map<String, List<String>> context = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(context, connection, "s3:GetObject");
        assertFalse(context.containsKey("aws:SourceIp"));
        assertEquals(List.of("true"), context.get("aws:SecureTransport"));
        assertEquals(List.of("vpce-0123456789abcdef0"), context.get("aws:SourceVpce"));
        assertEquals(List.of("vpc-0a1b2c3d"), context.get("aws:SourceVpc"));
        assertEquals(List.of("arn:aws:ec2:us-east-1:111111111111:vpc/vpc-0a1b2c3d"),
                context.get("aws:SourceVpcArn"));
        assertEquals(List.of("10.0.1.15"), context.get("aws:VpcSourceIp"));
        assertEquals(List.of("111111111111"), context.get("aws:VpceAccount"));
        assertEquals(List.of("o-a1b2c3d4e5"), context.get("aws:VpceOrgID"));
        assertEquals(List.of("o-a1b2c3d4e5/r-ab12/"), context.get("aws:VpceOrgPaths"));

        // The guide lists the services supporting aws:SourceVpcArn, and excepts iam:PassRole from IAM's.
        Map<String, List<String>> passRole = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(passRole, connection, "iam:PassRole");
        assertFalse(passRole.containsKey("aws:SourceVpcArn"));
        assertEquals(List.of("vpce-0123456789abcdef0"), passRole.get("aws:SourceVpce"));

        Map<String, List<String>> direct = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(direct, new RequestConnection("192.0.2.10", true, Map.of()),
                "s3:GetObject");
        assertEquals(List.of("192.0.2.10"), direct.get("aws:SourceIp"));
        assertFalse(direct.containsKey("aws:SourceVpce"));
    }

    @Test
    void anEndpointCreatedWithNoPolicyHasTheDefaultOne() {
        RequestEndpoint endpoint = new RequestEndpoint("vpce-1", "vpc-1", null, null, "111111111111", null, null, " ");
        assertEquals(IamGlobalConditionKeys.defaultEndpointPolicy(), endpoint.policy());
        assertEquals("{}", new RequestEndpoint("vpce-1", "vpc-1", null, null, "111111111111", null, null, "{}")
                .policy());
    }

    @Test
    void aCallCarriesTheValuesTheGuideGivesADirectOrAForwardedOne() {
        assertEquals("false", IamGlobalConditionKeys.directCallValues().get("aws:ViaAWSService"));
        assertEquals("true", IamGlobalConditionKeys.forwardedCallValues().get("aws:ViaAWSService"));
        Map<String, List<String>> direct = IamConditionContextResolver.withGlobalContext(
                Map.of(), "arn:aws:iam::000000000000:user/example", "us-east-1", "000000000000", "000000000000");
        IamGlobalConditionKeys.directCallValues().forEach(
                (key, value) -> assertEquals(List.of(value), direct.get(key)));

        Map<String, List<String>> forwarded = new HashMap<>();
        IamConditionContextResolver.putForwardedCallValues(forwarded);
        IamConditionContextResolver.putDirectCallValues(forwarded);
        IamGlobalConditionKeys.forwardedCallValues().forEach(
                (key, value) -> assertEquals(List.of(value), forwarded.get(key)));
    }

    /**
     * The IAM user guide's forward access sessions page: "When FAS requests are made, aws:CalledVia,
     * aws:CalledViaFirst, and aws:CalledViaLast condition keys are populated with the service principal of the service
     * that initiated the FAS call". A call S3 makes holds S3's principal under each, and a call the principal makes
     * directly none.
     */
    @Test
    void aForwardedCallHoldsThePrincipalOfTheServiceMakingItUnderEachKeyTheGuideNames() {
        assertEquals(Set.of("aws:CalledVia", "aws:CalledViaFirst", "aws:CalledViaLast"),
                IamGlobalConditionKeys.forwardedCallServiceKeys());
        Map<String, List<String>> forwarded = new HashMap<>();
        IamConditionContextResolver.putForwardingService(forwarded, "s3");
        IamGlobalConditionKeys.forwardedCallServiceKeys().forEach(
                key -> assertEquals(List.of("s3.amazonaws.com"), forwarded.get(key)));
        Map<String, List<String>> direct = IamConditionContextResolver.withGlobalContext(
                Map.of(), "arn:aws:iam::000000000000:user/example", "us-east-1", "000000000000", "000000000000");
        IamGlobalConditionKeys.forwardedCallServiceKeys().forEach(key -> assertFalse(direct.containsKey(key), key));
        Map<String, List<String>> unnamed = new HashMap<>();
        IamConditionContextResolver.putForwardingService(unnamed, null);
        assertTrue(unnamed.isEmpty());
    }

    /**
     * The global condition keys page: "The aws:CalledVia key contains an ordered list of each service in the chain that
     * made requests on the principal's behalf", aws:CalledViaFirst "the first service" and aws:CalledViaLast "the last
     * service" that made one. A call S3 makes for a request DynamoDB made holds both, in that order, and each of them
     * alone under the key of its end.
     */
    @Test
    void aCallAServiceMakesForAnotherServicesHoldsTheChainInItsOrderAndEachEndUnderItsKey() {
        assertEquals(Map.of("aws:CalledVia", IamGlobalConditionKeys.ChainPosition.CHAIN,
                        "aws:CalledViaFirst", IamGlobalConditionKeys.ChainPosition.FIRST,
                        "aws:CalledViaLast", IamGlobalConditionKeys.ChainPosition.LAST),
                IamGlobalConditionKeys.forwardedCallServices());
        Map<String, List<String>> chained = new HashMap<>();
        IamConditionContextResolver.putForwardingServices(chained, List.of("dynamodb", "s3"));
        assertEquals(List.of("dynamodb.amazonaws.com", "s3.amazonaws.com"), chained.get("aws:CalledVia"));
        assertEquals(List.of("dynamodb.amazonaws.com"), chained.get("aws:CalledViaFirst"));
        assertEquals(List.of("s3.amazonaws.com"), chained.get("aws:CalledViaLast"));
        Map<String, List<String>> none = new HashMap<>();
        IamConditionContextResolver.putForwardingServices(none, List.of());
        assertTrue(none.isEmpty());
    }

    /**
     * Every call a service makes for its caller, whichever check asks it, holds the same keys: the forwarded call's
     * values, the principal of the service making it, and its endpoint in the request's Region and partition under the
     * action's {@code ViaService} key.
     */
    @Test
    void everyForwardedCallHoldsItsValuesItsServiceAndItsEndpointInThePartition() {
        Map<String, List<String>> commercial = new HashMap<>();
        IamConditionContextResolver.putForwardedCall(commercial, "kms:ViaService", "s3", "us-east-1", "aws");
        assertEquals(List.of("true"), commercial.get("aws:ViaAWSService"));
        IamGlobalConditionKeys.forwardedCallServiceKeys().forEach(
                key -> assertEquals(List.of("s3.amazonaws.com"), commercial.get(key)));
        assertEquals(List.of("s3.us-east-1.amazonaws.com"), commercial.get("kms:ViaService"));
        Map<String, List<String>> china = new HashMap<>();
        IamConditionContextResolver.putForwardedCall(china, "kms:ViaService", "s3", "cn-north-1", "aws-cn");
        assertEquals(List.of("s3.cn-north-1.amazonaws.com.cn"), china.get("kms:ViaService"));
        Map<String, List<String>> withoutVia = new HashMap<>();
        IamConditionContextResolver.putForwardedCall(withoutVia, null, "s3", "us-east-1", "aws");
        assertFalse(withoutVia.containsKey("kms:ViaService"));
        assertEquals(List.of("s3.amazonaws.com"), withoutVia.get("aws:CalledVia"));
    }

    @Test
    void aServicesOwnPolicyCheckTakesTheConnectionKeysAndTheRequestTimeFromTheTable() {
        Map<String, String> headerKeys = Map.of("aws:UserAgent", "agent/1.0");
        Map<String, List<String>> context = IamConditionContextResolver.connectionContext(
                new RequestConnection("192.0.2.10", true, headerKeys));
        assertTrue(IamGlobalConditionKeys.requesterAddressKeys().contains("aws:SourceIp"));
        IamGlobalConditionKeys.requesterAddressKeys().forEach(
                key -> assertEquals(List.of("192.0.2.10"), context.get(key)));
        IamGlobalConditionKeys.sentOverTlsKeys().forEach(key -> assertEquals(List.of("true"), context.get(key)));
        assertEquals(List.of("agent/1.0"), context.get("aws:UserAgent"));
        assertTrue(context.containsKey("aws:CurrentTime"));
        assertTrue(context.containsKey("aws:EpochTime"));

        Map<String, List<String>> noAddress = IamConditionContextResolver.connectionContext(
                new RequestConnection(null, false, Map.of()));
        IamGlobalConditionKeys.requesterAddressKeys().forEach(key -> assertFalse(noAddress.containsKey(key)));
        IamGlobalConditionKeys.sentOverTlsKeys().forEach(key -> assertEquals(List.of("false"), noAddress.get(key)));
    }

    @Test
    void theRegionCalledIsPutAndReadUnderTheKeysTheTableGivesIt() {
        assertTrue(IamGlobalConditionKeys.regionCalledKeys().contains("aws:RequestedRegion"));
        Map<String, List<String>> context = IamConditionContextResolver.regionCalledContext("eu-west-1");
        assertEquals(IamGlobalConditionKeys.regionCalledKeys(), context.keySet());
        assertEquals("eu-west-1", IamConditionContextResolver.regionCalled(context));
        assertEquals("eu-west-1", IamConditionContextResolver.regionCalled(Map.of("AWS:REQUESTEDREGION",
                List.of("eu-west-1"))));

        assertTrue(IamConditionContextResolver.regionCalledContext(null).isEmpty());
        assertNull(IamConditionContextResolver.regionCalled(Map.of()));
        assertNull(IamConditionContextResolver.regionCalled(null));
    }

    @Test
    void servicePrincipalIsNotAForwardAccessSession() {
        Map<String, List<String>> result = IamConditionContextResolver.serviceCallContext(
                "sns.amazonaws.com", "arn:aws:lambda:us-east-1:000000000000:function:example",
                "000000000000", "arn:aws:sns:us-east-1:000000000000:example", "000000000000");
        assertEquals(List.of("true"), result.get("aws:PrincipalIsAWSService"));
        assertEquals(List.of("false"), result.get("aws:ViaAWSService"));
    }
}
