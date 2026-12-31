package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CompactJws;
import io.floci.aws.core.common.FederatedLogins.SamlLogin;
import io.floci.aws.core.common.FederatedLogins.Standing;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.OidcIssuerKeyLookup;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.services.iam.model.SAMLProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FederatedLoginVerifierTest {

    private static final String ACCOUNT = "000000000000";
    private static final String PROVIDER = "oidc.example.com";
    private static final String ARN = "arn:aws:iam::" + ACCOUNT + ":oidc-provider/" + PROVIDER;
    private static final String SAML_ARN = "arn:aws:iam::" + ACCOUNT + ":saml-provider/idp";
    private static final String SAML_ISSUER = "https://idp.example.test/saml";
    private static final String SAML_RECIPIENT = "https://signin.aws.amazon.com/saml";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/analyst";
    private static final KeyPair KEYS = keys();

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final IamService iam = mock(IamService.class);
    private final OidcIssuerKeyLookup hosted = mock(OidcIssuerKeyLookup.class);
    private final JwtSignatureVerifier published = mock(JwtSignatureVerifier.class);
    private final SAMLProviderService samlProviders = mock(SAMLProviderService.class);
    private final FederatedLoginVerifier logins = new FederatedLoginVerifier(config, iam,
            new WebIdentityTokenVerifier(JacksonConfig.jsonMapper()), hosted, published, samlProviders,
            Clock.systemUTC());

    @BeforeEach
    void enforceIamWithARegisteredProvider() throws Exception {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        OpenIDConnectProvider provider = new OpenIDConnectProvider();
        provider.setArn(ARN);
        provider.setUrl(PROVIDER);
        provider.setClientIdList(List.of("web"));
        when(iam.findOpenIDConnectProvider(ACCOUNT, ARN)).thenReturn(Optional.of(provider));
        when(hosted.findVerificationKey(anyString())).thenReturn(Optional.empty());
        when(published.signingKey("https://" + PROVIDER, "key"))
                .thenReturn(Optional.of((RSAPublicKey) KEYS.getPublic()));
    }

    @ParameterizedTest
    @CsvSource({"web, https://oidc.example.com, TRUSTED", "web, oidc.example.com, TRUSTED",
            "other, https://oidc.example.com, WRONG_AUDIENCE",
            "web, https://other.example.com, UNVERIFIED", "web, http://oidc.example.com, UNVERIFIED"})
    void aLoginIsForAClientOfTheProviderThatIssuedIt(String audience, String issuer, Standing expected) {
        String token = token(KEYS, issuer, audience);

        assertEquals(expected, logins.withRegisteredProvider(ARN, token));
        assertEquals(expected, logins.withPublicProvider(PROVIDER, "web", token));
    }

    @Test
    void theAuthorizedPartyCountsForARegisteredProviderAndTheAudienceForAPublicOne() {
        // As Google signs a user in on Android: azp is the Android client's id, aud the one the app asked for.
        String android = token(KEYS, "https://" + PROVIDER, "web\",\"azp\":\"android");
        assertEquals(Standing.TRUSTED, logins.withPublicProvider(PROVIDER, "web", android));
        assertEquals(Standing.WRONG_AUDIENCE, logins.withPublicProvider(PROVIDER, "android", android));
        assertEquals(Standing.WRONG_AUDIENCE, logins.withRegisteredProvider(ARN, android));

        String web = token(KEYS, "https://" + PROVIDER, "other\",\"azp\":\"web");
        assertEquals(Standing.TRUSTED, logins.withRegisteredProvider(ARN, web));
    }

    @Test
    void aSamlAssertionGivesItsAttributesAndTheRolesOfItsProviderWhetherOrNotIamIsEnforced() throws Exception {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        registerSamlProvider();
        SamlLogin login = logins.samlLogin(SAML_ARN, assertion(SAML_ARN, 300, true)).orElseThrow();

        assertEquals("saml-subject", login.claims().path("sub").asString());
        assertEquals(SAML_RECIPIENT, login.claims().path("aud").asString());
        assertEquals("[\"ops\",\"dev\"]", login.claims().path("team").toString());
        assertEquals(List.of(ROLE), login.roles());
        assertEquals(List.of(), logins.samlLogin(SAML_ARN, assertion(SAML_ARN + "-other", 300, true)).orElseThrow()
                .roles(), "a role paired with another provider is none of this one's");
    }

    @Test
    void anUnsignedOrExpiredAssertionOrOneOfNoProviderOfIamsIsNoLogin() throws Exception {
        registerSamlProvider();
        assertEquals(Optional.empty(), logins.samlLogin(SAML_ARN, assertion(SAML_ARN, 300, false)));
        assertEquals(Optional.empty(), logins.samlLogin(SAML_ARN, assertion(SAML_ARN, -1, true)));
        assertEquals(Optional.empty(), logins.samlLogin(SAML_ARN, "bogus"));
        assertEquals(Optional.empty(), logins.samlLogin(SAML_ARN + "-other", assertion(SAML_ARN, 300, true)));
    }

    private void registerSamlProvider() throws Exception {
        AssumeRoleWithSamlValidationIntegrationTest.createSigningCertificate();
        SAMLProvider provider = new SAMLProvider();
        provider.setArn(SAML_ARN);
        provider.setEntityId(SAML_ISSUER);
        provider.setCertificate(AssumeRoleWithSamlValidationIntegrationTest.certificateBase64);
        when(samlProviders.find(SAML_ARN)).thenReturn(Optional.of(provider));
    }

    private static String assertion(String provider, long expiresIn, boolean sign) {
        return AssumeRoleWithSamlValidationIntegrationTest.assertion(ROLE, provider,
                Instant.now().plusSeconds(expiresIn), "urn:amazon:webservices", SAML_ISSUER, sign, false,
                factory -> List.of(AssumeRoleWithSamlValidationIntegrationTest.enveloped(factory)), null, Map.of(),
                List.of(), Map.of("team", List.of("ops", "dev")), SAML_RECIPIENT);
    }

    @Test
    void aLoginSignedWithAnotherKeyIsUnverified() {
        assertEquals(Standing.UNVERIFIED,
                logins.withRegisteredProvider(ARN, token(keys(), "https://" + PROVIDER, "web")));
    }

    @Test
    void aLoginIsUnverifiedWhileItsProvidersKeysCannotBeRead() throws Exception {
        when(published.signingKey("https://" + PROVIDER, "key"))
                .thenThrow(new JwtSignatureVerifier.JwtVerificationException("unreachable"));

        assertEquals(Standing.UNVERIFIED,
                logins.withRegisteredProvider(ARN, token(KEYS, "https://" + PROVIDER, "web")));
    }

    @Test
    void aProviderIamNoLongerHasTakesNoAudience() {
        when(iam.findOpenIDConnectProvider(ACCOUNT, ARN)).thenReturn(Optional.empty());

        assertEquals(Standing.WRONG_AUDIENCE,
                logins.withRegisteredProvider(ARN, token(KEYS, "https://" + PROVIDER, "web")));
    }

    @Test
    void nothingIsCheckedWithoutEnforcement() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertEquals(Standing.TRUSTED, logins.withRegisteredProvider(ARN, "bogus"));
        assertEquals(Standing.TRUSTED, logins.withPublicProvider(PROVIDER, "web", "bogus"));
        verifyNoInteractions(iam, published);
    }

    private static String token(KeyPair signer, String issuer, String audience) {
        String claims = "{\"iss\":\"%s\",\"sub\":\"ivy\",\"aud\":\"%s\",\"exp\":%d}"
                .formatted(issuer, audience, Instant.now().getEpochSecond() + 3600);
        try {
            return CompactJws.sign("{\"alg\":\"RS256\",\"kid\":\"key\"}".getBytes(StandardCharsets.UTF_8),
                    claims.getBytes(StandardCharsets.UTF_8), signer.getPrivate(), "SHA256withRSA");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static KeyPair keys() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
