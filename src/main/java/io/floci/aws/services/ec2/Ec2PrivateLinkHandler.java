package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.boolParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.booleanResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.endResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getFiltersList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.intParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.startResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.tagSetXml;

/** The wire shapes of the VPC endpoint service operations, reached through {@link Ec2QueryHandler}. */
class Ec2PrivateLinkHandler {

    private static final Set<String> SERVICE_FILTERS = Set.of("service-name", "service-id", "service-state",
            "supported-ip-address-types", "tag-key");
    private static final Set<String> PERMISSION_FILTERS = Set.of("principal", "principal-type");
    /** The largest MaxResults of the EC2 listings that accept 1 to 1000. */
    static final int MAX_PAGE = 1000;
    private static final String STATE = "Available";

    private final Ec2PrivateLinkService privateLink;
    private final Ec2Service ec2;

    Ec2PrivateLinkHandler(Ec2PrivateLinkService privateLink, Ec2Service ec2) {
        this.privateLink = privateLink;
        this.ec2 = ec2;
    }

    Response create(MultivaluedMap<String, String> p, String region, List<Tag> tags) {
        Ec2QueryHandler.checkDryRun(p);
        VpcEndpointServiceConfiguration created = privateLink.create(region, new Ec2PrivateLinkService.CreateRequest(
                boolParam(p, "AcceptanceRequired"), p.getFirst("PrivateDnsName"),
                getList(p, "NetworkLoadBalancerArn"), getList(p, "GatewayLoadBalancerArn"),
                getList(p, "SupportedIpAddressType"), getList(p, "SupportedRegion"), p.getFirst("ClientToken")), tags);
        XmlBuilder xml = startResponse("CreateVpcEndpointServiceConfiguration").start("serviceConfiguration");
        configuration(xml, created, region, ec2.resourceTags(region, created.serviceId()));
        xml.end("serviceConfiguration");
        if (created.clientToken() != null) {
            xml.elem("clientToken", created.clientToken());
        }
        return endResponse(xml, "CreateVpcEndpointServiceConfiguration");
    }

