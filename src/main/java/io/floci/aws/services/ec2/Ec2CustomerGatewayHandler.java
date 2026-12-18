package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.ec2.model.CustomerGateway;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.booleanResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.endResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getFiltersList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.intParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.startResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.tagSetXml;

/** The wire shapes of the customer gateway operations, reached through {@link Ec2QueryHandler}. */
class Ec2CustomerGatewayHandler {

    private static final Set<String> FILTERS = Set.of("bgp-asn", "customer-gateway-id", "ip-address", "state",
            "type", "tag-key");

    private final Ec2CustomerGatewayService gateways;
    private final Ec2Service ec2;

    Ec2CustomerGatewayHandler(Ec2CustomerGatewayService gateways, Ec2Service ec2) {
        this.gateways = gateways;
        this.ec2 = ec2;
    }

    Response create(MultivaluedMap<String, String> p, String region, List<Tag> tags) {
        Ec2QueryHandler.checkDryRun(p, "Type");
        String ipAddress = p.getFirst("IpAddress") != null ? p.getFirst("IpAddress") : p.getFirst("PublicIp");
        CustomerGateway created = gateways.create(region, new Ec2CustomerGatewayService.CreateRequest(
                p.getFirst("Type"), ipAddress, intParam(p, "BgpAsn"), longParam(p, "BgpAsnExtended"),
                p.getFirst("CertificateArn"), p.getFirst("DeviceName")), tags);
        XmlBuilder xml = startResponse("CreateCustomerGateway").start("customerGateway");
        gateway(xml, created, ec2.resourceTags(region, created.customerGatewayId()), false);
        xml.end("customerGateway");
        return endResponse(xml, "CreateCustomerGateway");
    }

    Response describe(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(), FILTERS);
        List<CustomerGateway> matching = gateways.describe(region, getList(p, "CustomerGatewayId")).stream()
                .filter(gateway -> filters.stream().allMatch(filter -> matches(region, gateway,
                        filter.getKey(), filter.getValue())))
                .toList();
        XmlBuilder xml = startResponse("DescribeCustomerGateways").start("customerGatewaySet");
        for (CustomerGateway gateway : matching) {
            xml.start("item");
            gateway(xml, gateway, ec2.resourceTags(region, gateway.customerGatewayId()), true);
            xml.end("item");
        }
        xml.end("customerGatewaySet");
        return endResponse(xml, "DescribeCustomerGateways");
    }

    Response delete(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "CustomerGatewayId");
        String customerGatewayId = p.getFirst("CustomerGatewayId");
        if (customerGatewayId == null || customerGatewayId.isBlank()) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter CustomerGatewayId", 400);
        }
        gateways.delete(region, customerGatewayId);
        return booleanResponse("DeleteCustomerGateway");
    }

    private boolean matches(String region, CustomerGateway gateway, String filter, List<String> values) {
        return switch (filter) {
            case "bgp-asn" -> Ec2Service.matchesFilterValue(values, asn(gateway));
            case "customer-gateway-id" -> Ec2Service.matchesFilterValue(values, gateway.customerGatewayId());
            case "ip-address" -> gateway.ipAddress() != null
                    && Ec2Service.matchesFilterValue(values, gateway.ipAddress());
            case "state" -> Ec2Service.matchesFilterValue(values, gateway.state());
            case "type" -> Ec2Service.matchesFilterValue(values, gateway.type());
            default -> Ec2Service.matchesTagFilter(ec2.resourceTags(region, gateway.customerGatewayId()), filter,
                    values, Ec2Service::matchesFilterValue);
        };
    }

    /** The ASN the bgp-asn filter compares, whichever of the two members holds it. */
    private static String asn(CustomerGateway gateway) {
        return gateway.bgpAsn() != null ? gateway.bgpAsn().toString() : String.valueOf(gateway.bgpAsnExtended());
    }

    /**
     * One member only: AWS returns bgpAsn or bgpAsnExtended, whichever the gateway was created with.
     * {@code certificatePinning} is in AWS's Describe answer but not its Create answer.
     */
    private static void gateway(XmlBuilder xml, CustomerGateway gateway, List<Tag> tags, boolean described) {
        xml.elem("customerGatewayId", gateway.customerGatewayId())
                .elem("state", gateway.state())
                .elem("type", gateway.type());
        if (gateway.ipAddress() != null) {
            xml.elem("ipAddress", gateway.ipAddress());
        }
        if (gateway.bgpAsn() != null) {
            xml.elem("bgpAsn", gateway.bgpAsn().toString());
        }
        if (gateway.bgpAsnExtended() != null) {
            xml.elem("bgpAsnExtended", gateway.bgpAsnExtended().toString());
        }
        if (gateway.certificateArn() != null) {
            xml.elem("certificateArn", gateway.certificateArn());
        }
        if (gateway.deviceName() != null) {
            xml.elem("deviceName", gateway.deviceName());
        }
        if (described) {
            xml.elem("certificatePinning", "false");
        }
        xml.raw(tagSetXml(tags));
    }

    private static Long longParam(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " is not a valid integer.", 400);
        }
    }
}
