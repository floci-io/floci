package io.floci.aws.config;

import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.tls.TlsHostnameContributor;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code floci.dns.spoof-aws-endpoints}: real AWS endpoint names answered by Floci. The embedded
 * DNS server resolves every partition suffix to Floci (through
 * {@link AwsEndpointSpoofingDnsSuffixSource}), and the server certificate covers the endpoint names
 * under them (as a {@link TlsHostnameContributor}, registered in {@code META-INF/services}), so a
 * client built with an explicit real-AWS endpoint lands on the emulator and completes the handshake.
 *
 * <p>The certificate is issued before the full configuration exists, so it only sees the flag when
 * it is set as a system property or environment variable; see
 * {@link AwsEndpointSpoofingDnsSuffixSource} for the warning when it is set only in application.yml.
 */
@RegisterForReflection(methods = false, fields = false)
public class AwsEndpointSpoofing implements TlsHostnameContributor {

    static final String PROPERTY = "floci.dns.spoof-aws-endpoints";
    private static final String DEFAULT_REGION_PROPERTY = "floci.default-region";
    private static final String DEFAULT_REGION = "us-east-1"; // partition-literal: the default application.yml gives floci.default-region

    /** Service infixes that AWS virtual-hosts with an extra resource-id label before the region. */
    private static final List<String> MULTI_LABEL_REGIONAL_SERVICE_INFIXES = List.of(
            "ddb", "execute-api", "dkr.ecr", "s3-control", "s3.dualstack", "s3-website",
            "s3-fips", "s3-fips.dualstack");

    /**
     * S3 endpoint prefixes that join the region with a hyphen instead of a dot: the legacy
     * {@code s3-<region>} form and its website counterpart {@code s3-website-<region>}, per
     * {@code S3VirtualHostFilter#isS3QualifierTail}, the authoritative list of endpoint forms
     * Floci itself recognizes as S3.
     */
    private static final List<String> HYPHEN_JOINED_REGIONAL_S3_PREFIXES = List.of("s3", "s3-website");

    /**
     * Regional endpoints AWS names with two labels before the region and no resource id: the EKS IRSA issuer
     * {@code oidc.eks.<region>.<suffix>} that {@code EksOidcService} gives every cluster.
     */
    private static final List<String> TWO_LABEL_REGIONAL_HOSTS = List.of("oidc.eks");

    /** Regionless S3 transfer-acceleration endpoints, with and without dualstack. */
    private static final List<String> REGIONLESS_S3_INFIXES = List.of("s3-accelerate", "s3-accelerate.dualstack");

    /**
     * The suffixes floci.dns.spoof-aws-endpoints intercepts, shared by the embedded DNS server and
     * the certificate SANs: every partition's DNS and dual-stack suffix. Each covers the suffix
     * itself and its subdomains at any depth, so explicit SDK endpoints like
     * {@code sts.us-east-1.<suffix>} resolve to Floci instead of real AWS.
     */
    public static Set<String> endpointSuffixes() {
        Set<String> result = new LinkedHashSet<>();
        for (AwsPartition partition : AwsPartitions.all()) {
            result.add(partition.dnsSuffix());
            result.add(partition.dualStackDnsSuffix());
        }
        return result;
    }

    /**
     * Whether {@code floci.dns.spoof-aws-endpoints} is set where the certificate generator can read
     * it (system property or environment variable). It cannot see application.yml, so a flag set
     * only there leaves the certificate without the AWS SANs.
     */
    static boolean visibleToTls() {
        return enabled(TlsConfigSource::propertyVisibleToTls);
    }

    /**
     * The certificate generator cannot read application.yml, so DNS spoofing without AWS SANs on
     * the certificate only happens when the flag and TLS are on but the flag is not visible to it.
     */
    static boolean shouldWarnSpoofInvisibleToTls(boolean spoofConfigured, boolean tlsEnabled,
                                                 boolean spoofVisibleToTls) {
        return spoofConfigured && tlsEnabled && !spoofVisibleToTls;
    }

    private static boolean enabled(ConfigLookup config) {
        return config.get(PROPERTY).map("true"::equalsIgnoreCase).orElse(false);
    }

    /** {@link #certificateSans()} and {@link #ecrApiHost} when the flag is on, otherwise nothing. */
    @Override
    public List<String> certificateSans(ConfigLookup config) {
        if (!enabled(config)) {
            return List.of();
        }
        List<String> sans = new ArrayList<>(certificateSans());
        sans.add(ecrApiHost(config));
        return sans;
    }

    /**
     * The ECR API of the default region, {@code api.ecr.<region>.<suffix>}, which no wildcard covers and where a
     * client that ignores {@code AWS_ENDPOINT_URL} asks for its registry login. Only that region's: one name per
     * published region takes the certificate message past the 32 KiB a Java client accepts.
     */
    private static String ecrApiHost(ConfigLookup config) {
        return AwsEndpoints.host("api.ecr", certificateRegion(config));
    }