    Response describe(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(), SERVICE_FILTERS,
                "InvalidFilter");
        List<VpcEndpointServiceConfiguration> matching = privateLink.describe(region, getList(p, "ServiceId")).stream()
                .filter(service -> filters.stream().allMatch(filter -> matches(region, service,
                        filter.getKey(), filter.getValue())))
                .toList();
        PaginatedResult<VpcEndpointServiceConfiguration> page = page(p, matching,
                VpcEndpointServiceConfiguration::serviceId);
        XmlBuilder xml = startResponse("DescribeVpcEndpointServiceConfigurations").start("serviceConfigurationSet");
        for (VpcEndpointServiceConfiguration service : page.items()) {
            xml.start("item");
            configuration(xml, service, region, ec2.resourceTags(region, service.serviceId()));
            xml.end("item");
        }
        xml.end("serviceConfigurationSet");
        if (page.nextToken() != null) {
            xml.elem("nextToken", page.nextToken());
        }
        return endResponse(xml, "DescribeVpcEndpointServiceConfigurations");
    }

    Response modify(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        privateLink.modify(region, p.getFirst("ServiceId"), new Ec2PrivateLinkService.Change(
                boolParam(p, "AcceptanceRequired"), p.getFirst("PrivateDnsName"),
                Boolean.TRUE.equals(boolParam(p, "RemovePrivateDnsName")),
                getList(p, "AddNetworkLoadBalancerArn"), getList(p, "RemoveNetworkLoadBalancerArn"),
                getList(p, "AddGatewayLoadBalancerArn"), getList(p, "RemoveGatewayLoadBalancerArn"),
                getList(p, "AddSupportedIpAddressType"), getList(p, "RemoveSupportedIpAddressType"),
                getList(p, "AddSupportedRegion"), getList(p, "RemoveSupportedRegion")));
        return booleanResponse("ModifyVpcEndpointServiceConfiguration");
    }

    Response delete(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        List<String> missing = privateLink.delete(region, getList(p, "ServiceId"));
        XmlBuilder xml = startResponse("DeleteVpcEndpointServiceConfigurations").start("unsuccessful");
        for (String serviceId : missing) {
            xml.start("item")
                    .start("error")
                    .elem("code", "InvalidVpcEndpointServiceId.NotFound")
                    .elem("message", "The VpcEndpointService Id '" + serviceId + "' does not exist")
                    .end("error")
                    .elem("resourceId", serviceId)
                    .end("item");
        }
        xml.end("unsuccessful");
        return endResponse(xml, "DeleteVpcEndpointServiceConfigurations");
    }

    Response describePermissions(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        String serviceId = p.getFirst("ServiceId");
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(), PERMISSION_FILTERS,
                "InvalidFilter");
        List<Map.Entry<String, String>> matching = privateLink.allowedPrincipals(region, serviceId)
                .entrySet().stream()
                .filter(permission -> filters.stream().allMatch(filter -> Ec2Service.matchesFilterValue(
                        filter.getValue(), "principal".equals(filter.getKey()) ? permission.getKey()
                                : Ec2PrivateLinkService.principalType(permission.getKey()))))
                .sorted(Map.Entry.comparingByKey())
                .toList();
        PaginatedResult<Map.Entry<String, String>> page = page(p, matching, Map.Entry::getKey);
        XmlBuilder xml = startResponse("DescribeVpcEndpointServicePermissions").start("allowedPrincipals");
        page.items().forEach(permission -> permission(xml, serviceId, permission.getKey(), permission.getValue()));
        xml.end("allowedPrincipals");
        if (page.nextToken() != null) {
            xml.elem("nextToken", page.nextToken());
        }
        return endResponse(xml, "DescribeVpcEndpointServicePermissions");
    }

    Response modifyPermissions(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        String serviceId = p.getFirst("ServiceId");
        Map<String, String> added = privateLink.modifyPermissions(region, serviceId,
                getList(p, "AddAllowedPrincipals"), getList(p, "RemoveAllowedPrincipals"));
        XmlBuilder xml = startResponse("ModifyVpcEndpointServicePermissions").start("addedPrincipalSet");
        added.forEach((principal, permissionId) -> permission(xml, serviceId, principal, permissionId));
        xml.end("addedPrincipalSet").elem("return", "true");
        return endResponse(xml, "ModifyVpcEndpointServicePermissions");
    }

    private boolean matches(String region, VpcEndpointServiceConfiguration service, String filter,
                            List<String> values) {
        return switch (filter) {
            case "service-name" -> Ec2Service.matchesFilterValue(values,
                    Ec2PrivateLinkService.serviceName(region, service.serviceId()));
            case "service-id" -> Ec2Service.matchesFilterValue(values, service.serviceId());
            case "service-state" -> Ec2Service.matchesFilterValue(values, STATE);
            case "supported-ip-address-types" -> service.supportedIpAddressTypes().stream()
                    .anyMatch(type -> Ec2Service.matchesFilterValue(values, type));
            default -> Ec2Service.matchesTagFilter(ec2.resourceTags(region, service.serviceId()), filter, values,
                    Ec2Service::matchesFilterValue);
        };
    }

    private void configuration(XmlBuilder xml, VpcEndpointServiceConfiguration service, String region,
                               List<Tag> tags) {
        String serviceId = service.serviceId();
        List<String> zones = privateLink.availabilityZones(region, service);
        xml.start("serviceType").start("item")
                .elem("serviceType", service.gatewayLoadBalancerArns().isEmpty() ? "Interface" : "GatewayLoadBalancer")
                .end("item").end("serviceType")
                .elem("serviceId", serviceId)
                .elem("serviceName", Ec2PrivateLinkService.serviceName(region, serviceId))
                .elem("serviceState", STATE);
        items(xml, "availabilityZoneIdSet",
                zones.stream().map(zone -> AvailabilityZoneIds.forZoneName(region, zone)).toList());
        items(xml, "availabilityZoneSet", zones);
        xml.elem("acceptanceRequired", service.acceptanceRequired())
                .elem("managesVpcEndpoints", false);
        items(xml, "networkLoadBalancerArnSet", service.networkLoadBalancerArns());
        items(xml, "gatewayLoadBalancerArnSet", service.gatewayLoadBalancerArns());
        items(xml, "supportedIpAddressTypeSet", service.supportedIpAddressTypes());
        items(xml, "baseEndpointDnsNameSet", List.of(Ec2PrivateLinkService.baseEndpointDnsName(region, serviceId)));
        if (service.privateDnsName() != null) {
            xml.elem("privateDnsName", service.privateDnsName())
                    .start("privateDnsNameConfiguration")
                    .elem("state", "pendingVerification")
                    .elem("type", "TXT")
                    .elem("value", service.privateDnsVerificationValue())
                    .elem("name", service.privateDnsVerificationName())
                    .end("privateDnsNameConfiguration");
        }
        xml.start("supportedRegionSet");
        for (String supported : service.supportedRegions()) {
            xml.start("item").elem("region", supported).elem("serviceState", STATE).end("item");
        }
        xml.end("supportedRegionSet").raw(tagSetXml(tags));
    }

    private static void permission(XmlBuilder xml, String serviceId, String principal, String permissionId) {
        xml.start("item")
                .elem("principalType", Ec2PrivateLinkService.principalType(principal))
                .elem("principal", principal)
                .elem("servicePermissionId", permissionId)
                .elem("serviceId", serviceId)
                .end("item");
    }

    private static <T> PaginatedResult<T> page(MultivaluedMap<String, String> p, List<T> items,
                                               Function<T, String> cursorOf) {
        return Pagination.paginate(items, cursorOf, intParam(p, "MaxResults"), p.getFirst("NextToken"), MAX_PAGE,
                "InvalidParameterValue");
    }

    private static void items(XmlBuilder xml, String element, List<String> values) {
        xml.start(element);
        values.forEach(value -> xml.elem("item", value));
        xml.end(element);
    }
}
