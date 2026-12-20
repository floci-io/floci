package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.FlowLogsResourceType;
import software.amazon.awssdk.services.ec2.model.LogDestinationType;
import software.amazon.awssdk.services.ec2.model.TrafficType;

import java.net.URI;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code CreateFlowLogs} is checked as {@code ec2:CreateFlowLogs} on each network interface it names, with that
 * interface's tags and keys, and on the flow log it makes ({@code vpc-flow-log/*}), which the Service Authorization
 * Reference stars as required, with none of theirs.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2CreateFlowLogsIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String PREFIX = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":";
    private static final String FLOW_LOGS = PREFIX + "vpc-flow-log/*";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aFlowLogIsCheckedOnTheFlowLogItMakesBesideItsInterface() throws Exception {
        try (Ec2Client admin = admin()) {
            String eni = networkInterface(admin, "a", "a");
            try {
                assertEquals("UnauthorizedOperation", flowLogs(allow(PREFIX + "network-interface/" + eni), eni));
                assertEquals("DryRunOperation",
                        flowLogs(allow(PREFIX + "network-interface/" + eni, FLOW_LOGS), eni));
            } finally {
                admin.deleteNetworkInterface(r -> r.networkInterfaceId(eni));
            }
        }
    }

    @Test
    void eachInterfaceIsStillCheckedWithItsOwnKeysBesideTheFlowLog() throws Exception {
        try (Ec2Client admin = admin()) {
            String first = networkInterface(admin, "a", "a");
            try {
                String second = networkInterface(admin, "b", "a");
                try {
                    String bySubnet = """
                            {"Version":"2012-10-17","Statement":[%s,%s,
                            {"Effect":"Allow","Action":"ec2:CreateFlowLogs","Resource":"%s"}]}
                            """.formatted(inSubnet(first, "a"), inSubnet(second, "b"), FLOW_LOGS);
                    assertEquals("DryRunOperation", flowLogs(bySubnet, first, second));
                    assertEquals("DryRunOperation", flowLogs(bySubnet, second, first));
                } finally {
                    admin.deleteNetworkInterface(r -> r.networkInterfaceId(second));
                }
            } finally {
                admin.deleteNetworkInterface(r -> r.networkInterfaceId(first));
            }
        }
    }

    @Test
    void theFlowLogHoldsNoneOfItsInterfacesTags() throws Exception {
        try (Ec2Client admin = admin()) {
            String eni = networkInterface(admin, "a", "a");
            try {
                // The reference gives `vpc-flow-log*` aws:RequestTag, aws:TagKeys and ec2:Region, no resource tag.
                assertEquals("UnauthorizedOperation", flowLogs("""
                        {"Version":"2012-10-17","Statement":[%s]}
                        """.formatted(onTeam("Allow", "*", "a")), eni));
                assertEquals("DryRunOperation", flowLogs("""
                        {"Version":"2012-10-17","Statement":[
                        {"Effect":"Allow","Action":"ec2:CreateFlowLogs","Resource":"*"},%s]}
                        """.formatted(onTeam("Deny", FLOW_LOGS, "a")), eni));
            } finally {
                admin.deleteNetworkInterface(r -> r.networkInterfaceId(eni));
            }
        }
    }

    private String flowLogs(String policy, String... interfaces) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "flow-logs-", "flow-logs", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            Ec2Exception error = assertThrows(Ec2Exception.class, () -> caller.createFlowLogs(r -> r
                    .dryRun(true)
                    .resourceType(FlowLogsResourceType.NETWORK_INTERFACE)
                    .resourceIds(interfaces)
                    .trafficType(TrafficType.ALL)
                    .logDestinationType(LogDestinationType.S3)
                    .logDestination("arn:aws:s3:::flow-logs-iam")));
            return error.awsErrorDetails().errorCode();
        }
    }

    private static String allow(String... resources) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CreateFlowLogs","Resource":%s}]}
                """.formatted(Arrays.stream(resources).map(resource -> "\"" + resource + "\"").toList());
    }

    /** A statement of {@code effect} on {@code resource} for a resource tagged {@code team} with {@code value}. */
    private static String onTeam(String effect, String resource, String value) {
        return """
                {"Effect":"%s","Action":"ec2:CreateFlowLogs","Resource":"%s",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"%s"}}}""".formatted(effect, resource, value);
    }

    /** Allows {@code ec2:CreateFlowLogs} on the interface {@code eni} in the default subnet of {@code zone}. */
    private static String inSubnet(String eni, String zone) {
        return """
                {"Effect":"Allow","Action":"ec2:CreateFlowLogs","Resource":"%s",
                "Condition":{"ArnLike":{"ec2:Subnet":"arn:aws:ec2:*:*:subnet/%s"}}}""".formatted(
                PREFIX + "network-interface/" + eni, Ec2Service.defaultSubnetId("us-east-1", zone, ACCOUNT));
    }

    private Ec2Client admin() {
        return AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
    }

    /** A network interface in the default subnet of {@code zone}, tagged {@code team} with {@code team}. */
    private static String networkInterface(Ec2Client admin, String zone, String team) {
        String eni = admin.createNetworkInterface(r -> r.subnetId(Ec2Service.defaultSubnetId("us-east-1", zone,
                ACCOUNT))).networkInterface().networkInterfaceId();
        try {
            admin.createTags(r -> r.resources(eni).tags(tag -> tag.key("team").value(team)));
        } catch (RuntimeException e) {
            admin.deleteNetworkInterface(r -> r.networkInterfaceId(eni));
            throw e;
        }
        return eni;
    }
}
