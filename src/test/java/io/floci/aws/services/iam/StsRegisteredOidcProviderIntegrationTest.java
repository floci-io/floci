package io.floci.aws.services.iam;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.IamException;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleWithWebIdentityResponse;
import software.amazon.awssdk.services.sts.model.Credentials;
import software.amazon.awssdk.services.sts.model.StsException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.DoubleNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * {@code AssumeRoleWithWebIdentity} with a token from an issuer registered through
 * {@code CreateOpenIDConnectProvider}: "The JSON Web Key Set (JWKS) endpoint where IAM gets your
 * public keys" verifies it (IAM User Guide, Create an OpenID Connect (OIDC) identity provider in IAM).
 *
 * <p>The issuer's published keys are the network boundary, so the verifier that fetches them is
 * mocked; {@code JwtSignatureVerifierTest} covers the fetch itself.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class StsRegisteredOidcProviderIntegrationTest {

    private static final String KEY_ID = "registered-key";
    private static final String SUBJECT = "repro";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final List<String> sessions = new ArrayList<>();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iamService;

    @InjectMock
    JwtSignatureVerifier issuerKeys;

    private RSAPrivateKey privateKey;
    private RSAPublicKey publicKey;
    private String issuer;
    private String providerArn;
    private SignedIamUsers.User admin;
    private IamClient iam;
    private StsClient sts;
    private Role role;

    @BeforeEach
    void registerTheIssuer() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        privateKey = (RSAPrivateKey) pair.getPrivate();
        publicKey = (RSAPublicKey) pair.getPublic();
        String host = "issuer-" + UUID.randomUUID().toString().substring(0, 8) + ".example.test";
        issuer = "https://" + host;

        admin = SignedIamUsers.createUser(endpoint, "web-registered-", "admin",
                "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}}");
        iam = IamClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        admin.accessKeyId(), admin.secretAccessKey()))).build();
        sts = StsClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(AnonymousCredentialsProvider.create()).build();
        providerArn = iam.createOpenIDConnectProvider(b -> b.url(issuer).clientIDList("sts.amazonaws.com")
                .thumbprintList("0000000000000000000000000000000000000000")).openIDConnectProviderArn();
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\""
                + providerArn + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\",\"Condition\":{\"StringEquals\":{\""
                + host + ":sub\":\"" + SUBJECT + "\"}}}]}";
        role = iam.createRole(b -> b.roleName("web-registered-" + UUID.randomUUID().toString().substring(0, 8))
                .assumeRolePolicyDocument(trust)).role();
        when(issuerKeys.signingKey(issuer, KEY_ID)).thenReturn(Optional.of(publicKey));
    }

    @AfterEach
    void removeTheIssuer() throws Exception {
        try {
            for (String session : sessions) {
                iamService.unregisterSession("000000000000", session);
            }
            if (role != null) {
                iam.deleteRole(b -> b.roleName(role.roleName()));
            }
        } finally {
            try {
                if (providerArn != null) {
                    iam.deleteOpenIDConnectProvider(b -> b.openIDConnectProviderArn(providerArn));
                }
            } finally {
                try {
                    if (sts != null) {
                        sts.close();
                    }
                    if (iam != null) {
                        iam.close();
                    }
                } finally {
                    if (admin != null) {
                        admin.close();
                    }
                }
            }
        }
    }

    @Test
    void tokenFromTheRegisteredIssuerAssumesTheRole() throws Exception {
        AssumeRoleWithWebIdentityResponse response = assume(token(issuer, "sts.amazonaws.com", privateKey));

        assertEquals(SUBJECT, response.subjectFromWebIdentityToken());
        assertEquals(issuer, response.provider());
        assertEquals("sts.amazonaws.com", response.audience());
    }

    @Test
    void tokenSignedWithAnotherKeyIsRefused() throws Exception {
        RSAPrivateKey forged = (RSAPrivateKey) KeyPairGenerator.getInstance("RSA").generateKeyPair().getPrivate();

        StsException error = assertThrows(StsException.class,
                () -> assume(token(issuer, "sts.amazonaws.com", forged)));

        assertEquals("InvalidIdentityToken", error.awsErrorDetails().errorCode());
        assertEquals(400, error.statusCode());
    }

    @Test
    void tokenForAnAudienceTheProviderDoesNotListIsRefused() throws Exception {
        StsException error = assertThrows(StsException.class,
                () -> assume(token(issuer, "another-client", privateKey)));

        assertEquals("InvalidIdentityToken", error.awsErrorDetails().errorCode());
    }

    /**
     * A token listing more than one audience without {@code azp} is refused before its audiences are matched, with
     * the error the AWS Knowledge Center gives: "AWS doesn't support JWT tokens with multiple audiences", answered
     * as "InvalidIdentityToken: Token audience contains more than one audience while authorized party is not
     * present". A token listing its one audience in an array is accepted.
     */
    @Test
    void tokenListingSeveralAudiencesWithoutAnAuthorizedPartyIsRefused() throws Exception {
        ObjectNode audiences = objectMapper.createObjectNode();
        audiences.putArray("aud").add("sts.amazonaws.com").add("another-client");
        StsException error = assertThrows(StsException.class,
                () -> assume(token(issuer, "sts.amazonaws.com", privateKey, KEY_ID, audiences)));

        assertEquals("InvalidIdentityToken", error.awsErrorDetails().errorCode());
        assertEquals("Token audience contains more than one audience while authorized party is not present",
                error.awsErrorDetails().errorMessage());
        assertEquals(400, error.statusCode());

        ObjectNode single = objectMapper.createObjectNode();
        single.putArray("aud").add("sts.amazonaws.com");
        assertEquals("sts.amazonaws.com",
                assume(token(issuer, "sts.amazonaws.com", privateKey, KEY_ID, single)).audience());
    }

    @Test
    void tokenFromAnIssuerWithoutAProviderIsRefused() throws Exception {
        String unregistered = "https://unregistered-" + UUID.randomUUID().toString().substring(0, 8) + ".example.test";
        when(issuerKeys.signingKey(unregistered, KEY_ID)).thenReturn(Optional.of(publicKey));

        StsException error = assertThrows(StsException.class,
                () -> assume(token(unregistered, "sts.amazonaws.com", privateKey)));

        assertEquals("InvalidIdentityToken", error.awsErrorDetails().errorCode());
        assertEquals("The web identity token issuer is not trusted.", error.awsErrorDetails().errorMessage());
    }

    /**
     * A token naming no key ({@code kid}) is verified with the one signing key the issuer publishes, which the
     * verifier gives for a null key id; the IAM User Guide names no {@code kid} rule.
     */
    @Test
    void tokenWithoutAKeyIdIsVerifiedWithTheIssuersOneKey() throws Exception {
        when(issuerKeys.signingKey(issuer, null)).thenReturn(Optional.of(publicKey));

        assertEquals(SUBJECT, assume(token(issuer, "sts.amazonaws.com", privateKey, null))
                .subjectFromWebIdentityToken());
    }

    /**
     * A token whose {@code kid} is no key id names a key no issuer publishes, so it is refused as a key Floci cannot
     * find even where the issuer's one key would verify a token naming none.
     */
    @Test
    void tokenWhoseKeyIdIsNoKeyIdIsRefused() throws Exception {
        when(issuerKeys.signingKey(issuer, null)).thenReturn(Optional.of(publicKey));

        for (JsonNode keyId : List.of(objectMapper.createObjectNode(), objectMapper.createArrayNode(),
                StringNode.valueOf(""))) {
            StsException error = assertThrows(StsException.class, () -> assume(tokenNamingKeyId(issuer,
                    "sts.amazonaws.com", privateKey, keyId, objectMapper.createObjectNode())));

            assertEquals("InvalidIdentityToken", error.awsErrorDetails().errorCode());
            assertEquals("Couldn't retrieve verification key from your identity provider, please reference "
                    + "AssumeRoleWithWebIdentity documentation for requirements",
                    error.awsErrorDetails().errorMessage());
        }
        assertEquals(SUBJECT, assume(tokenNamingKeyId(issuer, "sts.amazonaws.com", privateKey, NullNode.getInstance(),
                objectMapper.createObjectNode())).subjectFromWebIdentityToken());
    }

    /** Where the issuer publishes no one key the token could only mean, it is refused as a key it cannot find. */
    @Test
    void tokenWithoutAKeyIdIsRefusedWhenTheIssuerPublishesSeveralKeys() throws Exception {
        when(issuerKeys.signingKey(issuer, null)).thenReturn(Optional.empty());

        StsException error = assertThrows(StsException.class,
                () -> assume(token(issuer, "sts.amazonaws.com", privateKey, null)));

        assertEquals("InvalidIdentityToken", error.awsErrorDetails().errorCode());
        assertEquals(400, error.statusCode());
        assertEquals("Couldn't retrieve verification key from your identity provider, please reference "
                + "AssumeRoleWithWebIdentity documentation for requirements", error.awsErrorDetails().errorMessage());
    }

    @Test
    void plainHttpIssuerDoesNotMatchTheHttpsProvider() throws Exception {
        String plainIssuer = "http://" + issuer.substring("https://".length());
        when(issuerKeys.signingKey(plainIssuer, KEY_ID)).thenReturn(Optional.of(publicKey));

        StsException error = assertThrows(StsException.class,
                () -> assume(token(plainIssuer, "sts.amazonaws.com", privateKey)));

        assertEquals("InvalidIdentityToken", error.awsErrorDetails().errorCode());
    }

    @Test
    void issuerWhoseKeysCannotBeFetchedAnswersInvalidIdentityToken() throws Exception {
        when(issuerKeys.signingKey(issuer, KEY_ID))
                .thenThrow(new JwtSignatureVerifier.JwtVerificationException("connection refused"));

        StsException error = assertThrows(StsException.class,
                () -> assume(token(issuer, "sts.amazonaws.com", privateKey)));

        assertEquals("InvalidIdentityToken", error.awsErrorDetails().errorCode());
        assertEquals(400, error.statusCode());
        assertEquals("Couldn't retrieve verification key from your identity provider, please reference "
                + "AssumeRoleWithWebIdentity documentation for requirements", error.awsErrorDetails().errorMessage());
    }

    @Test
    void roleInAnotherAccountIsVerifiedByThatAccountsProvider() throws Exception {
        String otherAccount = "111122223333";
        String host = issuer.substring("https://".length());
        String otherRoleName = "web-registered-other-" + UUID.randomUUID().toString().substring(0, 8);
        OpenIDConnectProvider otherProvider = RequestScopes.callAs(otherAccount, () -> iamService
                .createOpenIDConnectProvider(issuer, List.of("sts.amazonaws.com"),
                        List.of("0000000000000000000000000000000000000000"), Map.of()));
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\""
                + otherProvider.getArn() + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\",\"Condition\":{\"StringEquals\":{\""
                + host + ":sub\":\"" + SUBJECT + "\"}}}]}";
        IamRole otherRole = RequestScopes.callAs(otherAccount, () -> iamService.createRole(otherRoleName, "/", trust,
                null, 3600, Map.of()));
        String token = token(issuer, "sts.amazonaws.com", privateKey);
        try {
            AssumeRoleWithWebIdentityResponse response = sts.assumeRoleWithWebIdentity(b -> b
                    .roleArn(otherRole.getArn()).roleSessionName("registered").webIdentityToken(token));
            iamService.unregisterSession(otherAccount, response.credentials().accessKeyId());

            assertEquals(SUBJECT, response.subjectFromWebIdentityToken());
        } finally {
            RequestScopes.callAs(otherAccount, () -> {
                iamService.deleteRole(otherRoleName);
                iamService.deleteOpenIDConnectProvider(otherProvider.getArn());
                return null;
            });
        }
    }

    /**
     * The token's source identity is the session's: "include source identity in the
     * https://aws.amazon.com/source_identity namespace in the token". The response returns it, the session's requests
     * carry it as {@code aws:SourceIdentity}, and the trust policy reads it as {@code sts:SourceIdentity} and has to
     * allow setting it: "trust policies for all roles connected to an identity provider (IdP) must have the
     * sts:SetSourceIdentity permission". The role of this class's other cases allows the assume alone.
     */
    @Test
    void aTokensSourceIdentityIsTheSessionsWhereTheTrustPolicyAllowsSettingIt() throws Exception {
        StsException refused = assertThrows(StsException.class, () -> assume(token(issuer, "sts.amazonaws.com",
                privateKey, KEY_ID, sourceIdentity(StringNode.valueOf("Admin")))));
        assertEquals(403, refused.statusCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains("sts:SetSourceIdentity"), refused.getMessage());

        String host = issuer.substring("https://".length());
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{"
                + "\"Federated\":\"" + providerArn + "\"},\"Action\":[\"sts:AssumeRoleWithWebIdentity\","
                + "\"sts:SetSourceIdentity\"],\"Condition\":{\"StringEquals\":{\"" + host + ":sub\":\"" + SUBJECT
                + "\"},\"StringLike\":{\"sts:SourceIdentity\":\"Admin\"}}}]}";
        Role permitting = iam.createRole(b -> b.roleName("web-source-" + UUID.randomUUID().toString().substring(0, 8))
                .assumeRolePolicyDocument(trust)).role();
        try {
            AssumeRoleWithWebIdentityResponse response = assume(permitting, token(issuer, "sts.amazonaws.com",
                    privateKey, KEY_ID, sourceIdentity(StringNode.valueOf("Admin"))));
            assertEquals("Admin", response.sourceIdentity());
            assertEquals(Map.of("aws:SourceIdentity", "Admin"),
                    iamService.callerCarriedKeys(response.credentials().accessKeyId()));
            StsException other = assertThrows(StsException.class, () -> assume(permitting, token(issuer,
                    "sts.amazonaws.com", privateKey, KEY_ID, sourceIdentity(StringNode.valueOf("Other")))));
            assertEquals(403, other.statusCode());
        } finally {
            iam.deleteRole(b -> b.roleName(permitting.roleName()));
        }
    }

    /** The managed policies the request names in {@code PolicyArns} restrict the session. */
    @Test
    void aManagedPolicyRestrictsTheSession() throws Exception {
        iam.putRolePolicy(b -> b.roleName(role.roleName()).policyName("all")
                .policyDocument(IamTestPolicies.allow("\"*\"", "*")));
        String token = token(issuer, "sts.amazonaws.com", privateKey);
        try {
            Credentials credentials = sts.assumeRoleWithWebIdentity(b -> b.roleArn(role.arn())
                    .roleSessionName("registered").webIdentityToken(token)
                    .policyArns(p -> p.arn("arn:aws:iam::aws:policy/IAMReadOnlyAccess"))).credentials();
            sessions.add(credentials.accessKeyId());
            try (IamClient session = AwsTestClients.create(IamClient.builder(), AwsSessionCredentials.create(
                    credentials.accessKeyId(), credentials.secretAccessKey(), credentials.sessionToken()),
                    Region.US_EAST_1, endpoint)) {
                assertEquals(role.arn(), session.getRole(b -> b.roleName(role.roleName())).role().arn());
                IamException refused = assertThrows(IamException.class, () -> session.updateRole(b -> b
                        .roleName(role.roleName()).description("changed")));
                assertEquals("AccessDenied", refused.awsErrorDetails().errorCode());
            }
        } finally {
            iam.deleteRolePolicy(b -> b.roleName(role.roleName()).policyName("all"));
        }
    }

    /**
     * A session takes a single source identity of botocore's type, so a claim that is not one such string is
     * refused.
     */
    @Test
    void aSourceIdentityClaimThatIsNotOneValidStringIsRefused() throws Exception {
        for (JsonNode value : List.of(objectMapper.createArrayNode().add("Admin"), StringNode.valueOf("bad identity"))) {
            StsException refused = assertThrows(StsException.class, () -> assume(token(issuer, "sts.amazonaws.com",
                    privateKey, KEY_ID, sourceIdentity(value))));
            assertEquals(400, refused.statusCode());
            assertEquals("InvalidIdentityToken", refused.awsErrorDetails().errorCode());
            assertTrue(refused.awsErrorDetails().errorMessage()
                    .contains("token claim https://aws.amazon.com/source_identity"), refused.getMessage());
        }
    }

    /**
     * The token's tags are request tags of the trust policy, {@code aws:RequestTag/<key>} and {@code aws:TagKeys}: a
     * statement requiring a tag allows the token passing it and not one passing another value.
     */
    @Test
    void aTokensTagsAreRequestTagsOfTheTrustPolicy() throws Exception {
        String host = issuer.substring("https://".length());
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{"
                + "\"Federated\":\"" + providerArn + "\"},\"Action\":[\"sts:AssumeRoleWithWebIdentity\","
                + "\"sts:TagSession\"],\"Condition\":{\"StringEquals\":{\"" + host + ":sub\":\"" + SUBJECT
                + "\",\"aws:RequestTag/Project\":\"atlas\"}}}]}";
        Role tagged = iam.createRole(b -> b.roleName("web-tags-" + UUID.randomUUID().toString().substring(0, 8))
                .assumeRolePolicyDocument(trust)).role();
        try {
            assume(tagged, token(issuer, "sts.amazonaws.com", privateKey, KEY_ID, principalTag("atlas")));
            StsException other = assertThrows(StsException.class, () -> assume(tagged, token(issuer,
                    "sts.amazonaws.com", privateKey, KEY_ID, principalTag("orion"))));
            assertEquals(403, other.statusCode());
        } finally {
            iam.deleteRole(b -> b.roleName(tagged.roleName()));
        }
    }

    /**
     * The trust policy's {@code aud} key holds the one audience the token was accepted for, whatever else the token's
     * {@code aud} lists: the Service Authorization Reference types the key {@code String}, a single value, and it is the
     * audience the response returns. A token listing several audiences names that one in {@code azp}, as "AWS STS will
     * use the value in the azp claim as the aud claim". A statement requiring that audience allows a token listing
     * another one first, and a statement excluding it refuses that token.
     */
    @Test
    void theAudienceKeyIsTheAudienceTheTokenWasAcceptedFor() throws Exception {
        String host = issuer.substring("https://".length());
        ObjectNode audiences = objectMapper.createObjectNode();
        audiences.putArray("aud").add("another-client").add("sts.amazonaws.com");
        audiences.put("azp", "sts.amazonaws.com");
        String token = token(issuer, "sts.amazonaws.com", privateKey, KEY_ID, audiences);
        Role requiring = audienceRole(host, "StringEquals");
        Role excluding = audienceRole(host, "StringNotEquals");
        try {
            assertEquals("sts.amazonaws.com", assume(requiring, token).audience());
            StsException refused = assertThrows(StsException.class, () -> assume(excluding, token));
            assertEquals(403, refused.statusCode());
        } finally {
            iam.deleteRole(b -> b.roleName(requiring.roleName()));
            iam.deleteRole(b -> b.roleName(excluding.roleName()));
        }
    }

    /**
     * A token's {@code oaud} key holds every audience its {@code aud} lists, whether or not it sets {@code azp}, while
     * its {@code aud} key holds the one audience it was accepted for: a trust policy denying a token that lists another
     * client refuses the token listing it beside the accepted one, which it names in {@code azp}, and allows a token
     * listing the accepted one alone.
     */
    @Test
    void theOriginalAudienceKeyHoldsEveryAudienceTheTokenLists() throws Exception {
        String host = issuer.substring("https://".length());
        String federated = "\"Principal\":{\"Federated\":\"" + providerArn + "\"},"
                + "\"Action\":\"sts:AssumeRoleWithWebIdentity\",";
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\"," + federated
                + "\"Condition\":{\"StringEquals\":{\"" + host + ":aud\":\"sts.amazonaws.com\"}}},"
                + "{\"Effect\":\"Deny\"," + federated + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"" + host
                + ":oaud\":\"web-client\"}}}]}";
        Role role = iam.createRole(b -> b.roleName("web-oaud-" + UUID.randomUUID().toString().substring(0, 8))
                .assumeRolePolicyDocument(trust)).role();
        try {
            ObjectNode listing = objectMapper.createObjectNode();
            listing.putArray("aud").add("web-client").add("sts.amazonaws.com");
            listing.put("azp", "sts.amazonaws.com");
            StsException refused = assertThrows(StsException.class, () -> assume(role, token(issuer,
                    "sts.amazonaws.com", privateKey, KEY_ID, listing)));
            assertEquals(403, refused.statusCode());
            assertEquals("sts.amazonaws.com", assume(role, token(issuer, "sts.amazonaws.com", privateKey)).audience());
        } finally {
            iam.deleteRole(b -> b.roleName(role.roleName()));
        }
    }

    /**
     * A token's claims are the keys the IAM User Guide's Default mapping gives them. A token setting {@code azp}, as a
     * hybrid app's does, is accepted for that client ID, which the provider lists, whatever its {@code aud}, and its
     * keys are those of the guide's example: "The azp field value matches the accounts.google.com:aud condition key
     * value", while "the Google ID Token aud field value matches only the accounts.google.com:oaud condition key
     * value". Its {@code email} is read as the claim gives it, and its {@code amr}, which the guide says "is
     * multivalued", with a set operator. A token whose {@code azp} the provider does not list is refused though its
     * {@code aud} is listed, and one passing another email is refused by the trust policy.
     */
    @Test
    void aTokensClaimsAreTheKeysTheGuidesDefaultMappingGivesThem() throws Exception {
        String host = issuer.substring("https://".length());
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{"
                + "\"Federated\":\"" + providerArn + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\","
                + "\"Condition\":{\"StringEquals\":{\"" + host + ":aud\":\"sts.amazonaws.com\",\"" + host
                + ":oaud\":\"web-client\",\"" + host + ":email\":\"dev@example.test\"},"
                + "\"ForAnyValue:StringEquals\":{\"" + host + ":amr\":\"authenticated\"}}}]}";
        Role mapped = iam.createRole(b -> b.roleName("web-claims-" + UUID.randomUUID().toString().substring(0, 8))
                .assumeRolePolicyDocument(trust)).role();
        try {
            assertEquals("sts.amazonaws.com", assume(mapped, token(issuer, "web-client", privateKey, KEY_ID,
                    claims("sts.amazonaws.com", "dev@example.test"))).audience());
            StsException otherAzp = assertThrows(StsException.class, () -> assume(mapped, token(issuer,
                    "sts.amazonaws.com", privateKey, KEY_ID, claims("web-client", "dev@example.test"))));
            assertEquals("InvalidIdentityToken", otherAzp.awsErrorDetails().errorCode());
            StsException otherEmail = assertThrows(StsException.class, () -> assume(mapped, token(issuer,
                    "web-client", privateKey, KEY_ID, claims("sts.amazonaws.com", "ops@example.test"))));
            assertEquals(403, otherEmail.statusCode());
        } finally {
            iam.deleteRole(b -> b.roleName(mapped.roleName()));
        }
    }

    /** A hybrid app's claims: {@code azp}, an authenticated {@code amr} and {@code email}. */
    private ObjectNode claims(String azp, String email) {
        ObjectNode claims = objectMapper.createObjectNode();
        claims.put("azp", azp);
        claims.putArray("amr").add("authenticated").add("accounts.google.com");
        claims.put("email", email);
        return claims;
    }

    private Role audienceRole(String host, String operator) {
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{"
                + "\"Federated\":\"" + providerArn + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\","
                + "\"Condition\":{\"" + operator + "\":{\"" + host + ":aud\":\"sts.amazonaws.com\"}}}]}";
        return iam.createRole(b -> b.roleName("web-aud-" + UUID.randomUUID().toString().substring(0, 8))
                .assumeRolePolicyDocument(trust)).role();
    }

    /**
     * The AWS STS API reference: "When the token carries that claim, its value names the session; otherwise the
     * RoleSessionName parameter names it. You must supply one or the other, and if you supply both they must match
     * exactly, including letter case. AWS STS returns ValidationError when the request omits the RoleSessionName
     * parameter and the token carries no role_session_name claim, or when the two disagree."
     */
    @Test
    void aTokensSessionNameClaimNamesTheSessionTheRequestNamesNoneOrTheSameOf() throws Exception {
        String claimed = token(issuer, "sts.amazonaws.com", privateKey, KEY_ID, sessionName(StringNode.valueOf(
                "claimed")));
        AssumeRoleWithWebIdentityResponse unnamed = assume(role, null, null, claimed);
        assertTrue(unnamed.assumedRoleUser().arn().endsWith("/" + role.roleName() + "/claimed"),
                unnamed.assumedRoleUser().arn());
        AssumeRoleWithWebIdentityResponse same = assume(role, "claimed", null, claimed);
        assertTrue(same.assumedRoleUser().arn().endsWith("/claimed"), same.assumedRoleUser().arn());

        for (String other : List.of("Claimed", "other")) {
            StsException refused = assertThrows(StsException.class, () -> assume(role, other, null, claimed));
            assertEquals("ValidationError", refused.awsErrorDetails().errorCode());
            assertEquals(400, refused.statusCode());
        }
        StsException nameless = assertThrows(StsException.class, () -> assume(role, null, null,
                token(issuer, "sts.amazonaws.com", privateKey)));
        assertEquals("ValidationError", nameless.awsErrorDetails().errorCode());
        assertEquals(400, nameless.statusCode());
    }

    /**
     * "The role_session_name claim must meet the same length and character constraints as the RoleSessionName
     * parameter. AWS STS returns InvalidIdentityToken when the claim falls outside them." A claim that is no string,
     * null among them, is outside them too.
     */
    @Test
    void aSessionNameClaimOutsideTheParametersConstraintsIsRefused() throws Exception {
        for (JsonNode value : List.of(StringNode.valueOf("x"), StringNode.valueOf("bad name"),
                StringNode.valueOf("n".repeat(65)), objectMapper.createArrayNode().add("claimed"), NullNode.instance)) {
            StsException refused = assertThrows(StsException.class, () -> assume(role, null, null,
                    token(issuer, "sts.amazonaws.com", privateKey, KEY_ID, sessionName(value))));
            assertEquals("InvalidIdentityToken", refused.awsErrorDetails().errorCode());
            assertEquals(400, refused.statusCode());
        }
    }

    /** The trust policy reads the session the claim names as {@code sts:RoleSessionName}. */
    @Test
    void aTrustPolicyReadsTheSessionTheClaimNamesAsItsSessionName() throws Exception {
        String host = issuer.substring("https://".length());
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{"
                + "\"Federated\":\"" + providerArn + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\","
                + "\"Condition\":{\"StringEquals\":{\"" + host + ":sub\":\"" + SUBJECT
                + "\",\"sts:RoleSessionName\":\"claimed\"}}}]}";
        Role naming = iam.createRole(b -> b.roleName("web-named-" + UUID.randomUUID().toString().substring(0, 8))
                .assumeRolePolicyDocument(trust)).role();
        try {
            assume(naming, null, null, token(issuer, "sts.amazonaws.com", privateKey, KEY_ID,
                    sessionName(StringNode.valueOf("claimed"))));
            StsException other = assertThrows(StsException.class, () -> assume(naming, null, null,
                    token(issuer, "sts.amazonaws.com", privateKey, KEY_ID, sessionName(StringNode.valueOf("other")))));
            assertEquals("AccessDenied", other.awsErrorDetails().errorCode());
            assertEquals(403, other.statusCode());
        } finally {
            iam.deleteRole(b -> b.roleName(naming.roleName()));
        }
    }

    /**
     * "When the token carries that claim, AWS STS uses the lower of the claim and the duration the request asks for,
     * so the session_duration claim can shorten a session but never lengthen one. Because this operation defaults to
     * one hour, a claim above 3600 has no effect on a request that omits the DurationSeconds parameter." The claim is
     * a JSON number or a numeric string, a decimal with a whole value among the numbers.
     */
    @Test
    void aSessionDurationClaimShortensTheSessionButNeverLengthensIt() throws Exception {
        record Case(JsonNode claim, Integer requested, int seconds) {
        }
        for (Case each : List.of(new Case(IntNode.valueOf(1800), null, 1800),
                new Case(StringNode.valueOf("1800"), 3600, 1800), new Case(IntNode.valueOf(7200), null, 3600),
                new Case(IntNode.valueOf(900), 1200, 900), new Case(DecimalNode.valueOf(new BigDecimal("1800.0")),
                        null, 1800))) {
            Instant before = Instant.now();
            AssumeRoleWithWebIdentityResponse response = assume(role, "registered", each.requested(),
                    token(issuer, "sts.amazonaws.com", privateKey, KEY_ID, sessionDuration(each.claim())));
            Instant expiration = response.credentials().expiration();
            assertTrue(!expiration.isBefore(before.plusSeconds(each.seconds() - 1))
                    && !expiration.isAfter(Instant.now().plusSeconds(each.seconds())), each + " " + expiration);
        }
    }

    /**
     * "The session_duration claim must be a whole number of seconds from 900 seconds (15 minutes) to 43200 seconds
     * (12 hours), supplied either as a JSON number or as a numeric string. AWS STS returns InvalidIdentityToken when
     * the claim falls outside that range or is not a whole number." A fraction too close to a whole number for a
     * double to hold is no whole number either, nor is null.
     */
    @Test
    void aSessionDurationClaimThatIsNoWholeNumberOfSecondsInItsRangeIsRefused() throws Exception {
        for (JsonNode value : List.of(IntNode.valueOf(899), IntNode.valueOf(43201), DoubleNode.valueOf(1800.5),
                StringNode.valueOf("1800.5"), StringNode.valueOf("soon"), objectMapper.createArrayNode().add(1800),
                DecimalNode.valueOf(new BigDecimal("899.99999999999999")),
                DecimalNode.valueOf(new BigDecimal("1800.00000000000001")), NullNode.instance)) {
            StsException refused = assertThrows(StsException.class, () -> assume(role, "registered", null,
                    token(issuer, "sts.amazonaws.com", privateKey, KEY_ID, sessionDuration(value))));
            assertEquals("InvalidIdentityToken", refused.awsErrorDetails().errorCode(), value.toString());
            assertEquals(400, refused.statusCode());
        }
    }

    /**
     * The AWS STS API reference: "When the token carries that claim, the claim's list of role ARNs must include the
     * value of this parameter", and "When the claim authorizes the role, AWS STS sets the sts:RoleAuthorizedByIdp
     * condition key to true for the request". The IAM User Guide gives the claim as a JSON array or a
     * semicolon-delimited string, and the key false "when the token does not include the claim", so a trust policy
     * requiring it true refuses a token without the claim.
     */
    @Test
    void aRolesClaimListingTheRoleSetsTheKeyATrustPolicyCanRequire() throws Exception {
        String host = issuer.substring("https://".length());
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{"
                + "\"Federated\":\"" + providerArn + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\","
                + "\"Condition\":{\"StringEquals\":{\"" + host + ":sub\":\"" + SUBJECT
                + "\"},\"Bool\":{\"sts:RoleAuthorizedByIdp\":\"true\"}}}]}";
        Role authorized = iam.createRole(b -> b.roleName("web-idp-" + UUID.randomUUID().toString().substring(0, 8))
                .assumeRolePolicyDocument(trust)).role();
        try {
            assume(authorized, "listed", null, token(issuer, "sts.amazonaws.com", privateKey, KEY_ID,
                    roles(objectMapper.createArrayNode().add(role.arn()).add(authorized.arn()))));
            assume(authorized, "delimited", null, token(issuer, "sts.amazonaws.com", privateKey, KEY_ID,
                    roles(StringNode.valueOf(role.arn() + ";" + authorized.arn()))));
            StsException unclaimed = assertThrows(StsException.class, () -> assume(authorized, "unclaimed", null,
                    token(issuer, "sts.amazonaws.com", privateKey)));
            assertEquals("AccessDenied", unclaimed.awsErrorDetails().errorCode());
            assertEquals(403, unclaimed.statusCode());
        } finally {
            iam.deleteRole(b -> b.roleName(authorized.roleName()));
        }
    }

    /**
     * "When the token carries that claim, the claim's list of role ARNs must include the value of this parameter.
     * Otherwise, AWS STS returns InvalidIdentityToken." A claim in neither of the guide's formats lists no role.
     */
    @Test
    void aRolesClaimNotListingTheRoleIsRefused() throws Exception {
        String other = role.arn() + "-other";
        for (JsonNode value : List.of(objectMapper.createArrayNode().add(other), StringNode.valueOf(other),
                StringNode.valueOf(other + "," + role.arn()), objectMapper.createArrayNode(), IntNode.valueOf(1),
                objectMapper.createObjectNode().put("arn", role.arn()), NullNode.instance)) {
            StsException refused = assertThrows(StsException.class, () -> assume(role, "registered", null,
                    token(issuer, "sts.amazonaws.com", privateKey, KEY_ID, roles(value))));
            assertEquals("InvalidIdentityToken", refused.awsErrorDetails().errorCode(), value.toString());
            assertEquals(400, refused.statusCode());
        }
    }

    private ObjectNode roles(JsonNode value) {
        ObjectNode claims = objectMapper.createObjectNode();
        claims.set("https://aws.amazon.com/roles", value);
        return claims;
    }

    private ObjectNode sessionName(JsonNode value) {
        ObjectNode claims = objectMapper.createObjectNode();
        claims.set("https://aws.amazon.com/role_session_name", value);
        return claims;
    }

    private ObjectNode sessionDuration(JsonNode value) {
        ObjectNode claims = objectMapper.createObjectNode();
        claims.set("https://aws.amazon.com/session_duration", value);
        return claims;
    }

    /** An assume of {@code target} naming {@code sessionName} and asking for {@code durationSeconds}, either none. */
    private AssumeRoleWithWebIdentityResponse assume(Role target, String sessionName, Integer durationSeconds,
                                                     String token) {
        AssumeRoleWithWebIdentityResponse response = sts.assumeRoleWithWebIdentity(b -> b.roleArn(target.arn())
                .roleSessionName(sessionName).durationSeconds(durationSeconds).webIdentityToken(token));
        sessions.add(response.credentials().accessKeyId());
        return response;
    }

    /** The nested claim the IAM user guide gives a token's session tags in, passing Project as {@code value}. */
    private ObjectNode principalTag(String value) {
        ObjectNode claims = objectMapper.createObjectNode();
        claims.putObject("https://aws.amazon.com/tags").putObject("principal_tags").putArray("Project").add(value);
        return claims;
    }

    private ObjectNode sourceIdentity(JsonNode value) {
        ObjectNode claims = objectMapper.createObjectNode();
        claims.set("https://aws.amazon.com/source_identity", value);
        return claims;
    }

    private AssumeRoleWithWebIdentityResponse assume(Role target, String token) {
        AssumeRoleWithWebIdentityResponse response = sts.assumeRoleWithWebIdentity(b -> b.roleArn(target.arn())
                .roleSessionName("registered").webIdentityToken(token));
        sessions.add(response.credentials().accessKeyId());
        return response;
    }

    private AssumeRoleWithWebIdentityResponse assume(String token) {
        AssumeRoleWithWebIdentityResponse response = sts.assumeRoleWithWebIdentity(b -> b.roleArn(role.arn())
                .roleSessionName("registered").webIdentityToken(token));
        sessions.add(response.credentials().accessKeyId());
        return response;
    }

    private String token(String tokenIssuer, String audience, RSAPrivateKey signingKey)
            throws GeneralSecurityException {
        return token(tokenIssuer, audience, signingKey, KEY_ID);
    }

    private String token(String tokenIssuer, String audience, RSAPrivateKey signingKey, String keyId)
            throws GeneralSecurityException {
        return token(tokenIssuer, audience, signingKey, keyId, objectMapper.createObjectNode());
    }

    /** A token as the others, its payload carrying {@code claims} beside the standard ones. */
    private String token(String tokenIssuer, String audience, RSAPrivateKey signingKey, String keyId,
                         ObjectNode claims) throws GeneralSecurityException {
        return tokenNamingKeyId(tokenIssuer, audience, signingKey, keyId == null ? null : StringNode.valueOf(keyId),
                claims);
    }

    /** A token as the others, its header giving {@code keyId} as its {@code kid}, whatever JSON it is, or none. */
    private String tokenNamingKeyId(String tokenIssuer, String audience, RSAPrivateKey signingKey, JsonNode keyId,
                                    ObjectNode claims) throws GeneralSecurityException {
        ObjectNode header = objectMapper.createObjectNode();
        header.put("alg", "RS256");
        header.put("typ", "JWT");
        if (keyId != null) {
            header.set("kid", keyId);
        }
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("iss", tokenIssuer);
        payload.put("sub", SUBJECT);
        payload.put("aud", audience);
        payload.put("exp", System.currentTimeMillis() / 1000 + 3600);
        payload.setAll(claims);
        String signingInput = Base64Url.encode(header.toString().getBytes(StandardCharsets.UTF_8)) + "."
                + Base64Url.encode(payload.toString().getBytes(StandardCharsets.UTF_8));
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(signingKey);
        signature.update(signingInput.getBytes(StandardCharsets.UTF_8));
        return signingInput + "." + Base64Url.encode(signature.sign());
    }
}
