package io.floci.aws.core.common;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.Route53Exception;
import software.amazon.awssdk.services.route53.model.VPCRegion;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A Route 53 VPC association call is checked with {@code route53:VPCs}, the VPC its request names in the format
 * Route 53's developer guide gives, {@code VPCId=<vpc-id>,VPCRegion=<region>}: in the body of
 * AssociateVPCWithHostedZone, DisassociateVPCFromHostedZone and CreateHostedZone, and in the query string of
 * ListHostedZonesByVPC. A request naming no VPC carries no value.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class Route53VpcConditionsIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aVpcAssociationCallIsCheckedWithTheVpcItsRequestNames() {
        String user = "vpc-conditions-" + UUID.randomUUID();
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"),
                user);
        try (Route53Client client = AwsTestClients.create(Route53Client.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1, endpoint);
             Route53Client admin = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
            String home = ec2.createVpc(r -> r.cidrBlock("10.91.0.0/16")).vpc().vpcId();
            String allowed = ec2.createVpc(r -> r.cidrBlock("10.92.0.0/16")).vpc().vpcId();
            String other = ec2.createVpc(r -> r.cidrBlock("10.93.0.0/16")).vpc().vpcId();
            String zone = admin.createHostedZone(r -> r.name("vpcs.internal")
                    .callerReference(UUID.randomUUID().toString())
                    .vpc(v -> v.vpcId(home).vpcRegion(VPCRegion.US_EAST_1))).hostedZone().id();

            policy(user, onVpc("Allow", "route53:AssociateVPCWithHostedZone", "StringEquals", allowed));
            denied(() -> client.associateVPCWithHostedZone(r -> r.hostedZoneId(zone)
                    .vpc(v -> v.vpcId(other).vpcRegion(VPCRegion.US_EAST_1))));
            client.associateVPCWithHostedZone(r -> r.hostedZoneId(zone)
                    .vpc(v -> v.vpcId(allowed).vpcRegion(VPCRegion.US_EAST_1)));

            // ListHostedZonesByVPC names its VPC in its query string.
            policy(user, onVpc("Allow", "route53:ListHostedZonesByVPC", "StringEquals", allowed));
            client.listHostedZonesByVPC(r -> r.vpcId(allowed).vpcRegion(VPCRegion.US_EAST_1));
            denied(() -> client.listHostedZonesByVPC(r -> r.vpcId(other).vpcRegion(VPCRegion.US_EAST_1)));

            // An explicit deny on a VPC holds against an allow of every association.
            policy(user, "{\"Effect\":\"Allow\",\"Action\":\"route53:DisassociateVPCFromHostedZone\","
                    + "\"Resource\":\"*\"}," + onVpc("Deny", "route53:DisassociateVPCFromHostedZone", "StringEquals",
                    allowed));
            denied(() -> client.disassociateVPCFromHostedZone(r -> r.hostedZoneId(zone)
                    .vpc(v -> v.vpcId(allowed).vpcRegion(VPCRegion.US_EAST_1))));

            // A public zone names no VPC, so a grant conditioned on one does not cover it.
            policy(user, onVpc("Allow", "route53:CreateHostedZone", "StringEquals", allowed));
            denied(() -> client.createHostedZone(r -> r.name("public.vpcs.test").callerReference(UUID.randomUUID()
                    .toString())));
            client.createHostedZone(r -> r.name("private.vpcs.internal").callerReference(UUID.randomUUID().toString())
                    .vpc(v -> v.vpcId(allowed).vpcRegion(VPCRegion.US_EAST_1)));
        }
    }

    /**
     * A request naming a second VPC, or a VPC's id or Region twice, is refused before it acts, as a change batch
     * naming an element twice is: IAM reads one VPC from the elements the handler reads, so a Deny on a VPC cannot be
     * passed by naming it beside another.
     */
    @Test
    void aRequestNamingTheVpcTwiceIsRefusedBeforeItActs() {
        String user = "vpc-twice-" + UUID.randomUUID();
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"),
                user);
        try (Route53Client admin = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
            String home = ec2.createVpc(r -> r.cidrBlock("10.94.0.0/16")).vpc().vpcId();
            String forbidden = ec2.createVpc(r -> r.cidrBlock("10.95.0.0/16")).vpc().vpcId();
            String other = ec2.createVpc(r -> r.cidrBlock("10.96.0.0/16")).vpc().vpcId();
            String zone = admin.createHostedZone(r -> r.name("twice.internal")
                    .callerReference(UUID.randomUUID().toString())
                    .vpc(v -> v.vpcId(home).vpcRegion(VPCRegion.US_EAST_1))).hostedZone().id();
            policy(user, "{\"Effect\":\"Allow\",\"Action\":\"route53:*\",\"Resource\":\"*\"},"
                    + onVpc("Deny", "route53:AssociateVPCWithHostedZone", "StringEquals", forbidden) + ","
                    + onVpc("Deny", "route53:ListHostedZonesByVPC", "StringEquals", forbidden));
            String path = "/2013-04-01/hostedzone/" + zone.replace("/hostedzone/", "") + "/associatevpc";
            String twoIds = "<VPC><VPCId>" + forbidden + "</VPCId><VPCId>" + other + "</VPCId>"
                    + "<VPCRegion>us-east-1</VPCRegion></VPC>";
            for (String vpcs : new String[] {vpc(forbidden) + vpc(other), twoIds}) {
                given().port(endpoint.getPort()).header("Authorization", auth(credentials.accessKeyId(), "route53"))
                        .contentType("application/xml")
                        .body("<AssociateVPCWithHostedZoneRequest "
                                + "xmlns=\"https://route53.amazonaws.com/doc/2013-04-01/\">" + vpcs
                                + "</AssociateVPCWithHostedZoneRequest>")
                        .post(path).then().statusCode(400).body(containsString("InvalidInput"));
            }
            assertEquals(List.of(home), admin.getHostedZone(r -> r.id(zone)).vpCs().stream().map(v -> v.vpcId())
                    .toList());
            given().port(endpoint.getPort()).header("Authorization", auth(credentials.accessKeyId(), "route53"))
                    .get("/2013-04-01/hostedzonesbyvpc?vpcid=" + forbidden + "&vpcid=" + other
                            + "&vpcregion=us-east-1")
                    .then().statusCode(400).body(containsString("InvalidInput"));
        }
    }

    private static String vpc(String id) {
        return "<VPC><VPCId>" + id + "</VPCId><VPCRegion>us-east-1</VPCRegion></VPC>";
    }

    /** A statement of the effect on the action, conditioned on {@code route53:VPCs} being the VPC in us-east-1. */
    private static String onVpc(String effect, String action, String operator, String vpc) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":{\""
                + operator + "\":{\"route53:VPCs\":\"VPCId=" + vpc + ",VPCRegion=us-east-1\"}}}";
    }

    private static void denied(Runnable call) {
        Route53Exception error = assertThrows(Route53Exception.class, call::run);
        assertEquals(403, error.statusCode());
    }

    private void policy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, "vpcs",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
    }
}
