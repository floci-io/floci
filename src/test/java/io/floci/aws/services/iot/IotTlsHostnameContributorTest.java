package io.floci.aws.services.iot;

import io.floci.aws.core.common.tls.TlsHostnameContributor;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class IotTlsHostnameContributorTest {

    private final IotTlsHostnameContributor contributor = new IotTlsHostnameContributor();

    @Test
    void theEndpointAddressHostIsAnEndpointHost() {
        assertEquals(List.of("iot.example.localhost.floci.io"), hosts("iot.example.localhost.floci.io"));
        assertEquals(List.of("iot.example.localhost.floci.io"), hosts("  iot.example.localhost.floci.io:8443  "));
        assertEquals(List.of("[fd00::10]"), hosts("[fd00::10]:8883"));
        assertEquals(List.of("MQTT.example.test"), hosts("MQTT.example.test:8443"), "case is the caller's to fold");
    }

    @Test
    void anUnsetOrBlankAddressContributesNothing() {
        assertEquals(List.of(), contributor.endpointHosts(key -> Optional.empty()));
        assertEquals(List.of(), hosts("   "));
    }

    @Test
    void anAddressThatIsNotAHostIsSkipped() {
        for (String typo : List.of("not a host", "https://iot.example.localhost.floci.io",
                "iot.example.localhost.floci.io:8443/", "user@iot.example.localhost.floci.io",
                "iot.example.localhost.floci.io:abc", "iot.example.localhost.floci.io?x=1",
                "iot.example.localhost.floci.io#fragment")) {
            assertEquals(List.of(), hosts(typo), typo);
        }
    }

    @Test
    void itAddsNoFurtherCertificateNames() {
        assertEquals(List.of(), contributor.certificateSans(key -> Optional.of("iot.example.localhost.floci.io")));
    }

    private List<String> hosts(String endpointAddress) {
        TlsHostnameContributor.ConfigLookup config = key -> IotTlsHostnameContributor.ENDPOINT_ADDRESS.equals(key)
                ? Optional.of(endpointAddress) : Optional.empty();
        return contributor.endpointHosts(config);
    }
}
