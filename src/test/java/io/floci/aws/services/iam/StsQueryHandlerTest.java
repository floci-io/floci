package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IdentityPoolTokenKeys;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.OidcIssuerKeyLookup;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.WebIdentityToken;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.iam.model.DelegationRequest;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.OutboundWebIdentityFederation;
import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class StsQueryHandlerTest {

    private static final String REGION = "us-east-1";
    private static final Pattern SECRET_ACCESS_KEY =
            Pattern.compile("<SecretAccessKey>([^<]+)</SecretAccessKey>");
    private static final Pattern SESSION_TOKEN =
            Pattern.compile("<SessionToken>([^<]+)</SessionToken>");

    private static final Pattern SESSION_TOKEN_SIZE =
            Pattern.compile("<SessionTokenSize>([^<]+)</SessionTokenSize>");
    private static final Pattern SESSION_TOKEN_UTILIZATION =
            Pattern.compile("<SessionTokenUtilization>([^<]+)</SessionTokenUtilization>");
    private static final Pattern PACKED_POLICY_SIZE =
            Pattern.compile("<PackedPolicySize>([^<]+)</PackedPolicySize>");

    private static final Pattern ARN = Pattern.compile("<Arn>([^<]+)</Arn>");
    private static final Pattern EXPIRATION = Pattern.compile("<Expiration>([^<]+)</Expiration>");

    private static StsQueryHandler newHandler() {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setArn("arn:aws:iam::000000000000:role/TestRole");
        return newHandler(role);
    }

    private static StsQueryHandler newHandler(IamRole role) {
        return newHandler(role, new RegionResolver(REGION, "000000000000"));
    }

    private static StsQueryHandler newHandlerForRegion(RegionResolver regionResolver) {
        return newHandler((IamRole) null, regionResolver);
    }

    private static StsQueryHandler newHandler(IamRole role, RegionResolver regionResolver) {
        IamService iamService = mock(IamService.class);
        when(iamService.findRole(anyString(), anyString())).thenReturn(Optional.ofNullable(role));
        return newHandler(iamService, regionResolver);
    }

    private static StsQueryHandler newHandler(IamService iamService, RegionResolver regionResolver) {
        return newHandler(iamService, regionResolver, Clock.systemUTC());
    }

    private static StsQueryHandler newHandler(IamService iamService, RegionResolver regionResolver, Clock clock) {
        return newHandler(iamService, regionResolver, clock, mock(DelegationRequestService.class));
    }

    private static StsQueryHandler newHandler(IamService iamService, RegionResolver regionResolver,
                                              Clock clock, DelegationRequestService delegation) {
        return newHandler(iamService, regionResolver, clock, delegation,
                mock(WebIdentityTokenIssuer.class));
    }

    private static StsQueryHandler newHandler(IamService iamService, RegionResolver regionResolver,
                                              Clock clock, DelegationRequestService delegation,
                                              WebIdentityTokenIssuer tokenIssuer) {
        return newHandler(iamService, regionResolver, clock, delegation, tokenIssuer,
                mock(WebIdentityTokenVerifier.class));
    }

    private static StsQueryHandler newHandler(IamService iamService, RegionResolver regionResolver,
                                              Clock clock, DelegationRequestService delegation,
                                              WebIdentityTokenIssuer tokenIssuer, WebIdentityTokenVerifier verifier) {
        return newHandler(iamService, regionResolver, clock, delegation, tokenIssuer, verifier,
                mock(IdentityPoolTokenKeys.class));
    }

    private static StsQueryHandler newHandler(IamService iamService, RegionResolver regionResolver,
                                              Clock clock, DelegationRequestService delegation,
                                              WebIdentityTokenIssuer tokenIssuer, WebIdentityTokenVerifier verifier,
                                              IdentityPoolTokenKeys identityPoolKeys) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.IamServiceConfig iam = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(iam);
        when(iam.enforcementEnabled()).thenReturn(false);

        return new StsQueryHandler(
                iamService,
                new AccountResolver("000000000000"),
                regionResolver,
                config,
                mock(AssumeRolePolicyEvaluator.class),
                mock(WebIdentityTrustPolicyEvaluator.class),
                verifier,
                mock(OidcIssuerKeyLookup.class),
                identityPoolKeys,
                mock(JwtSignatureVerifier.class),
                mock(SAMLProviderService.class),
                mock(SAMLTrustPolicyEvaluator.class),
                delegation,
                mock(CentralRootAccess.class),
                tokenIssuer,
                new RequestContext(),
                mock(CurrentVertxRequest.class),
                clock);
    }

    @ParameterizedTest
    @CsvSource({"false, absent, 3600", "false, 900, 900", "false, 3600, 3600",
            "false, 3601, 3600", "false, 129600, 3600", "true, absent, 43200",
            "true, 900, 900", "true, 3600, 3600", "true, 3601, 3601", "true, 129600, 129600"})
    void accountTokensAreCappedWhileIamUserDurationsArePreserved(boolean knownUser, String duration,
                                                                 int expectedSeconds) {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        for (String action : new String[]{"GetSessionToken", "GetFederationToken"}) {
            IamService service = mock(IamService.class);
            when(service.isKnownAccessKey("AKIAlongterm")).thenReturn(knownUser);
            StsQueryHandler handler = newHandler(service, new RegionResolver(REGION, "000000000000"),
                    Clock.fixed(now, ZoneOffset.UTC));
            setCaller(handler, "AKIAlongterm", "-");
            MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
            params.putSingle("Name", "duration");
            if (!"absent".equals(duration)) {
                params.putSingle("DurationSeconds", duration);
            }
            Response response = handler.handle(action, params);
            assertEquals(200, response.getStatus(), response.getEntity().toString());
            Instant expected = now.plusSeconds(expectedSeconds);
            assertEquals(expected.toString(), extract(EXPIRATION, response.getEntity().toString()), action);
            ArgumentCaptor<Instant> expiration = ArgumentCaptor.forClass(Instant.class);
            verify(service).registerIssuedSession(anyString(), anyString(), anyString(),
                    "GetSessionToken".equals(action) ? isNull() : anyString(), expiration.capture(),
                    isNull(), eq("000000000000"), eq("AKIAlongterm"));
            assertEquals(expected, expiration.getValue());
        }
    }

    @ParameterizedTest
    @CsvSource({"ASIAtemporary, AKIAlongterm", "-, ASIAtemporary", "ASIAtemporary, -",
            "blank, ASIAtemporary", "space, ASIAtemporary"})
    void temporaryHeaderOrQueryCallerIsRejectedBeforeSessionRegistration(String headerKey, String queryKey) {
        for (String action : new String[]{"GetSessionToken", "GetFederationToken"}) {
            IamService service = mock(IamService.class);
            StsQueryHandler handler = newHandler(service, new RegionResolver(REGION, "000000000000"));
            setCaller(handler, headerKey, queryKey);
            Response response = handler.handle(action, new MultivaluedHashMap<>());
            assertEquals(403, response.getStatus());
            assertTrue(response.getEntity().toString().contains("<Code>AccessDenied</Code>"));
            assertTrue(response.getEntity().toString().contains("Cannot call " + action + " with session credentials"));
            // The refusal reads the caller's ARN for its log line, and nothing else.
            verify(service).resolveCallerArn(any());
            verifyNoMoreInteractions(service);
        }
    }

    @ParameterizedTest
    @CsvSource({"AKIAlongterm, ASIAtemporary", "-, AKIAlongterm", "-, -",
            "blank, AKIAlongterm", "space, AKIAlongterm", "blank, -", "space, -"})
    void longTermAndAnonymousCompatibilityCallsKeepExistingIssuance(String headerKey, String queryKey) {
        for (String action : new String[]{"GetSessionToken", "GetFederationToken"}) {
            StsQueryHandler handler = newHandler();
            setCaller(handler, headerKey, queryKey);
            MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
            if ("GetFederationToken".equals(action)) {
                params.putSingle("Name", "caller");
            }
            Response response = handler.handle(action, params);
            assertEquals(200, response.getStatus());
        }
    }

    /**
     * A session policy naming an incomplete ARN is refused by the operations that refuse one before anything is
     * minted, with the message recorded of each, and passes where the operation takes no policy.
     */
    @Test
    void aSessionPolicyNamingAnIncompleteArnIsRefusedBeforeAnythingIsMinted() {
        IamService iamService = mock(IamService.class);
        StsQueryHandler handler = newHandler(iamService, new RegionResolver(REGION, "000000000000"));
        setCaller(handler, "AKIAlongterm", "-");
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Name", "caller");
        params.putSingle("Policy", "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"sqs:*\",\"Resource\":\"arn:aws:sqs\"}]}");

        AwsException refused = assertThrows(AwsException.class, () -> handler.handle("GetFederationToken", params));

        assertEquals("MalformedPolicyDocument", refused.getErrorCode());
        assertEquals("The following resources are invalid : arn:aws:sqs", refused.getMessage());
        verifyNoInteractions(iamService);
        assertEquals(200, handler.handle("GetSessionToken", params).getStatus());
    }

    /**
     * A duration the constraint check accepted is the duration the caller gets. The check reads a
     * Query number with the whitespace around it off, so a padded value passes its range, and the
     * read behind it takes it off as well: parsing the raw value would throw and fall back to the
     * default, so a request asking for an hour would have been handed the twelve hours
     * {@code GetSessionToken} defaults to, or the five minutes a web identity token defaults to.
     */
    @Test
    void aPaddedDurationIsTheOneAskedForRatherThanTheDefault() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        IamService iamService = mock(IamService.class);
        StsQueryHandler sessions =
                newHandler(iamService, new RegionResolver(REGION, "000000000000"), clock);
        setCaller(sessions, "AKIAlongterm", "-");

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("DurationSeconds", " 3600 ");

        Response session = sessions.handle("GetSessionToken", params);

        assertEquals(200, session.getStatus(), (String) session.getEntity());
        assertEquals("2026-01-01T01:00:00Z", extract(EXPIRATION, (String) session.getEntity()));

        when(iamService.findEnabledOutboundWebIdentityFederation())
                .thenReturn(Optional.of(enabledFederation()));
        WebIdentityTokenIssuer tokenIssuer = mock(WebIdentityTokenIssuer.class);
        when(tokenIssuer.mint(any(), anyString(), anyString(), anyList(), any(), any(), any()))
                .thenReturn("header.claims.signature");
        StsQueryHandler tokens = newHandler(iamService, new RegionResolver(REGION, "000000000000"),
                clock, mock(DelegationRequestService.class), tokenIssuer);
        setCaller(tokens, "AKIAlongterm", "-");

        MultivaluedMap<String, String> tokenParams = new MultivaluedHashMap<>();
        tokenParams.putSingle("Audience.member.1", "app");
        tokenParams.putSingle("SigningAlgorithm", "RS256");
        tokenParams.putSingle("DurationSeconds", " 1800 ");

        Response token = tokens.handle("GetWebIdentityToken", tokenParams);

        assertEquals(200, token.getStatus(), (String) token.getEntity());
        assertEquals("2026-01-01T00:30:00Z", extract(EXPIRATION, (String) token.getEntity()));
    }

    /** The account's federation state with the feature on, which the operation reads the issuer from. */
    private static OutboundWebIdentityFederation enabledFederation() {
        OutboundWebIdentityFederation federation = new OutboundWebIdentityFederation();
        federation.setEnabled(true);
        federation.setIssuerIdentifier("https://sts.us-east-1.amazonaws.com/000000000000");
        return federation;
    }

    /**
     * A caller on temporary credentials "cannot use this operation to extend the lifetime of a
     * session beyond what was granted when the session was originally created", so the ceiling on
     * a web identity token is the session's own expiration. The boundary is that instant itself: a
     * token ending exactly with the session is issued, and one ending a second later is not, which
     * is why the clock is fixed here rather than read. A long-term caller has no session to
     * escalate, so only the duration's own 3600 holds it.
     */
    @ParameterizedTest
    @CsvSource({"ASIASESSION, 299, 200", "ASIASESSION, 300, 200", "ASIASESSION, 301, 403",
            "ASIASESSION, 3600, 403", "AKIALONGTERM, 3600, 200"})
    void aWebIdentityTokenCannotOutliveTheCallersSession(String accessKeyId, String duration,
                                                         int expectedStatus) {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        IamService iamService = mock(IamService.class);
        when(iamService.findEnabledOutboundWebIdentityFederation())
                .thenReturn(Optional.of(enabledFederation()));
        when(iamService.findSessionExpiration("ASIASESSION"))
                .thenReturn(Optional.of(now.plusSeconds(300)));
        WebIdentityTokenIssuer tokenIssuer = mock(WebIdentityTokenIssuer.class);
        when(tokenIssuer.mint(any(), anyString(), anyString(), anyList(), any(), any(), any()))
                .thenReturn("header.claims.signature");
        StsQueryHandler handler = newHandler(iamService, new RegionResolver(REGION, "000000000000"),
                Clock.fixed(now, ZoneOffset.UTC), mock(DelegationRequestService.class),
                tokenIssuer);
        setCaller(handler, accessKeyId, "-");

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Audience.member.1", "app");
        params.putSingle("SigningAlgorithm", "RS256");
        params.putSingle("DurationSeconds", duration);
        Response response = handler.handle("GetWebIdentityToken", params);

        String body = (String) response.getEntity();
        assertEquals(expectedStatus, response.getStatus(), body);
        if (expectedStatus == 403) {
            assertTrue(body.contains("<Code>SessionDurationEscalationException</Code>"), body);
            assertTrue(body.contains("You cannot use this operation to extend the lifetime of a"
                    + " session beyond what was granted when the session was originally created."),
                    body);
            verifyNoInteractions(tokenIssuer);
        } else {
            verify(tokenIssuer).mint(any(), anyString(), anyString(), anyList(), any(), any(),
                    any());
        }
    }

    /**
     * A temporary credential the session store no longer knows is refused as expired rather than
     * minted for. The lookup comes back empty for a session that has gone, which would otherwise
     * fall through to the account root ARN this file hands a caller it cannot resolve, and a
     * token's subject is signed and outlives the request that asked for it.
     */
    @Test
    void aTemporaryCredentialWithNoLiveSessionIsRefusedRatherThanSignedAsRoot() {
        IamService iamService = mock(IamService.class);
        when(iamService.findEnabledOutboundWebIdentityFederation())
                .thenReturn(Optional.of(enabledFederation()));
        WebIdentityTokenIssuer tokenIssuer = mock(WebIdentityTokenIssuer.class);
        StsQueryHandler handler = newHandler(iamService, new RegionResolver(REGION, "000000000000"),
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
                mock(DelegationRequestService.class), tokenIssuer);
        setCaller(handler, "ASIAGONE", "-");

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Audience.member.1", "app");
        params.putSingle("SigningAlgorithm", "RS256");
        Response response = handler.handle("GetWebIdentityToken", params);

        String body = (String) response.getEntity();
        assertEquals(403, response.getStatus(), body);
        assertTrue(body.contains("<Code>ExpiredTokenException</Code>"), body);
        assertTrue(body.contains("The security token included in the request has expired."), body);
        assertFalse(body.contains(":root"), body);
        verifyNoInteractions(tokenIssuer);
    }

    private static void setCaller(StsQueryHandler handler, String headerKey, String queryKey) {
        handler.headers = mock(HttpHeaders.class);
        if (!"-".equals(headerKey)) {
            String authorization = switch (headerKey) {
                case "blank" -> "";
                case "space" -> " ";
                default -> "AWS4-HMAC-SHA256 Credential=" + headerKey + "/20261013/us-east-1/sts/aws4_request";
            };
            when(handler.headers.getHeaderString("Authorization")).thenReturn(authorization);
        }
        handler.uriInfo = mock(UriInfo.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        if (!"-".equals(queryKey)) {
            query.putSingle("X-Amz-Credential", queryKey + "/20261013/us-east-1/sts/aws4_request");
        }
        when(handler.uriInfo.getQueryParameters()).thenReturn(query);
    }

    @Test
    void getSessionTokenIssuesFortyCharSecretAndTwoHundredCharToken() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();

        Response response = newHandler().handle("GetSessionToken", params);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertEquals(40, extract(SECRET_ACCESS_KEY, body).length());
        assertEquals(200, extract(SESSION_TOKEN, body).length());
    }

    /**
     * {@code MinimumSessionTokenSize} is the size materialized rather than a value only validated:
     * every operation that models it mints its token through one writer, so asking for 1024
     * characters gets 1024 on each of them. A request asking for less than the 200 this emulator
     * mints gets the 200, which is what a minimum asks for. Each operation is asked on its own
     * rather than the writer being trusted through one of them, so an operation that stopped
     * reading the member is caught here. The two the model carries that this harness cannot reach
     * are pinned where their requests can be built: {@code StsAssumeRootIntegrationTest} on
     * {@code AssumeRoot} and {@code AssumeRoleWithSamlValidationIntegrationTest} on
     * {@code AssumeRoleWithSAML}, which needs a signed assertion before a token is minted at all.
     */
    @ParameterizedTest
    @ValueSource(strings = {"GetSessionToken", "AssumeRole", "AssumeRoleWithWebIdentity",
            "GetFederationToken"})
    void theSessionTokenIsAsLongAsTheRequestAsksFor(String action) {
        MultivaluedMap<String, String> asked = sessionRequest(action);
        asked.putSingle("MinimumSessionTokenSize", "1024");

        Response response = newHandler().handle(action, asked);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        assertEquals(1024, extract(SESSION_TOKEN, (String) response.getEntity()).length());

        MultivaluedMap<String, String> under = sessionRequest(action);
        under.putSingle("MinimumSessionTokenSize", "10");

        String shorter = (String) newHandler().handle(action, under).getEntity();

        assertEquals(200, extract(SESSION_TOKEN, shorter).length());
    }

    /**
     * What a session cost is published as the two members that replace the deprecated one: the
     * size the token comes to in bytes, and that size as the percentage of the 4,096-byte limit it
     * consumes. A token asked to be 1024 characters is a quarter of the limit, and the pair is
     * asked of each operation on its own so one that stopped publishing it is caught here. The two
     * this harness cannot reach are pinned where their requests can be built, as the token length
     * above is.
     */
    @ParameterizedTest
    @ValueSource(strings = {"GetSessionToken", "AssumeRole", "AssumeRoleWithWebIdentity",
            "GetFederationToken"})
    void theSizeMembersReportTheTokenAndItsShareOfTheLimit(String action) {
        MultivaluedMap<String, String> params = sessionRequest(action);
        params.putSingle("MinimumSessionTokenSize", "1024");

        String body = (String) newHandler().handle(action, params).getEntity();

        assertEquals("1024", extract(SESSION_TOKEN_SIZE, body));
        assertEquals("25", extract(SESSION_TOKEN_UTILIZATION, body));
    }

    /**
     * The member AWS deprecated is published where its response still declares it, carrying the
     * same percentage as the member that replaces it, and nowhere else: a session minted out of
     * the caller's own credentials never packed anything, and its response declares neither that
     * member nor the refusal.
     */
    @Test
    void theDeprecatedMemberIsPublishedOnlyWhereItsResponseDeclaresIt() {
        String assumed = (String) newHandler()
                .handle("AssumeRole", sessionRequest("AssumeRole")).getEntity();

        assertEquals(extract(SESSION_TOKEN_UTILIZATION, assumed), extract(PACKED_POLICY_SIZE, assumed));

        String longTerm = (String) newHandler()
                .handle("GetSessionToken", sessionRequest("GetSessionToken")).getEntity();

        assertFalse(PACKED_POLICY_SIZE.matcher(longTerm).find(), longTerm);
    }

    /**
     * What a session's size counts is the state the operation declares, read from the generated
     * request shapes rather than named per operation in the handler. These are the declarations
     * the measure turns on, so a regenerated file that stopped carrying an operation is caught
     * here rather than by a session quietly reporting its token alone.
     */
    @Test
    void theGeneratedShapesDeclareTheStateEachSessionCarries() {
        assertTrue(StsRequestShapes.hasMember("AssumeRole", "Policy"));
        assertTrue(StsRequestShapes.hasMember("AssumeRole", "PolicyArns"));
        assertTrue(StsRequestShapes.hasMember("AssumeRole", "Tags"));
        assertTrue(StsRequestShapes.hasMember("GetFederationToken", "Policy"));
        assertTrue(StsRequestShapes.hasMember("GetFederationToken", "Tags"));
        assertTrue(StsRequestShapes.hasMember("AssumeRoleWithSAML", "Policy"));
        assertTrue(StsRequestShapes.hasMember("AssumeRoleWithWebIdentity", "Policy"));

        // A session tag reaches these two inside the assertion or the token rather than as a
        // member of the request, and the two below carry no state into their token at all.
        assertFalse(StsRequestShapes.hasMember("AssumeRoleWithSAML", "Tags"));
        assertFalse(StsRequestShapes.hasMember("AssumeRoleWithWebIdentity", "Tags"));
        assertFalse(StsRequestShapes.hasMember("GetSessionToken", "Policy"));
        assertFalse(StsRequestShapes.hasMember("GetSessionToken", "Tags"));
        assertFalse(StsRequestShapes.hasMember("AssumeRoot", "Policy"));
        assertFalse(StsRequestShapes.hasMember("AssumeRoot", "Tags"));

        // The one operation that chains tags is the one declaring the keys to chain them under,
        // which is what the inheritance reads rather than naming the operation itself.
        assertTrue(StsRequestShapes.hasMember("AssumeRole", "TransitiveTagKeys"));
        assertFalse(StsRequestShapes.hasMember("GetFederationToken", "TransitiveTagKeys"));
        assertFalse(StsRequestShapes.hasMember("AssumeRoleWithSAML", "TransitiveTagKeys"));
        assertFalse(StsRequestShapes.hasMember("AssumeRoleWithWebIdentity", "TransitiveTagKeys"));
    }

    /**
     * The tags the request's own {@code Tags} member carries are recorded on the session the
     * operation mints, which is what its requests then publish as {@code aws:PrincipalTag}. An
     * operation that declares no such member records nothing: the long-term session mints from the
     * caller's own credentials and takes no tags at all.
     */
    @Test
    void theTagsAnOperationDeclaresAreRecordedOnTheSessionItMints() {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setArn("arn:aws:iam::000000000000:role/TestRole");
        IamService assumed = mock(IamService.class);
        when(assumed.findRole(anyString(), anyString())).thenReturn(Optional.of(role));
        MultivaluedMap<String, String> params = sessionRequest("AssumeRole");
        params.putSingle("Tags.member.1.Key", "Project");
        params.putSingle("Tags.member.1.Value", "atlas");

        Response response = newHandler(assumed, new RegionResolver(REGION, "000000000000"))
                .handle("AssumeRole", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        verify(assumed).recordSessionTags(anyString(), eq(Map.of("Project", "atlas")), eq(List.of()));

        IamService longTerm = mock(IamService.class);
        MultivaluedMap<String, String> untagged = sessionRequest("GetSessionToken");
        untagged.putSingle("Tags.member.1.Key", "Project");
        untagged.putSingle("Tags.member.1.Value", "atlas");

        Response longTermResponse = newHandler(longTerm, new RegionResolver(REGION, "000000000000"))
                .handle("GetSessionToken", untagged);

        assertEquals(200, longTermResponse.getStatus(), (String) longTermResponse.getEntity());
        verify(longTerm, never()).recordSessionTags(anyString(), anyMap(), anyList());
    }

    /**
     * What the calling session passes down joins the tags of the session being minted, and the
     * keys it came in under stay transitive so the next link inherits them too. The request's own
     * transitive keys are added to them, and a request that names one is still measured by the
     * tags it carries rather than by the keys: "the transitive status of a session tag does not
     * impact its packed binary size".
     */
    @Test
    void aChainedSessionCarriesTheTagsTheCallingSessionPassesDown() {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setArn("arn:aws:iam::000000000000:role/TestRole");
        IamService chained = mock(IamService.class);
        when(chained.findRole(anyString(), anyString())).thenReturn(Optional.of(role));
        when(chained.callerTransitiveSessionTags(any())).thenReturn(Map.of("Star", "1"));
        MultivaluedMap<String, String> params = sessionRequest("AssumeRole");
        params.putSingle("Tags.member.1.Key", "Sun");
        params.putSingle("Tags.member.1.Value", "2");
        params.putSingle("TransitiveTagKeys.member.1", "Sun");

        Response response = newHandler(chained, new RegionResolver(REGION, "000000000000"))
                .handle("AssumeRole", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        verify(chained).recordSessionTags(anyString(), eq(Map.of("Star", "1", "Sun", "2")),
                eq(List.of("Star", "Sun")));
    }

    /**
     * A session tag whose key the calling session already passes down is refused: "if you pass a
     * session tag with the same key as an inherited tag, the operation fails". Nothing is minted
     * for it, and the key is matched without regard to case.
     */
    @Test
    void aSessionTagCollidingWithAnInheritedTransitiveTagIsRefused() {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setArn("arn:aws:iam::000000000000:role/TestRole");
        IamService chained = mock(IamService.class);
        when(chained.findRole(anyString(), anyString())).thenReturn(Optional.of(role));
        when(chained.callerTransitiveSessionTags(any())).thenReturn(Map.of("Star", "1"));
        MultivaluedMap<String, String> params = sessionRequest("AssumeRole");
        params.putSingle("Tags.member.1.Key", "star");
        params.putSingle("Tags.member.1.Value", "9");

        Response response = newHandler(chained, new RegionResolver(REGION, "000000000000"))
                .handle("AssumeRole", params);

        assertEquals(400, response.getStatus(), (String) response.getEntity());
        String body = (String) response.getEntity();
        assertTrue(body.contains("ValidationError"), body);
        assertTrue(body.contains("Session tag star"), body);
        verify(chained, never()).registerSession(anyString(), anyString(), anyString(), anyString(),
                any(), any(), anyString(), anyString(), anyString());
    }

    /** The least a request needs to reach issuance on an operation that models a token size. */
    private static MultivaluedMap<String, String> sessionRequest(String action) {
        Map<String, String> members = switch (action) {
            case "AssumeRole" -> Map.of(
                    "RoleArn", "arn:aws:iam::000000000000:role/TestRole",
                    "RoleSessionName", "test-session");
            case "AssumeRoleWithWebIdentity" -> Map.of(
                    "RoleArn", "arn:aws:iam::000000000000:role/TestRole",
                    "RoleSessionName", "test-session",
                    "WebIdentityToken", "opaque-token");
            case "GetFederationToken" -> Map.of("Name", "test-user");
            default -> Map.of();
        };
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        members.forEach(params::putSingle);
        return params;
    }

    @Test
    void getSessionTokensAreUniqueAcrossCalls() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();

        String firstBody = (String) newHandler().handle("GetSessionToken", params).getEntity();
        String secondBody = (String) newHandler().handle("GetSessionToken", params).getEntity();

        assertNotEquals(extract(SECRET_ACCESS_KEY, firstBody), extract(SECRET_ACCESS_KEY, secondBody));
        assertNotEquals(extract(SESSION_TOKEN, firstBody), extract(SESSION_TOKEN, secondBody));
    }

    @Test
    void assumeRoleDeniesRoleThatDoesNotExist() {
        StsQueryHandler handler = newHandler(null);
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/definitely-does-not-exist");
        params.putSingle("RoleSessionName", "test-session");

        Response response = handler.handle("AssumeRole", params);

        assertEquals(403, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>AccessDenied</Code>"));
    }

    @Test
    void assumeRoleDeniesRoleWhenPathDiffers() {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setPath("/team/");
        role.setArn("arn:aws:iam::000000000000:role/team/TestRole");
        StsQueryHandler handler = newHandler(role);

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/other/TestRole");
        params.putSingle("RoleSessionName", "test-session");

        Response response = handler.handle("AssumeRole", params);

        assertEquals(403, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>AccessDenied</Code>"));
    }

    @Test
    void assumeRoleAllowsPartitionCorrectRoleArn() {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setPath("/");
        role.setArn("arn:aws:iam::000000000000:role/TestRole");
        StsQueryHandler handler = newHandler(role);

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws-cn:iam::000000000000:role/TestRole");
        params.putSingle("RoleSessionName", "test-session");

        Response response = handler.handle("AssumeRole", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Arn>arn:aws:sts::000000000000:assumed-role/TestRole/test-session</Arn>"),
                "AssumedRoleUser Arn must use the stored role's partition");
    }

    @Test
    void assumeRoleAllowsGovCloudPartitionRoleArn() {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setPath("/");
        role.setArn("arn:aws:iam::000000000000:role/TestRole");
        StsQueryHandler handler = newHandler(role);

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws-us-gov:iam::000000000000:role/TestRole");
        params.putSingle("RoleSessionName", "test-session");

        Response response = handler.handle("AssumeRole", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Arn>arn:aws:sts::000000000000:assumed-role/TestRole/test-session</Arn>"),
                "AssumedRoleUser Arn must use the stored role's partition");
    }

    @Test
    void assumeRoleOnARoleArnFromAnotherPartitionRegistersTheAccountsOneRole() {
        String storedArn = "arn:aws:iam::000000000000:role/TestRole";
        IamService iamService = mock(IamService.class);
        when(iamService.findRole("000000000000", "TestRole"))
                .thenReturn(Optional.of(new IamRole("AROA-test", "TestRole", "/", storedArn, "{}")));
        StsQueryHandler handler = newHandler(iamService, new RegionResolver(REGION, "000000000000"));

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws-cn:iam::000000000000:role/TestRole");
        params.putSingle("RoleSessionName", "test-session");
        Response response = handler.handle("AssumeRole", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        verify(iamService).registerSession(anyString(), anyString(), anyString(), eq(storedArn), any(),
                any(), eq("000000000000"), eq("test-session"), eq("AROA-test:test-session"));
    }

    /**
     * A token's claims are the keys the generated table's Default mapping gives them: each key its claim, or the claim
     * its row names when that claim has no value, and none where the token sets neither. The key reading the audience
     * claims holds the one audience the token was accepted for; any other its claim's value as text, or each value of
     * an array, {@code oaud} every audience the token lists even where the audience was read from {@code aud}.
     */
    @Test
    void aWebIdentityTokensClaimsAreTheKeysTheGeneratedTableGivesThem() {
        IamAuthorizedActions.WebIdentityClaims mapping = IamAuthorizedActions.webIdentityClaims();
        JsonNode hybrid = JacksonConfig.jsonMapper().readTree("{\"sub\":\"s\",\"aud\":\"web\",\"azp\":\"android\","
                + "\"amr\":[\"authenticated\",\"accounts.google.com\"],\"email\":\"a@example.test\"}");
        assertEquals(Map.of("sub", List.of("s"), "aud", List.of("android"), "oaud", List.of("web"),
                "amr", List.of("authenticated", "accounts.google.com"), "email", List.of("a@example.test")),
                StsQueryHandler.claimKeys(hybrid, mapping, "android"));
        JsonNode listed = JacksonConfig.jsonMapper().readTree("{\"sub\":7,\"aud\":[\"other\",\"sts.amazonaws.com\"]}");
        assertEquals(Map.of("sub", List.of("7"), "aud", List.of("sts.amazonaws.com"),
                "oaud", List.of("other", "sts.amazonaws.com")),
                StsQueryHandler.claimKeys(listed, mapping, "sts.amazonaws.com"));
    }

    @Test
    void roleArnMatchesValidatesPartitionsAndPaths() {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setPath("/team/");
        role.setArn("arn:aws:iam::000000000000:role/team/TestRole");

        assertTrue(IamService.roleArnMatches("arn:aws:iam::000000000000:role/team/TestRole", role));
        assertTrue(IamService.roleArnMatches("arn:aws-cn:iam::000000000000:role/team/TestRole", role));
        assertTrue(IamService.roleArnMatches("arn:aws-us-gov:iam::000000000000:role/team/TestRole", role));

        assertFalse(IamService.roleArnMatches("arn:aws:iam::000000000000:role/other/TestRole", role));
        assertFalse(IamService.roleArnMatches("arn:aws:iam::111111111111:role/team/TestRole", role));
        assertFalse(IamService.roleArnMatches("arn:aws:iam:us-east-1:000000000000:role/team/TestRole", role));
        assertFalse(IamService.roleArnMatches("arn:aws:s3:::bucket", role));
        assertFalse(IamService.roleArnMatches("not-an-arn", role));
        assertFalse(IamService.roleArnMatches(null, role));
    }

    @ParameterizedTest
    @ValueSource(strings = {"900", "43200"})
    void assumeRoleAcceptsDurationSecondsAtTheLimits(String durationSeconds) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/TestRole");
        params.putSingle("RoleSessionName", "test-session");
        params.putSingle("DurationSeconds", durationSeconds);

        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setArn(params.getFirst("RoleArn"));
        role.setMaxSessionDuration(43200);
        Response response = newHandler(role).handle("AssumeRole", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
    }

    @ParameterizedTest
    @ValueSource(strings = {"900", "129600"})
    void getSessionTokenAcceptsDurationSecondsAtTheLimits(String durationSeconds) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("DurationSeconds", durationSeconds);

        Response response = newHandler().handle("GetSessionToken", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
    }

    @ParameterizedTest
    @ValueSource(strings = {"900", "129600"})
    void getFederationTokenAcceptsDurationSecondsAtTheLimits(String durationSeconds) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Name", "test-user");
        params.putSingle("DurationSeconds", durationSeconds);

        Response response = newHandler().handle("GetFederationToken", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
    }

    @ParameterizedTest
    @CsvSource({"3600,3601,400", "7200,7201,400", "3600,3600,200", "7200,7200,200",
            "3600,900,200", "43200,43200,200", "3600,0,200"})
    void assumeRoleDurationUsesTheRoleLimitBeforeRegistering(int maximum, int requested, int status) {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setArn("arn:aws:iam::000000000000:role/TestRole");
        role.setMaxSessionDuration(maximum);
        IamService service = mock(IamService.class);
        when(service.findRole(anyString(), anyString())).thenReturn(Optional.of(role));
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        StsQueryHandler handler = newHandler(service, new RegionResolver(REGION, "000000000000"),
                Clock.fixed(now, ZoneOffset.UTC));
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", role.getArn());
        params.putSingle("RoleSessionName", "duration");
        if (requested != 0) {
            params.putSingle("DurationSeconds", Integer.toString(requested));
        }
        Response response = handler.handle("AssumeRole", params);
        String body = (String) response.getEntity();
        assertEquals(status, response.getStatus(), body);
        if (status == 400) {
            assertTrue(body.contains("<Code>ValidationError</Code>"), body);
            assertTrue(body.contains("The requested DurationSeconds exceeds the MaxSessionDuration set for this role."), body);
            verify(service, never()).registerSession(anyString(), anyString(), anyString(), anyString(),
                    any(), any(), anyString(), anyString(), anyString());
        } else {
            Instant expiry = now.plusSeconds(requested == 0 ? 3600 : requested);
            assertEquals(expiry.toString(), extract(EXPIRATION, body));
            verify(service).registerSession(anyString(), anyString(), anyString(), eq(role.getArn()),
                    eq(expiry), isNull(), eq("000000000000"), eq("duration"), anyString());
        }
    }

    @Test
    void missingRoleIsDeniedBeforeItsDurationIsChecked() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/MissingRole");
        params.putSingle("RoleSessionName", "duration");
        params.putSingle("DurationSeconds", "43200");
        IamService service = mock(IamService.class);
        Response response = newHandler(service, new RegionResolver(REGION, "000000000000"))
                .handle("AssumeRole", params);
        assertEquals(403, response.getStatus());
        assertTrue(response.getEntity().toString().contains("<Code>AccessDenied</Code>"));
        verify(service, never()).registerSession(anyString(), anyString(), anyString(), anyString(),
                any(), any(), anyString(), anyString(), anyString());
    }

    @Test
    void assumeRoleRejectsDurationSecondsBelowMinimum() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/TestRole");
        params.putSingle("RoleSessionName", "test-session");
        params.putSingle("DurationSeconds", "899");

        Response response = newHandler().handle("AssumeRole", params);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("ValidationError"), body);
        assertTrue(body.contains("greater than or equal to 900"), body);
    }

    @Test
    void assumeRoleRejectsDurationSecondsAboveMaximum() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/TestRole");
        params.putSingle("RoleSessionName", "test-session");
        params.putSingle("DurationSeconds", "43201");

        Response response = newHandler().handle("AssumeRole", params);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("ValidationError"), body);
        assertTrue(body.contains("less than or equal to 43200"), body);
    }

    @Test
    void assumeRoleRejectsNonNumericDurationSeconds() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/TestRole");
        params.putSingle("RoleSessionName", "test-session");
        params.putSingle("DurationSeconds", "notanumber");

        Response response = newHandler().handle("AssumeRole", params);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("InvalidParameterValue"), body);
    }

    @Test
    void getSessionTokenRejectsDurationSecondsBelowMinimum() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("DurationSeconds", "899");

        Response response = newHandler().handle("GetSessionToken", params);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("ValidationError"), body);
        assertTrue(body.contains("greater than or equal to 900"), body);
    }

    @Test
    void getSessionTokenRejectsDurationSecondsAboveMaximum() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("DurationSeconds", "129601");

        Response response = newHandler().handle("GetSessionToken", params);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("ValidationError"), body);
        assertTrue(body.contains("less than or equal to 129600"), body);
    }

    @Test
    void getFederationTokenRejectsDurationSecondsAboveMaximum() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Name", "test-user");
        params.putSingle("DurationSeconds", "129601");

        Response response = newHandler().handle("GetFederationToken", params);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("ValidationError"), body);
        assertTrue(body.contains("less than or equal to 129600"), body);
    }

    @ParameterizedTest
    @CsvSource({"3600,3601,400", "7200,7201,400", "3600,3600,200", "7200,7200,200",
            "3600,900,200", "43200,43200,200", "3600,0,200"})
    void webIdentityDurationUsesTheRoleLimitBeforeRegistering(int maximum, int requested, int status) {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setArn("arn:aws:iam::000000000000:role/TestRole");
        role.setMaxSessionDuration(maximum);
        IamService service = mock(IamService.class);
        when(service.findRole(anyString(), anyString())).thenReturn(Optional.of(role));
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", role.getArn());
        params.putSingle("RoleSessionName", "duration");
        params.putSingle("WebIdentityToken", "opaque-token");
        if (requested != 0) {
            params.putSingle("DurationSeconds", Integer.toString(requested));
        }
        Response response = newHandler(service, new RegionResolver(REGION, "000000000000"))
                .handle("AssumeRoleWithWebIdentity", params);
        assertEquals(status, response.getStatus(), (String) response.getEntity());
        if (status == 400) {
            assertTrue(((String) response.getEntity()).contains("ValidationError"));
            verify(service, never()).registerSession(anyString(), anyString(), anyString(), anyString(),
                    any(), any(), anyString(), anyString(), anyString());
        }
    }

    @Test
    void assumeRoleWithWebIdentityRejectsDurationSecondsBelowMinimum() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/TestRole");
        params.putSingle("RoleSessionName", "test-session");
        params.putSingle("WebIdentityToken", "token");
        params.putSingle("DurationSeconds", "899");

        Response response = newHandler().handle("AssumeRoleWithWebIdentity", params);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("ValidationError"), body);
        assertTrue(body.contains("greater than or equal to 900"), body);
    }

    @Test
    void anUnknownRolesRefusalOfAnUnverifiedTokenIsLoggedWithTheIssuerAndSubjectItClaims() throws Exception {
        IamService iamService = mock(IamService.class);
        when(iamService.findRole(anyString(), anyString())).thenReturn(Optional.empty());
        WebIdentityTokenVerifier verifier = mock(WebIdentityTokenVerifier.class);
        when(verifier.peekIssuer("unverified")).thenReturn(Optional.of("https://issuer.example"));
        when(verifier.peekClaims("unverified")).thenReturn(Optional.of(JacksonConfig.jsonMapper().readTree(
                "{\"sub\":\"claimed-subject\"}")));
        StsQueryHandler handler = newHandler(iamService, new RegionResolver(REGION, "000000000000"),
                Clock.systemUTC(), mock(DelegationRequestService.class), mock(WebIdentityTokenIssuer.class), verifier);
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/NonexistentRole");
        params.putSingle("RoleSessionName", "test-session");
        params.putSingle("WebIdentityToken", "unverified");

        List<String> logged = LogCapture.formattedFromThisThread(StsQueryHandler.class,
                () -> assertEquals(403, handler.handle("AssumeRoleWithWebIdentity", params).getStatus())).stream()
                .filter(line -> line.contains("NonexistentRole")).toList();

        assertEquals(List.of("STS DENY: caller=https://issuer.example subject=claimed-subject"
                + " action=sts:AssumeRoleWithWebIdentity role=arn:aws:iam::000000000000:role/NonexistentRole,"
                + " which does not exist"), logged);
    }

    /** With IAM enforcement off too, a token for a pool Floci has is held to that pool's key, whatever its kid. */
    @Test
    void aTokenClaimingAPoolFlociHasIsNeverTakenUnverified() throws Exception {
        String issuer = "https://cognito-identity.amazonaws.com";
        String signed = "us-east-1:00000000-0000-4000-8000-000000000001";
        String neverSigned = "us-east-1:00000000-0000-4000-8000-000000000002";
        IamService iamService = mock(IamService.class);
        IdentityPoolTokenKeys pools = mock(IdentityPoolTokenKeys.class);
        when(pools.findSigningKey(issuer, signed)).thenReturn(Optional.of(new IdentityPoolTokenKeys.PoolKey(
                signed, "000000000000", "cognito-identity.amazonaws.com", mock(RSAPublicKey.class))));
        when(pools.findSigningKey(issuer, neverSigned)).thenReturn(Optional.of(new IdentityPoolTokenKeys.PoolKey(
                neverSigned, "000000000000", "cognito-identity.amazonaws.com", null)));
        WebIdentityTokenVerifier verifier = mock(WebIdentityTokenVerifier.class);
        when(verifier.peekIssuer(anyString())).thenReturn(Optional.of(issuer));
        when(verifier.verify(anyString(), any(), eq(issuer), eq(List.of(signed)), anyList()))
                .thenThrow(new WebIdentityTokenVerifier.InvalidTokenException("signature"));
        StsQueryHandler handler = newHandler(iamService, new RegionResolver(REGION, "000000000000"),
                Clock.systemUTC(), mock(DelegationRequestService.class), mock(WebIdentityTokenIssuer.class), verifier,
                pools);

        for (String pool : List.of(signed, neverSigned)) {
            when(verifier.peekClaims(pool)).thenReturn(Optional.of(JacksonConfig.jsonMapper().readTree(
                    "{\"aud\":\"" + pool + "\"}")));
            MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
            params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/TestRole");
            params.putSingle("RoleSessionName", "test-session");
            params.putSingle("WebIdentityToken", pool);
            Response response = handler.handle("AssumeRoleWithWebIdentity", params);
            assertEquals(400, response.getStatus());
            assertTrue(((String) response.getEntity()).contains("<Code>InvalidIdentityToken</Code>"));
        }
    }

    @Test
    void assumeRoleWithWebIdentityRejectsMalformedRoleArnWhenTokenCannotBeVerified() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "not-an-arn");
        params.putSingle("RoleSessionName", "test-session");
        params.putSingle("WebIdentityToken", "opaque-token");

        Response response = newHandler(null).handle("AssumeRoleWithWebIdentity", params);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>ValidationError</Code>"));
    }

    @Test
    void assumeRoleWithWebIdentityRejectsNonexistentRoleWhenTokenCannotBeVerified() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/NonexistentRole");
        params.putSingle("RoleSessionName", "test-session");
        params.putSingle("WebIdentityToken", "opaque-token");

        Response response = newHandler(null).handle("AssumeRoleWithWebIdentity", params);

        assertEquals(403, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>AccessDenied</Code>"), body);
        assertTrue(body.contains("Not authorized to perform sts:AssumeRoleWithWebIdentity on resource: "
                + "arn:aws:iam::000000000000:role/NonexistentRole"), body);
    }

    @Test
    void assumeRoleWithWebIdentitySucceedsWhenRoleExistsAndTokenCannotBeVerified() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/TestRole");
        params.putSingle("RoleSessionName", "test-session");
        params.putSingle("WebIdentityToken", "opaque-token");

        Response response = newHandler().handle("AssumeRoleWithWebIdentity", params);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<AssumeRoleWithWebIdentityResult>"), body);
        assertTrue(body.contains("<Arn>arn:aws:sts::000000000000:assumed-role/TestRole/test-session</Arn>"), body);
    }

    @Test
    void assumeRoleWithWebIdentityRejectsRoleMismatchWhenTokenCannotBeVerified() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::111111111111:role/TestRole");
        params.putSingle("RoleSessionName", "test-session");
        params.putSingle("WebIdentityToken", "opaque-token");

        Response response = newHandler().handle("AssumeRoleWithWebIdentity", params);

        assertEquals(403, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>AccessDenied</Code>"), body);
    }

    @Test
    void assumeRoleWithSAMLRejectsDurationSecondsBelowMinimum() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/TestRole");
        params.putSingle("PrincipalArn", "arn:aws:iam::000000000000:saml-provider/test");
        params.putSingle("SAMLAssertion", "not-checked-before-duration-validation");
        params.putSingle("DurationSeconds", "899");

        Response response = newHandler().handle("AssumeRoleWithSAML", params);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("ValidationError"), body);
        assertTrue(body.contains("greater than or equal to 900"), body);
    }

    /** The root ARN GetCallerIdentity falls back to carries the deployment's partition, not {@code aws}. */
    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void getCallerIdentityMintsTheRootArnInTheDeploymentsPartition(PartitionCase partitionCase) {
        Response response = newHandlerForRegion(PartitionMatrix.regionResolver(partitionCase))
                .handle("GetCallerIdentity", new MultivaluedHashMap<>());

        assertEquals(200, response.getStatus());
        String arn = extract(ARN, (String) response.getEntity());
        assertEquals("arn:" + partitionCase.partition() + ":iam::" + PartitionMatrix.ACCOUNT + ":root", arn);
        PartitionMatrix.assertGlobalArnIn(partitionCase, arn);
    }

    @Test
    void getAccessKeyInfoAnswersTheAccountThatHoldsTheKey() {
        IamService service = mock(IamService.class);
        when(service.findAccountForAccessKeyId("AKIAIOSFODNN7EXAMPLE"))
                .thenReturn(Optional.of("111122223333"));
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AccessKeyId", "AKIAIOSFODNN7EXAMPLE");

        Response response = newHandler(service, new RegionResolver(REGION, "000000000000"))
                .handle("GetAccessKeyInfo", params);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<GetAccessKeyInfoResponse"), body);
        assertTrue(body.contains("<Account>111122223333</Account>"), body);
        // The lookup is the state-independent one, not the authentication path.
        verify(service).findAccountForAccessKeyId("AKIAIOSFODNN7EXAMPLE");
        verify(service, never()).resolveAccountId(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AKIAABSENTKEY0000000", "ASIAABSENTKEY0000000"})
    void getAccessKeyInfoRefusesAKeyNobodyHolds(String accessKeyId) {
        // The operation models no error, and the page says only that a deleted key "might return
        // an error that the key doesn't exist". A capture from a real account answers both id
        // formats the same way: ValidationError with a sentence that quotes neither the id nor a
        // violation count, rather than an account decoded out of the id.
        IamService service = mock(IamService.class);
        when(service.findAccountForAccessKeyId(anyString())).thenReturn(Optional.empty());
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AccessKeyId", accessKeyId);

        Response response = newHandler(service, new RegionResolver(REGION, "000000000000"))
                .handle("GetAccessKeyInfo", params);

        assertEquals(400, response.getStatus());
        String body = response.getEntity().toString();
        assertTrue(body.contains("<Code>ValidationError</Code>"), body);
        assertTrue(body.contains("<Message>Access key ID is not valid.</Message>"), body);
        assertTrue(body.contains("<Type>Sender</Type>"), body);
        assertFalse(body.contains(accessKeyId), body);
    }

    @ParameterizedTest
    @CsvSource({
        "-, Value null at 'accessKeyId' failed to satisfy constraint: Member must not be null",
        "AKIATOOSHORT, Value 'AKIATOOSHORT' at 'accessKeyId' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 16",
        "AKIA-NOT-A-VALID-KEY-ID, Member must satisfy regular expression pattern",
    })
    void getAccessKeyInfoReadsTheIdsShapeBeforeAnyLookup(String accessKeyId, String expected) {
        IamService service = mock(IamService.class);
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        if (!"-".equals(accessKeyId)) {
            params.add("AccessKeyId", accessKeyId);
        }

        Response response = newHandler(service, new RegionResolver(REGION, "000000000000"))
                .handle("GetAccessKeyInfo", params);

        assertEquals(400, response.getStatus());
        // The Query error body escapes the apostrophes the message quotes the member with.
        String body = ((String) response.getEntity()).replace("&apos;", "'");
        assertTrue(body.contains("<Code>ValidationError</Code>"), body);
        assertTrue(body.contains(expected), body);
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void getAccessKeyInfoReadsAPresentBlankIdAsAValue(String accessKeyId) {
        // Present and empty is a value, not an absence: it fails the minimum and is quoted in the
        // message, which is what IAM answers for an empty RoleName over this same wire.
        IamService service = mock(IamService.class);
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AccessKeyId", accessKeyId);

        Response response = newHandler(service, new RegionResolver(REGION, "000000000000"))
                .handle("GetAccessKeyInfo", params);

        assertEquals(400, response.getStatus());
        String body = ((String) response.getEntity()).replace("&apos;", "'");
        assertTrue(body.contains("Value '" + accessKeyId + "' at 'accessKeyId' failed to satisfy "
                + "constraint: Member must have length greater than or equal to 16"), body);
        verifyNoInteractions(service);
    }

    @Test
    void getAccessKeyInfoRefusesAnIdPastTheMaximum() {
        IamService service = mock(IamService.class);
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("AccessKeyId", "A".repeat(129));

        Response response = newHandler(service, new RegionResolver(REGION, "000000000000"))
                .handle("GetAccessKeyInfo", params);

        assertEquals(400, response.getStatus());
        assertTrue(response.getEntity().toString()
                .contains("Member must have length less than or equal to 128"));
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void getFederationTokenMintsTheFederatedUserArnInTheDeploymentsPartition(PartitionCase partitionCase) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Name", "bob");

        Response response = newHandlerForRegion(PartitionMatrix.regionResolver(partitionCase))
                .handle("GetFederationToken", params);

        assertEquals(200, response.getStatus());
        String arn = extract(ARN, (String) response.getEntity());
        assertEquals("arn:" + partitionCase.partition() + ":sts::" + PartitionMatrix.ACCOUNT
                + ":federated-user/bob", arn);
    }

    /**
     * A role and its account's OIDC provider are IAM resources of one partition, so a trust policy
     * naming the provider ARN CreateOpenIDConnectProvider returned keeps matching and the session
     * lands in the stored role's partition, whatever region AssumeRoleWithWebIdentity is signed for
     * and whichever partition its RoleArn names. The session tags the token passed are recorded on
     * it as well, this operation taking them from the token rather than from a request member.
     */
    @Test
    void webIdentityMatchesTheProviderAndMintsTheSessionInTheRolesPartition() throws Exception {
        String issuer = "https://oidc.example.com/id/ABC";
        String roleArn = "arn:aws-cn:iam::000000000000:role/web-role";
        String requestedRoleArn = "arn:aws:iam::000000000000:role/web-role";
        String providerArn = "arn:aws-cn:iam::000000000000:oidc-provider/oidc.example.com/id/ABC";

        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.IamServiceConfig iam = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(iam);
        IamService iamService = mock(IamService.class);
        IamRole role = new IamRole();
        role.setArn(roleArn);
        role.setAssumeRolePolicyDocument("{}");
        when(iamService.findRole("000000000000", "web-role")).thenReturn(Optional.of(role));
        WebIdentityTokenVerifier verifier = mock(WebIdentityTokenVerifier.class);
        when(verifier.peekIssuer("jwt0")).thenReturn(Optional.of(issuer));
        // The token's audience is read from the claims the generated table names, azp before aud.
        when(verifier.verify(eq("jwt0"), any(), eq(issuer), anyList(), eq(List.of("azp", "aud"))))
                .thenReturn(new WebIdentityToken(issuer, "system:serviceaccount:default:app",
                        List.of("sts.amazonaws.com"), Map.of("Project", "atlas"),
                        List.of("Project")));
        OidcIssuerKeyLookup keys = mock(OidcIssuerKeyLookup.class);
        when(keys.findVerificationKey(issuer)).thenReturn(Optional.of(mock(RSAPublicKey.class)));
        WebIdentityTrustPolicyEvaluator trust = mock(WebIdentityTrustPolicyEvaluator.class);
        when(trust.allows(eq("sts:AssumeRoleWithWebIdentity"), eq("{}"), eq(providerArn),
                eq("oidc.example.com/id/ABC"), anyMap(), eq("app"), anyMap(), eq(List.of())))
                .thenReturn(true);
        // The token passes a session tag, which the trust policy has to permit as well.
        when(trust.allows(eq("sts:TagSession"), eq("{}"), eq(providerArn), eq("oidc.example.com/id/ABC"),
                anyMap(), eq("app"), anyMap()))
                .thenReturn(true);

        StsQueryHandler handler = new StsQueryHandler(iamService, mock(AccountResolver.class),
                new RegionResolver(REGION, "000000000000"), config, mock(AssumeRolePolicyEvaluator.class),
                trust, verifier, keys, mock(IdentityPoolTokenKeys.class), mock(JwtSignatureVerifier.class),
                mock(SAMLProviderService.class), mock(SAMLTrustPolicyEvaluator.class),
                mock(DelegationRequestService.class), mock(CentralRootAccess.class),
                mock(WebIdentityTokenIssuer.class), new RequestContext(), mock(CurrentVertxRequest.class));
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", requestedRoleArn);
        params.putSingle("RoleSessionName", "app");
        params.putSingle("WebIdentityToken", "jwt0");

        Response response = handler.handle("AssumeRoleWithWebIdentity", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        verify(trust).allows(eq("sts:AssumeRoleWithWebIdentity"), eq("{}"), eq(providerArn),
                eq("oidc.example.com/id/ABC"), anyMap(), eq("app"), anyMap(), eq(List.of()));
        assertEquals("arn:aws-cn:sts::000000000000:assumed-role/web-role/app",
                extract(ARN, (String) response.getEntity()));
        // The token's own transitive key is recorded with its tags, so a session assumed from this
        // one inherits the tag.
        verify(iamService).recordSessionTags(anyString(), eq(Map.of("Project", "atlas")),
                eq(List.of("Project")));
        // The token's sub and aud are in the session, which the guide gives as available there.
        verify(iamService).recordWebIdentityKeys(anyString(), eq(Map.of("oidc.example.com/id/ABC:aud",
                List.of("sts.amazonaws.com"))));
        // The token's tags are state its session carries, so they count with the token itself.
        assertEquals(Integer.toString(200 + "Project".length() + "atlas".length()),
                extract(SESSION_TOKEN_SIZE, (String) response.getEntity()));
    }

    /** A session keeps its role's partition even when AssumeRole is signed for another one. */
    @Test
    void assumeRoleMintsTheSessionInTheRolesPartition() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", "arn:aws:iam::000000000000:role/commercial-role");
        params.putSingle("RoleSessionName", "sx");
        IamRole role = new IamRole();
        role.setRoleName("commercial-role");
        role.setArn("arn:aws:iam::000000000000:role/commercial-role");

        Response response = newHandler(role, new RegionResolver("cn-north-1", "000000000000"))
                .handle("AssumeRole", params);

        assertEquals(200, response.getStatus());
        assertEquals("arn:aws:sts::000000000000:assumed-role/commercial-role/sx",
                extract(ARN, (String) response.getEntity()));
    }

    @Test
    void assumeRoleUsesRolesOwnRoleIdForAssumedRoleId() {
        IamRole role = new IamRole();
        role.setRoleName("sender");
        role.setRoleId("AROAKX9OBMP2TSQJZ48H");
        role.setArn("arn:aws:iam::000000000000:role/sender");
        StsQueryHandler handler = newHandler(role);

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("RoleArn", role.getArn());
        params.add("RoleSessionName", "my-session");

        Response response = handler.handle("AssumeRole", params);
        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<AssumedRoleId>AROAKX9OBMP2TSQJZ48H:my-session</AssumedRoleId>"), body);
    }

    /**
     * Smithy's date-time format carries at most millisecond precision and asks serializers to truncate
     * anything finer, so the XML drops the sub-millisecond digits while the session keeps the full instant.
     */
    @ParameterizedTest
    @CsvSource({
            "2026-10-05T05:47:29.777826302Z, 2026-10-05T05:47:29.777Z",
            "2026-10-05T05:47:29.010000000Z, 2026-10-05T05:47:29.010Z",
            "2026-10-05T05:47:29.000999999Z, 2026-10-05T05:47:29Z",
            "2026-10-05T05:47:29Z, 2026-10-05T05:47:29Z"
    })
    void assumeRoleWritesExpirationAtMillisecondPrecision(String expiresAt, String expected) {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setArn("arn:aws:iam::000000000000:role/TestRole");
        IamService iamService = mock(IamService.class);
        when(iamService.findRole(anyString(), anyString())).thenReturn(Optional.of(role));
        Instant expiration = Instant.parse(expiresAt);
        Clock clock = Clock.fixed(expiration.minusSeconds(900), ZoneOffset.UTC);
        StsQueryHandler handler = newHandler(iamService, new RegionResolver(REGION, "000000000000"), clock);

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", role.getArn());
        params.putSingle("RoleSessionName", "sx");
        params.putSingle("DurationSeconds", "900");

        Response response = handler.handle("AssumeRole", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        assertEquals(expected, extract(EXPIRATION, (String) response.getEntity()));
        ArgumentCaptor<Instant> sessionExpiration = ArgumentCaptor.forClass(Instant.class);
        verify(iamService).registerSession(anyString(), anyString(), anyString(), eq(role.getArn()),
                sessionExpiration.capture(), isNull(), eq("000000000000"), eq("sx"), anyString());
        assertEquals(expiration, sessionExpiration.getValue());
    }

    /**
     * A token Floci accepts without verifying it, with IAM enforcement off, still names, limits and authorizes its
     * session through the claims the AWS STS API reference gives: "When the token carries that claim, its value names
     * the session", "AWS STS uses the lower of the claim and the duration the request asks for", and "the claim's list
     * of role ARNs must include the value of this parameter", here as the IAM User Guide's semicolon-delimited string.
     */
    @Test
    void anUnverifiedTokensClaimsNameLimitAndAuthorizeItsSession() throws Exception {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setArn("arn:aws:iam::000000000000:role/TestRole");
        IamService iamService = mock(IamService.class);
        when(iamService.findRole(anyString(), anyString())).thenReturn(Optional.of(role));
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        WebIdentityTokenVerifier verifier = mock(WebIdentityTokenVerifier.class);
        when(verifier.peekClaims("named")).thenReturn(Optional.of(JacksonConfig.jsonMapper().readTree(
                "{\"https://aws.amazon.com/role_session_name\":\"claimed\","
                        + "\"https://aws.amazon.com/session_duration\":\"1800\","
                        + "\"https://aws.amazon.com/roles\":\"arn:aws:iam::000000000000:role/Other;"
                        + role.getArn() + "\"}")));
        when(verifier.peekClaims("too-long")).thenReturn(Optional.of(JacksonConfig.jsonMapper().readTree(
                "{\"https://aws.amazon.com/session_duration\":43201}")));
        when(verifier.peekClaims("null-duration")).thenReturn(Optional.of(JacksonConfig.jsonMapper().readTree(
                "{\"https://aws.amazon.com/session_duration\":null}")));
        when(verifier.peekClaims("other-role")).thenReturn(Optional.of(JacksonConfig.jsonMapper().readTree(
                "{\"https://aws.amazon.com/roles\":[\"arn:aws:iam::000000000000:role/Other\"]}")));
        StsQueryHandler handler = newHandler(iamService, new RegionResolver(REGION, "000000000000"),
                Clock.fixed(now, ZoneOffset.UTC), mock(DelegationRequestService.class),
                mock(WebIdentityTokenIssuer.class), verifier);

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", role.getArn());
        params.putSingle("WebIdentityToken", "named");
        Response response = handler.handle("AssumeRoleWithWebIdentity", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        assertEquals("arn:aws:sts::000000000000:assumed-role/TestRole/claimed",
                extract(ARN, (String) response.getEntity()));
        assertEquals("2026-01-01T00:30:00Z", extract(EXPIRATION, (String) response.getEntity()));

        params.putSingle("RoleSessionName", "Claimed");
        AwsException disagreeing = assertThrows(AwsException.class,
                () -> handler.handle("AssumeRoleWithWebIdentity", params));
        assertEquals("ValidationError", disagreeing.getErrorCode());
        assertEquals(400, disagreeing.getHttpStatus());

        params.putSingle("RoleSessionName", "named");
        for (String token : List.of("too-long", "null-duration", "other-role")) {
            params.putSingle("WebIdentityToken", token);
            AwsException refused = assertThrows(AwsException.class,
                    () -> handler.handle("AssumeRoleWithWebIdentity", params));
            assertEquals("InvalidIdentityToken", refused.getErrorCode(), token);
            assertEquals(400, refused.getHttpStatus());
        }

        params.remove("RoleSessionName");
        params.putSingle("WebIdentityToken", "opaque-token");
        AwsException nameless = assertThrows(AwsException.class,
                () -> handler.handle("AssumeRoleWithWebIdentity", params));
        assertEquals("ValidationError", nameless.getErrorCode());
        verify(iamService).registerSession(anyString(), anyString(), anyString(), anyString(), any(), any(),
                anyString(), eq("claimed"), anyString());
    }

    @ParameterizedTest
    @CsvSource({"header,3601,400", "form,3601,400", "query,3601,400",
            "empty-header,3601,200", "header,3600,200"})
    void roleChainingUsesCallerTokenPrecedenceBeforeRegistration(String tokenSource, int duration, int status) {
        IamRole role = new IamRole();
        role.setRoleName("TestRole");
        role.setArn("arn:aws:iam::000000000000:role/TestRole");
        role.setMaxSessionDuration(7200);
        IamService service = mock(IamService.class);
        when(service.findRole(anyString(), anyString())).thenReturn(Optional.of(role));
        when(service.isRoleSession("ASIACHAIN", "issued-token")).thenReturn(true);
        StsQueryHandler handler = newHandler(service, new RegionResolver(REGION, "000000000000"));
        handler.headers = mock(HttpHeaders.class);
        when(handler.headers.getHeaderString("Authorization")).thenReturn(
                "AWS4-HMAC-SHA256 Credential=ASIACHAIN/20261031/us-east-1/sts/aws4_request, "
                        + "SignedHeaders=host, Signature=unused-in-unit-test");
        handler.uriInfo = mock(UriInfo.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle("X-Amz-Security-Token", "issued-token");
        when(handler.uriInfo.getQueryParameters()).thenReturn(query);
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleArn", role.getArn());
        params.putSingle("RoleSessionName", "chained");
        params.putSingle("DurationSeconds", Integer.toString(duration));
        if ("header".equals(tokenSource)) {
            when(handler.headers.getHeaderString("X-Amz-Security-Token")).thenReturn("issued-token");
            params.putSingle("X-Amz-Security-Token", "wrong-form-token");
        } else if ("empty-header".equals(tokenSource)) {
            when(handler.headers.getHeaderString("X-Amz-Security-Token")).thenReturn("");
            params.putSingle("X-Amz-Security-Token", "issued-token");
        } else if ("form".equals(tokenSource)) {
            params.putSingle("X-Amz-Security-Token", "issued-token");
            query.putSingle("X-Amz-Security-Token", "wrong-query-token");
        }

        Response response = handler.handle("AssumeRole", params);

        assertEquals(status, response.getStatus(), response.getEntity().toString());
        if (status == 400) {
            assertTrue(response.getEntity().toString().contains("role chaining"));
            verify(service, never()).registerSession(anyString(), anyString(), anyString(), anyString(), any(),
                    any(), anyString(), anyString(), anyString());
        } else {
            verify(service).registerSession(anyString(), anyString(), anyString(), eq(role.getArn()), any(),
                    isNull(), eq("000000000000"), eq("chained"), anyString());
        }
    }

    private static String extract(Pattern pattern, String body) {
        Matcher matcher = pattern.matcher(body);
        assertTrue(matcher.find(), "expected " + pattern + " in " + body);
        return matcher.group(1);
    }

    /**
     * The delegated session is the customer's grant, so it is registered in the customer's
     * account, as a delegated session carrying the identity that approved the request, and with no
     * issuing key. The request names a different owner here: accepting one records the identity
     * that called it and "this is the identity that gets mapped to the delegated credential", so a
     * session carrying the owner would hand over the wrong permissions on every request that was
     * forwarded for approval. A partner key that happened to name an IAM user would otherwise
     * become the session's issuer and bound it to that user's own permissions, which is the
     * opposite of what the delegation gave away, and registering the approver as an issued
     * session's role ARN would have it resolved by name.
     */
    @Test
    void theDelegatedSessionBelongsToTheCustomerAndCarriesItsApprover() {
        DelegationRequest request = new DelegationRequest();
        request.setDelegationRequestId("dr-0123456789abcdef01234567");
        request.setOwnerAccountId("000000000002");
        request.setOwnerId("arn:aws:iam::000000000002:user/claimant");
        request.setApproverId("arn:aws:iam::000000000002:user/admin");
        Instant expiry = Instant.parse("2026-01-01T02:00:00Z");
        IamService iamService = mock(IamService.class);
        DelegationRequestService delegation = mock(DelegationRequestService.class);
        when(delegation.redeem("000000000001", "token-1"))
                .thenReturn(new DelegationRequestService.Redeemed(request, expiry));
        StsQueryHandler handler = newHandler(iamService, new RegionResolver(REGION, "000000000001"),
                Clock.systemUTC(), delegation);

        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("TradeInToken", "token-1");
        Response response = handler.handle("GetDelegatedAccessToken", params);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        assertTrue(((String) response.getEntity()).contains(
                "<AssumedPrincipal>arn:aws:iam::000000000002:user/admin</AssumedPrincipal>"),
                (String) response.getEntity());
        // The eighth argument is what the request restricts a role to, which is nothing here: no
        // partner boundary is registered in this fixture.
        verify(iamService).registerDelegatedSession(anyString(), anyString(), anyString(),
                eq("arn:aws:iam::000000000002:user/admin"), eq(expiry), isNull(),
                eq("000000000002"), eq(List.of()));
        verify(iamService, never()).registerIssuedSession(anyString(), anyString(), anyString(),
                anyString(), any(), any(), anyString(), any());
    }
}
