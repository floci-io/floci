package io.floci.aws.core.common.dns;

import io.floci.aws.config.AwsEndpointSpoofingDnsSuffixSource;
import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Pins which names the embedded DNS server answers with Floci's address, with
 * {@code floci.dns.spoof-aws-endpoints} on and off, against tables recorded before AWS endpoint
 * spoofing became a {@link DnsSuffixSource} ({@code src/test/resources/dns-snapshots/}). The server
 * is built from {@link EmbeddedDnsServer#emulatorSuffixes} with the AWS source, as startup does.
 */
class EmbeddedDnsServerSpoofSnapshotTest {

    private static final List<String> NAMES = List.of("sts.amazonaws.com", "amazonaws.com",
            "sts.us-east-1.amazonaws.com", "my-bucket.s3.us-east-1.amazonaws.com", "sts.cn-north-1.amazonaws.com.cn",
            "x.api.aws", "api.aws", "sts.eusc-de-east-1.amazonaws.eu", "sts.us-iso-east-1.c2s.ic.gov",
            "myamazonaws.com", "amazonaws.com.evil.example", "business-api.tiktok.com",
            "my-bucket.s3.localhost.floci.io", "localhost.floci.io", "a.localhost.localstack.cloud", "floci",
            "x.floci", "extra.test", "a.b.extra.test", "abc.lambda-url.us-east-1.on.aws",
            "s3.dualstack.us-east-1.amazonaws.com");

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resolvesTheSameNamesAsBefore(boolean spoof) throws IOException {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.hostname()).thenReturn(Optional.of("floci"));
        when(config.dns().extraSuffixes()).thenReturn(Optional.of(List.of("extra.test")));
        when(config.dns().spoofAwsEndpoints()).thenReturn(spoof);
        List<DnsSuffixSource> sources = List.of(new AwsEndpointSpoofingDnsSuffixSource(config));
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.copyOf(EmbeddedDnsServer.emulatorSuffixes(config, sources)));

        StringBuilder actual = new StringBuilder();
        for (String name : NAMES) {
            actual.append(name).append(' ').append(dns.matchesSuffix(name)).append(' ')
                    .append(dns.resolveARecord(name, "172.19.0.2")).append('\n');
        }

        assertEquals(expected("resolution-spoof-" + spoof), actual.toString());
    }

    private static String expected(String name) throws IOException {
        try (InputStream in = EmbeddedDnsServerSpoofSnapshotTest.class.getResourceAsStream("/dns-snapshots/" + name + ".txt")) {
            assertNotNull(in, name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
