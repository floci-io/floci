package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * A relay that holds 169.254.169.254 for containers that cannot hold it themselves names each caller in
 * {@code X-Forwarded-For}, which the server reads from a relay it trusts alone, so no other caller can claim another
 * instance's metadata by sending the header itself.
 */
@ResourceLock(ParallelLocks.PORTS)
class Ec2MetadataForwarderTest {

    // The address a relay's caller has on its cluster's network.
    private static final String CALLER = "169.254.1.5";

    private Ec2MetadataTestFixture fixture;

    @BeforeEach
    void startServer() throws Exception {
        fixture = new Ec2MetadataTestFixture();
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        Instance node = Ec2MetadataTestFixture.instance("i-00000000000000001");
        fixture.server().registerContainer(CALLER, node.getInstanceId(), node);
    }

    @AfterEach
    void stopServer() throws Exception {
        fixture.close();
    }

    @Test
    void aTrustedRelaysCallerIsAnsweredAsTheInstanceItsAddressIs() throws Exception {
        fixture.server().trustForwarder(Ec2MetadataTestFixture.CALLER_IP, CALLER::equals);

        HttpResponse<String> answered = fixture.forwarded("GET", "/latest/meta-data/instance-id", CALLER, null);

        assertEquals(200, answered.statusCode());
        assertEquals("i-00000000000000001", answered.body());
    }

    @Test
    void aTrustedRelaysCallerGetsAndUsesAnImdsV2Token() throws Exception {
        fixture.server().trustForwarder(Ec2MetadataTestFixture.CALLER_IP, CALLER::equals);
        HttpResponse<String> token = fixture.forwarded("PUT", "/latest/api/token", CALLER, null);

        HttpResponse<String> answered = fixture.forwarded("GET", "/latest/meta-data/instance-id", CALLER, token.body());

        assertEquals(200, answered.statusCode());
        assertEquals("i-00000000000000001", answered.body());
    }

    @Test
    void aTrustedRelaysCallerWhoseInstanceAllowsOnlyImdsV2IsRefusedWithoutAToken() throws Exception {
        // An EMR node of a cluster whose security configuration allows only IMDSv2.
        String v2Caller = "169.254.1.6";
        Instance node = Ec2MetadataTestFixture.instance("i-00000000000000002");
        LaunchTemplateData.MetadataOptions options = LaunchTemplateData.MetadataOptions.launchDefaults();
        options.setHttpTokens("required");
        node.setMetadataOptions(options);
        fixture.server().registerContainer(v2Caller, node.getInstanceId(), node);
        fixture.server().trustForwarder(Ec2MetadataTestFixture.CALLER_IP, v2Caller::equals);

        HttpResponse<String> refused = fixture.forwarded("GET", "/latest/meta-data/instance-id", v2Caller, null);
        HttpResponse<String> token = fixture.forwarded("PUT", "/latest/api/token", v2Caller, null);
        HttpResponse<String> answered = fixture.forwarded("GET", "/latest/meta-data/instance-id", v2Caller,
                token.body());

        assertEquals(401, refused.statusCode());
        assertEquals(200, answered.statusCode());
        assertEquals("i-00000000000000002", answered.body());
    }

    @Test
    void anotherCallerNamingAnAddressIsAnsweredForItsOwn() throws Exception {
        HttpResponse<String> refused = fixture.forwarded("GET", "/latest/meta-data/instance-id", CALLER, null);

        assertEquals(404, refused.statusCode());
    }

    @Test
    void aRelayNoLongerTrustedIsAnsweredForItsOwnAddress() throws Exception {
        fixture.server().trustForwarder(Ec2MetadataTestFixture.CALLER_IP, CALLER::equals);
        fixture.server().distrustForwarder(Ec2MetadataTestFixture.CALLER_IP);

        HttpResponse<String> refused = fixture.forwarded("GET", "/latest/meta-data/instance-id", CALLER, null);

        assertEquals(404, refused.statusCode());
    }
}
