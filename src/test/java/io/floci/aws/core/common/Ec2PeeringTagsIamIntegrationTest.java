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
import software.amazon.awssdk.services.ec2.model.Tag;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * CreateTags and DeleteTags on a VPC peering connection under IAM enforcement. Each {@code pcx-} id a request names
 * is checked on the connection's ARN in the caller's own account and Region, with the tags that side of the peering
 * holds: the VPC Peering Guide has each side tag the connection apart from the other. A grant on one connection
 * therefore reaches neither the other side's ARN nor another connection of the same batch, and a deny on it holds
 * against a grant on everything.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class Ec2PeeringTagsIamIntegrationTest {
    private static final String REQUESTER = "000000000000";
    private static final String ACCEPTER = "111111111111";

    @TestHTTPResource("/")
    URI endpoint;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource({"us-east-1,eu-west-1,aws", "us-gov-west-1,us-gov-east-1,aws-us-gov",
            "cn-north-1,cn-northwest-1,aws-cn"})
    void theAccepterTagsAConnectionOnItsOwnArnAndItsOwnTags(String region, String peerRegion, String partition) {
        String user = "pcx-tagger-" + UUID.randomUUID();
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                auth(ACCEPTER, peerRegion, "iam"), user);
        String requesterArn = "arn:" + partition + ":ec2:" + region + ":" + REQUESTER + ":vpc-peering-connection/";
        String accepterArn = "arn:" + partition + ":ec2:" + peerRegion + ":" + ACCEPTER + ":vpc-peering-connection/";
        try (Ec2Client requesterAdmin = AwsTestClients.create(Ec2Client.builder(), REQUESTER, Region.of(region),
                endpoint);
             Ec2Client accepterAdmin = AwsTestClients.create(Ec2Client.builder(), ACCEPTER, Region.of(peerRegion),
                     endpoint);
             Ec2Client accepter = AwsTestClients.create(Ec2Client.builder(), keys.accessKeyId(),
                     keys.secretAccessKey(), Region.of(peerRegion), endpoint)) {
            String requesterVpc = requesterAdmin.createVpc(r -> r.cidrBlock("10.214.0.0/16")).vpc().vpcId();
            String accepterVpc = accepterAdmin.createVpc(r -> r.cidrBlock("10.215.0.0/16")).vpc().vpcId();
            String otherVpc = accepterAdmin.createVpc(r -> r.cidrBlock("10.216.0.0/16")).vpc().vpcId();
            List<String> connections = new ArrayList<>();
            try {
                String pcx = peer(requesterAdmin, requesterVpc, accepterVpc, peerRegion);
                connections.add(pcx);
                String other = peer(requesterAdmin, requesterVpc, otherVpc, peerRegion);
                connections.add(other);
                requesterAdmin.createTags(r -> r.resources(pcx).tags(tag -> tag.key("Side").value("requester")));

                // The requester's side is another account's and Region's ARN: a grant on it is none on the accepter's.
                putPolicy(peerRegion, user, statements(allow("\"ec2:CreateTags\"", requesterArn + pcx, "")));
                assertRefused(() -> accepter.createTags(r -> r.resources(pcx)
                        .tags(tag -> tag.key("Side").value("accepter"))));

                putPolicy(peerRegion, user, statements(allow("\"ec2:CreateTags\"", accepterArn + pcx, "")));
                accepter.createTags(r -> r.resources(pcx).tags(tag -> tag.key("Side").value("accepter")));
                assertEquals(Map.of("Side", "accepter"), tags(accepterAdmin, pcx));
                assertEquals(Map.of("Side", "requester"), tags(requesterAdmin, pcx));

                // Every connection of a batch is checked, and one outside the grant refuses it before any is tagged.
                assertRefused(() -> accepter.createTags(r -> r.resources(pcx, other)
                        .tags(tag -> tag.key("Batch").value("both"))));
                assertEquals(Map.of("Side", "accepter"), tags(accepterAdmin, pcx));
                assertEquals(Map.of(), tags(accepterAdmin, other));

                // A resource-tag condition reads the tags the accepter's side holds, not the requester's.
                String sideIs = ",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/Side\":\"%s\","
                        + "\"ec2:ResourceTag/Side\":\"%s\"}}";
                putPolicy(peerRegion, user, statements(allow("\"ec2:DeleteTags\"", accepterArn + pcx,
                        sideIs.formatted("requester", "requester"))));
                assertRefused(() -> accepter.deleteTags(r -> r.resources(pcx).tags(tag -> tag.key("Side"))));
                putPolicy(peerRegion, user, statements(allow("\"ec2:DeleteTags\"", accepterArn + pcx,
                        sideIs.formatted("accepter", "accepter"))));
                accepter.deleteTags(r -> r.resources(pcx).tags(tag -> tag.key("Side")));
                assertEquals(Map.of(), tags(accepterAdmin, pcx));
                assertEquals(Map.of("Side", "requester"), tags(requesterAdmin, pcx));

                // A deny on the connection holds against a grant on everything, wherever it stands in the batch.
                putPolicy(peerRegion, user, statements(allow("\"ec2:CreateTags\"", "*", ""), """
                        {"Effect":"Deny","Action":"ec2:CreateTags","Resource":"%s"}""".formatted(accepterArn + pcx)));
                assertRefused(() -> accepter.createTags(r -> r.resources(other, pcx)
                        .tags(tag -> tag.key("Side").value("denied"))));
                assertEquals(Map.of(), tags(accepterAdmin, other));
                accepter.createTags(r -> r.resources(other).tags(tag -> tag.key("Side").value("accepter")));
                assertEquals(Map.of("Side", "accepter"), tags(accepterAdmin, other));
            } finally {
                for (String connection : connections) {
                    requesterAdmin.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(connection));
                }
                requesterAdmin.deleteVpc(r -> r.vpcId(requesterVpc));
                accepterAdmin.deleteVpc(r -> r.vpcId(accepterVpc));
                accepterAdmin.deleteVpc(r -> r.vpcId(otherVpc));
            }
        }
    }

    /** A peering connection the requester asks of {@code accepterVpc}, in the accepter's account and Region. */
    private static String peer(Ec2Client requesterAdmin, String requesterVpc, String accepterVpc, String peerRegion) {
        return requesterAdmin.createVpcPeeringConnection(r -> r.vpcId(requesterVpc).peerVpcId(accepterVpc)
                .peerOwnerId(ACCEPTER).peerRegion(peerRegion)).vpcPeeringConnection().vpcPeeringConnectionId();
    }

    /** The tags the caller's side of the connection holds, as DescribeVpcPeeringConnections answers them. */
    private static Map<String, String> tags(Ec2Client client, String connection) {
        return client.describeVpcPeeringConnections(r -> r.vpcPeeringConnectionIds(connection))
                .vpcPeeringConnections().getFirst().tags().stream().collect(Collectors.toMap(Tag::key, Tag::value));
    }

    /** A statement allowing {@code actions}, a JSON list's members, on {@code resource}, with {@code condition}. */
    private static String allow(String actions, String resource, String condition) {
        return "{\"Effect\":\"Allow\",\"Action\":[" + actions + "],\"Resource\":\"" + resource + "\"" + condition
                + "}";
    }

    /** A policy document of {@code statements}. */
    private static String statements(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private void putPolicy(String region, String user, String policy) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCEPTER, region, "iam"), user, "tagging", policy);
    }

    private static void assertRefused(Executable call) {
        assertEquals("UnauthorizedOperation",
                assertThrows(Ec2Exception.class, call).awsErrorDetails().errorCode());
    }
}
