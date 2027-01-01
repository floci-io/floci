package io.floci.aws.services.elb;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancing.ElasticLoadBalancingClient;
import software.amazon.awssdk.services.elasticloadbalancing.model.DuplicatePolicyNameException;
import software.amazon.awssdk.services.elasticloadbalancing.model.ElasticLoadBalancingException;
import software.amazon.awssdk.services.elasticloadbalancing.model.InvalidConfigurationRequestException;
import software.amazon.awssdk.services.elasticloadbalancing.model.Listener;
import software.amazon.awssdk.services.elasticloadbalancing.model.ListenerDescription;
import software.amazon.awssdk.services.elasticloadbalancing.model.ListenerNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancing.model.LoadBalancerDescription;
import software.amazon.awssdk.services.elasticloadbalancing.model.LoadBalancerNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancing.model.Policies;
import software.amazon.awssdk.services.elasticloadbalancing.model.PolicyDescription;
import software.amazon.awssdk.services.elasticloadbalancing.model.PolicyNotFoundException;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cookie stickiness policies of a Classic (2012-06-01) load balancer, through the AWS SDK:
 * created, enabled for a listener, reported by both describe operations, and deleted.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ElbClassicPolicyIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260427/us-east-1/elasticloadbalancing/aws4_request";
    private static final String V1 = "2012-06-01";
    private static final String LB = "classic-elb-policies";
    private static final String DURATION = "my-duration-cookie-policy";
    private static final String SESSION = "my-session-cookie-policy";
    private static final String APP = "my-app-cookie-policy";

    private static ElasticLoadBalancingClient elb() {
        return AwsTestClients.create(ElasticLoadBalancingClient.builder(), "test", Region.US_EAST_1);
    }

    private static LoadBalancerDescription describe(ElasticLoadBalancingClient elb) {
        return elb.describeLoadBalancers(r -> r.loadBalancerNames(LB)).loadBalancerDescriptions().getFirst();
    }

    private static List<String> policyNamesOf(LoadBalancerDescription lb, int port) {
        return lb.listenerDescriptions().stream()
                .filter(description -> description.listener().loadBalancerPort() == port)
                .map(ListenerDescription::policyNames)
                .findFirst().orElseThrow();
    }

    private static Map<String, String> attributesOf(PolicyDescription policy) {
        return policy.policyAttributeDescriptions().stream()
                .collect(Collectors.toMap(a -> a.attributeName(), a -> a.attributeValue()));
    }

    @Test
    @Order(1)
    void aNewLoadBalancerHasNoPolicies() {
        try (ElasticLoadBalancingClient elb = elb()) {
            elb.createLoadBalancer(r -> r.loadBalancerName(LB)
                    .subnets(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"))
                    .listeners(
                            Listener.builder().protocol("HTTP").loadBalancerPort(80)
                                    .instanceProtocol("HTTP").instancePort(8080).build(),
                            Listener.builder().protocol("TCP").loadBalancerPort(9000)
                                    .instanceProtocol("TCP").instancePort(9000).build()));

            assertTrue(elb.describeLoadBalancerPolicies(r -> r.loadBalancerName(LB)).policyDescriptions().isEmpty());
            LoadBalancerDescription lb = describe(elb);
            assertTrue(lb.policies().lbCookieStickinessPolicies().isEmpty());
            assertTrue(lb.policies().appCookieStickinessPolicies().isEmpty());
            assertTrue(lb.policies().otherPolicies().isEmpty());
            assertTrue(policyNamesOf(lb, 80).isEmpty());
        }
    }

    @Test
    @Order(2)
    void stickinessPoliciesAreCreatedAndDescribedWithTheirTypeAndAttribute() {
        try (ElasticLoadBalancingClient elb = elb()) {
            elb.createLBCookieStickinessPolicy(r -> r.loadBalancerName(LB).policyName(DURATION)
                    .cookieExpirationPeriod(60L));
            elb.createLBCookieStickinessPolicy(r -> r.loadBalancerName(LB).policyName(SESSION));
            elb.createAppCookieStickinessPolicy(r -> r.loadBalancerName(LB).policyName(APP)
                    .cookieName("my-app-cookie"));

            Map<String, PolicyDescription> policies = elb.describeLoadBalancerPolicies(r -> r.loadBalancerName(LB))
                    .policyDescriptions().stream()
                    .collect(Collectors.toMap(PolicyDescription::policyName, policy -> policy));
            assertEquals(3, policies.size());
            assertEquals("LBCookieStickinessPolicyType", policies.get(DURATION).policyTypeName());
            assertEquals(Map.of("CookieExpirationPeriod", "60"), attributesOf(policies.get(DURATION)));
            // The AWS provider reads exactly one attribute, CookieExpirationPeriod, off a policy
            // created without a period.
            assertEquals("LBCookieStickinessPolicyType", policies.get(SESSION).policyTypeName());
            assertEquals(Map.of("CookieExpirationPeriod", "0"), attributesOf(policies.get(SESSION)));
            assertEquals("AppCookieStickinessPolicyType", policies.get(APP).policyTypeName());
            assertEquals(Map.of("CookieName", "my-app-cookie"), attributesOf(policies.get(APP)));

            List<PolicyDescription> named = elb.describeLoadBalancerPolicies(r -> r.loadBalancerName(LB)
                    .policyNames(APP)).policyDescriptions();
            assertEquals(1, named.size());
            assertEquals(APP, named.getFirst().policyName());

            Policies described = describe(elb).policies();
            assertEquals(2, described.lbCookieStickinessPolicies().size());
            assertEquals(DURATION, described.lbCookieStickinessPolicies().getFirst().policyName());
            assertEquals(60L, described.lbCookieStickinessPolicies().getFirst().cookieExpirationPeriod());
            assertEquals(SESSION, described.lbCookieStickinessPolicies().getLast().policyName());
            assertNull(described.lbCookieStickinessPolicies().getLast().cookieExpirationPeriod());
            assertEquals(1, described.appCookieStickinessPolicies().size());
            assertEquals(APP, described.appCookieStickinessPolicies().getFirst().policyName());
            assertEquals("my-app-cookie", described.appCookieStickinessPolicies().getFirst().cookieName());
            assertTrue(described.otherPolicies().isEmpty());
        }
    }

    @Test
    @Order(3)
    void creatingAPolicyRefusesATakenNameAnInvalidNameAndAnUnknownLoadBalancer() {
        try (ElasticLoadBalancingClient elb = elb()) {
            DuplicatePolicyNameException duplicate = assertThrows(DuplicatePolicyNameException.class,
                    () -> elb.createAppCookieStickinessPolicy(r -> r.loadBalancerName(LB).policyName(DURATION)
                            .cookieName("my-app-cookie")));
            assertEquals(400, duplicate.statusCode());

            ElasticLoadBalancingException invalid = assertThrows(ElasticLoadBalancingException.class,
                    () -> elb.createLBCookieStickinessPolicy(r -> r.loadBalancerName(LB).policyName("not_valid")));
            assertEquals("ValidationError", invalid.awsErrorDetails().errorCode());

            assertThrows(LoadBalancerNotFoundException.class,
                    () -> elb.createLBCookieStickinessPolicy(r -> r.loadBalancerName("classic-elb-absent")
                            .policyName(DURATION)));
            assertThrows(LoadBalancerNotFoundException.class,
                    () -> elb.describeLoadBalancerPolicies(r -> r.loadBalancerName("classic-elb-absent")));
            assertThrows(PolicyNotFoundException.class,
                    () -> elb.describeLoadBalancerPolicies(r -> r.loadBalancerName(LB).policyNames("missing")));
        }
    }

    @Test
    @Order(4)
    void thePoliciesOfAListenerAreReplacedByEachCallAndDisabledByAnEmptyList() {
        try (ElasticLoadBalancingClient elb = elb()) {
            elb.setLoadBalancerPoliciesOfListener(r -> r.loadBalancerName(LB).loadBalancerPort(80)
                    .policyNames(DURATION));
            LoadBalancerDescription lb = describe(elb);
            assertEquals(List.of(DURATION), policyNamesOf(lb, 80));
            assertTrue(policyNamesOf(lb, 9000).isEmpty());

            elb.setLoadBalancerPoliciesOfListener(r -> r.loadBalancerName(LB).loadBalancerPort(80)
                    .policyNames(APP));
            assertEquals(List.of(APP), policyNamesOf(describe(elb), 80));

            elb.setLoadBalancerPoliciesOfListener(r -> r.loadBalancerName(LB).loadBalancerPort(80)
                    .policyNames(List.of()));
            assertTrue(policyNamesOf(describe(elb), 80).isEmpty());
        }
    }

    @Test
    @Order(5)
    void settingPoliciesRefusesAnUnknownPolicyAnUnknownListenerAndATcpListener() {
        try (ElasticLoadBalancingClient elb = elb()) {
            PolicyNotFoundException noPolicy = assertThrows(PolicyNotFoundException.class,
                    () -> elb.setLoadBalancerPoliciesOfListener(r -> r.loadBalancerName(LB).loadBalancerPort(80)
                            .policyNames("missing")));
            assertEquals(400, noPolicy.statusCode());

            ListenerNotFoundException noListener = assertThrows(ListenerNotFoundException.class,
                    () -> elb.setLoadBalancerPoliciesOfListener(r -> r.loadBalancerName(LB).loadBalancerPort(81)
                            .policyNames(DURATION)));
            assertEquals(400, noListener.statusCode());

            // A cookie stickiness policy can be associated only with HTTP/HTTPS listeners.
            InvalidConfigurationRequestException tcp = assertThrows(InvalidConfigurationRequestException.class,
                    () -> elb.setLoadBalancerPoliciesOfListener(r -> r.loadBalancerName(LB).loadBalancerPort(9000)
                            .policyNames(DURATION)));
            assertEquals(409, tcp.statusCode());

            LoadBalancerDescription lb = describe(elb);
            assertTrue(policyNamesOf(lb, 80).isEmpty());
            assertTrue(policyNamesOf(lb, 9000).isEmpty());
        }
    }

    @Test
    @Order(6)
    void aPolicyAListenerHasEnabledIsNotDeletedUntilItIsDisabled() {
        try (ElasticLoadBalancingClient elb = elb()) {
            elb.setLoadBalancerPoliciesOfListener(r -> r.loadBalancerName(LB).loadBalancerPort(80)
                    .policyNames(DURATION));

            InvalidConfigurationRequestException inUse = assertThrows(InvalidConfigurationRequestException.class,
                    () -> elb.deleteLoadBalancerPolicy(r -> r.loadBalancerName(LB).policyName(DURATION)));
            assertEquals(409, inUse.statusCode());

            elb.deleteLoadBalancerPolicy(r -> r.loadBalancerName(LB).policyName(SESSION));
            elb.setLoadBalancerPoliciesOfListener(r -> r.loadBalancerName(LB).loadBalancerPort(80)
                    .policyNames(List.of()));
            elb.deleteLoadBalancerPolicy(r -> r.loadBalancerName(LB).policyName(DURATION));

            List<PolicyDescription> remaining = elb.describeLoadBalancerPolicies(r -> r.loadBalancerName(LB))
                    .policyDescriptions();
            assertEquals(List.of(APP), remaining.stream().map(PolicyDescription::policyName).toList());
            // A policy that is already gone is deleted without an error.
            elb.deleteLoadBalancerPolicy(r -> r.loadBalancerName(LB).policyName(DURATION));
        }
    }

    @Test
    @Order(7)
    void withoutALoadBalancerNameTheSamplePoliciesAreDescribed() {
        try (ElasticLoadBalancingClient elb = elb()) {
            List<PolicyDescription> samples = elb.describeLoadBalancerPolicies().policyDescriptions();
            assertEquals(List.of("ELBSample-ELBDefaultCipherPolicy", "ELBSample-OpenSSLDefaultCipherPolicy"),
                    samples.stream().map(PolicyDescription::policyName).toList());
            for (PolicyDescription sample : samples) {
                assertEquals("SSLNegotiationPolicyType", sample.policyTypeName());
            }

            List<PolicyDescription> named = elb.describeLoadBalancerPolicies(r -> r
                    .policyNames("ELBSample-OpenSSLDefaultCipherPolicy")).policyDescriptions();
            assertEquals(1, named.size());
            assertThrows(PolicyNotFoundException.class,
                    () -> elb.describeLoadBalancerPolicies(r -> r.policyNames(APP)));
        }
    }

    /** The members as they go over the wire, which the SDK's own reading of them cannot show. */
    @Test
    @Order(8)
    void bothDescribeAnswersCarryThePolicyOnTheWire() {
        given()
                .formParam("Action", "SetLoadBalancerPoliciesOfListener")
                .formParam("Version", V1)
                .formParam("LoadBalancerName", LB)
                .formParam("LoadBalancerPort", "80")
                .formParam("PolicyNames.member.1", APP)
                .header("Authorization", AUTH)
            .when().post("/").then().statusCode(200);

        XmlPath policies = given()
                .formParam("Action", "DescribeLoadBalancerPolicies")
                .formParam("Version", V1)
                .formParam("LoadBalancerName", LB)
                .header("Authorization", AUTH)
            .when().post("/")
            .then().statusCode(200)
                .extract().xmlPath();
        String policy = "DescribeLoadBalancerPoliciesResponse.DescribeLoadBalancerPoliciesResult"
                + ".PolicyDescriptions.member.";
        assertEquals(List.of(APP), policies.getList(policy + "PolicyName"));
        assertEquals(List.of("AppCookieStickinessPolicyType"), policies.getList(policy + "PolicyTypeName"));
        assertEquals(List.of("CookieName"),
                policies.getList(policy + "PolicyAttributeDescriptions.member.AttributeName"));
        assertEquals(List.of("my-app-cookie"),
                policies.getList(policy + "PolicyAttributeDescriptions.member.AttributeValue"));

        XmlPath loadBalancers = given()
                .formParam("Action", "DescribeLoadBalancers")
                .formParam("Version", V1)
                .formParam("LoadBalancerNames.member.1", LB)
                .header("Authorization", AUTH)
            .when().post("/")
            .then().statusCode(200)
                .extract().xmlPath();
        String described = "DescribeLoadBalancersResponse.DescribeLoadBalancersResult"
                + ".LoadBalancerDescriptions.member.";
        assertEquals(List.of(APP), loadBalancers.getList(described + "ListenerDescriptions.member.PolicyNames.member"));
        assertEquals(List.of(APP),
                loadBalancers.getList(described + "Policies.AppCookieStickinessPolicies.member.PolicyName"));
        assertEquals(List.of("my-app-cookie"),
                loadBalancers.getList(described + "Policies.AppCookieStickinessPolicies.member.CookieName"));
        assertTrue(loadBalancers.getList(described + "Policies.LBCookieStickinessPolicies.member").isEmpty());
        assertTrue(loadBalancers.getList(described + "Policies.OtherPolicies.member").isEmpty());
    }

    @Test
    @Order(9)
    void deletingTheLoadBalancerTakesItsPoliciesWithIt() {
        try (ElasticLoadBalancingClient elb = elb()) {
            elb.deleteLoadBalancer(r -> r.loadBalancerName(LB));
            assertThrows(LoadBalancerNotFoundException.class,
                    () -> elb.describeLoadBalancerPolicies(r -> r.loadBalancerName(LB)));
        }
    }
}
