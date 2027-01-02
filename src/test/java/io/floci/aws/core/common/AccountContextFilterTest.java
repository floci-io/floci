package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.auth.BedrockApiKeys;
import io.floci.aws.services.s3.S3Controller;
import io.floci.core.xml.XmlBuilder;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AccountContextFilterTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String DEFAULT_REGION = "us-east-1";

    private AccountResolver accountResolver;
    private RegionResolver regionResolver;
    private RequestContext requestContext;
    private Map<String, String> sessionAccounts;
    private Set<String> closedAccounts;
    private boolean allowUnknownRegions;
    private boolean strictPartitions;
    private boolean enforceIam;
    private ResolvedServiceCatalog catalog;
    private BedrockApiKeys apiKeys;
    private AccountContextFilter filter;

    @BeforeEach
    void setUp() {
        accountResolver = new AccountResolver(DEFAULT_ACCOUNT);
        regionResolver = spy(new RegionResolver(DEFAULT_REGION, DEFAULT_ACCOUNT));
        requestContext = new RequestContext();
        sessionAccounts = new HashMap<>();
        closedAccounts = new HashSet<>();
        allowUnknownRegions = false;
        strictPartitions = false;
        enforceIam = false;
        catalog = mock(ResolvedServiceCatalog.class);
        apiKeys = mock(BedrockApiKeys.class);
        when(catalog.byResourceClass(S3Controller.class)).thenReturn(Optional.of(legacyDescriptor()));
        when(catalog.canonicalCredentialScope(anyString())).thenAnswer(call -> call.getArgument(0));
        SessionAccountLookup sessionLookup = akid -> Optional.ofNullable(sessionAccounts.get(akid));
        filter = new AccountContextFilter(accountResolver, regionResolver, requestContext, sessionLookup,
                closedAccountLookup(closedAccounts::contains), this::config, () -> catalog,
                () -> apiKeys);
    }

    private ServiceDescriptor legacyDescriptor() {
        return new ServiceDescriptor("s3", "s3", true, true, "s3", "memory", 0L,
                null, ServiceProtocol.REST_XML, Set.of(ServiceProtocol.REST_XML), Set.of(),
                Set.of("s3"), Set.of(), Set.of(S3Controller.class), Set.of(), true);
    }

    /** The request the server received is one operation, which KMS reads an alias once in ({@code KmsAliasReads}). */
    @Test
    void aRequestTheServerReceivesIsMarkedAnApiRequest() {
        assertFalse(requestContext.isApiRequest());
        filter.filter(mockContext("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20260101/us-east-1/kms/aws4_request", null));
        assertTrue(requestContext.isApiRequest());
    }

    @Test
    void legacyAdmissionComesFromTheRegisteredService() {
        filter.resourceInfo = mock(ResourceInfo.class);
        doReturn(AccountContextFilterTest.class).when(filter.resourceInfo).getResourceClass();
        when(catalog.byResourceClass(AccountContextFilterTest.class))
                .thenReturn(Optional.of(legacyDescriptor()));
        filter.filter(mockContext("AWS 000000000001:signature", null));
        assertEquals("000000000001", requestContext.getAccountId());
    }

    @Test
    void anUnregisteredResourceDoesNotAdmitLegacyAuthorization() {
        filter.resourceInfo = mock(ResourceInfo.class);
        doReturn(S3Controller.class).when(filter.resourceInfo).getResourceClass();
        when(catalog.byResourceClass(S3Controller.class)).thenReturn(Optional.empty());
        filter.filter(mockContext("AWS 000000000001:signature", null));
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
    }

    private EmulatorConfig config() {
        EmulatorConfig.PartitionsConfig partitions = mock(EmulatorConfig.PartitionsConfig.class);
        when(partitions.allowUnknownRegions()).thenReturn(allowUnknownRegions);
        when(partitions.strict()).thenReturn(strictPartitions);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.partitions()).thenReturn(partitions);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.IamServiceConfig iam = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(iam);
        when(iam.enforcementEnabled()).thenReturn(enforceIam);
        return config;
    }

    @ParameterizedTest
    @ValueSource(strings = {"000000000001", "AKIAEXAMPLE", "ASIAEXAMPLE"})
    void permissiveS3LegacyHeadersUseTheCredentialAccount(String accessKeyId) {
        sessionAccounts.put(accessKeyId, "000000000001");
        filter.resourceInfo = mock(ResourceInfo.class);
        doReturn(S3Controller.class).when(filter.resourceInfo).getResourceClass();
        filter.filter(mockContext("AWS " + accessKeyId + ":signature", null));
        assertEquals("000000000001", requestContext.getAccountId());
        assertEquals(accessKeyId, requestContext.getAccessKeyId());
        assertEquals(DEFAULT_REGION, requestContext.getRegion());
    }

    @Test
    void legacyHeadersLeaveOtherResourcesAndIamEnforcementUnchanged() {
        filter.resourceInfo = mock(ResourceInfo.class);
        doReturn(AccountContextFilterTest.class).when(filter.resourceInfo).getResourceClass();
        filter.filter(mockContext("AWS 000000000001:signature", null));
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
        assertNull(requestContext.getAccessKeyId());

        doReturn(S3Controller.class).when(filter.resourceInfo).getResourceClass();
        enforceIam = true;
        filter.filter(mockContext("AWS 000000000001:signature", null));
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
        assertNull(requestContext.getAccessKeyId());
    }

    @Test
    void modernS3HeadersRetainTheirRegionAndUnknownLegacyKeysUseTheDefault() {
        filter.resourceInfo = mock(ResourceInfo.class);
        doReturn(S3Controller.class).when(filter.resourceInfo).getResourceClass();
        filter.filter(mockContext("AWS4-HMAC-SHA256 Credential=000000000001/20260617/us-west-2/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc", null));
        assertEquals("000000000001", requestContext.getAccountId());
        assertEquals("us-west-2", requestContext.getRegion());

        filter.filter(mockContext("AWS unknown-key:signature", null));
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
        assertEquals(DEFAULT_REGION, requestContext.getRegion());
        assertEquals("unknown-key", requestContext.getAccessKeyId());
        filter.filter(mockContext(null, null));
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
        assertNull(requestContext.getAccessKeyId());
    }

    @Test
    void resolvesFromAuthHeaderWhenPresent() {
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=000000000001/20260617/us-west-2/s3/aws4_request, SignedHeaders=host, Signature=abc",
            null
        );
        filter.filter(ctx);
        assertEquals("000000000001", requestContext.getAccountId());
        assertEquals("us-west-2", requestContext.getRegion());
    }

    @Test
    void aHeaderWithoutAColonIsNotParsedForAnAmbiguousRegion() {
        filter.filter(mockContext(
                "AWS4-HMAC-SHA256 Credential=AKID/20261015/us-west-2/sqs/aws4_request, SignedHeaders=host, Signature=abc",
                null));
        assertEquals("us-west-2", requestContext.getRegion());
        verify(regionResolver, never()).resolveRegionFromAuthOrNull(any());
    }

    @Test
    void resolvesFromPresignedCredentialWhenNoAuthHeader() {
        ContainerRequestContext ctx = mockContext(null,
            "000000000002/20260617/eu-west-1/s3/aws4_request");
        filter.filter(ctx);
        assertEquals("000000000002", requestContext.getAccountId());
        assertEquals("eu-west-1", requestContext.getRegion());
    }

    @Test
    void authHeaderTakesPrecedenceOverPresignedCredential() {
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=000000000001/20260617/us-west-2/s3/aws4_request, SignedHeaders=host, Signature=abc",
            "000000000002/20260617/eu-west-1/s3/aws4_request"
        );
        filter.filter(ctx);
        assertEquals("000000000001", requestContext.getAccountId());
        assertEquals("us-west-2", requestContext.getRegion());
    }

    @Test
    void fallsBackToDefaultsWhenNoAuthInfo() {
        ContainerRequestContext ctx = mockContext(null, null);
        filter.filter(ctx);
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
        assertEquals(DEFAULT_REGION, requestContext.getRegion());
        assertEquals("aws", requestContext.getPartition());
    }

    /** The signing region carries the partition: a China-signed request is a China request. */
    @Test
    void partitionFollowsTheSigningRegionOfTheAuthorizationHeader() {
        filter.filter(mockContext(
            "AWS4-HMAC-SHA256 Credential=000000000001/20260617/cn-north-1/iam/aws4_request, SignedHeaders=host, Signature=abc",
            null));
        assertEquals("cn-north-1", requestContext.getRegion());
        assertEquals("aws-cn", requestContext.getPartition());

        filter.filter(mockContext(
            "AWS4-HMAC-SHA256 Credential=000000000001/20260617/eusc-de-east-1/sqs/aws4_request, SignedHeaders=host, Signature=abc",
            null));
        assertEquals("aws-eusc", requestContext.getPartition());

        filter.filter(mockContext(
            "AWS4-HMAC-SHA256 Credential=000000000001/20260617/aws-cn-global/iam/aws4_request, SignedHeaders=host, Signature=abc",
            null));
        assertEquals("cn-northwest-1", requestContext.getRegion(), "a pseudo-region is never a request region");
        assertEquals("aws-cn", requestContext.getPartition());
    }

    @Test
    void partitionFollowsThePresignedCredentialRegion() {
        filter.filter(mockContext(null, "000000000002/20260617/us-gov-west-1/s3/aws4_request"));
        assertEquals("us-gov-west-1", requestContext.getRegion());
        assertEquals("aws-us-gov", requestContext.getPartition());
    }

    /** With no credential the request belongs to the deployment's partition, whatever it is. */
    @Test
    void anUnsignedRequestGetsTheDeploymentPartition() {
        RegionResolver china = new RegionResolver("cn-north-1", DEFAULT_ACCOUNT);
        AccountContextFilter chinaFilter = new AccountContextFilter(accountResolver, china, requestContext,
                akid -> Optional.empty(), closedAccountLookup(accountId -> false), this::config, () -> catalog,
                () -> apiKeys);
        chinaFilter.filter(mockContext(null, null));
        assertEquals("cn-north-1", requestContext.getRegion());
        assertEquals("aws-cn", requestContext.getPartition());
    }

    /** A label no partition publishes or admits is refused; the context still names it for the mappers. */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " \t")
    void anUnknownScopeRegionIsRefusedWithTheJsonSignatureError(String contentType) {
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=AKID/20260617/polygondwanaland-west-1/sqs/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null);
        when(ctx.getHeaderString("Content-Type")).thenReturn(contentType);
        if (contentType != null) {
            when(ctx.getMediaType()).thenAnswer(invocation -> MediaType.valueOf(contentType));
        }
        filter.filter(ctx);
        ArgumentCaptor<Response> aborted = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(aborted.capture());
        assertEquals(400, aborted.getValue().getStatus());
        assertEquals("InvalidSignatureException", aborted.getValue().getHeaderString("X-Amzn-Errortype"));
        assertTrue(aborted.getValue().getEntity().toString().contains("polygondwanaland-west-1"),
                aborted.getValue().getEntity().toString());
        assertEquals("polygondwanaland-west-1", requestContext.getRegion());
        assertEquals("aws", requestContext.getPartition());
    }

    @Test
    void anUnknownScopeRegionOnAnS3RequestGetsS3sXmlError() {
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=AKID/20260617/polygondwanaland-west-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null);
        filter.filter(ctx);
        ArgumentCaptor<Response> aborted = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(aborted.capture());
        assertEquals(400, aborted.getValue().getStatus());
        String body = aborted.getValue().getEntity().toString();
        assertTrue(body.contains("<Code>AuthorizationHeaderMalformed</Code>"), body);
        // XmlBuilder escapes the quotes around the label, as S3's own error document does.
        assertTrue(body.contains("the region &apos;polygondwanaland-west-1&apos; is wrong"), body);
    }

    @Test
    void anUnknownRegionInAPresignedCredentialIsRefusedToo() {
        ContainerRequestContext ctx = mockContext(null, "AKID/20260617/polygondwanaland-west-1/s3/aws4_request");
        filter.filter(ctx);
        ArgumentCaptor<Response> aborted = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(aborted.capture());
        assertEquals(400, aborted.getValue().getStatus());
    }

    /** The pattern rule is the SDKs' own: an unpublished label of a known shape is served. */
    @Test
    void aPatternAdmittedUnpublishedRegionIsServed() {
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=AKID/20260617/eu-south-9/sqs/aws4_request, SignedHeaders=host, Signature=abc",
            null);
        filter.filter(ctx);
        verify(ctx, never()).abortWith(any());
        assertEquals("eu-south-9", requestContext.getRegion());
        assertEquals("aws", requestContext.getPartition());
    }

    @Test
    void allowUnknownRegionsServesTheLabelWithItsOwnNamespace() {
        allowUnknownRegions = true;
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=AKID/20260617/polygondwanaland-west-1/sqs/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null);
        filter.filter(ctx);
        verify(ctx, never()).abortWith(any());
        assertEquals("polygondwanaland-west-1", requestContext.getRegion());
    }

    /** Strict mode: a service AWS publishes nowhere in the request's partition is refused as a 404. */
    @Test
    void strictModeRejectsAServiceThePartitionDoesNotPublish() {
        strictPartitions = true;
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=AKID/20260617/us-gov-west-1/cloudfront/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null);
        filter.filter(ctx);
        ArgumentCaptor<Response> aborted = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(aborted.capture());
        assertEquals(404, aborted.getValue().getStatus());
        assertEquals("UnknownOperationException", aborted.getValue().getHeaderString("X-Amzn-Errortype"));
        String body = aborted.getValue().getEntity().toString();
        assertTrue(body.contains("aws-us-gov"), body);
        assertEquals("aws-us-gov", requestContext.getPartition());
    }

    /** The signing name is checked, not the endpoint key: ECR signs {@code ecr} for {@code api.ecr}. */
    @Test
    void strictModeAcceptsAServiceThePartitionPublishesUnderAnotherEndpointPrefix() {
        strictPartitions = true;
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=AKID/20260617/cn-north-1/ecr/aws4_request, SignedHeaders=host, Signature=abc",
            null);
        filter.filter(ctx);
        verify(ctx, never()).abortWith(any());
        filter.filter(mockContext(null, "AKID/20260617/us-gov-west-1/iam/aws4_request"));
    }

    /** endpoints.json omits the ruleset-only services; silence there is not absence. */
    @Test
    void strictModeServesAServiceThePublishedDataDoesNotListAnywhere() {
        strictPartitions = true;
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=AKID/20260617/us-gov-west-1/fis/aws4_request, "
                    + "SignedHeaders=host, Signature=abc",
            null);
        filter.filter(ctx);
        verify(ctx, never()).abortWith(any());
    }

    @Test
    void strictModeAlsoCoversPresignedCredentials() {
        strictPartitions = true;
        ContainerRequestContext ctx = mockContext(null, "AKID/20260617/cn-north-1/lightsail/aws4_request");
        filter.filter(ctx);
        ArgumentCaptor<Response> aborted = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(aborted.capture());
        assertEquals(404, aborted.getValue().getStatus());
    }

    /** The default serves every service everywhere: the catalog is consulted only when strict. */
    @Test
    void lenientModeServesAPartitionAbsentService() {
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=AKID/20260617/us-gov-west-1/cloudfront/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null);
        filter.filter(ctx);
        verify(ctx, never()).abortWith(any());
        assertEquals("aws-us-gov", requestContext.getPartition());
    }

    @Test
    void emptyAuthHeaderFallsBackToPresignedCredential() {
        ContainerRequestContext ctx = mockContext("",
            "000000000002/20260617/eu-west-1/s3/aws4_request");
        filter.filter(ctx);
        assertEquals("000000000002", requestContext.getAccountId());
        assertEquals("eu-west-1", requestContext.getRegion());
    }

    @Test
    void emptyPresignedCredentialFallsBackToDefaults() {
        ContainerRequestContext ctx = mockContext("", "");
        filter.filter(ctx);
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
        assertEquals(DEFAULT_REGION, requestContext.getRegion());
    }

    @Test
    void resolvesAssumedRoleSessionKeyToSessionAccount() {
        sessionAccounts.put("ASIAEXAMPLESESSIONKEY", "222233334444");
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=ASIAEXAMPLESESSIONKEY/20260617/us-west-2/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null
        );
        filter.filter(ctx);
        assertEquals("222233334444", requestContext.getAccountId());
        assertEquals("us-west-2", requestContext.getRegion());
    }

    @Test
    void resolvesIamAccessKeyToOwningAccount() {
        sessionAccounts.put("AKIAEXAMPLEACCESSKEY", "333344445555");
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=AKIAEXAMPLEACCESSKEY/20260617/us-west-2/kms/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null
        );
        filter.filter(ctx);
        assertEquals("333344445555", requestContext.getAccountId());
        assertEquals("us-west-2", requestContext.getRegion());
    }

    /** The account's own 12-digit key, an IAM user's key and a session in the account all resolve to it. */
    @ParameterizedTest
    @ValueSource(strings = {"333344445555", "AKIAEXAMPLEACCESSKEY", "ASIAEXAMPLESESSIONKEY"})
    void aClosedAccountsCredentialIsRefused(String accessKeyId) {
        sessionAccounts.put("AKIAEXAMPLEACCESSKEY", "333344445555");
        sessionAccounts.put("ASIAEXAMPLESESSIONKEY", "333344445555");
        closedAccounts.add("333344445555");
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/20260617/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null
        );

        filter.filter(ctx);

        assertRefusedAsUnrecognized(ctx);
    }

    @Test
    void aClosedAccountsPresignedRequestIsRefused() {
        closedAccounts.add("333344445555");
        ContainerRequestContext ctx = mockContext(null, "333344445555/20260617/us-east-1/sqs/aws4_request");

        filter.filter(ctx);

        assertRefusedAsUnrecognized(ctx);
    }

    @Test
    void aClosedAccountsS3RequestGetsS3sError() {
        closedAccounts.add("333344445555");
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=333344445555/20260617/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null
        );

        filter.filter(ctx);

        assertRefusedAsS3InvalidAccessKey(ctx);
    }

    @Test
    void aClosedAccountsLegacyS3SignatureGetsS3sError() {
        filter.resourceInfo = mock(ResourceInfo.class);
        doReturn(S3Controller.class).when(filter.resourceInfo).getResourceClass();
        closedAccounts.add("333344445555");
        ContainerRequestContext ctx = mockContext("AWS 333344445555:signature", null);

        filter.filter(ctx);

        assertRefusedAsS3InvalidAccessKey(ctx);
    }

    @Test
    void noAccountIsClosedWithoutOrganizations() {
        @SuppressWarnings("unchecked")
        Instance<ClosedAccountLookup> absent = mock(Instance.class);
        AccountContextFilter withoutOrganizations = new AccountContextFilter(accountResolver, regionResolver,
                requestContext, akid -> Optional.empty(), absent, this::config, () -> catalog,
                () -> apiKeys);
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=333344445555/20260617/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null
        );

        withoutOrganizations.filter(ctx);

        assertEquals("333344445555", requestContext.getAccountId());
        verify(ctx, never()).abortWith(any());
    }

    @Test
    void anotherAccountIsServedWhileOneIsClosed() {
        closedAccounts.add("333344445555");
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=444455556666/20260617/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null
        );

        filter.filter(ctx);

        assertEquals("444455556666", requestContext.getAccountId());
        verify(ctx, never()).abortWith(any());
    }

    private static Instance<ClosedAccountLookup> closedAccountLookup(ClosedAccountLookup lookup) {
        @SuppressWarnings("unchecked")
        Instance<ClosedAccountLookup> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(lookup);
        return instance;
    }

    private static void assertRefusedAsUnrecognized(ContainerRequestContext ctx) {
        ArgumentCaptor<Response> aborted = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(aborted.capture());
        assertEquals(403, aborted.getValue().getStatus());
        AwsErrorResponse error = (AwsErrorResponse) aborted.getValue().getEntity();
        assertEquals("UnrecognizedClientException", error.type());
        assertEquals("The security token included in the request is invalid.", error.message());
    }

    private static void assertRefusedAsS3InvalidAccessKey(ContainerRequestContext ctx) {
        ArgumentCaptor<Response> aborted = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(aborted.capture());
        assertEquals(403, aborted.getValue().getStatus());
        assertTrue(aborted.getValue().getEntity().toString().contains("<Code>InvalidAccessKeyId</Code>"),
                aborted.getValue().getEntity().toString());
    }

    @Test
    void resolvesIamAccessKeyFromPresignedCredential() {
        sessionAccounts.put("AKIAPRESIGNEDACCESSKEY", "444455556666");
        ContainerRequestContext ctx = mockContext(null,
            "AKIAPRESIGNEDACCESSKEY/20260617/eu-central-1/s3/aws4_request");
        filter.filter(ctx);
        assertEquals("444455556666", requestContext.getAccountId());
        assertEquals("eu-central-1", requestContext.getRegion());
    }

    @Test
    void twelveDigitAkidWinsOverSessionLookup() {
        sessionAccounts.put("000000000001", "999999999999");
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=000000000001/20260617/us-west-2/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null
        );
        filter.filter(ctx);
        assertEquals("000000000001", requestContext.getAccountId());
    }

    @Test
    void unknownSessionKeyFallsBackToDefault() {
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=ASIAUNKNOWNKEY/20260617/us-west-2/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null
        );
        filter.filter(ctx);
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
    }

    @Test
    void resolvesSessionKeyFromPresignedCredential() {
        sessionAccounts.put("ASIAPRESIGNEDKEY", "555566667777");
        ContainerRequestContext ctx = mockContext(null,
            "ASIAPRESIGNEDKEY/20260617/eu-west-1/s3/aws4_request");
        filter.filter(ctx);
        assertEquals("555566667777", requestContext.getAccountId());
        assertEquals("eu-west-1", requestContext.getRegion());
    }

    @Test
    void pinnedAccountWinsOverTheAuthorizationHeader() {
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=000000000001/20260617/us-west-2/s3/aws4_request, SignedHeaders=host, Signature=abc",
            null
        );
        when(ctx.getProperty(AccountContextFilter.PINNED_ACCOUNT_PROPERTY)).thenReturn("111122223333");
        filter.filter(ctx);
        assertEquals("111122223333", requestContext.getAccountId());
        assertEquals(DEFAULT_REGION, requestContext.getRegion());
    }

    @Test
    void aRequestPinnedToAClosedAccountIsRefused() {
        closedAccounts.add("111122223333");
        ContainerRequestContext ctx = mockContext("Bearer eyJhbGciOiJSUzI1NiJ9.e30.c2ln", null);
        when(ctx.getProperty(AccountContextFilter.PINNED_ACCOUNT_PROPERTY)).thenReturn("111122223333");

        filter.filter(ctx);

        assertRefusedAsUnrecognized(ctx);
    }

    @Test
    void pinnedAccountAppliesToAnUnsignedRequest() {
        ContainerRequestContext ctx = mockContext("Basic Y2xpZW50OnNlY3JldA==", null);
        when(ctx.getProperty(AccountContextFilter.PINNED_ACCOUNT_PROPERTY)).thenReturn("111122223333");
        filter.filter(ctx);
        assertEquals("111122223333", requestContext.getAccountId());
    }

    /** A Query SDK parses only an XML error body, and this filter runs before the protocol claim. */
    @Test
    void anUnknownScopeRegionOnAFormEncodedRequestGetsTheQueryXmlError() {
        ContainerRequestContext ctx = mockContext(
            "AWS4-HMAC-SHA256 Credential=AKID/20260617/polygondwanaland-west-1/sts/aws4_request, "
                + "SignedHeaders=host, Signature=abc",
            null);
        when(ctx.getMediaType()).thenReturn(MediaType.APPLICATION_FORM_URLENCODED_TYPE);
        filter.filter(ctx);
        ArgumentCaptor<Response> aborted = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(aborted.capture());
        String body = aborted.getValue().getEntity().toString();
        assertEquals(400, aborted.getValue().getStatus());
        assertEquals(MediaType.APPLICATION_XML_TYPE, aborted.getValue().getMediaType());
        assertTrue(body.contains("<Code>InvalidSignatureException</Code>"), body);
        assertTrue(body.contains("polygondwanaland-west-1"), body);
    }

    @Test
    void nonSigV4AuthHeaderDoesNotSelectAccount() {
        ContainerRequestContext ctx = mockContext(
                "X Credential=111122223333/20260617/us-west-2/s3/aws4_request",
                null);
        filter.filter(ctx);
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
    }

    @Test
    void bareCredentialHeaderSelectsNeitherAccountNorRegion() {
        ContainerRequestContext ctx = mockContext(
                "Credential=111122223333/20260617/us-west-2/s3/aws4_request",
                null);
        filter.filter(ctx);
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
        assertEquals(DEFAULT_REGION, requestContext.getRegion());
    }

    @Test
    void unrecognisedAuthHeaderStopsQueryCredentialFromSelectingAccount() {
        ContainerRequestContext ctx = mockContext("Credential=111122223333/20260617/us-west-2/s3/aws4_request",
                "444455556666/20260617/eu-west-1/s3/aws4_request");
        filter.filter(ctx);
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
        assertEquals(DEFAULT_REGION, requestContext.getRegion());
    }

    @Test
    void blankAuthHeaderDoesNotHidePresignedQueryCredential() {
        ContainerRequestContext ctx = mockContext("   ", "111122223333/20260617/eu-west-1/s3/aws4_request");
        filter.filter(ctx);
        assertEquals("111122223333", requestContext.getAccountId());
        assertEquals("eu-west-1", requestContext.getRegion());
    }

    @Test
    void presignedCredentialWithoutAlgorithmDoesNotSelectAccount() {
        ContainerRequestContext ctx = mockContext(null,
                "111122223333/20260617/eu-west-1/s3/aws4_request", null);
        filter.filter(ctx);
        assertEquals(DEFAULT_ACCOUNT, requestContext.getAccountId());
        assertEquals(DEFAULT_REGION, requestContext.getRegion());
    }

    @Test
    void populatesAccessKeyIdInRequestContextFromAuthHeader() {
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20261001/us-east-1/sqs/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        ContainerRequestContext ctx = mockContext(auth, null);
        filter.filter(ctx);
        assertEquals("AKIAIOSFODNN7EXAMPLE", requestContext.getAccessKeyId());
    }

    @Test
    void populatesAccessKeyIdInRequestContextFromPresignedQuery() {
        ContainerRequestContext ctx = mockContext(null,
                "AKIAIOSFODNN7EXAMPLE/20261001/us-east-1/sqs/aws4_request", "AWS4-HMAC-SHA256");
        filter.filter(ctx);
        assertEquals("AKIAIOSFODNN7EXAMPLE", requestContext.getAccessKeyId());
    }

    @Test
    void accessKeyIdIsNullWhenNoAuthInfo() {
        ContainerRequestContext ctx = mockContext(null, null);
        filter.filter(ctx);
        assertNull(requestContext.getAccessKeyId());
    }

    @Test
    void populatesSessionTokenInRequestContextFromHeader() {
        String auth = "AWS4-HMAC-SHA256 Credential=ASIAIOSFODNN7EXAMPLE/20261001/us-east-1/sqs/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        ContainerRequestContext ctx = mockContext(auth, null, null, "my-session-token");
        filter.filter(ctx);
        assertEquals("ASIAIOSFODNN7EXAMPLE", requestContext.getAccessKeyId());
        assertEquals("my-session-token", requestContext.getSessionToken());
    }

    @Test
    void populatesSessionTokenInRequestContextFromPresignedQuery() {
        ContainerRequestContext ctx = mockContext(null,
                "ASIAIOSFODNN7EXAMPLE/20261001/us-east-1/sqs/aws4_request", "AWS4-HMAC-SHA256", "query-token");
        filter.filter(ctx);
        assertEquals("ASIAIOSFODNN7EXAMPLE", requestContext.getAccessKeyId());
        assertEquals("query-token", requestContext.getSessionToken());
    }

    private ContainerRequestContext mockContext(String authHeader, String xAmzCredential) {
        return mockContext(authHeader, xAmzCredential, xAmzCredential != null ? "AWS4-HMAC-SHA256" : null, null);
    }

    private ContainerRequestContext mockContext(String authHeader, String xAmzCredential, String xAmzAlgorithm) {
        return mockContext(authHeader, xAmzCredential, xAmzAlgorithm, null);
    }

    private ContainerRequestContext mockContext(String authHeader, String xAmzCredential,
                                                String xAmzAlgorithm, String xAmzSecurityToken) {
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        when(ctx.getHeaderString("Authorization")).thenReturn(authHeader);
        if (xAmzSecurityToken != null) {
            when(ctx.getHeaderString("X-Amz-Security-Token")).thenReturn(xAmzSecurityToken);
        }

        UriInfo uriInfo = mock(UriInfo.class);
        MultivaluedMap<String, String> queryParams = new MultivaluedHashMap<>();
        if (xAmzCredential != null) {
            queryParams.add("X-Amz-Credential", xAmzCredential);
        }
        if (xAmzAlgorithm != null) {
            queryParams.add("X-Amz-Algorithm", xAmzAlgorithm);
        }
        if (xAmzSecurityToken != null && authHeader == null) {
            queryParams.add("X-Amz-Security-Token", xAmzSecurityToken);
        }
        when(uriInfo.getQueryParameters()).thenReturn(queryParams);
        when(uriInfo.getPath()).thenReturn("/");
        when(ctx.getUriInfo()).thenReturn(uriInfo);
        when(ctx.getMethod()).thenReturn("POST");

        return ctx;
    }
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void colonRefusalPrecedesStrictPartitionServiceRefusal(boolean query) {
        allowUnknownRegions = true;
        strictPartitions = true;
        RegionResolver gov = new RegionResolver("us-gov-west-1", DEFAULT_ACCOUNT);
        AccountContextFilter govFilter = new AccountContextFilter(accountResolver, gov, requestContext,
                key -> Optional.empty(), closedAccountLookup(accountId -> false), this::config, () -> catalog,
                () -> apiKeys);
        String credential = "AKID/20261015/custom:222222222222/cloudfront/aws4_request";
        ContainerRequestContext ctx = mockContext(query ? null : "AWS4-HMAC-SHA256 Credential=" + credential,
                query ? credential : null);
        govFilter.filter(ctx);
        ArgumentCaptor<Response> error = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(error.capture());
        assertEquals(400, error.getValue().getStatus());
        assertEquals("InvalidSignatureException", error.getValue().getHeaderString("X-Amzn-Errortype"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"AKID:alias/20261015/us-east-1/sqs/aws4_request",
            "AKID/20261015/us-east-1/custom:service/aws4_request"})
    void aColonOutsideTheRegionDoesNotChangeAdmission(String credential) {
        ContainerRequestContext ctx = mockContext("AWS4-HMAC-SHA256 Credential=" + credential, null);
        filter.filter(ctx);
        verify(ctx, never()).abortWith(any());
        assertEquals(DEFAULT_REGION, requestContext.getRegion());
    }

}
