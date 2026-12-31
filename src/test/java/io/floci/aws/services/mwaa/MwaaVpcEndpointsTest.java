package io.floci.aws.services.mwaa;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.NetworkConfiguration;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The endpoint services of an environment and its customer's endpoints to them, against the real EC2 service. */
class MwaaVpcEndpointsTest {

    private static final String REGION = "us-east-1";
    /** WebserverVpcEndpointService's and DatabaseVpcEndpointService's pattern in the service model. */
    private static final String SERVICE_NAME =
            "([a-z.-]+)?com\\.amazonaws\\.vpce\\.[a-z0-9\\-]+\\.[a-zA-Z_0-9+=,.@\\-_/]+";

    private final Ec2Service ec2 = Ec2ServiceFixtures.mockModeService();
    private final MwaaVpcEndpoints endpoints = new MwaaVpcEndpoints(ec2);
    private final String vpcId = ec2.createVpc(REGION, "10.40.0.0/16", false).getVpcId();
    private final String first = subnet("10.40.1.0/24");
    private final String second = subnet("10.40.2.0/24");

    private String subnet(String cidrBlock) {
        return ec2.createSubnet(REGION, vpcId, cidrBlock, null).getSubnetId();
    }

    private Environment environment(String endpointManagement, String webserverAccessMode) {
        Environment environment = new Environment();
        environment.setName("etl");
        environment.setEndpointManagement(endpointManagement);
        environment.setWebserverAccessMode(webserverAccessMode);
        NetworkConfiguration network = new NetworkConfiguration();
        network.setSubnetIds(List.of(first, second));
        environment.setNetworkConfiguration(network);
        MwaaVpcEndpoints.nameServices(environment, REGION);
        return environment;
    }

    private void createEndpoint(String service, String type, List<String> subnetIds) {
        ec2.createVpcEndpoint(REGION, vpcId, service, type, List.of(), subnetIds, List.of(), null, null, List.of());
    }

    @Test
    void onlyAnEnvironmentWithCustomerManagedEndpointsHasEndpointServices() {
        Environment service = environment("SERVICE", "PRIVATE_ONLY");
        assertNull(service.getDatabaseVpcEndpointService());
        assertNull(service.getWebserverVpcEndpointService());

        Environment publicWeb = environment("CUSTOMER", "PUBLIC_ONLY");
        assertTrue(publicWeb.getDatabaseVpcEndpointService().matches(SERVICE_NAME));
        assertTrue(publicWeb.getDatabaseVpcEndpointService().startsWith("com.amazonaws.vpce.us-east-1.vpce-svc-"));
        assertNull(publicWeb.getWebserverVpcEndpointService());

        Environment privateWeb = environment("CUSTOMER", "PRIVATE_ONLY");
        assertTrue(privateWeb.getWebserverVpcEndpointService().matches(SERVICE_NAME));
        assertNotEquals(privateWeb.getDatabaseVpcEndpointService(), privateWeb.getWebserverVpcEndpointService());
    }

    @Test
    void theWebServersServiceComesAndGoesWithItsAccessMode() {
        Environment environment = environment("CUSTOMER", "PUBLIC_ONLY");
        String database = environment.getDatabaseVpcEndpointService();

        environment.setWebserverAccessMode("PRIVATE_ONLY");
        MwaaVpcEndpoints.nameServices(environment, REGION);
        String webserver = environment.getWebserverVpcEndpointService();
        assertTrue(webserver.matches(SERVICE_NAME));
        MwaaVpcEndpoints.nameServices(environment, REGION);
        assertEquals(webserver, environment.getWebserverVpcEndpointService());

        environment.setWebserverAccessMode("PUBLIC_ONLY");
        MwaaVpcEndpoints.nameServices(environment, REGION);
        assertNull(environment.getWebserverVpcEndpointService());
        assertEquals(database, environment.getDatabaseVpcEndpointService());
    }

    @Test
    void aPrivateWebServerNeedsItsEndpointToo() {
        Environment environment = environment("CUSTOMER", "PRIVATE_ONLY");
        assertFalse(endpoints.areCreated(environment, REGION));

        createEndpoint(environment.getDatabaseVpcEndpointService(), "Interface", List.of(first, second));
        assertFalse(endpoints.areCreated(environment, REGION));

        createEndpoint(environment.getWebserverVpcEndpointService(), "Interface", List.of(second, first));
        assertTrue(endpoints.areCreated(environment, REGION));
        assertFalse(endpoints.areCreated(environment, "eu-west-1"));
    }

    @Test
    void anEnvironmentThatNamesNoSubnetsHasNoEndpointsInThem() {
        Environment environment = environment("CUSTOMER", "PUBLIC_ONLY");
        createEndpoint(environment.getDatabaseVpcEndpointService(), "Interface", List.of(first, second));

        environment.getNetworkConfiguration().setSubnetIds(null);
        assertFalse(endpoints.areCreated(environment, REGION));
        environment.getNetworkConfiguration().setSubnetIds(List.of());
        assertFalse(endpoints.areCreated(environment, REGION));
        environment.setNetworkConfiguration(null);
        assertFalse(endpoints.areCreated(environment, REGION));
    }

    @Test
    void aGatewayEndpointOrOneOutsideTheEnvironmentsSubnetsDoesNotCount() {
        Environment environment = environment("CUSTOMER", "PUBLIC_ONLY");
        String service = environment.getDatabaseVpcEndpointService();

        createEndpoint(service, null, List.of());
        createEndpoint(service, "Interface", List.of(first));
        assertFalse(endpoints.areCreated(environment, REGION));

        createEndpoint(service, "Interface", List.of(first, second, subnet("10.40.3.0/24")));
        assertTrue(endpoints.areCreated(environment, REGION));
    }
}
