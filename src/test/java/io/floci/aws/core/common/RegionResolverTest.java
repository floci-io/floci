package io.floci.aws.core.common;

import io.floci.aws.testing.ParallelLocks;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RegionResolverTest {

    private final RegionResolver resolver = new RegionResolver("us-east-1", "000000000000");

    @Test
    void resolveRegionFromAuthorizationHeader() {
        HttpHeaders headers = stubHeaders(
                "AWS4-HMAC-SHA256 Credential=AKID/20260215/us-west-2/s3/aws4_request, " +
                "SignedHeaders=host, Signature=abc123");

        assertEquals("us-west-2", resolver.resolveRegion(headers));
    }

    @Test
    void sigV4aRegionSetOfOneRegionSelectsIt() {
        assertEquals("eu-west-1", resolver.resolveRegionFromRegionSet("eu-west-1"));
        assertEquals("eu-west-1", resolver.resolveRegionFromRegionSet(" eu-west-1 "));
    }

    @Test
    void sigV4aWildcardListOrMissingRegionSetServesTheDefaultRegion() {
        assertEquals("us-east-1", resolver.resolveRegionFromRegionSet("*"));
        assertEquals("us-east-1", resolver.resolveRegionFromRegionSet("eu-*"));
        assertEquals("us-east-1", resolver.resolveRegionFromRegionSet("eu-west-1,us-west-2"));
        assertEquals("us-east-1", resolver.resolveRegionFromRegionSet(""));
        assertEquals("us-east-1", resolver.resolveRegionFromRegionSet(null));
        assertEquals("us-east-1", resolver.resolveRegionFromRegionSet(","));
        assertEquals("us-east-1", resolver.resolveRegionFromRegionSet(",,"));
        assertEquals("us-east-1", resolver.resolveRegionFromRegionSet(" , , "));
    }

    @Test
    void sigV4aAuthorizationResolvesFromRegionSet() {
        HttpHeaders headers = stubHeaders(
                "AWS4-ECDSA-P256-SHA256 Credential=AKID/20260215/sqs/aws4_request, SignedHeaders=host, Signature=abc",
                "eu-west-1");
        assertEquals("eu-west-1", resolver.resolveRegion(headers));
    }

    @Test
    void resolveRegionFromDifferentRegion() {
        HttpHeaders headers = stubHeaders(
                "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20260215/eu-west-1/sqs/aws4_request, " +
                "SignedHeaders=host, Signature=xyz");

        assertEquals("eu-west-1", resolver.resolveRegion(headers));
    }

    @Test
    void fallsBackToDefaultWhenNoAuthHeader() {
        HttpHeaders headers = stubHeaders(null);
        assertEquals("us-east-1", resolver.resolveRegion(headers));
    }

    @Test
    void resolveRegionFromAuthOrNullReturnsCredentialRegion() {
        assertEquals("eu-west-1", resolver.resolveRegionFromAuthOrNull(
                "AWS4-HMAC-SHA256 Credential=AKID/20260215/eu-west-1/iotdata/aws4_request, " +
                "SignedHeaders=host, Signature=abc123"));
    }

    @Test
    void resolveRegionFromAuthOrNullIsNullWhereResolveReturnsDefault() {
        assertNull(resolver.resolveRegionFromAuthOrNull("Bearer some-token"));
        assertEquals("us-east-1", resolver.resolveRegionFromAuth("Bearer some-token"));
    }

    @Test
    void resolveRegionFromAuthOrNullIsNullForAbsentOrBlank() {
        assertNull(resolver.resolveRegionFromAuthOrNull(null));
        assertNull(resolver.resolveRegionFromAuthOrNull(""));
        assertNull(resolver.resolveRegionFromAuthOrNull(" "));
    }

    @Test
    void fallsBackToDefaultWhenEmptyAuthHeader() {
        HttpHeaders headers = stubHeaders("");
        assertEquals("us-east-1", resolver.resolveRegion(headers));
    }

    @Test
    void fallsBackToDefaultWhenNullHeaders() {
        assertEquals("us-east-1", resolver.resolveRegion(null));
    }

    @Test
    void fallsBackToDefaultWhenMalformedAuthHeader() {
        HttpHeaders headers = stubHeaders("Bearer some-token");
        assertEquals("us-east-1", resolver.resolveRegion(headers));
    }

    @Test
    void aServiceEndpointsHostNamesItsRegion() {
        assertEquals("us-west-2", resolver.resolveRegionFromServiceHost("bedrock-runtime.us-west-2.amazonaws.com"));
        assertEquals("eu-west-1", resolver.resolveRegionFromServiceHost("bedrock.EU-WEST-1.localhost.floci.io:4566"));
        assertEquals("cn-north-1", resolver.resolveRegionFromServiceHost("bedrock.cn-north-1.amazonaws.com.cn"));
        assertNull(resolver.resolveRegionFromServiceHost("localhost:4566"));
        assertNull(resolver.resolveRegionFromServiceHost("localhost.floci.io"));
        assertNull(resolver.resolveRegionFromServiceHost("bedrock.localhost.floci.io"));
        assertNull(resolver.resolveRegionFromServiceHost("bedrock.not-a-region.amazonaws.com"));
        assertNull(resolver.resolveRegionFromServiceHost(null));
    }

    @Test
    void aHeaderCarryingAnotherKindOfCredentialIsServedInTheRegionTheRequestWasRoutedIn() {
        // A short-term Amazon Bedrock API key works only in the Region it was generated in, which the account
        // filter reads from the key, since the header names none.
        RequestContext requestContext = new RequestContext();
        requestContext.setRegion("eu-west-1");
        @SuppressWarnings("unchecked")
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(requestContext);
        resolver.requestContextInstance = instance;

        assertEquals("eu-west-1", resolver.resolveRegion(stubHeaders("Bearer bedrock-api-key-token")));
        assertEquals("us-west-2", resolver.resolveRegion(stubHeaders(
                "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-west-2/bedrock/aws4_request, SignedHeaders=host, "
                        + "Signature=abc")));
    }

    /** Published, pseudo, and pattern-admitted labels are regions; garbage, null and blank are not. */
    @Test
    void isKnownRegionFollowsThePartitionCatalogAndItsRegionPatterns() {
        assertTrue(RegionResolver.isKnownRegion("us-east-1"));
        assertTrue(RegionResolver.isKnownRegion("cn-north-1"));
        assertTrue(RegionResolver.isKnownRegion("aws-cn-global"));
        assertTrue(RegionResolver.isKnownRegion("eu-south-9"), "unpublished but matches the commercial pattern");
        assertFalse(RegionResolver.isKnownRegion("polygondwanaland-west-1"));
        assertFalse(RegionResolver.isKnownRegion("s3"));
        assertFalse(RegionResolver.isKnownRegion(null));
        assertFalse(RegionResolver.isKnownRegion(" "));
    }

    @Test
    void getAccountId() {
        assertEquals("000000000000", resolver.getAccountId());
    }

    @Test
    void buildArn() {
        assertEquals("arn:aws:ssm:us-west-2:000000000000:parameter/myParam",
                resolver.buildArn("ssm", "us-west-2", "parameter/myParam"));
    }

    @Test
    void customDefaultRegionAndAccountId() {
        RegionResolver custom = new RegionResolver("ap-southeast-1", "123456789012");
        assertEquals("ap-southeast-1", custom.getDefaultRegion());
        assertEquals("123456789012", custom.getAccountId());
        assertEquals("ap-southeast-1", custom.resolveRegion(null));
    }

    // --- resolveRegionFromPresignedCredential(String credentialValue) tests ---

    @Test
    void resolveRegionFromPresignedCredential_validCredential_returnsRegion() {
        assertEquals("us-west-2",
                resolver.resolveRegionFromPresignedCredential("000000000001/20260617/us-west-2/s3/aws4_request"));
    }

    @Test
    void resolveRegionFromPresignedCredential_differentRegion() {
        assertEquals("eu-central-1",
                resolver.resolveRegionFromPresignedCredential("AKID/20260617/eu-central-1/s3/aws4_request"));
    }

    @Test
    void resolveRegionFromPresignedCredential_null_returnsDefault() {
        assertEquals("us-east-1", resolver.resolveRegionFromPresignedCredential(null));
    }

    @Test
    void resolveRegionFromPresignedCredential_empty_returnsDefault() {
        assertEquals("us-east-1", resolver.resolveRegionFromPresignedCredential(""));
    }

    @Test
    void resolveRegionFromPresignedCredential_malformedTooFewParts_returnsDefault() {
        assertEquals("us-east-1", resolver.resolveRegionFromPresignedCredential("only-two/parts"));
    }

    /**
     * A pin of today's behaviour, not a requirement: a credential whose Region segment is there but blank answers
     * with that blank label rather than the default Region, unlike a credential with too few segments.
     */
    @Test
    void resolveRegionFromPresignedCredential_blankRegionSegment_pinsTheBlankLabel() {
        assertEquals("", resolver.resolveRegionFromPresignedCredential("AKID/20260617//s3/aws4_request"));
        assertEquals(" ", resolver.resolveRegionFromPresignedCredential("AKID/20260617/ /s3/aws4_request"));
    }

    // --- resolveRegionFromHost(String host) tests (issue #1871) ---

    @Test
    void resolveRegionFromHost_regionBearingHost_returnsRegion() {
        assertEquals("ap-northeast-2",
                resolver.resolveRegionFromHost("abc123.execute-api.ap-northeast-2.localhost:4566"));
        assertEquals("us-west-2",
                resolver.resolveRegionFromHost("abc123.execute-api.us-west-2.localhost"));
        assertEquals("eu-west-1",
                resolver.resolveRegionFromHost("abc123.execute-api.eu-west-1.amazonaws.com"));
        assertEquals("us-gov-east-1",
                resolver.resolveRegionFromHost("abc123.execute-api.us-gov-east-1.amazonaws.com"));
    }

    @Test
    void resolveRegionFromHost_normalizesUppercaseRegionToLowercase() {
        // Hostnames are case-insensitive; the region must be lowercased so the region-scoped
        // API lookup does not 403 on a casing mismatch (PR review P1).
        assertEquals("us-east-1",
                resolver.resolveRegionFromHost("abc123.execute-api.US-EAST-1.localhost:4566"));
    }

    @Test
    void resolveRegionFromHost_builtinDnsSuffixes_returnNull() {
        // Floci's built-in execute-api suffixes carry NO region label. The old pattern parsed
        // "localhost" as the region and broke the lookup — these must return null so the caller
        // falls back (default region / cross-region apiId scan) instead. (PR #2188 review.)
        assertNull(resolver.resolveRegionFromHost("abc123.execute-api.localhost:4566"));
        assertNull(resolver.resolveRegionFromHost("abc123.execute-api.localhost.floci.io:4566"));
        assertNull(resolver.resolveRegionFromHost("abc123.execute-api.localhost.localstack.cloud:4566"));
    }

    @Test
    void resolveRegionFromHost_nonExecuteApiHost_returnsNull() {
        assertNull(resolver.resolveRegionFromHost("localhost:4566"));
        assertNull(resolver.resolveRegionFromHost("my-bucket.localhost:4566"));
        assertNull(resolver.resolveRegionFromHost("abc123.lambda-url.us-east-1.localhost"));
    }

    @Test
    void resolveRegionFromHost_nullOrEmpty_returnsNull() {
        assertNull(resolver.resolveRegionFromHost(null));
        assertNull(resolver.resolveRegionFromHost(""));
    }

    @Test
    void theDeploymentPartitionFollowsTheDefaultRegion() {
        assertEquals("aws", resolver.getDefaultPartition());
        assertEquals("aws-cn", new RegionResolver("cn-north-1", "000000000000").getDefaultPartition());
        assertEquals("aws-us-gov", new RegionResolver("us-gov-west-1", "000000000000").getDefaultPartition());
        assertEquals("aws-iso-b", new RegionResolver("us-isob-east-1", "000000000000", "aws-iso-b").getDefaultPartition());
    }

    @Test
    void anExplicitPartitionIdOverridesTheRegionDerivedOne() {
        assertEquals("aws-cn", RegionResolver.effectivePartition("cn-north-1", Optional.empty()));
        assertEquals("aws-us-gov", RegionResolver.effectivePartition("us-east-1", Optional.of(" AWS-US-GOV ")));
        assertEquals("aws", RegionResolver.effectivePartition("us-east-1", Optional.of("  ")));
    }

    /**
     * The request's partition comes from its signing region. A blank region (no credential) is
     * the deployment's partition, never a literal {@code aws}; a pseudo-region resolves to its
     * partition; and a region the catalog cannot place stays local rather than commercial.
     */
    @Test
    void partitionForRegionScopesARequest() {
        RegionResolver china = new RegionResolver("cn-north-1", "000000000000");
        assertEquals("aws-cn", china.partitionForRegion(null));
        assertEquals("aws-cn", china.partitionForRegion(""));
        assertEquals("aws-cn", china.partitionForRegion("xx-nowhere-9"));
        assertEquals("aws", china.partitionForRegion("us-east-1"));
        assertEquals("aws-us-gov", china.partitionForRegion("us-gov-west-1"));
        assertEquals("aws-eusc", china.partitionForRegion("eusc-de-east-1"));
        assertEquals("aws-cn", resolver.partitionForRegion("aws-cn-global"));
        assertEquals("aws-iso", resolver.partitionForRegion("aws-iso-global"));
        assertEquals("aws", resolver.partitionForRegion("aws-global"));
    }

    /**
     * AWS never signs with a pseudo-region, so one named in a credential scope is served as its
     * partition's implicit global region instead of becoming a regional namespace of its own.
     */
    @Test
    void aPseudoSigningRegionIsServedAsItsPartitionsGlobalRegion() {
        assertEquals("cn-northwest-1", resolver.resolveRegionFromAuth(
                "AWS4-HMAC-SHA256 Credential=AKID/20260617/aws-cn-global/sqs/aws4_request, SignedHeaders=host, Signature=abc"));
        assertEquals("us-east-1", resolver.resolveRegionFromAuthOrNull(
                "AWS4-HMAC-SHA256 Credential=AKID/20260617/aws-global/sqs/aws4_request, SignedHeaders=host, Signature=abc"));
        assertEquals("us-gov-west-1",
                resolver.resolveRegionFromPresignedCredential("AKID/20260617/aws-us-gov-global/s3/aws4_request"));
        assertEquals("cn-north-1", resolver.resolveRegionFromAuth(
                "AWS4-HMAC-SHA256 Credential=AKID/20260617/cn-north-1/sqs/aws4_request, SignedHeaders=host, Signature=abc"));
        assertEquals("xx-nowhere-9", resolver.resolveRegionFromAuth(
                "AWS4-HMAC-SHA256 Credential=AKID/20260617/xx-nowhere-9/sqs/aws4_request, SignedHeaders=host, Signature=abc"),
                "an unknown label stays raw so the unknown-region guard can name it");
    }

    /**
     * A region no partition publishes is scoped to the deployment's partition when served
     * ({@code floci.partitions.allow-unknown-regions}), and its ARNs must agree with that scope.
     */
    @Test
    void buildArnMintsAnUnknownRegionInTheDeploymentPartition() {
        RegionResolver china = new RegionResolver("cn-north-1", "000000000000");
        assertEquals("arn:aws-cn:sqs:xx-nowhere-9:000000000000:q", china.buildArn("sqs", "xx-nowhere-9", "q"));
        assertEquals("arn:aws:sqs:us-east-1:000000000000:q", china.buildArn("sqs", "us-east-1", "q"));
        assertEquals("arn:aws:sqs:xx-nowhere-9:000000000000:q", resolver.buildArn("sqs", "xx-nowhere-9", "q"));
    }

    @Test
    void inRegionPartitionAgreesWithTheArnsItMints() {
        RegionResolver china = new RegionResolver("cn-north-1", "000000000000");
        assertTrue(china.inRegionPartition(AwsArnUtils.parse(china.buildArn("sqs", "xx-nowhere-9", "q"))));
        assertTrue(china.inRegionPartition(AwsArnUtils.parse("arn:aws:sqs:us-east-1:000000000000:q")));
        assertFalse(china.inRegionPartition(AwsArnUtils.parse("arn:aws:sqs:cn-north-1:000000000000:q")));
        assertFalse(china.inRegionPartition(AwsArnUtils.parse("arn:aws:sqs:xx-nowhere-9:000000000000:q")));
        assertFalse(resolver.inRegionPartition(AwsArnUtils.parse("arn:aws-cn:sqs:us-east-1:000000000000:q")));
    }

    @Test
    void buildArnPreservesAnExplicitOwnerAcrossRegionalAndGlobalScopes() {
        RegionResolver china = new RegionResolver("cn-north-1", "000000000000");
        assertEquals("arn:aws-cn:rds:xx-nowhere-9:222222222222:db:db1",
                china.buildArn("rds", "xx-nowhere-9", "222222222222", "db:db1"));
        assertEquals("arn:aws:rds:us-east-1:222222222222:db:db1",
                china.buildArn("rds", "us-east-1", "222222222222", "db:db1"));
        assertEquals("arn:aws-cn:iam::222222222222:role/r",
                china.buildArn("iam", "", "222222222222", "role/r"));
        assertEquals("arn:aws-cn:iam::222222222222:role/r",
                china.buildArn("iam", null, "222222222222", "role/r"));
        assertEquals("arn:aws-cn:s3:::bucket", china.buildArn("s3", "", "", "bucket"));
    }

    @Test
    void getPartitionOutsideARequestIsTheDeploymentPartition() {
        assertEquals("aws", resolver.getPartition());
        assertEquals("aws-cn", new RegionResolver("cn-north-1", "000000000000").getPartition());
    }

    @Test
    void buildArnRoutesABlankRegionToTheDeploymentPartition() {
        RegionResolver govCloud = new RegionResolver("us-gov-west-1", "000000000000");
        assertEquals("arn:aws-us-gov:iam::000000000000:role/r", govCloud.buildArn("iam", "", "role/r"));
        assertEquals("arn:aws-us-gov:iam::000000000000:role/r", govCloud.buildArn("iam", null, "role/r"));
        assertEquals("arn:aws-us-gov:s3:::bucket", govCloud.buildGlobalArn("s3", "", "bucket"));
        assertEquals("arn:aws-us-gov:sqs:us-gov-west-1:000000000000:q", govCloud.buildArn("sqs", "us-gov-west-1", "q"));
        assertEquals("arn:aws:iam::000000000000:role/r", resolver.buildArn("iam", "", "role/r"));
    }

    @Test
    void resolveRegionFromHostAcceptsEveryPartitionsShapeButOnlyPublishedIds() {
        assertEquals("eusc-de-east-1", resolver.resolveRegionFromHost("abc123.execute-api.eusc-de-east-1.localhost:4566"));
        assertEquals("us-isob-east-1", resolver.resolveRegionFromHost("abc123.execute-api.us-isob-east-1.localhost"));
        assertEquals("cn-north-1", resolver.resolveRegionFromHost("abc123.execute-api.cn-north-1.amazonaws.com.cn"));
        assertNull(resolver.resolveRegionFromHost("abc123.execute-api.xx-nowhere-9.localhost:4566"));
        assertNull(resolver.resolveRegionFromHost("abc123.execute-api.my-cd-1.localhost:4566"));
    }

    private static HttpHeaders stubHeaders(String authorizationValue) {
        return stubHeaders(authorizationValue, null);
    }

    private static HttpHeaders stubHeaders(String authorizationValue, String regionSetValue) {
        return new HttpHeaders() {
            @Override public List<String> getRequestHeader(String name) {
                if ("Authorization".equalsIgnoreCase(name) && authorizationValue != null) {
                    return List.of(authorizationValue);
                }
                if ("X-Amz-Region-Set".equalsIgnoreCase(name) && regionSetValue != null) {
                    return List.of(regionSetValue);
                }
                return List.of();
            }
            @Override public String getHeaderString(String name) {
                if ("Authorization".equalsIgnoreCase(name)) return authorizationValue;
                if ("X-Amz-Region-Set".equalsIgnoreCase(name)) return regionSetValue;
                return null;
            }
            @Override public MultivaluedMap<String, String> getRequestHeaders() { return new MultivaluedHashMap<>(); }
            @Override public boolean containsHeaderString(String name, String valueSeparatorRegex,
                    Predicate<String> valuePredicate) {
                return getRequestHeader(name).stream().flatMap(value -> Arrays.stream(value.split(valueSeparatorRegex)))
                        .map(String::trim).anyMatch(valuePredicate);
            }
            @Override public List<MediaType> getAcceptableMediaTypes() { return List.of(); }
            @Override public List<Locale> getAcceptableLanguages() { return List.of(); }
            @Override public MediaType getMediaType() { return null; }
            @Override public Locale getLanguage() { return null; }
            @Override public Map<String, Cookie> getCookies() { return Map.of(); }
            @Override public Date getDate() { return null; }
            @Override public int getLength() { return 0; }
        };
    }

    @Test
    void regionFromAuthReadsHeadersWithoutSpacesAfterCommas() {
        String header = "AWS4-HMAC-SHA256 Credential=AKID/20260215/eu-west-1/s3/aws4_request,"
                + "SignedHeaders=host,Signature=abc";
        assertEquals("eu-west-1", resolver.resolveRegionFromAuth(header));
        assertEquals("eu-west-1", resolver.resolveRegionFromAuthOrNull(header));
    }

    @Test
    void regionFromAuthWithTwoCredentialsUsesTheFirstScope() {
        String header = "AWS4-HMAC-SHA256 Credential=AKID/20260215/eu-west-1/s3/aws4_request, "
                + "SignedHeaders=host, Credential=AKID/20260215/ap-south-1/s3/aws4_request";
        assertEquals("eu-west-1", resolver.resolveRegionFromAuth(header));
    }

    @Test
    void regionFromAuthWithASlashInTheKey() {
        String header = "AWS4-HMAC-SHA256 Credential=a/b/20260215/eu-west-1/s3/aws4_request, SignedHeaders=host";
        assertEquals("eu-west-1", resolver.resolveRegionFromAuth(header));
    }

    @Test
    void regionFromAuthWithASlashLaterInTheHeader() {
        String header = "AWS4-HMAC-SHA256 Credential=AKID/20260215/eu-west-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=ab/cd";
        assertEquals("eu-west-1", resolver.resolveRegionFromAuth(header));
    }

    @Test
    void regionFromAuthWithAnEightDigitRegion() {
        String header = "AWS4-HMAC-SHA256 Credential=AKID/20260215/12345678/s3/aws4_request, SignedHeaders=host";
        assertEquals("s3", resolver.resolveRegionFromAuth(header));
        assertEquals("s3", resolver.resolveRegionFromAuthOrNull(header));
    }

    @Test
    void regionFromAuthOfASigV4aHeaderIsTheServiceSegment() {
        String header = "AWS4-ECDSA-P256-SHA256 Credential=AKID/20260215/s3/aws4_request, SignedHeaders=host";
        assertEquals("s3", resolver.resolveRegionFromAuthOrNull(header));
    }

    @Test
    void regionFromAuthWithATrailingControlCharacter() {
        String header = "AWS4-HMAC-SHA256 Credential=AKID/20260215/eu-west-1/s3/aws4_request\u0001";
        assertEquals("eu-west-1", resolver.resolveRegionFromAuth(header));
    }

    @Test
    void aStoredResourcesRegionIsTheOneItsArnNamesOrTheDefault() {
        assertEquals("eu-west-1", resolver.regionOf("arn:aws:appsync:eu-west-1:000000000000:apis/abc"));
        // Records stored without an ARN, or with one that names no Region, count as the default Region's.
        assertEquals("us-east-1", resolver.regionOf(null));
        assertEquals("us-east-1", resolver.regionOf("arn:aws:iam::000000000000:role/r"));
        assertEquals("us-east-1", resolver.regionOf("not-an-arn"));
    }

    @Test
    void outsideARequestOnlyTheDefaultRegionsResourcesAreInTheRequestsRegion() {
        assertTrue(resolver.inRequestRegion("arn:aws:appsync:us-east-1:000000000000:apis/abc"));
        assertTrue(resolver.inRequestRegion(null));
        assertFalse(resolver.inRequestRegion("arn:aws:appsync:eu-west-1:000000000000:apis/abc"));
    }

    @Test
    void regionFromAuthWithAShortDateStaysDefault() {
        String header = "AWS4-HMAC-SHA256 Credential=AKID/2026021/eu-west-1/s3/aws4_request";
        assertEquals("us-east-1", resolver.resolveRegionFromAuth(header));
        assertNull(resolver.resolveRegionFromAuthOrNull(header));
    }
}
