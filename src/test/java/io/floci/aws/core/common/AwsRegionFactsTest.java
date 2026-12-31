package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The vendored per-region tables, pinned against the Terraform and CDK rows they came from. */
class AwsRegionFactsTest {

    @Test
    void rdsHostedZoneIsPresentOnlyForCapturedRegions() {
        assertEquals(Optional.of("Z2R2ITUGPM61AM"), AwsRegionFacts.rdsHostedZoneId("us-east-1"));
        assertTrue(AwsRegionFacts.rdsHostedZoneId("eu-west-1").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "us-east-1,      Z35SXDOTRQ7X7K,        Z26RNL4JYFTOTI,        Z3AQBSTGFYJSTF",
            "cn-north-1,     Z1GDH35T77C1KE,        Z3QFB96KMJ7ED6,        Z5CN8UMXT92WN",
            "us-gov-west-1,  Z33AYJ8TM3BH4J,        ZMG1MZ2THAWF1,         Z31GFT0UA1I2HV",
            "af-south-1,     Z268VQBMOI5EKX,        Z203XCE67M25HM,        Z83WF9RJE8B12",
            "mx-central-1,   Z023552324OKD1BB28BH5, Z02031231H3ID6HYJ9A7U, Z057606446ZNVQJJ8WOP"})
    void loadBalancerAndWebsiteZonesFollowTheTerraformTables(String region, String alb, String nlb, String website) {
        assertEquals(Optional.of(alb), AwsRegionFacts.albHostedZoneId(region));
        assertEquals(Optional.of(alb), AwsRegionFacts.classicElbHostedZoneId(region), "classic shares the ALB zone");
        assertEquals(Optional.of(nlb), AwsRegionFacts.nlbHostedZoneId(region));
        assertEquals(Optional.of(website), AwsRegionFacts.s3WebsiteHostedZoneId(region));
    }

    /** The ISO-F website zones exist only in the CDK table; the ISO load balancer zones nowhere. */
    @Test
    void isoRegionsHaveOnlyWhatIsPublished() {
        assertEquals(Optional.of("Z03376072I8GXC2DXUFXI"), AwsRegionFacts.s3WebsiteHostedZoneId("us-isof-south-1"));
        assertTrue(AwsRegionFacts.albHostedZoneId("us-isof-south-1").isEmpty());
        assertTrue(AwsRegionFacts.nlbHostedZoneId("us-iso-east-1").isEmpty());
        assertTrue(AwsRegionFacts.s3WebsiteHostedZoneId("eusc-de-east-1").isEmpty());
        assertTrue(AwsRegionFacts.albHostedZoneId("xx-nowhere-9").isEmpty());
        assertTrue(AwsRegionFacts.albHostedZoneId(null).isEmpty());
    }

    @Test
    void cloudFrontZoneAndSamlUrlArePerPartition() {
        assertEquals(Optional.of("Z2FDTNDATAQYW2"), AwsRegionFacts.cloudFrontHostedZoneId("aws"));
        assertEquals(Optional.of("Z3RFFRIM2A3IF5"), AwsRegionFacts.cloudFrontHostedZoneId("aws-cn"));
        assertEquals(Optional.of("Z02010231DDS20FNRTLEC"), AwsRegionFacts.cloudFrontHostedZoneId("aws-eusc"));
        assertTrue(AwsRegionFacts.cloudFrontHostedZoneId("aws-us-gov").isEmpty());
        assertEquals(Optional.of("https://signin.aws.amazon.com/saml"), AwsRegionFacts.samlSignOnUrl("aws"));
        assertEquals(Optional.of("https://signin.amazonaws.cn/saml"), AwsRegionFacts.samlSignOnUrl("aws-cn"));
        assertEquals(Optional.of("https://signin.amazonaws-us-gov.com/saml"), AwsRegionFacts.samlSignOnUrl("aws-us-gov"));
        assertEquals(Optional.of("https://signin.sc2shome.sgov.gov/saml"), AwsRegionFacts.samlSignOnUrl("aws-iso-b"));
        assertTrue(AwsRegionFacts.samlSignOnUrl("aws-eusc").isEmpty());
        assertTrue(AwsRegionFacts.samlSignOnUrl(null).isEmpty());
    }

    /** The commercial and EUSC IAM guides address an assertion to a Region's sign-in endpoint; no other guide does. */
    @Test
    void theRegionalSamlEndpointIsTheCommercialAndEuscGuidesForm() {
        assertEquals(Optional.of("https://{region}.signin.amazonaws-eusc.eu/saml/acs/{id}"),
                AwsRegionFacts.samlRegionalAcsUrl("aws-eusc"));
        assertEquals(Optional.of("https://{region}.signin.aws.amazon.com/saml/acs/{id}"),
                AwsRegionFacts.samlRegionalAcsUrl("aws"));
        assertTrue(AwsRegionFacts.samlRegionalAcsUrl("aws-cn").isEmpty());
        assertEquals(Optional.of("https://{region}.signin.aws.amazon.com/saml"),
                AwsRegionFacts.samlRegionalSignInUrl("aws"));
        assertEquals(Optional.of("https://{region}.signin.amazonaws-eusc.eu/saml"),
                AwsRegionFacts.samlRegionalSignInUrl("aws-eusc"));
        assertTrue(AwsRegionFacts.samlRegionalSignInUrl("aws-cn").isEmpty());
        assertTrue(AwsRegionFacts.samlRegionalAcsUrl("aws-iso-e").isEmpty());
        assertTrue(AwsRegionFacts.samlRegionalAcsUrl(null).isEmpty());
    }

