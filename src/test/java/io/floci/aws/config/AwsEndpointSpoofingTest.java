package io.floci.aws.config;

import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.tls.TlsHostnameContributor;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.eks.EksOidcService;
import io.floci.aws.services.iot.IotTlsHostnameContributor;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AwsEndpointSpoofingTest {

    /** Every partition's DNS and dual-stack suffix, in partition order, as the DNS server has always listed them. */
    static final List<String> ENDPOINT_SUFFIXES = List.of(
            "amazonaws.com", "api.aws", "amazonaws.com.cn", "api.amazonwebservices.com.cn",
            "amazonaws.eu", "api.amazonwebservices.eu", "c2s.ic.gov", "api.aws.ic.gov",
            "sc2s.sgov.gov", "api.aws.scloud", "cloud.adc-e.uk", "api.cloud-aws.adc-e.uk",
            "csp.hci.ic.gov", "api.aws.hci.ic.gov");

    @Test
    void warnsWhenSpoofIsOnTlsIsOnAndCertificateCannotSeeTheFlag() {
        // Catches: no warning when DNS spoofs amazonaws.com but the certificate has no AWS SANs
        assertTrue(AwsEndpointSpoofing.shouldWarnSpoofInvisibleToTls(true, true, false));
    }

    @Test
    void staysQuietWhenCertificateSeesTheFlag() {
        // Catches: warning even though the certificate already carries the AWS SANs
        assertFalse(AwsEndpointSpoofing.shouldWarnSpoofInvisibleToTls(true, true, true));
    }

    @Test
    void staysQuietWhenTlsIsOff() {
        // Catches: warning about certificate SANs when there is no TLS at all
        assertFalse(AwsEndpointSpoofing.shouldWarnSpoofInvisibleToTls(true, false, false));
    }

    @Test
    void staysQuietWhenSpoofIsOff() {
        // Catches: warning when the spoof flag is not enabled
        assertFalse(AwsEndpointSpoofing.shouldWarnSpoofInvisibleToTls(false, true, false));
    }

    @Test
    void endpointSuffixesAreEveryPartitionSuffixInOrder() {
        assertEquals(ENDPOINT_SUFFIXES, List.copyOf(AwsEndpointSpoofing.endpointSuffixes()));
    }

    @Test
    void dnsSuffixSourceContributesTheSuffixesOnlyWhenSpoofing() {
        assertEquals(List.of(), new AwsEndpointSpoofingDnsSuffixSource(config(false)).suffixes());
        assertEquals(ENDPOINT_SUFFIXES, new AwsEndpointSpoofingDnsSuffixSource(config(true)).suffixes());
    }

    @Test
    void certificateSansFollowTheFlagItIsHanded() {
        AwsEndpointSpoofing spoofing = new AwsEndpointSpoofing();
        assertEquals(List.of(), spoofing.certificateSans(lookup(Map.of())));
        assertEquals(List.of(), spoofing.certificateSans(lookup(Map.of("floci.dns.spoof-aws-endpoints", "false"))));
        List<String> sans = spoofing.certificateSans(lookup(Map.of("floci.dns.spoof-aws-endpoints", "TRUE")));
        assertEquals(AwsEndpointSpoofing.certificateSans(), sans.subList(0, sans.size() - 1));
        assertEquals("api.ecr.us-east-1.amazonaws.com", sans.getLast());
        assertEquals(List.of("*.amazonaws.com", "*.s3.amazonaws.com", "*.s3-accelerate.amazonaws.com",
                "*.s3-accelerate.dualstack.amazonaws.com"), sans.subList(0, 4));
        assertEquals(List.of(), spoofing.endpointHosts(lookup(Map.of("floci.dns.spoof-aws-endpoints", "true"))),
                "wildcards are certificate names, not endpoint hosts");
    }

    @Test
    void certificateSansNameTheEcrApiHostOfTheDefaultRegion() {
        List<String> sans = new AwsEndpointSpoofing().certificateSans(lookup(Map.of(
                "floci.dns.spoof-aws-endpoints", "true", "floci.default-region", "cn-north-1")));
        assertEquals(List.of("api.ecr.cn-north-1.amazonaws.com.cn"),
                sans.stream().filter(san -> san.startsWith("api.ecr.")).toList());
    }

    @Test
    void warnsWhenTheCertificateNamesAnotherRegionsEcrApiHost() {
        TlsHostnameContributor.ConfigLookup unset = lookup(Map.of());
        TlsHostnameContributor.ConfigLookup set = lookup(Map.of("floci.default-region", "eu-west-1"));
        assertTrue(AwsEndpointSpoofing.shouldWarnRegionInvisibleToTls("eu-west-1", true, unset));
        assertFalse(AwsEndpointSpoofing.shouldWarnRegionInvisibleToTls("eu-west-1", true, set));
        assertFalse(AwsEndpointSpoofing.shouldWarnRegionInvisibleToTls("us-east-1", true, unset));
        assertFalse(AwsEndpointSpoofing.shouldWarnRegionInvisibleToTls("eu-west-1", false, unset));
    }

    @Test
    void certificateSansNameTheEksIssuerHostUnderEachRegionsOwnSuffix() {
        List<String> sans = AwsEndpointSpoofing.certificateSans();
        assertTrue(sans.contains("oidc.eks.eu-west-1.amazonaws.com"));
        assertTrue(sans.contains("oidc.eks.us-gov-west-1.amazonaws.com"));
        assertTrue(sans.contains("oidc.eks.cn-north-1.amazonaws.com.cn"));
        assertFalse(sans.contains("oidc.eks.cn-north-1.amazonaws.com"));
    }

    @Test
    void certificateSansNameEveryIssuerHostAnEksClusterIsGiven() {
        EksOidcService oidc = new EksOidcService(mock(StorageFactory.class), null);
        List<String> sans = AwsEndpointSpoofing.certificateSans();
        for (String region : AwsRegions.KNOWN_IDS) {
            String issuerHost = URI.create(oidc.newIssuerUrl(region)).getHost();
            assertTrue(sans.contains(issuerHost), issuerHost);
        }
    }

    @Test
    void bothContributorsAreDiscoveredThroughServiceLoader() {
        assertEquals(List.of(IotTlsHostnameContributor.class, AwsEndpointSpoofing.class),
                TlsHostnameContributor.discover().stream().map(Object::getClass).toList());
    }

    private static TlsHostnameContributor.ConfigLookup lookup(Map<String, String> values) {
        return key -> Optional.ofNullable(values.get(key));
    }

    private static EmulatorConfig config(boolean spoof) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.dns().spoofAwsEndpoints()).thenReturn(spoof);
        return config;
    }
}
