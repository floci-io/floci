package io.floci.aws.services.iam;

import io.floci.aws.core.common.CompactJws;
import io.floci.aws.services.eks.EksOidcService;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SamlMetadata;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;
import software.amazon.awssdk.services.sts.model.Tag;
import tools.jackson.databind.ObjectMapper;

import javax.xml.crypto.dsig.Transform;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.spec.TransformParameterSpec;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A role's trust policy reads the keys of the request that assumes the role, as every other policy does: the
 * connection it was sent on, the headers it carries, the Region and time it was made in, and the role's account.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class TrustPolicyRequestKeysIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ACCOUNT_ROOT = "{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"}";
    private static final String ISSUER = "https://idp.example.test/saml";
    private static final String SOURCE_IDENTITY = "Person_A";
    private static final String REFERER = "https://app.example.test/start";

    /** A key of the request, in a condition the test's plain request over loopback meets and in one it does not. */
    enum RequestKey {
        SECURE_TRANSPORT("{\"Bool\":{\"aws:SecureTransport\":\"false\"}}",
                "{\"Bool\":{\"aws:SecureTransport\":\"true\"}}"),
        SOURCE_IP("{\"IpAddress\":{\"aws:SourceIp\":[\"127.0.0.0/8\",\"::1/128\"]}}",
                "{\"IpAddress\":{\"aws:SourceIp\":\"192.0.2.0/24\"}}"),
        USER_AGENT("{\"StringLike\":{\"aws:UserAgent\":\"aws-sdk-java/*\"}}",
                "{\"StringEquals\":{\"aws:UserAgent\":\"another-agent\"}}"),
        REFERER_HEADER("{\"StringEquals\":{\"aws:referer\":\"" + REFERER + "\"}}",
                "{\"StringEquals\":{\"aws:referer\":\"https://other.example.test/\"}}"),
        REQUESTED_REGION("{\"StringEquals\":{\"aws:RequestedRegion\":\"us-east-1\"}}",
                "{\"StringEquals\":{\"aws:RequestedRegion\":\"eu-west-1\"}}"),
        RESOURCE_ACCOUNT("{\"StringEquals\":{\"aws:ResourceAccount\":\"" + ACCOUNT + "\"}}",
                "{\"StringEquals\":{\"aws:ResourceAccount\":\"111111111111\"}}"),
        CURRENT_TIME("{\"DateGreaterThan\":{\"aws:CurrentTime\":\"2020-01-01T00:00:00Z\"}}",
                "{\"DateLessThan\":{\"aws:CurrentTime\":\"2020-01-01T00:00:00Z\"}}"),
        EPOCH_TIME("{\"NumericGreaterThan\":{\"aws:EpochTime\":\"1577836800\"}}",
                "{\"NumericLessThan\":{\"aws:EpochTime\":\"1577836800\"}}"),
        VIA_AWS_SERVICE("{\"Bool\":{\"aws:ViaAWSService\":\"false\"}}",
                "{\"Bool\":{\"aws:ViaAWSService\":\"true\"}}"),
        VIA_AWS_MCP_SERVICE("{\"Bool\":{\"aws:ViaAWSMCPService\":\"false\"}}",
                "{\"Bool\":{\"aws:ViaAWSMCPService\":\"true\"}}");

        private final String met;
        private final String notMet;

        RequestKey(String met, String notMet) {
            this.met = met;
            this.notMet = notMet;
        }
    }

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iamService;

    @Inject
    EksOidcService oidc;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "trust-keys-" + UUID.randomUUID();
    private IamClient admin;

    @BeforeAll
    static void signingCertificate() throws Exception {
        AssumeRoleWithSamlValidationIntegrationTest.createSigningCertificate();
    }

    @BeforeEach
    void openAdmin() {
        admin = AwsTestClients.create(IamClient.builder(), "test", "test", Region.US_EAST_1, endpoint);
        cleanup.register(admin::close);
    }

    @AfterEach
    void removeSigningKey() {
        oidc.deleteKey(name);
    }

    // Catches: an account root assuming a role of its own account past a Deny its trust policy makes on the request.
    @ParameterizedTest
    @EnumSource(RequestKey.class)
    void theAccountRootsAssumeRole(RequestKey key) {
        StsClient sts = sts("test", "test");

        assertTrustReads(key, ACCOUNT_ROOT, "sts:AssumeRole", assumingRole(sts));
    }

    // Catches: a user assuming a role past a Deny its trust policy makes on the request.
    @ParameterizedTest
    @EnumSource(RequestKey.class)
    void aUsersAssumeRole(RequestKey key) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "trust-keys-", "assume",
                "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\",\"Resource\":\"*\"}}")) {
            StsClient sts = sts(user.accessKeyId(), user.secretAccessKey());

            assertTrustReads(key, ACCOUNT_ROOT, "sts:AssumeRole", assumingRole(sts));
        }
    }

    // Catches: a SAML assertion's holder assuming a role past a Deny its trust policy makes on the request.
    @ParameterizedTest
    @EnumSource(RequestKey.class)
    void aSamlIdentitysAssumeRole(RequestKey key) {
        String provider = samlProvider();
        StsClient sts = unsignedSts();

        assertTrustReads(key, "{\"Federated\":\"" + provider + "\"}", "sts:AssumeRoleWithSAML",
                assumeRoleWithSaml(sts, provider, false));
    }

    // Catches: a web identity token's holder assuming a role past a Deny its trust policy makes on the request.
    @ParameterizedTest
    @EnumSource(RequestKey.class)
    void aWebIdentitysAssumeRole(RequestKey key) {
        String issuer = oidc.newIssuerUrl("us-east-1");
        StsClient sts = unsignedSts();

        assertTrustReads(key, "{\"Federated\":\"" + oidcProvider(issuer) + "\"}", "sts:AssumeRoleWithWebIdentity",
                assumeRoleWithWebIdentity(sts, token(issuer)));
    }

    // Catches: tags or a source identity set on a session past a Deny the trust policy makes on the request alone for
    // sts:TagSession or sts:SetSourceIdentity, read without the request's keys.
    @ParameterizedTest
    @EnumSource(value = RequestKey.class, names = {"SECURE_TRANSPORT", "SOURCE_IP"})
    void whatAnAssumedSessionCarries(RequestKey key) throws Exception {
        StsClient signed = sts("test", "test");
        assertSessionTrustReads(key, "assume", ACCOUNT_ROOT, "sts:AssumeRole", role -> signed.assumeRole(
                r -> r.roleArn(role).roleSessionName("keys").sourceIdentity(SOURCE_IDENTITY)
                        .tags(Tag.builder().key("Project").value("blue").build())).credentials());

        String provider = samlProvider();
        StsClient unsigned = unsignedSts();
        assertSessionTrustReads(key, "saml", "{\"Federated\":\"" + provider + "\"}", "sts:AssumeRoleWithSAML",
                assumeRoleWithSaml(unsigned, provider, true));

        String issuer = oidc.newIssuerUrl("us-east-1");
        String token = tokenWithSessionClaims(issuer);
        assertSessionTrustReads(key, "web", "{\"Federated\":\"" + oidcProvider(issuer) + "\"}",
                "sts:AssumeRoleWithWebIdentity", assumeRoleWithWebIdentity(unsigned, token));
    }

    // Catches: a request no AWS credentials sign described as the call of a signer that is not a service.
    @Test
    void anUnsignedRequestHasNoKeyOfASigner() {
        String signer = "{\"Null\":{\"aws:PrincipalIsAWSService\":\"false\"}}";
        String provider = samlProvider();
        String issuer = oidc.newIssuerUrl("us-east-1");
        StsClient sts = unsignedSts();

        String samlRole = role("saml", trust("{\"Federated\":\"" + provider + "\"}", "sts:AssumeRoleWithSAML", signer));
        String webRole = role("web", trust("{\"Federated\":\"" + oidcProvider(issuer) + "\"}",
                "sts:AssumeRoleWithWebIdentity", signer));

        assertNotNull(registered(assumeRoleWithSaml(sts, provider, false).apply(samlRole)));
        assertNotNull(registered(assumeRoleWithWebIdentity(sts, token(issuer)).apply(webRole)));
    }

    /**
     * The trust policy refuses the tags and the source identity of the session {@code assume} asks for where its Deny
     * on that action alone is on a condition the request meets, and lets them through where it is on another value.
     */
    private void assertSessionTrustReads(RequestKey key, String suffix, String principal, String action,
                                         Function<String, Credentials> assume) {
        String allow = "{\"Effect\":\"Allow\",\"Principal\":" + principal + ",\"Action\":[\"" + action
                + "\",\"sts:TagSession\",\"sts:SetSourceIdentity\"]}";
        String role = role(suffix, "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow + "]}");
        for (String sessionAction : List.of("sts:TagSession", "sts:SetSourceIdentity")) {
            trusts(suffix, "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow + ","
                    + trustStatement("Deny", principal, sessionAction, key.met) + "]}");
            String refusal = AwsSdkErrors.assertAwsError("AccessDenied", 403, () -> registered(assume.apply(role)))
                    .awsErrorDetails().errorMessage();
            assertTrue(refusal.contains(sessionAction), refusal);

            trusts(suffix, "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow + ","
                    + trustStatement("Deny", principal, sessionAction, key.notMet) + "]}");
            assertNotNull(registered(assume.apply(role)));
        }
    }

    /**
     * The trust policy refuses the request where its Deny is on a condition the request meets, and lets it through
     * where it is on another value of the same key, or where its Allow needs the value the request has.
     */
    private void assertTrustReads(RequestKey key, String principal, String action,
                                  Function<String, Credentials> assume) {
        String role = role("role", trust(principal, action, key.met));

        AwsSdkErrors.assertAwsError("AccessDenied", 403, () -> registered(assume.apply(role)));

        trusts("role", trust(principal, action, key.notMet));
        assertNotNull(registered(assume.apply(role)));

        trusts("role", "{\"Version\":\"2012-10-17\",\"Statement\":"
                + trustStatement("Allow", principal, action, key.met) + "}");
        assertNotNull(registered(assume.apply(role)));
    }

    /** A trust policy allowing {@code principal} the {@code action}, but not where {@code denied} holds. */
    private static String trust(String principal, String action, String denied) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + trustStatement("Allow", principal, action, null) + ","
                + trustStatement("Deny", principal, action, denied) + "]}";
    }

    private static String trustStatement(String effect, String principal, String action, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Principal\":" + principal + ",\"Action\":\"" + action + "\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}";
    }

    private String role(String suffix, String trust) {
        String roleName = name + "-" + suffix;
        String arn = admin.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument(trust)).role().arn();
        cleanup.register(() -> admin.deleteRole(r -> r.roleName(roleName)));
        return arn;
    }

    private void trusts(String suffix, String trust) {
        admin.updateAssumeRolePolicy(r -> r.roleName(name + "-" + suffix).policyDocument(trust));
    }

    private Credentials registered(Credentials session) {
        cleanup.register(() -> iamService.unregisterSession(ACCOUNT, session.accessKeyId()));
        return session;
    }

    private StsClient sts(String accessKeyId, String secretAccessKey) {
        StsClient sts = AwsTestClients.create(StsClient.builder(), accessKeyId, secretAccessKey, Region.US_EAST_1,
                endpoint);
        cleanup.register(sts::close);
        return sts;
    }

    private StsClient unsignedSts() {
        StsClient sts = StsClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(AnonymousCredentialsProvider.create()).build();
        cleanup.register(sts::close);
        return sts;
    }

    private static Function<String, Credentials> assumingRole(StsClient sts) {
        return role -> sts.assumeRole(r -> r.roleArn(role).roleSessionName("keys")
                .overrideConfiguration(TrustPolicyRequestKeysIntegrationTest::fromPage)).credentials();
    }

    /** Assumes a role with an assertion, one that passes a session tag and a source identity where {@code carries}. */
    private static Function<String, Credentials> assumeRoleWithSaml(StsClient sts, String provider, boolean carries) {
        return role -> {
            String assertion = AssumeRoleWithSamlValidationIntegrationTest.assertion(role, provider,
                    Instant.now().plusSeconds(1800), "urn:amazon:webservices", ISSUER, true, false,
                    TrustPolicyRequestKeysIntegrationTest::enveloped, null,
                    carries ? Map.of("Project", List.of("blue")) : Map.of(), List.of(),
                    carries ? Map.of("https://aws.amazon.com/SAML/Attributes/SourceIdentity", List.of(SOURCE_IDENTITY))
                            : Map.of(), "https://signin.aws.amazon.com/saml");
            return sts.assumeRoleWithSAML(r -> r.roleArn(role).principalArn(provider).samlAssertion(assertion)
                    .overrideConfiguration(TrustPolicyRequestKeysIntegrationTest::fromPage)).credentials();
        };
    }

    private static List<Transform> enveloped(XMLSignatureFactory factory) {
        try {
            return List.of(factory.newTransform(Transform.ENVELOPED, (TransformParameterSpec) null));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Function<String, Credentials> assumeRoleWithWebIdentity(StsClient sts, String token) {
        return role -> sts.assumeRoleWithWebIdentity(r -> r.roleArn(role).roleSessionName("keys")
                .webIdentityToken(token).overrideConfiguration(TrustPolicyRequestKeysIntegrationTest::fromPage))
                .credentials();
    }

    private String token(String issuer) {
        return oidc.mintServiceAccountToken(name, issuer, "default", "app", "sts.amazonaws.com", 3600);
    }

    /** A token of {@code issuer} that passes a session tag and sets the session's source identity. */
    private String tokenWithSessionClaims(String issuer) throws Exception {
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(
                Base64.getDecoder().decode(oidc.ensureKey(name, issuer).getPrivateKey())));
        Map<String, Object> claims = Map.of("iss", issuer, "sub", "subject", "aud", "sts.amazonaws.com",
                "exp", Instant.now().plusSeconds(3600).getEpochSecond(),
                "https://aws.amazon.com/source_identity", SOURCE_IDENTITY,
                "https://aws.amazon.com/tags", Map.of("principal_tags", Map.of("Project", List.of("blue"))));
        return CompactJws.sign(mapper.writeValueAsBytes(Map.of("alg", "RS256")), mapper.writeValueAsBytes(claims), key,
                "SHA256withRSA");
    }

    private static void fromPage(AwsRequestOverrideConfiguration.Builder configuration) {
        configuration.putHeader("Referer", REFERER);
    }

    private static String oidcProvider(String issuer) {
        return "arn:aws:iam::" + ACCOUNT + ":oidc-provider/" + issuer.substring("https://".length());
    }

    private String samlProvider() {
        String metadata = SamlMetadata.forEntity(ISSUER, AssumeRoleWithSamlValidationIntegrationTest.certificateBase64);
        String arn = admin.createSAMLProvider(r -> r.name(name).samlMetadataDocument(metadata)).samlProviderArn();
        cleanup.register(() -> admin.deleteSAMLProvider(r -> r.samlProviderArn(arn)));
        return arn;
    }
}
