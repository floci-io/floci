package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.CustomerGateway;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.net.InetAddress;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static io.floci.aws.services.ec2.Ec2Ids.randomHex;

/**
 * Site-to-Site VPN customer gateways. A record of the customer's device: no VPN connection uses
 * one, so DeleteCustomerGateway never refuses, and a gateway is {@code available} from creation.
 * A deleted gateway stays, in the {@code deleted} state and without its tags, as AWS keeps it: Describe
 * still answers it and a second delete succeeds. Floci keeps it until the emulator is reset.
 */
@ApplicationScoped
public class Ec2CustomerGatewayService implements Ec2TaggableResourceProvider {

    static final String TYPE_IPSEC_1 = "ipsec.1";
    static final int DEFAULT_BGP_ASN = 65000;
    private static final String ID_PREFIX = "cgw-";
    private static final long MAX_BGP_ASN = Integer.MAX_VALUE;
    private static final long MIN_BGP_ASN_EXTENDED = MAX_BGP_ASN + 1;
    private static final long MAX_BGP_ASN_EXTENDED = 4_294_967_295L;
    private static final int MAX_DEVICE_NAME_LENGTH = 255;

    private final StorageBackend<String, CustomerGateway> gateways;
    private final Ec2Service ec2;

    @Inject
    public Ec2CustomerGatewayService(StorageFactory storageFactory, Ec2Service ec2) {
        this(storageFactory.create("ec2", "ec2-customer-gateways.json",
                new TypeReference<Map<String, CustomerGateway>>() {}), ec2);
    }

    Ec2CustomerGatewayService(StorageBackend<String, CustomerGateway> gateways, Ec2Service ec2) {
        this.gateways = gateways;
        this.ec2 = ec2;
    }

    /**
     * What CreateCustomerGateway takes. {@code ipAddress} is IpAddress, or the deprecated PublicIp. A blank
     * {@code certificateArn} names no certificate, so it is absent rather than standing in for the address.
     */
    public record CreateRequest(String type, String ipAddress, Integer bgpAsn, Long bgpAsnExtended,
                                String certificateArn, String deviceName) {
        public CreateRequest {
            if (certificateArn != null && certificateArn.isBlank()) {
                certificateArn = null;
            }
        }
    }

