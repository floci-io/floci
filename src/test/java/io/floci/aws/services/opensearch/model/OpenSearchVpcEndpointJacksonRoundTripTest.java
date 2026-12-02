package io.floci.aws.services.opensearch.model;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A VPC endpoint survives the persistent storage modes. */
class OpenSearchVpcEndpointJacksonRoundTripTest {

    /** Same configuration {@code PersistentStorage}, {@code HybridStorage} and {@code WalStorage} use. */
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    OpenSearchVpcEndpointJacksonRoundTripTest() {
    }

    @Test
    void anEndpointSurvivesARoundTrip() throws Exception {
        OpenSearchVpcEndpoint endpoint = new OpenSearchVpcEndpoint();
        endpoint.setVpcEndpointId("aos-0123456789ab");
        endpoint.setVpcEndpointOwner("000000000000");
        endpoint.setDomainArn("arn:aws:es:us-east-1:000000000000:domain/orders");
        VpcOptions options = new VpcOptions();
        options.setSubnetIds(List.of("subnet-a", "subnet-b"));
        options.setSecurityGroupIds(List.of("sg-one"));
        options.setAvailabilityZones(List.of("us-east-1a", "us-east-1b"));
        options.setVpcId("vpc-one");
        endpoint.setVpcOptions(options);
        endpoint.setEgressEnabled(true);
        endpoint.setStatus("ACTIVE");
        endpoint.setClientToken("token-1");

        OpenSearchVpcEndpoint reloaded =
                mapper.readValue(mapper.writeValueAsString(endpoint), OpenSearchVpcEndpoint.class);

        assertEquals("aos-0123456789ab", reloaded.getVpcEndpointId());
        assertEquals("000000000000", reloaded.getVpcEndpointOwner());
        assertEquals("arn:aws:es:us-east-1:000000000000:domain/orders", reloaded.getDomainArn());
        assertEquals(List.of("subnet-a", "subnet-b"), reloaded.getVpcOptions().getSubnetIds());
        assertEquals(List.of("sg-one"), reloaded.getVpcOptions().getSecurityGroupIds());
        assertEquals(List.of("us-east-1a", "us-east-1b"), reloaded.getVpcOptions().getAvailabilityZones());
        assertEquals("vpc-one", reloaded.getVpcOptions().getVpcId());
        assertTrue(reloaded.getEgressEnabled());
        assertEquals("ACTIVE", reloaded.getStatus());
        assertEquals("token-1", reloaded.getClientToken());
    }
}
