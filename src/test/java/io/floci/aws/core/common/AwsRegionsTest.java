package io.floci.aws.core.common;

import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AwsRegionsTest {

    /** Each partition's {@code implicitGlobalRegion} in botocore's {@code partitions.json}. */
    private static final Map<String, String> GLOBAL_REGIONS = Map.of(
            "aws", "us-east-1",
            "aws-cn", "cn-northwest-1",
            "aws-us-gov", "us-gov-west-1",
            "aws-iso", "us-iso-east-1",
            "aws-iso-b", "us-isob-east-1",
            "aws-iso-e", "eu-isoe-west-1",
            "aws-iso-f", "us-isof-south-1",
            "aws-eusc", "eusc-de-east-1");

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void everyRegionOfAPartitionSharesItsGlobalRegion(PartitionCase partitionCase) {
        String expected = GLOBAL_REGIONS.get(partitionCase.partition());

        assertEquals(expected, AwsRegions.globalRegionFor(partitionCase.region()));
        for (String region : AwsRegions.advertised(partitionCase.partition())) {
            assertEquals(expected, AwsRegions.globalRegionFor(region), region);
        }
        assertEquals(expected, PartitionMatrix.regionResolver(partitionCase).getGlobalRegion());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "polygondwanaland-west-1")
    void aRegionNoPartitionPublishesGetsTheCommercialGlobalRegion(String region) {
        assertEquals("us-east-1", AwsRegions.globalRegionFor(region));
    }

    @ParameterizedTest
    @CsvSource({
            "us-east-1, ec2.internal",
            "us-west-2, us-west-2.compute.internal",
            "eu-central-1, eu-central-1.compute.internal"})
    void ec2PrivateDnsNamesUseTheRegionalDomain(String region, String domain) {
        assertEquals(domain, AwsRegions.ec2PrivateDnsDomain(region));
        assertEquals("ip-10-24-34-0." + domain,
                AwsRegions.ec2PrivateIpDnsName("10.24.34.0", region));
    }

    /**
     * {@code ALL} is what the emulator advertises; {@code KNOWN_IDS} is what it recognises. The
     * second must contain the first, or DescribeRegions could name a region that hostname parsing
     * refuses to read back.
     */
    @Test
    void everyAdvertisedRegionIsAKnownRegionId() {
        for (String region : AwsRegions.advertised("aws")) {
            assertTrue(AwsRegions.KNOWN_IDS.contains(region),
                    region + " is advertised by DescribeRegions but is not a known region id");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "eu-west-1", "ap-northeast-3", "us-gov-west-1",
            "cn-northwest-1", "il-central-1", "US-EAST-1"})
    void realRegionIdsAreRecognised(String label) {
        assertTrue(AwsRegions.isRegionId(label));
    }

    /**
     * The point of an id list over a pattern: these all match the region <em>shape</em>
     * {@code [a-z]{2}-[a-z-]+-\d+} and none of them is a region. Treating them as regions is what
     * made {@code data.my-cd-1} unreachable as an S3 bucket.
     */
    @ParameterizedTest
    @ValueSource(strings = {"my-cd-1", "eu-team-2", "us-west-9", "ap-corp-1", "no-such-region-12"})
    void regionShapedStringsThatAreNotRegionsAreRejected(String label) {
        assertFalse(AwsRegions.isRegionId(label));
    }

    @Test
    void nullIsNotARegionId() {
        assertFalse(AwsRegions.isRegionId(null));
    }

    /**
     * One row per partition botocore defines, so a partition going missing is a failing test
     * rather than a silently commercial ARN.
     */
    @ParameterizedTest
    @CsvSource({
            "us-east-1,       aws,        amazonaws.com",
            "eu-west-1,       aws,        amazonaws.com",
            "us-gov-west-1,   aws-us-gov, amazonaws.com",
            "us-gov-east-1,   aws-us-gov, amazonaws.com",
            "cn-north-1,      aws-cn,     amazonaws.com.cn",
            "cn-northwest-1,  aws-cn,     amazonaws.com.cn",
            "us-iso-east-1,   aws-iso,    c2s.ic.gov",
            "us-isob-east-1,  aws-iso-b,  sc2s.sgov.gov",
            "eu-isoe-west-1,  aws-iso-e,  cloud.adc-e.uk",
            "us-isof-south-1, aws-iso-f,  csp.hci.ic.gov",
            "eusc-de-east-1,  aws-eusc,   amazonaws.eu"})
    void everyPartitionResolvesFromItsRegion(String region, String partition, String dnsSuffix) {
        assertEquals(partition, AwsRegions.partitionFor(region));
        assertEquals(dnsSuffix, AwsRegions.dnsSuffixFor(region));
    }

    /**
     * The pair that would collide under a naive prefix check: {@code us-isob-east-1} is
     * {@code aws-iso-b}, not {@code aws-iso}.
     */
    @Test
    void isobIsNotIso() {
        assertEquals("aws-iso", AwsRegions.partitionFor("us-iso-west-1"));
        assertEquals("aws-iso-b", AwsRegions.partitionFor("us-isob-west-1"));
    }

    /**
     * Blank is the common case, not an error: a global-service ARN carries no region and keeps
     * the commercial partition.
     */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "xx-nowhere-9", "not-a-region", "us-gov", "cn-north"})
    void blankAndUnrecognisedRegionsFallBackToCommercial(String region) {
        assertEquals("aws", AwsRegions.partitionFor(region));
        assertEquals("amazonaws.com", AwsRegions.dnsSuffixFor(region));
    }

    @Test
    void regionMatchingIsCaseInsensitive() {
        assertEquals("aws-cn", AwsRegions.partitionFor("CN-NORTH-1"));
    }

    /** Every known id resolves to a partition whose published regions contain it. */
    @Test
    void everyKnownIdResolvesToThePartitionThatPublishesIt() {
        for (String region : AwsRegions.KNOWN_IDS) {
            String partition = AwsRegions.partitionFor(region);
            assertTrue(AwsRegions.advertised(partition).contains(region),
                    region + " resolves to " + partition + ", which does not publish it");
        }
    }

    @Test
    void advertisedListsArePerPartition() {
        assertEquals(36, AwsRegions.advertised("aws").size());
        assertEquals(List.of("cn-north-1", "cn-northwest-1"), AwsRegions.advertised("aws-cn"));
        assertTrue(AwsRegions.KNOWN_IDS.contains("eusc-de-east-1"));
        assertTrue(AwsRegions.KNOWN_IDS.contains("us-isof-south-1"));
    }

    @Test
    void pseudoRegionsResolveToTheirPartition() {
        assertEquals("aws-cn", AwsRegions.partitionFor("aws-cn-global"));
        assertEquals("amazonaws.com.cn", AwsRegions.dnsSuffixFor("aws-cn-global"));
        assertEquals("aws-us-gov", AwsRegions.partitionFor("aws-us-gov-global"));
    }
}