    /** The default region as the certificate generator reads it, which cannot see application.yml. */
    private static String certificateRegion(ConfigLookup config) {
        return config.get(DEFAULT_REGION_PROPERTY).orElse(DEFAULT_REGION);
    }

    /** Whether TLS is on and the certificate names the ECR API host of another region than {@code defaultRegion}. */
    static boolean shouldWarnRegionInvisibleToTls(String defaultRegion, boolean tlsEnabled, ConfigLookup config) {
        return tlsEnabled && !certificateRegion(config).equals(defaultRegion);
    }

    /**
     * SANs covering AWS endpoint hostnames spoofed by the embedded DNS server.
     * Wildcards match a single label, so {@code *.amazonaws.com} covers global
     * endpoints ({@code sts.amazonaws.com}) but not regional ones
     * ({@code sts.us-east-1.amazonaws.com}), which need their own
     * {@code *.<region>.amazonaws.com} entry. A client can hit an explicit endpoint outside
     * {@code floci.default-region} (a cross-region call, a Lambda whose own AWS_REGION differs
     * from the emulator default, or a published region this emulator doesn't advertise via
     * DescribeRegions); DNS spoofing routes it to Floci regardless of region, so every
     * {@link AwsRegions#KNOWN_IDS published region id} gets a SAN, not just the configured default.
     *
     * <p>A single wildcard label also cannot cover multi-label endpoints, where a resource id
     * contributes an extra label before the service name:
     * {@code <api-id>.execute-api.<region>.amazonaws.com},
     * {@code <account>.dkr.ecr.<region>.amazonaws.com},
     * {@code <account>.s3-control.<region>.amazonaws.com}, and
     * {@code <bucket>.s3.dualstack.<region>.amazonaws.com}. Each needs its own
     * {@code *.<infix>.<region>.amazonaws.com} SAN. A two-label name with no resource id, the EKS issuer host
     * {@code oidc.eks.<region>.amazonaws.com}, is named exactly instead.
     *
     * <p>S3 publishes several more forms: some join the region with a hyphen
     * ({@code <bucket>.s3-<region>.amazonaws.com}, {@code <bucket>.s3-website-<region>.amazonaws.com}),
     * and two are regionless transfer-acceleration endpoints
     * ({@code <bucket>.s3-accelerate.amazonaws.com},
     * {@code <bucket>.s3-accelerate.dualstack.amazonaws.com}). The set follows
     * {@code S3VirtualHostFilter#isS3QualifierTail}, which documents every S3 endpoint form Floci
     * itself routes; keep the two in sync so the SAN list does not drift from what gets spoofed.
     *
     * <p>The suffix is never fixed: global names use every partition's DNS suffix from
     * {@link AwsPartitions#all()}, and each region's names use {@link AwsRegions#dnsSuffixFor}, so
     * {@code cn-north-1} is named under the China suffix and never under the commercial one. Lambda
     * function URLs ({@code <url-id>.lambda-url.<region>.on.aws}) live outside the partition suffix
     * and are not intercepted, so they get no SAN.
     */
    static List<String> certificateSans() {
        List<String> sans = new ArrayList<>();
        for (String suffix : endpointSuffixes()) {
            sans.add("*." + suffix);
            sans.add("*.s3." + suffix);
            for (String infix : REGIONLESS_S3_INFIXES) {
                sans.add("*." + infix + "." + suffix);
            }
        }
        for (String region : AwsRegions.KNOWN_IDS.stream().sorted().toList()) {
            String suffix = AwsRegions.dnsSuffixFor(region);
            // A wildcard matches exactly one label (RFC 6125 6.4.3), so the two broad
            // wildcards miss virtual-hosted addressing, where the bucket adds a label:
            // my-bucket.s3.<suffix> and my-bucket.s3.<region>.<suffix>. The DNS
            // spoof does route those, so without these the handshake fails on a hostname
            // mismatch rather than the request reaching Floci.
            sans.add("*." + region + "." + suffix);
            sans.add("*.s3." + region + "." + suffix);
            sans.add("*." + region + "." + AwsPartitions.forRegionOrCommercial(region).dualStackDnsSuffix());
            for (String infix : MULTI_LABEL_REGIONAL_SERVICE_INFIXES) {
                sans.add("*." + infix + "." + region + "." + suffix);
            }
            for (String prefix : HYPHEN_JOINED_REGIONAL_S3_PREFIXES) {
                sans.add("*." + prefix + "-" + region + "." + suffix);
            }
            for (String host : TWO_LABEL_REGIONAL_HOSTS) {
                sans.add(AwsEndpoints.host(host, region));
            }
        }
        return sans;
    }
}