    /**
     * Creates a gateway, or returns the one an identical request created: AWS creates a second gateway
     * with the same type, address and ASN only when the device name differs.
     */
    public synchronized CustomerGateway create(String region, CreateRequest request, List<Tag> tags) {
        if (request.type() == null || request.type().isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter Type", 400);
        }
        if (!TYPE_IPSEC_1.equals(request.type())) {
            throw new AwsException("InvalidParameterValue",
                    "Value (" + request.type() + ") for parameter type is invalid. Valid value: " + TYPE_IPSEC_1, 400);
        }
        if (request.bgpAsn() != null && request.bgpAsnExtended() != null) {
            throw new AwsException("InvalidParameterCombination",
                    "BgpAsn and BgpAsnExtended cannot both be specified.", 400);
        }
        if (request.bgpAsn() != null && request.bgpAsn() < 1) {
            throw invalid("Value (" + request.bgpAsn() + ") for parameter bgpAsn is invalid. Invalid Format.");
        }
        if (request.bgpAsnExtended() != null && (request.bgpAsnExtended() < MIN_BGP_ASN_EXTENDED
                || request.bgpAsnExtended() > MAX_BGP_ASN_EXTENDED)) {
            throw invalid("Value (" + request.bgpAsnExtended() + ") for parameter BgpAsnExtended is invalid. "
                    + "Valid values: " + MIN_BGP_ASN_EXTENDED + " to " + MAX_BGP_ASN_EXTENDED);
        }
        if (request.ipAddress() == null && request.certificateArn() == null) {
            throw new AwsException("MissingParameter", "The request must contain the parameter IpAddress", 400);
        }
        if (request.ipAddress() != null && !isIpLiteral(request.ipAddress())) {
            throw invalid("Value (" + request.ipAddress() + ") for parameter IpAddress is invalid.");
        }
        if (request.deviceName() != null && request.deviceName().length() > MAX_DEVICE_NAME_LENGTH) {
            throw invalid("The device name must be at most " + MAX_DEVICE_NAME_LENGTH + " characters.");
        }

        Integer bgpAsn = request.bgpAsn() == null && request.bgpAsnExtended() == null
                ? Integer.valueOf(DEFAULT_BGP_ASN) : request.bgpAsn();
        Optional<CustomerGateway> identical = all(region).stream()
                .filter(gateway -> !gateway.isDeleted()
                        && Objects.equals(gateway.type(), request.type())
                        && Objects.equals(gateway.ipAddress(), request.ipAddress())
                        && Objects.equals(gateway.bgpAsn(), bgpAsn)
                        && Objects.equals(gateway.bgpAsnExtended(), request.bgpAsnExtended())
                        && Objects.equals(gateway.certificateArn(), request.certificateArn())
                        && Objects.equals(gateway.deviceName(), request.deviceName()))
                .findFirst();
        if (identical.isPresent()) {
            return identical.get();
        }

        CustomerGateway created = new CustomerGateway(ID_PREFIX + randomHex(17), CustomerGateway.AVAILABLE, request.type(),
                request.ipAddress(), bgpAsn, request.bgpAsnExtended(), request.certificateArn(), request.deviceName());
        // Stored before it is tagged, because CreateTags requires the gateway; a refused tag
        // removes it again, so the failed request leaves nothing behind.
        String storeKey = key(region, created.customerGatewayId());
        gateways.put(storeKey, created);
        if (!tags.isEmpty()) {
            try {
                ec2.createTags(region, List.of(created.customerGatewayId()), tags);
            } catch (RuntimeException refused) {
                gateways.delete(storeKey);
                throw refused;
            }
        }
        return created;
    }

    @Override
    public String resourceIdPrefix() {
        return ID_PREFIX.substring(0, ID_PREFIX.length() - 1);
    }

    /** A deleted gateway is not found here, as Floci's other deleted EC2 resources are not taggable. */
    @Override
    public void requireResource(String region, String resourceId) {
        if (require(region, resourceId).isDeleted()) {
            throw notFound(resourceId);
        }
    }

    /** All gateways of the region, deleted ones included, or the named ones; an id that names nothing fails the call. */
    public List<CustomerGateway> describe(String region, List<String> customerGatewayIds) {
        if (customerGatewayIds.isEmpty()) {
            return all(region);
        }
        return customerGatewayIds.stream().distinct().map(id -> require(region, id)).toList();
    }

    /** Marks the gateway deleted and drops its tags; deleting a deleted gateway again succeeds and changes nothing. */
    public synchronized void delete(String region, String customerGatewayId) {
        CustomerGateway gateway = require(region, customerGatewayId);
        if (gateway.isDeleted()) {
            return;
        }
        ec2.deleteTags(region, List.of(customerGatewayId), List.of());
        gateways.put(key(region, customerGatewayId), gateway.asDeleted());
    }

    private CustomerGateway require(String region, String customerGatewayId) {
        return gateways.get(key(region, customerGatewayId)).orElseThrow(() -> notFound(customerGatewayId));
    }

    private static AwsException notFound(String customerGatewayId) {
        return new AwsException("InvalidCustomerGatewayID.NotFound",
                "The customerGateway ID '" + customerGatewayId + "' does not exist", 400);
    }

    private List<CustomerGateway> all(String region) {
        String prefix = key(region, "");
        return gateways.scan(storeKey -> storeKey.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(CustomerGateway::customerGatewayId))
                .toList();
    }

    /** An IPv4 or IPv6 address literal; never a host name, so this does no DNS lookup. */
    private static boolean isIpLiteral(String value) {
        try {
            InetAddress.ofLiteral(value);
            return true;
        } catch (IllegalArgumentException notALiteral) {
            return false;
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }

    private static String key(String region, String customerGatewayId) {
        return region + "::" + customerGatewayId;
    }
}
