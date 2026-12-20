package io.floci.aws.core.common;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A VPC peering connection's {@code ec2:AccepterVpc} and {@code ec2:RequesterVpc} under IAM enforcement: the ARN of
 * each VPC it joins, in that VPC's own Region and account. A create takes them for the connection it makes from its
 * request, and every later action from the connection EC2 holds, so a cross-account, cross-Region peering can be
 * scoped by either side, as the VPC Peering Guide's example policies do. Accepting a connection is also checked on the
 * accepter's own VPC, the one the connection joins in the accepting account.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class Ec2PeeringVpcContextIntegrationTest {
    private static final String REQUESTER = "000000000000";
    private static final String ACCEPTER = "111111111111";

    @TestHTTPResource("/")
    URI endpoint;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource({"us-east-1,us-west-2,aws", "us-gov-west-1,us-gov-east-1,aws-us-gov",
            "cn-north-1,cn-northwest-1,aws-cn"})
    void eachSideOfAPeeringIsItsVpcsArnInItsOwnRegionAndAccount(String region, String peerRegion,
                                                                 String partition) {
        String requesterUser = "pcx-requester-" + UUID.randomUUID();
        String accepterUser = "pcx-accepter-" + UUID.randomUUID();
        UserCredentials requesterKeys = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                auth(REQUESTER, region, "iam"), requesterUser);
        UserCredentials accepterKeys = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                auth(ACCEPTER, peerRegion, "iam"), accepterUser);
        String requesterArn = "arn:" + partition + ":ec2:" + region + ":" + REQUESTER + ":";
        String accepterArn = "arn:" + partition + ":ec2:" + peerRegion + ":" + ACCEPTER + ":";
        try (Ec2Client requesterAdmin = AwsTestClients.create(Ec2Client.builder(), REQUESTER, Region.of(region),
                endpoint);
             Ec2Client accepterAdmin = AwsTestClients.create(Ec2Client.builder(), ACCEPTER, Region.of(peerRegion),
                     endpoint);
             Ec2Client requester = AwsTestClients.create(Ec2Client.builder(), requesterKeys.accessKeyId(),
                     requesterKeys.secretAccessKey(), Region.of(region), endpoint);
             Ec2Client accepter = AwsTestClients.create(Ec2Client.builder(), accepterKeys.accessKeyId(),
                     accepterKeys.secretAccessKey(), Region.of(peerRegion), endpoint)) {
            String requesterVpc = requesterAdmin.createVpc(r -> r.cidrBlock("10.211.0.0/16")).vpc().vpcId();
            String accepterVpc = accepterAdmin.createVpc(r -> r.cidrBlock("10.212.0.0/16")).vpc().vpcId();
            String otherVpc = accepterAdmin.createVpc(r -> r.cidrBlock("10.213.0.0/16")).vpc().vpcId();
            String sides = "\"ec2:AccepterVpc\":\"" + accepterArn + "vpc/" + accepterVpc
                    + "\",\"ec2:RequesterVpc\":\"" + requesterArn + "vpc/" + requesterVpc + "\"";
            String pcx = null;
            try {
                // The request's VPC is checked too, and the reference lists neither key on it: a grant requiring
                // the accepter VPC on every resource refuses the create.
                putPolicy(REQUESTER, region, requesterUser, """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                        "Action":"ec2:CreateVpcPeeringConnection","Resource":"*",
                        "Condition":{"ArnEquals":{%s}}}]}
                        """.formatted(sides));
                assertRefused(() -> requester.createVpcPeeringConnection(r -> r.vpcId(requesterVpc)
                        .peerVpcId(accepterVpc).peerOwnerId(ACCEPTER).peerRegion(peerRegion)));

                // A grant to peer with the requester's own VPCs alone: claiming its own account for the accepter's
                // VPC, or leaving PeerOwnerId out, does not make that VPC its own.
                putPolicy(REQUESTER, region, requesterUser, """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                        "Action":"ec2:CreateVpcPeeringConnection","Resource":"%svpc/*"},
                        {"Effect":"Allow","Action":"ec2:CreateVpcPeeringConnection",
                        "Resource":"%svpc-peering-connection/*",
                        "Condition":{"ArnLike":{"ec2:AccepterVpc":"arn:%s:ec2:*:%s:vpc/*"}}}]}
                        """.formatted(requesterArn, requesterArn, partition, REQUESTER));
                assertRefused(() -> requester.createVpcPeeringConnection(r -> r.vpcId(requesterVpc)
                        .peerVpcId(accepterVpc).peerOwnerId(REQUESTER).peerRegion(peerRegion)));
                assertRefused(() -> requester.createVpcPeeringConnection(r -> r.vpcId(requesterVpc)
                        .peerVpcId(accepterVpc).peerRegion(peerRegion)));

                putPolicy(REQUESTER, region, requesterUser, """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                        "Action":"ec2:CreateVpcPeeringConnection","Resource":"%svpc/*"},
                        {"Effect":"Allow","Action":["ec2:CreateVpcPeeringConnection","ec2:DeleteVpcPeeringConnection"],
                        "Resource":"%svpc-peering-connection/*","Condition":{"ArnEquals":{%s}}}]}
                        """.formatted(requesterArn, requesterArn, sides));
                assertRefused(() -> requester.createVpcPeeringConnection(r -> r.vpcId(requesterVpc)
                        .peerVpcId(otherVpc).peerOwnerId(ACCEPTER).peerRegion(peerRegion)));
                // Without PeerRegion the accepter VPC is one of the request's own Region.
                assertRefused(() -> requester.createVpcPeeringConnection(r -> r.vpcId(requesterVpc)
                        .peerVpcId(accepterVpc).peerOwnerId(ACCEPTER)));
                String created = requester.createVpcPeeringConnection(r -> r.vpcId(requesterVpc)
                        .peerVpcId(accepterVpc).peerOwnerId(ACCEPTER).peerRegion(peerRegion))
                        .vpcPeeringConnection().vpcPeeringConnectionId();
                pcx = created;

                // The accepter, in its own account and Region, is scoped by the VPC that asked, and is checked on its
                // own VPC as well, which the VPC Peering Guide's policies grant on vpc/* in the accepting account.
                String ownVpc = """
                        {"Effect":"Allow","Action":"ec2:AcceptVpcPeeringConnection","Resource":"%svpc/*"%s}""";
                String askedBy = """
                        {"Effect":"Allow","Action":"ec2:AcceptVpcPeeringConnection",
                        "Resource":"%svpc-peering-connection/*",
                        "Condition":{"ArnEquals":{"ec2:RequesterVpc":"%svpc/%s"}}}""";
                putPolicy(ACCEPTER, peerRegion, accepterUser, statements(
                        askedBy.formatted(accepterArn, requesterArn, "vpc-0000000000000000f"),
                        ownVpc.formatted(accepterArn, "")));
                assertRefused(() -> accepter.acceptVpcPeeringConnection(r -> r.vpcPeeringConnectionId(created)));
                // Granted the connection but not its own VPC, the accepter is refused.
                putPolicy(ACCEPTER, peerRegion, accepterUser, statements(
                        askedBy.formatted(accepterArn, requesterArn, requesterVpc)));
                assertRefused(() -> accepter.acceptVpcPeeringConnection(r -> r.vpcPeeringConnectionId(created)));
                // The guide's policy accepting "if the VPC has the tag Purpose=Peering" reads the accepter's VPC, not
                // the requester's, which lies in an account its vpc/* does not reach.
                putPolicy(ACCEPTER, peerRegion, accepterUser, statements(
                        askedBy.formatted(accepterArn, requesterArn, requesterVpc),
                        ownVpc.formatted(accepterArn, ",\"Condition\":{\"StringEquals\":{\"ec2:ResourceTag/Purpose\":"
                                + "\"Peering\"}}")));
                assertRefused(() -> accepter.acceptVpcPeeringConnection(r -> r.vpcPeeringConnectionId(created)));
                accepterAdmin.createTags(r -> r.resources(accepterVpc)
                        .tags(tag -> tag.key("Purpose").value("Peering")));
                assertEquals("active", accepter.acceptVpcPeeringConnection(r -> r.vpcPeeringConnectionId(created))
                        .vpcPeeringConnection().status().codeAsString());

                // The requester deletes it only while both VPCs are the ones its grant names.
                putPolicy(REQUESTER, region, requesterUser, """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                        "Action":"ec2:DeleteVpcPeeringConnection","Resource":"%svpc-peering-connection/*",
                        "Condition":{"ArnEquals":{%s}}}]}
                        """.formatted(requesterArn, sides.replace("vpc/" + accepterVpc, "vpc/" + otherVpc)));
                assertRefused(() -> requester.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(created)));
                putPolicy(REQUESTER, region, requesterUser, """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                        "Action":"ec2:DeleteVpcPeeringConnection","Resource":"%svpc-peering-connection/*",
                        "Condition":{"ArnEquals":{%s}}}]}
                        """.formatted(requesterArn, sides));
                requester.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(created));
                pcx = null;
            } finally {
                if (pcx != null) {
                    String leftOver = pcx;
                    requesterAdmin.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(leftOver));
                }
                requesterAdmin.deleteVpc(r -> r.vpcId(requesterVpc));
                accepterAdmin.deleteVpc(r -> r.vpcId(accepterVpc));
                accepterAdmin.deleteVpc(r -> r.vpcId(otherVpc));
            }
        }
    }

    /** A policy document of {@code statements}. */
    private static String statements(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private void putPolicy(String account, String region, String user, String policy) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(account, region, "iam"), user, "peering", policy);
    }

    private static void assertRefused(Executable call) {
        assertEquals("UnauthorizedOperation",
                assertThrows(Ec2Exception.class, call).awsErrorDetails().errorCode());
    }
}
