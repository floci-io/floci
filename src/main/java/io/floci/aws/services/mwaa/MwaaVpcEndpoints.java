package io.floci.aws.services.mwaa;

import io.floci.aws.services.ec2.Ec2PrivateLinkService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.NetworkConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * The VPC endpoints of an environment whose {@code EndpointManagement} is {@code CUSTOMER}: Amazon MWAA names an
 * endpoint service for its database, and one for its web server when that is private, and waits for the customer to
 * create an interface endpoint to each, as the user guide's "Managing your own Amazon VPC endpoints" describes.
 */
@ApplicationScoped
public class MwaaVpcEndpoints {

    static final String SERVICE = "SERVICE";
    private static final String CUSTOMER = "CUSTOMER";
    private static final String PRIVATE_WEB_SERVER = "PRIVATE_ONLY";

    private final Ec2Service ec2Service;

    @Inject
    public MwaaVpcEndpoints(Ec2Service ec2Service) {
        this.ec2Service = ec2Service;
    }

    static boolean areCustomers(Environment environment) {
        return CUSTOMER.equals(environment.getEndpointManagement());
    }

    /** Gives the environment the endpoint services it has none of yet, and takes a public web server's away. */
    static void nameServices(Environment environment, String region) {
        if (!areCustomers(environment)) {
            return;
        }
        if (environment.getDatabaseVpcEndpointService() == null) {
            environment.setDatabaseVpcEndpointService(Ec2PrivateLinkService.newServiceName(region));
        }
        if (!PRIVATE_WEB_SERVER.equals(environment.getWebserverAccessMode())) {
            environment.setWebserverVpcEndpointService(null);
        } else if (environment.getWebserverVpcEndpointService() == null) {
            environment.setWebserverVpcEndpointService(Ec2PrivateLinkService.newServiceName(region));
        }
    }

    /**
     * Whether each of its services has an available interface endpoint in the environment's subnets, which none has
     * for an environment that names no subnets.
     */
    boolean areCreated(Environment environment, String region) {
        NetworkConfiguration network = environment.getNetworkConfiguration();
        List<String> subnetIds = network == null ? null : network.getSubnetIds();
        if (subnetIds == null || subnetIds.isEmpty()) {
            return false;
        }
        return Stream.of(environment.getDatabaseVpcEndpointService(), environment.getWebserverVpcEndpointService())
                .filter(Objects::nonNull)
                .allMatch(service -> ec2Service.interfaceEndpointsTo(region, service).stream()
                        .anyMatch(endpoint -> "available".equals(endpoint.getState())
                                && endpoint.getSubnetIds().containsAll(subnetIds)));
    }
}
