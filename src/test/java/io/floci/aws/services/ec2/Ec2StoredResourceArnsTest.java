package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.core.xml.XmlParser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.ok;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * The resource a request names by a member EC2 finds it by, as the records the request-resources table gives
 * ({@code findRecords}) hold what the member names, each listing served by EC2's handler in the caller's account: an
 * attachment's instance and interface, the subnet a network ACL association or a subnet's own CIDR association
 * names, the instance an IAM instance profile association names, and a launch template or a security group by its
 * name. Nothing for a value EC2 holds nothing under, or another account's.
 */
class Ec2StoredResourceArnsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String STRANGER = "111111111111";
    private static final String IMAGE = "ami-0abcdef1234567890";

    private final RequestContext context = new RequestContext();
    private final Ec2Service service = Ec2ServiceFixtures.mockModeService(context, null);
    private final Ec2QueryHandler handler = queryHandler(service);
    private final Ec2StoredResourceArns reader = new Ec2StoredResourceArns(service, callersResolver(),
            Ec2ServiceFixtures.resolving(handler), Ec2ServiceFixtures.outsideRequest());

    Ec2StoredResourceArnsTest() {
        context.setAccountId(ACCOUNT);
    }

    @Test
    void anAttachmentFindsTheInstanceAndTheInterfaceItJoins() {
        String subnet = first(ok(handler, "DescribeSubnets"), "subnetId");
        String instance = launch(subnet);
        String eni = first(ok(handler, "CreateNetworkInterface", "SubnetId", subnet), "networkInterfaceId");
        String attachment = first(ok(handler, "AttachNetworkInterface", "NetworkInterfaceId", eni,
                "InstanceId", instance, "DeviceIndex", "1"), "attachmentId");

        assertEquals(Optional.of(arn("instance/" + instance)), find("instance", "AttachmentId", attachment));
        assertEquals(Optional.of(arn("network-interface/" + eni)),
                find("network-interface", "AttachmentId", attachment));
        assertEquals(Optional.empty(), find("instance", "AttachmentId", "eni-attach-0missing"));
        // Read, not detached.
        assertEquals(attachment, first(ok(handler, "DescribeNetworkInterfaces", "NetworkInterfaceId.1", eni),
                "attachmentId"));
        context.setAccountId(STRANGER);
        assertEquals(Optional.empty(), find("network-interface", "AttachmentId", attachment));
        assertEquals(Optional.empty(), find("instance", "AttachmentId", attachment));
    }

    @Test
    void anAclAssociationFindsItsSubnetAndASubnetsOwnCidrAssociationFindsIt() {
        String vpc = first(ok(handler, "CreateVpc", "CidrBlock", "10.1.0.0/16", "AmazonProvidedIpv6CidrBlock",
                "true"), "vpcId");
        String ipv6 = first(ok(handler, "DescribeVpcs", "VpcId.1", vpc), "ipv6CidrBlock");
        String created = ok(handler, "CreateSubnet", "VpcId", vpc, "CidrBlock", "10.1.1.0/24",
                "Ipv6CidrBlock", ipv6.replace("/56", "/64"));
        String subnet = first(created, "subnetId");
        String cidrAssociation = first(created, "associationId");
        String acls = ok(handler, "DescribeNetworkAcls", "Filter.1.Name", "association.subnet-id",
                "Filter.1.Value.1", subnet);
        String aclAssociation = first(acls, "networkAclAssociationId");

        assertEquals(Optional.of(arn("subnet/" + subnet)), find("subnet", "AssociationId", aclAssociation));
        assertEquals(Optional.of(arn("subnet/" + subnet)), find("subnet", "AssociationId", cidrAssociation));
        assertEquals(Optional.empty(), find("subnet", "AssociationId", "aclassoc-0missing"));
        assertTrue(reader.findByMembers("subnet", List.of("AssociationId"), List.of(aclAssociation), "eu-west-1")
                .isEmpty());
    }

    @Test
    void anInstanceProfileAssociationFindsItsInstance() {
        String instance = launch(first(ok(handler, "DescribeSubnets"), "subnetId"));
        held(instance).setIamInstanceProfileArn("arn:aws:iam::" + ACCOUNT + ":instance-profile/app");

        assertEquals(Optional.of(arn("instance/" + instance)), find("instance", "AssociationId",
                Ec2Service.iamInstanceProfileAssociationId(instance)));
        assertEquals(Optional.empty(), find("instance", "AssociationId", "iip-assoc-0missing"));
    }

    @Test
    void aLaunchTemplateOrASecurityGroupIsFoundByItsName() {
        String template = first(ok(handler, "CreateLaunchTemplate", "LaunchTemplateName", "web",
                "LaunchTemplateData.InstanceType", "t3.micro"), "launchTemplateId");
        String group = first(ok(handler, "CreateSecurityGroup", "GroupName", "web", "GroupDescription", "web"),
                "groupId");

        for (String member : List.of("LaunchTemplateName", "LaunchTemplate.LaunchTemplateName",
                "LaunchTemplateConfigs[].LaunchTemplateSpecification.LaunchTemplateName")) {
            assertEquals(Optional.of(arn("launch-template/" + template)), find("launch-template", member, "web"));
        }
        assertEquals(Optional.of(arn("security-group/" + group)), find("security-group", "GroupName", "web"));
        assertEquals(Optional.empty(), find("launch-template", "LaunchTemplateName", "absent"));
        // A member the table finds nothing by, or more than one value, finds nothing.
        assertEquals(Optional.empty(), find("launch-template", "LaunchTemplateId", template));
        assertTrue(reader.findByMembers("security-group", List.of("GroupName"), List.of("web", "web"), REGION)
                .isEmpty());
    }

    private Optional<String> find(String type, String member, String value) {
        return reader.findByMembers(type, List.of(member), List.of(value), REGION);
    }

    /** An instance launched into {@code subnet}, running. */
    private String launch(String subnet) {
        String instance = first(ok(handler, "RunInstances", "ImageId", IMAGE, "MinCount", "1", "MaxCount", "1",
                "SubnetId", subnet), "instanceId");
        held(instance).setState(InstanceState.running());
        return instance;
    }

    /** The instance as the caller's store holds it, which the test changes in place. */
    private Instance held(String instance) {
        return service.findInstanceForAccount(ACCOUNT, REGION, instance).orElseThrow();
    }

    /** The account of the request the test calls in, as {@link RegionResolver} reads it in one. */
    private RegionResolver callersResolver() {
        RegionResolver resolver = spy(new RegionResolver(REGION, ACCOUNT));
        doAnswer(call -> context.getAccountId()).when(resolver).getAccountId();
        return resolver;
    }

    private static String first(String xml, String element) {
        String value = XmlParser.extractFirst(xml, element, null);
        assertTrue(value != null && !value.isBlank(), element + " in " + xml);
        return value;
    }

    private static String arn(String resource) {
        return AwsArnUtils.Arn.of("ec2", REGION, ACCOUNT, resource).toString();
    }
}
