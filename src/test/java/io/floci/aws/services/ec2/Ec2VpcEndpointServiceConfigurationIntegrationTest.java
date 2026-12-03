package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AllowedPrincipal;
import software.amazon.awssdk.services.ec2.model.CreateVpcEndpointServiceConfigurationResponse;
import software.amazon.awssdk.services.ec2.model.DeleteVpcEndpointServiceConfigurationsResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.PrincipalType;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.ServiceConfiguration;
import software.amazon.awssdk.services.ec2.model.ServiceDetail;
import software.amazon.awssdk.services.ec2.model.ServiceState;
import software.amazon.awssdk.services.ec2.model.ServiceType;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagDescription;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerSchemeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;

import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** VPC endpoint service configurations, driven by the AWS SDK. Each test uses its own account. */
@QuarkusTest
class Ec2VpcEndpointServiceConfigurationIntegrationTest {

    @Test
    void aServiceBackedByANetworkLoadBalancerIsCreatedDiscoveredAndDeleted() {
        String account = "111100000401";
        try (Ec2Client ec2 = ec2(account); ElasticLoadBalancingV2Client elb = elb(account)) {
            String loadBalancer = loadBalancer(ec2, elb, "private-api", LoadBalancerTypeEnum.NETWORK);

            CreateVpcEndpointServiceConfigurationResponse created = ec2.createVpcEndpointServiceConfiguration(r -> r
                    .networkLoadBalancerArns(loadBalancer).clientToken("token-1")
                    .tagSpecifications(t -> t.resourceType(ResourceType.VPC_ENDPOINT_SERVICE)
                            .tags(Tag.builder().key("team").value("payments").build())));
            ServiceConfiguration service = created.serviceConfiguration();
            assertTrue(service.serviceId().startsWith("vpce-svc-"), service.serviceId());
            assertEquals("com.amazonaws.vpce.us-east-1." + service.serviceId(), service.serviceName());
            assertEquals(ServiceState.AVAILABLE, service.serviceState());
            assertTrue(service.acceptanceRequired());
            assertEquals(List.of(loadBalancer), service.networkLoadBalancerArns());
            assertEquals(List.of("us-east-1a", "us-east-1b"), service.availabilityZones());
            assertEquals(ServiceType.INTERFACE, service.serviceType().get(0).serviceType());
            assertEquals(service.serviceId(), ec2.createVpcEndpointServiceConfiguration(r -> r
                    .networkLoadBalancerArns(loadBalancer).clientToken("token-1")).serviceConfiguration().serviceId());

            assertEquals(List.of(service.serviceId()), ec2.describeVpcEndpointServiceConfigurations(r -> r
                    .filters(Filter.builder().name("tag:team").values("payments").build()))
                    .serviceConfigurations().stream().map(ServiceConfiguration::serviceId).toList());

            ServiceDetail discovered = ec2.describeVpcEndpointServices(r -> r.serviceNames(service.serviceName()))
                    .serviceDetails().get(0);
            assertEquals(service.serviceId(), discovered.serviceId());
            assertEquals(account, discovered.owner());
            assertTrue(discovered.acceptanceRequired());
            assertTrue(ec2.describeVpcEndpointServices(r -> { }).serviceNames().contains(service.serviceName()));

            ec2.modifyVpcEndpointServiceConfiguration(r -> r.serviceId(service.serviceId()).acceptanceRequired(false)
                    .privateDnsName("api.example.com").addSupportedIpAddressTypes("ipv6"));
            ServiceConfiguration modified = describe(ec2, service.serviceId());
            assertFalse(modified.acceptanceRequired());
            assertEquals(List.of("ipv4", "ipv6"), modified.supportedIpAddressTypesAsStrings());
            assertEquals("api.example.com", modified.privateDnsName());
            assertEquals("TXT", modified.privateDnsNameConfiguration().type());

            DeleteVpcEndpointServiceConfigurationsResponse deleted = ec2.deleteVpcEndpointServiceConfigurations(
                    r -> r.serviceIds(service.serviceId(), "vpce-svc-0000000000000000f"));
            assertEquals(List.of("vpce-svc-0000000000000000f"),
                    deleted.unsuccessful().stream().map(item -> item.resourceId()).toList());
            Ec2Exception missing = assertThrows(Ec2Exception.class, () -> describe(ec2, service.serviceId()));
            assertEquals("InvalidVpcEndpointServiceId.NotFound", missing.awsErrorDetails().errorCode());
        }
    }