    /** The hosts the China, GovCloud and EUSC user guides state; no guide covers the ISO partitions. */
    @Test
    void consoleHostIsPerPartitionWhereAGuideStatesIt() {
        assertEquals(Optional.of("console.aws.amazon.com"), AwsRegionFacts.consoleHost("aws"));
        assertEquals(Optional.of("console.amazonaws.cn"), AwsRegionFacts.consoleHost("aws-cn"));
        assertEquals(Optional.of("console.amazonaws-us-gov.com"), AwsRegionFacts.consoleHost("aws-us-gov"));
        assertTrue(AwsRegionFacts.consoleHost("aws-iso").isEmpty());
        assertEquals(Optional.of("eusc-de-east-1.console.amazonaws-eusc.eu"), AwsRegionFacts.consoleHost("aws-eusc"));
        assertTrue(AwsRegionFacts.consoleHost(null).isEmpty());
    }

    /** The botocore model's example name for the commercial partition, the China guide for {@code aws-cn}. */
    @Test
    void cloudFrontDomainSuffixIsPerPartitionWhereCloudFrontExists() {
        assertEquals(Optional.of("cloudfront.net"), AwsRegionFacts.cloudFrontDomainSuffix("aws"));
        assertEquals(Optional.of("cloudfront.cn"), AwsRegionFacts.cloudFrontDomainSuffix("aws-cn"));
        assertTrue(AwsRegionFacts.cloudFrontDomainSuffix("aws-us-gov").isEmpty());
        assertTrue(AwsRegionFacts.cloudFrontDomainSuffix("aws-eusc").isEmpty());
        assertTrue(AwsRegionFacts.cloudFrontDomainSuffix(null).isEmpty());
    }

    /** The General Reference data plane table; the GovCloud guide states the same two GovCloud zones. */
    @ParameterizedTest
    @CsvSource({
            "us-east-1,      Z1UJRXOUMOOFQ8",
            "eu-west-1,      ZLY8HYME6SFDD",
            "ap-east-2,      Z02909591O7FG9Q56HWB1",
            "us-gov-west-1,  Z1K6XKP9SAGWDV",
            "us-gov-east-1,  Z3SE9ATJYCRCZJ"})
    void apiGatewayRegionalZoneFollowsTheGeneralReference(String region, String zone) {
        assertEquals(Optional.of(zone), AwsRegionFacts.apiGatewayRegionalHostedZoneId(region));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ap-southeast-6", "cn-north-1", "cn-northwest-1", "eusc-de-east-1", "us-iso-east-1",
            "us-isob-east-1", "eu-isoe-west-1", "us-isof-south-1"})
    void apiGatewayRegionalZoneIsAbsentWhereTheTableHasNoRow(String region) {
        assertTrue(AwsRegionFacts.apiGatewayRegionalHostedZoneId(region).isEmpty());
    }

    @Test
    void apiGatewayRegionalZoneIsAbsentWithoutARegion() {
        assertTrue(AwsRegionFacts.apiGatewayRegionalHostedZoneId(null).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "us-east-1,       s3,         com.amazonaws.us-east-1.s3",
            "us-gov-west-1,   s3,         com.amazonaws.us-gov-west-1.s3",
            "cn-north-1,      s3,         cn.com.amazonaws.cn-north-1.s3",
            "cn-north-1,      dynamodb,   com.amazonaws.cn-north-1.dynamodb",
            "cn-northwest-1,  transcribe, cn.com.amazonaws.cn-northwest-1.transcribe.cn",
            "us-iso-east-1,   ecr.api,    gov.ic.c2s.us-iso-east-1.ecr.api",
            "us-iso-east-1,   s3,         com.amazonaws.us-iso-east-1.s3",
            "eusc-de-east-1,  execute-api, eu.amazonaws.eusc-de-east-1.execute-api",
            "us-isof-south-1, ebs,        gov.ic.hci.csp.us-isof-south-1.ebs"})
    void vpcEndpointServiceNamesReverseTheSuffixOnlyForTheListedPairs(String region, String service, String expected) {
        assertEquals(expected, AwsRegionFacts.vpcEndpointServiceName(region, service));
    }

    @Test
    void vpcEndpointServiceNamePrefixIsTheReversedSuffix() {
        assertEquals(Optional.of("com.amazonaws.vpce"), AwsRegionFacts.vpcEndpointServiceNamePrefix("aws"));
        assertEquals(Optional.of("com.amazonaws.vpce"), AwsRegionFacts.vpcEndpointServiceNamePrefix("aws-us-gov"));
        assertEquals(Optional.of("cn.com.amazonaws.vpce"), AwsRegionFacts.vpcEndpointServiceNamePrefix("aws-cn"));
        assertEquals(Optional.of("gov.sgov.sc2s.vpce"), AwsRegionFacts.vpcEndpointServiceNamePrefix("aws-iso-b"));
        assertEquals(52, AwsRegionFacts.vpcEndpointPrefixServices("cn-north-1").size());
        assertTrue(AwsRegionFacts.vpcEndpointPrefixServices("us-east-1").isEmpty());
    }
}