    @Test
    void allowedPrincipalsAreRecordedAndRemoved() {
        String account = "111100000402";
        String root = "arn:aws:iam::222200000000:root";
        try (Ec2Client ec2 = ec2(account); ElasticLoadBalancingV2Client elb = elb(account)) {
            String loadBalancer = loadBalancer(ec2, elb, "consumers", LoadBalancerTypeEnum.NETWORK);
            String serviceId = ec2.createVpcEndpointServiceConfiguration(r -> r.networkLoadBalancerArns(loadBalancer))
                    .serviceConfiguration().serviceId();
            assertEquals(List.of(), ec2.describeVpcEndpointServicePermissions(r -> r.serviceId(serviceId))
                    .allowedPrincipals());

            ec2.modifyVpcEndpointServicePermissions(r -> r.serviceId(serviceId).addAllowedPrincipals(root, "*"));
            List<AllowedPrincipal> allowed = ec2.describeVpcEndpointServicePermissions(r -> r.serviceId(serviceId))
                    .allowedPrincipals();
            assertEquals(List.of("*", root), allowed.stream().map(AllowedPrincipal::principal).toList());
            assertEquals(List.of(PrincipalType.ALL, PrincipalType.ACCOUNT),
                    allowed.stream().map(AllowedPrincipal::principalType).toList());

            ec2.modifyVpcEndpointServicePermissions(r -> r.serviceId(serviceId).removeAllowedPrincipals("*"));
            assertEquals(List.of(root), ec2.describeVpcEndpointServicePermissions(r -> r.serviceId(serviceId))
                    .allowedPrincipals().stream().map(AllowedPrincipal::principal).toList());
        }
    }

    @Test
    void theTwoNotFoundAnswersAreWordedAsAwsWordsThem() {
        try (Ec2Client ec2 = ec2("111100000404")) {
            String unknown = "vpce-svc-0000000000000000f";

            Ec2Exception configuration = assertThrows(Ec2Exception.class, () -> describe(ec2, unknown));
            assertEquals("The VpcEndpointService Id '" + unknown + "' does not exist",
                    configuration.awsErrorDetails().errorMessage());
            Ec2Exception permissions = assertThrows(Ec2Exception.class,
                    () -> ec2.describeVpcEndpointServicePermissions(r -> r.serviceId(unknown)));
            assertEquals("InvalidVpcEndpointServiceId.NotFound", permissions.awsErrorDetails().errorCode());
            assertEquals("The vpc-endpoint-service ID '" + unknown + "' does not exist",
                    permissions.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void tagsOfAServiceAreDescribedAsVpcEndpointService() {
        String account = "111100000405";
        try (Ec2Client ec2 = ec2(account); ElasticLoadBalancingV2Client elb = elb(account)) {
            String loadBalancer = loadBalancer(ec2, elb, "tagged", LoadBalancerTypeEnum.NETWORK);
            String serviceId = ec2.createVpcEndpointServiceConfiguration(r -> r.networkLoadBalancerArns(loadBalancer))
                    .serviceConfiguration().serviceId();
            ec2.createTags(r -> r.resources(serviceId).tags(Tag.builder().key("team").value("edge").build()));

            List<TagDescription> tags = ec2.describeTags(r -> r.filters(
                    Filter.builder().name("resource-type").values("vpc-endpoint-service").build())).tags();
            assertEquals(List.of(serviceId), tags.stream().map(TagDescription::resourceId).toList());
            assertEquals(ResourceType.VPC_ENDPOINT_SERVICE, tags.get(0).resourceType());
        }
    }

    @Test
    void theLoadBalancersMustExistAndBeOfTheRightKind() {
        String account = "111100000403";
        try (Ec2Client ec2 = ec2(account); ElasticLoadBalancingV2Client elb = elb(account)) {
            String application = loadBalancer(ec2, elb, "web", LoadBalancerTypeEnum.APPLICATION);

            Ec2Exception wrongKind = assertThrows(Ec2Exception.class,
                    () -> ec2.createVpcEndpointServiceConfiguration(r -> r.networkLoadBalancerArns(application)));
            assertEquals("InvalidNetworkLoadBalancerArn.Malformed", wrongKind.awsErrorDetails().errorCode());
            assertEquals("", Objects.requireNonNullElse(wrongKind.awsErrorDetails().errorMessage(), ""));
            Ec2Exception unknown = assertThrows(Ec2Exception.class, () -> ec2.createVpcEndpointServiceConfiguration(
                    r -> r.networkLoadBalancerArns(application.replace("web", "gone"))));
            assertEquals("InvalidParameter", unknown.awsErrorDetails().errorCode());
            assertThrows(Ec2Exception.class, () -> ec2.createVpcEndpointServiceConfiguration(r -> { }));
            assertEquals(List.of(), ec2.describeVpcEndpointServiceConfigurations(r -> { }).serviceConfigurations());
        }
    }

    private static ServiceConfiguration describe(Ec2Client ec2, String serviceId) {
        return ec2.describeVpcEndpointServiceConfigurations(r -> r.serviceIds(serviceId))
                .serviceConfigurations().get(0);
    }

    private static String loadBalancer(Ec2Client ec2, ElasticLoadBalancingV2Client elb, String name,
                                       LoadBalancerTypeEnum type) {
        String vpc = ec2.createVpc(r -> r.cidrBlock("10.88.0.0/16")).vpc().vpcId();
        String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.88.1.0/24")
                .availabilityZone("us-east-1a")).subnet().subnetId();
        String other = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.88.2.0/24")
                .availabilityZone("us-east-1b")).subnet().subnetId();
        return elb.createLoadBalancer(r -> r.name(name).type(type).scheme(LoadBalancerSchemeEnum.INTERNAL)
                .subnets(subnet, other)).loadBalancers().get(0).loadBalancerArn();
    }

    private static Ec2Client ec2(String account) {
        return AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
    }

    private static ElasticLoadBalancingV2Client elb(String account) {
        return AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), account, Region.US_EAST_1);
    }
}
