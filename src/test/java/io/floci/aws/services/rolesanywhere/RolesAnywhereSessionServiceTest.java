package io.floci.aws.services.rolesanywhere;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleSessions;
import io.floci.aws.services.rolesanywhere.RolesAnywhereSessionService.CreatedSession;
import io.floci.aws.services.rolesanywhere.RolesAnywhereTestPki.Identity;
import io.floci.aws.services.rolesanywhere.RolesAnywhereTestPki.Template;
import io.floci.aws.services.rolesanywhere.X509RequestSignature.SignedRequest;
import io.floci.aws.services.rolesanywhere.model.CredentialSummary;
import io.floci.aws.services.rolesanywhere.model.Crl;
import io.floci.aws.services.rolesanywhere.model.Profile;
import io.floci.aws.services.rolesanywhere.model.Subject;
import io.floci.aws.services.rolesanywhere.model.TrustAnchor;
import io.floci.aws.testing.StorageFactories;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RolesAnywhereSessionServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE_NAME = "workload";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/app/" + ROLE_NAME;
    private static final String HOST = "rolesanywhere.us-east-1.amazonaws.com";
    private static final String UNABLE = "Unable to assume role for " + ROLE_ARN;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Identity CA = RolesAnywhereTestPki.authority("CN=Test CA,O=Floci");
    private static final Identity CLIENT = RolesAnywhereTestPki.endEntity(CA, "CN=alice,O=Floci");

    @TempDir
    Path tempDir;

    private RolesAnywhereService service;
    private RolesAnywhereSessionService sessions;
    private IamService iam;
    private TrustAnchor anchor;
    private Profile profile;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        service = new RolesAnywhereService(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), regionResolver);
        EmulatorConfig config = StorageFactories.config(tempDir, ACCOUNT);
        iam = new IamService(StorageFactories.open(config, "memory"), config, regionResolver, Clock.systemUTC());
        sessions = sessionsAt(Clock.systemUTC());
        iam.createRole(ROLE_NAME, "/app/", RolesAnywhereTestPki.trustPolicy(), null, 3600, Map.of());
        anchor = trustAnchor(CA.pem());
        profile = profile(3600, node -> node);
    }

    @ParameterizedTest
    @CsvSource({"RSA,RSA", "EC,EC", "RSA,EC", "EC,RSA", "EC,ML-DSA-65"})
    void sessionForACertificateOfEachKeyType(String authorityKey, String clientKey) {
        Identity ca = RolesAnywhereTestPki.issue(null, Template.authority("CN=CA").withKeyType(authorityKey));
        Identity client = RolesAnywhereTestPki.issue(ca, Template.endEntity("CN=bob").withKeyType(clientKey));
        anchor = trustAnchor(ca.pem());

        CreatedSession created = create(client);

        String serial = client.certificate().getSerialNumber().toString(16);
        assertEquals("arn:aws:sts::" + ACCOUNT + ":assumed-role/" + ROLE_NAME + "/" + serial,
                created.session().assumedRoleArn());
        assertTrue(created.session().assumedRoleId().endsWith(":" + serial));
        assertEquals(ROLE_ARN, created.session().roleArn());
        assertEquals(created.session().secretAccessKey(), iam.findSecretKey(created.session().accessKeyId(),
                created.session().sessionToken()).orElseThrow());
    }

    @Test
    void intermediateChainLeadsToTheTrustAnchorOnlyWhenSent() {
        Identity intermediate = RolesAnywhereTestPki.issue(CA, Template.authority("CN=Intermediate"));
        Identity client = RolesAnywhereTestPki.endEntity(intermediate, "CN=carol");

        create(client.withChain(intermediate.certificate()));
        assertDenied("Untrusted signing certificate", client);
    }

    @Test
    void certificateOfAnotherAuthorityIsUntrustedEvenUnderTheSameName() {
        Identity impostor = RolesAnywhereTestPki.authority("CN=Test CA,O=Floci");
        Identity client = RolesAnywhereTestPki.endEntity(impostor, "CN=alice,O=Floci");

        assertDenied("Untrusted signing certificate", client);
        assertDenied("Untrusted signing certificate", client.withChain(impostor.certificate()));
    }

    @Test
    void aCertificateThatIsNoAuthorityIssuesNothing() {
        Identity forged = RolesAnywhereTestPki.endEntity(CLIENT, "CN=admin");

        assertDenied("Untrusted signing certificate", forged.withChain(CLIENT.certificate()));
    }

    @Test
    void certificateOutsideItsValidityIsUntrusted() {
        Instant now = Instant.now();
        Template template = Template.endEntity("CN=late");

        assertDenied("Untrusted signing certificate", RolesAnywhereTestPki.issue(CA,
                template.valid(now.minus(Duration.ofDays(9)), now.minus(Duration.ofDays(1)))));
        assertDenied("Untrusted signing certificate", RolesAnywhereTestPki.issue(CA,
                template.valid(now.plus(Duration.ofDays(1)), now.plus(Duration.ofDays(9)))));
    }

    @Test
    void trustAnchorCertificateHasToBeAValidAuthority() {
        Instant now = Instant.now();
        List<Template> unsuitable = List.of(
                Template.authority("CN=CA").valid(now.minus(Duration.ofDays(9)), now.minus(Duration.ofDays(1))),
                Template.authority("CN=CA").withKeyUsage(KeyUsage.digitalSignature),
                Template.authority("CN=CA").withKeyUsage(0),
                Template.authority("CN=CA").withKeyType("RSA").withSignatureAlgorithm("SHA1withRSA"));
        for (Template template : unsuitable) {
            Identity ca = RolesAnywhereTestPki.issue(null, template);
            anchor = trustAnchor(ca.pem());
            assertDenied("Untrusted signing certificate", RolesAnywhereTestPki.endEntity(ca, "CN=dave"));
        }
    }

    @Test
    void endEntityCertificateHasToMeetTheConstraints() {
        Identity rsaCa = RolesAnywhereTestPki.issue(null, Template.authority("CN=CA").withKeyType("RSA"));
        anchor = trustAnchor(CA.pem() + rsaCa.pem());
        Template template = Template.endEntity("CN=erin");

        assertDenied("Untrusted certificate. Insufficient certificate",
                RolesAnywhereTestPki.issue(CA, template.withCa(true)));
        assertDenied("Untrusted certificate. Insufficient certificate",
                RolesAnywhereTestPki.issue(CA, template.withKeyUsage(KeyUsage.keyEncipherment)));
        assertDenied("Untrusted certificate. Insufficient certificate",
                RolesAnywhereTestPki.issue(CA, template.withKeyUsage(0)));
        assertDenied("Untrusted certificate. Insufficient certificate",
                RolesAnywhereTestPki.issue(rsaCa, template.withSignatureAlgorithm("SHA1withRSA")));
        assertDenied("Untrusted certificate. Insufficient certificate",
                RolesAnywhereTestPki.endEntity(CA, "CN=" + "e".repeat(257)));
        assertDenied("Untrusted certificate. Insufficient certificate",
                RolesAnywhereTestPki.issue(CA, Template.endEntity("").withAlternativeNames(
                        new GeneralNames(new GeneralName(GeneralName.dNSName, "example.com")))));
        create(RolesAnywhereTestPki.issue(rsaCa, template.withCa(null)));
    }

    @ParameterizedTest
    @CsvSource({"SHA224withRSA,false", "SHA3-224withRSA,false", "SHA384withRSA,true", "SHA3-256withRSA,true"})
    void signatureDigestHasToBeSha256OrStronger(String algorithm, boolean taken) {
        Identity rsaCa = RolesAnywhereTestPki.issue(null, Template.authority("CN=CA").withKeyType("RSA"));
        anchor = trustAnchor(rsaCa.pem());
        Identity client = RolesAnywhereTestPki.issue(rsaCa,
                Template.endEntity("CN=erin").withSignatureAlgorithm(algorithm));

        if (taken) {
            create(client);
        } else {
            assertDenied("Untrusted certificate. Insufficient certificate", client);
        }
    }

    @Test
    void tamperedRequestIsRefused() {
        Map<String, String> query = query();
        byte[] body = "{\"durationSeconds\":900}".getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = RolesAnywhereTestPki.sign(CLIENT, HOST, REGION, query, body, Instant.now());
        send(headers, query, body);

        assertRefused("AccessDeniedException", () -> send(headers, query,
                "{\"durationSeconds\":3600}".getBytes(StandardCharsets.UTF_8)));
        assertRefused("AccessDeniedException",
                () -> send(headers, with(query, "roleArn", ROLE_ARN + "-admin"), body));
        assertRefused("AccessDeniedException", () -> send(with(headers, "host", "example.com"), query, body));
        Identity sameName = RolesAnywhereTestPki.endEntity(CA, "CN=alice,O=Floci");
        assertRefused("AccessDeniedException", () -> send(with(headers, "x-amz-x509",
                Base64.getEncoder().encodeToString(RolesAnywhereTestPki.der(sameName.certificate()))), query, body));
        String authorization = headers.get("authorization");
        char last = authorization.charAt(authorization.length() - 1);
        assertRefused("AccessDeniedException", () -> send(with(headers, "authorization",
                authorization.substring(0, authorization.length() - 1) + (last == '0' ? '1' : '0')), query, body));
    }

    @Test
    void aStolenCertificateWithoutItsKeyIsRefused() {
        Identity thief = new Identity(CLIENT.certificate(),
                RolesAnywhereTestPki.endEntity(CA, "CN=mallory").key(), List.of());

        AwsException refused = assertThrows(AwsException.class, () -> create(thief));

        assertEquals(403, refused.getHttpStatus());
        assertTrue(refused.getMessage().startsWith("The request signature we calculated does not match"));
        assertTrue(service.listSubjects(REGION, null, null).items().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20260101/us-east-1/rolesanywhere/aws4_request, "
                    + "SignedHeaders=host, Signature=00",
            "AWS4-X509-ECDSA-SHA256 Credential=1/20260101/us-east-1/rolesanywhere/aws4_request",
            "AWS4-X509-ECDSA-SHA256 Credential=1/20260101/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=00"})
    void requestWithoutAnX509SignatureIsRefused(String authorization) {
        Map<String, String> headers = RolesAnywhereTestPki.sign(CLIENT, HOST, REGION, query(), new byte[0],
                Instant.now());

        assertRefused("AccessDeniedException",
                () -> send(with(headers, "authorization", authorization), query(), new byte[0]));
    }

    @ParameterizedTest
    @ValueSource(ints = {-16, 16})
    void signatureOutsideTheClockSkewIsRefused(int minutes) {
        sessions = sessionsAt(Clock.fixed(Instant.now().plus(Duration.ofMinutes(minutes)), ZoneOffset.UTC));

        assertRefused("AccessDeniedException", () -> create(CLIENT));
    }

    @Test
    void scopeOfAnotherRegionThanTheTrustAnchorsIsRefused() {
        Map<String, String> headers = RolesAnywhereTestPki.sign(CLIENT, HOST, "eu-west-1", query(), new byte[0],
                Instant.now());

        assertRefused("AccessDeniedException", () -> send(headers, query(), new byte[0]));
    }

    @Test
    void enabledCrlRevokesACertificateUntilItIsDisabledOrDeleted() {
        Identity other = RolesAnywhereTestPki.endEntity(CA, "CN=other");
        Crl crl = importCrl(RolesAnywhereTestPki.crl(CA, CA, CLIENT.certificate()));
        create(CLIENT);

        service.enableCrl(crl.getCrlId(), REGION);
        assertDenied("Certificate revoked", CLIENT);
        create(other);

        service.disableCrl(crl.getCrlId(), REGION);
        create(CLIENT);

        service.enableCrl(crl.getCrlId(), REGION);
        assertDenied("Certificate revoked", CLIENT);
        service.deleteCrl(crl.getCrlId(), REGION);
        create(CLIENT);
    }

    @Test
    void crlIsReadAsPemToo() {
        byte[] pem = RolesAnywhereTestPki.crlPem(RolesAnywhereTestPki.crl(CA, CA, CLIENT.certificate()))
                .getBytes(StandardCharsets.UTF_8);
        service.enableCrl(importCrl(pem).getCrlId(), REGION);

        assertDenied("Certificate revoked", CLIENT);
    }

    @Test
    void crlRevokesAnIntermediateAuthority() {
        Identity intermediate = RolesAnywhereTestPki.issue(CA, Template.authority("CN=Intermediate"));
        Identity client = RolesAnywhereTestPki.endEntity(intermediate, "CN=carol")
                .withChain(intermediate.certificate());
        create(client);

        service.enableCrl(importCrl(RolesAnywhereTestPki.crl(CA, CA, intermediate.certificate())).getCrlId(), REGION);

        assertDenied("Certificate revoked", client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not a CRL", "-----BEGIN X509 CRL-----\nAAAA\n-----END X509 CRL-----\n"})
    void anEnabledCrlThatCannotBeReadRefusesEverySession(String data) {
        Crl crl = importCrl(data.getBytes(StandardCharsets.UTF_8));
        create(CLIENT);

        service.enableCrl(crl.getCrlId(), REGION);
        assertDenied("An enabled CRL of the trust anchor cannot be read.", CLIENT);

        service.disableCrl(crl.getCrlId(), REGION);
        create(CLIENT);
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "trustAnchorArn; ''; :rolesanywhere(:.*){2}(:trust-anchor.*|:alias/trust-anchor/.*)",
            "trustAnchorArn; arn:aws:iam::000000000000:role/alice;"
                    + " :rolesanywhere(:.*){2}(:trust-anchor.*|:alias/trust-anchor/.*)",
            "profileArn; ''; :rolesanywhere(:.*){2}(:profile.*|:alias/profile/.*)",
            "profileArn; profile; :rolesanywhere(:.*){2}(:profile.*|:alias/profile/.*)",
            "roleArn; ''; :iam(:.*){2}(:role.*)",
            "roleArn; alice; :iam(:.*){2}(:role.*)"})
    void anArnOfAnotherShapeIsAValidationError(String member, String value, String resourcePattern) {
        AwsException refused = assertThrows(AwsException.class,
                () -> create(CLIENT, with(query(), member, value), "{}"));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("1 validation error detected: Value '" + value + "' at '" + member
                + "' failed to satisfy constraint: Member must satisfy regular expression pattern: arn:aws(-[^:]+)?"
                + resourcePattern,
                refused.getMessage());
    }

    @Test
    void crlCountsOnlyForTheAuthorityThatIssuedAndSignedIt() {
        Identity impostor = RolesAnywhereTestPki.authority("CN=Test CA,O=Floci");
        Identity otherCa = RolesAnywhereTestPki.authority("CN=Other CA");
        TrustAnchor otherAnchor = trustAnchor(CA.pem());
        service.enableCrl(importCrl(RolesAnywhereTestPki.crl(CA, impostor, CLIENT.certificate())).getCrlId(), REGION);
        service.enableCrl(importCrl(RolesAnywhereTestPki.crl(otherCa, otherCa, CLIENT.certificate())).getCrlId(),
                REGION);
        anchor = otherAnchor;
        service.enableCrl(importCrl(RolesAnywhereTestPki.crl(CA, CA)).getCrlId(), REGION);

        create(CLIENT);
    }

    @Test
    void crlOfAnotherTrustAnchorDoesNotApply() {
        TrustAnchor first = anchor;
        service.enableCrl(importCrl(RolesAnywhereTestPki.crl(CA, CA, CLIENT.certificate())).getCrlId(), REGION);
        anchor = trustAnchor(CA.pem());
        create(CLIENT);

        anchor = first;
        assertDenied("Certificate revoked", CLIENT);
    }

    @Test
    void disabledOrMissingTrustAnchorAndProfileAreRefused() {
        service.disableTrustAnchor(anchor.getTrustAnchorId(), REGION);
        assertRefused("AccessDeniedException", () -> create(CLIENT));
        service.enableTrustAnchor(anchor.getTrustAnchorId(), REGION);

        service.disableProfile(profile.getProfileId(), REGION);
        assertRefused("AccessDeniedException", () -> create(CLIENT));
        service.deleteProfile(profile.getProfileId(), REGION);
        assertRefused("ResourceNotFoundException", () -> create(CLIENT));
        service.deleteTrustAnchor(anchor.getTrustAnchorId(), REGION);
        assertRefused("ResourceNotFoundException", () -> create(CLIENT));
    }

    @Test
    void closedAccountIsRefused() {
        Clock clock = Clock.systemUTC();
        sessions = new RolesAnywhereSessionService(service, roleSessionsAt(clock), ACCOUNT::equals, clock);

        assertRefused("AccessDeniedException", () -> create(CLIENT));
    }

    @Test
    void aliasArnsNameTheTrustAnchorAndTheProfile() {
        Map<String, String> query = with(with(query(), "trustAnchorArn", anchor.getAliasArn()),
                "profileArn", profile.getAliasArn());
        iam.updateAssumeRolePolicy(ROLE_NAME,
                RolesAnywhereTestPki.trustPolicyOn("ArnEquals", "aws:SourceArn", anchor.getTrustAnchorArn()));

        create(CLIENT, query, "{}");
    }

    @Test
    void roleHasToBeListedInTheProfile() {
        iam.createRole("other", "/", RolesAnywhereTestPki.trustPolicy(), null, 3600, Map.of());
        Map<String, String> query = with(query(), "roleArn", "arn:aws:iam::" + ACCOUNT + ":role/other");

        AwsException refused = assertThrows(AwsException.class, () -> create(CLIENT, query, "{}"));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals("Requested Role isn't one of those listed in the Profile.", refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sts:AssumeRole", "sts:TagSession", "sts:SetSourceIdentity"})
    void trustPolicyHasToAllowEachAction(String missing) {
        iam.updateAssumeRolePolicy(ROLE_NAME, RolesAnywhereTestPki.trustPolicy()
                .replace("\"" + missing + "\"", "\"sts:GetCallerIdentity\""));

        assertDenied(UNABLE, CLIENT);
    }

    @Test
    void trustPolicyOfAnotherServiceIsRefused() {
        iam.updateAssumeRolePolicy(ROLE_NAME, RolesAnywhereTestPki.trustPolicy().replace("rolesanywhere", "ec2"));

        assertDenied(UNABLE, CLIENT);
    }

    @ParameterizedTest
    @CsvSource({
            "StringLike,sts:RoleSessionName,a1b2*,zz*",
            "StringEquals,aws:SourceAccount,000000000000,111111111111"})
    void trustPolicyConditionsReadTheRequest(String operator, String key, String allowed, String refused) {
        iam.updateAssumeRolePolicy(ROLE_NAME, RolesAnywhereTestPki.trustPolicyOn(operator, key, allowed));
        create(CLIENT);

        iam.updateAssumeRolePolicy(ROLE_NAME, RolesAnywhereTestPki.trustPolicyOn(operator, key, refused));
        assertDenied(UNABLE, CLIENT);
    }

    @ParameterizedTest
    @CsvSource({
            "aws:PrincipalTag/x509Subject/CN,alice,bob",
            "aws:PrincipalTag/x509Subject/O,Floci,Other",
            "aws:PrincipalTag/x509Issuer/CN,Test CA,Other CA",
            "sts:SourceIdentity,CN=alice,CN=bob"})
    void trustPolicyConditionsReadTheCertificatesNames(String key, String allowed, String refused) {
        iam.updateAssumeRolePolicy(ROLE_NAME, RolesAnywhereTestPki.trustPolicyOn("StringEquals", key, allowed));
        create(CLIENT);

        iam.updateAssumeRolePolicy(ROLE_NAME, RolesAnywhereTestPki.trustPolicyOn("StringEquals", key, refused));
        assertDenied(UNABLE, CLIENT);
    }

    @Test
    void aRequestTagOfTheCertificatesNamesFindsNoValue() {
        iam.updateAssumeRolePolicy(ROLE_NAME,
                RolesAnywhereTestPki.trustPolicyOn("StringEquals", "aws:RequestTag/x509Subject/CN", "alice"));

        assertDenied(UNABLE, CLIENT);
    }

    @Test
    void sessionCarriesTheSourceIdentityAndTheCertificatesNamesAsPrincipalTags() {
        ServiceRoleSessions.Session session = create(CLIENT).session();

        assertEquals("CN=alice", session.sourceIdentity());
        IamService.CallerArns caller = iam.resolveCallerArns(session.accessKeyId()).orElseThrow();
        assertEquals(Map.of("x509Subject/CN", "alice", "x509Subject/O", "Floci", "x509Issuer/CN", "Test CA",
                "x509Issuer/O", "Floci"), caller.principalTags());
        assertEquals("CN=alice", caller.carriedKeys().get("aws:SourceIdentity"));
    }

    @Test
    void aSubjectWithoutACommonNameIsIdentifiedByItsSerialNumberPaddedToAnEvenLength() {
        Identity unnamed = RolesAnywhereTestPki.endEntity(CA, "O=Floci");
        String hex = unnamed.certificate().getSerialNumber().toString(16);

        assertEquals("ID=" + (hex.length() % 2 == 0 ? hex : "0" + hex), create(unnamed).session().sourceIdentity());
    }

    @Test
    void aLongCommonNameIsTheSourceIdentityWithoutAPrefixAndOneTooLongIsRefused() {
        String longName = "a".repeat(256);
        assertEquals(longName,
                create(RolesAnywhereTestPki.endEntity(CA, "CN=" + longName)).session().sourceIdentity());
        assertEquals("a".repeat(62),
                create(RolesAnywhereTestPki.endEntity(CA, "CN=" + "a".repeat(62))).session().sourceIdentity());
        assertEquals("CN=" + "a".repeat(61),
                create(RolesAnywhereTestPki.endEntity(CA, "CN=" + "a".repeat(61))).session().sourceIdentity());

        assertDenied("Untrusted certificate. Insufficient certificate",
                RolesAnywhereTestPki.endEntity(CA, "CN=" + "a".repeat(200) + ", CN=" + "b".repeat(100)));
    }

    @Test
    void theProfilesMappingRulesSelectThePrincipalTags() {
        ObjectNode subjectOnly = MAPPER.createObjectNode().put("certificateField", "x509Subject");
        subjectOnly.putArray("mappingRules").addObject().put("specifier", "CN");
        service.putAttributeMapping(profile.getProfileId(), subjectOnly, REGION);
        service.deleteAttributeMapping(profile.getProfileId(), "x509Issuer", List.of(), REGION);

        ServiceRoleSessions.Session session = create(CLIENT).session();

        assertEquals(Map.of("x509Subject/CN", "alice"),
                iam.resolveCallerArns(session.accessKeyId()).orElseThrow().principalTags());
    }

    @Test
    void theFirstSanValueOfEachTypeIsATagOfItsTypeCodeAndADirectoryNameOneOfEachRdn() {
        Identity named = RolesAnywhereTestPki.issue(CA, Template.endEntity("CN=alice").withAlternativeNames(
                new GeneralNames(new GeneralName[]{
                        new GeneralName(GeneralName.dNSName, "example.com"),
                        new GeneralName(GeneralName.dNSName, "second.example.com"),
                        new GeneralName(GeneralName.uniformResourceIdentifier, "spiffe://example.com/workload/alice"),
                        new GeneralName(GeneralName.directoryName, "CN=Alice,OU=Security,OU=Engineering")})));

        Map<String, String> tags = iam.resolveCallerArns(create(named).session().accessKeyId()).orElseThrow()
                .principalTags();

        assertEquals("example.com", tags.get("x509SAN/DNS"));
        assertEquals("spiffe://example.com/workload/alice", tags.get("x509SAN/URI"));
        assertEquals("Alice", tags.get("x509SAN/Name/CN"));
        assertEquals("Security/Engineering", tags.get("x509SAN/Name/OU"));
    }

    @Test
    void severalValuesOfOneRdnAreJoinedInTheCertificatesOrder() {
        Identity units = RolesAnywhereTestPki.endEntity(CA, "OU=Research,OU=Engineering,OU=Security,CN=alice");

        assertEquals("Security/Engineering/Research",
                iam.resolveCallerArns(create(units).session().accessKeyId()).orElseThrow().principalTags()
                        .get("x509Subject/OU"));
    }

    @Test
    void aValueOutsideTheSessionTagPatternIsLeftOutOfTheTags() {
        Identity odd = RolesAnywhereTestPki.endEntity(CA, "CN=alice#1,O=Floci");

        ServiceRoleSessions.Session session = create(odd).session();

        Map<String, String> tags = iam.resolveCallerArns(session.accessKeyId()).orElseThrow().principalTags();
        assertFalse(tags.containsKey("x509Subject/CN"));
        assertEquals("Floci", tags.get("x509Subject/O"));
        assertEquals("CN=alice#1", session.sourceIdentity());
    }

    @ParameterizedTest
    @CsvSource({"3600,900,900", "900,3600,900", "3600,,3600"})
    void durationIsTheShorterOfTheProfilesAndTheRequests(int profileSeconds, Integer requested, int expected) {
        profile = profile(profileSeconds, node -> node);
        String body = requested == null ? "{}" : "{\"durationSeconds\":" + requested + "}";

        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        sessions = sessionsAt(Clock.fixed(now, ZoneOffset.UTC));

        assertEquals(now.plusSeconds(expected), create(CLIENT, query(), body).session().expiration());
    }

    @Test
    void durationOutsideTheLimitsIsRefused() {
        assertRefused("ValidationException", () -> create(CLIENT, query(), "{\"durationSeconds\":899}"));
        assertRefused("ValidationException", () -> create(CLIENT, query(), "{\"durationSeconds\":43201}"));
        assertRefused("ValidationException", () -> create(CLIENT, query(), "{\"durationSeconds\":\"long\"}"));

        profile = profile(7200, node -> node);
        assertDenied(UNABLE, CLIENT);
    }

    @Test
    void roleSessionNameNeedsAProfileThatAcceptsIt() {
        String body = "{\"roleSessionName\":\"batch-7\"}";
        assertRefused("AccessDeniedException", () -> create(CLIENT, query(), body));

        profile = profile(3600, node -> node.put("acceptRoleSessionName", true));
        assertTrue(create(CLIENT, query(), body).session().assumedRoleArn().endsWith("/" + ROLE_NAME + "/batch-7"));
        assertRefused("ValidationException", () -> create(CLIENT, query(), "{\"roleSessionName\":\"a b\"}"));
    }

    @Test
    void arnsAreReadFromTheBodyAndAMissingOneIsNamed() {
        ObjectNode body = MAPPER.createObjectNode();
        query().forEach(body::put);
        create(CLIENT, Map.of(), body.toString());

        body.remove("profileArn");
        AwsException refused = assertThrows(AwsException.class, () -> create(CLIENT, Map.of(), body.toString()));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("1 validation error detected: Value at 'profileArn' failed to satisfy constraint: "
                + "Member must not be null", refused.getMessage());
    }

    @Test
    void missingManagedSessionPolicyIsRefused() {
        profile = profile(3600, node -> {
            node.putArray("managedPolicyArns").add("arn:aws:iam::" + ACCOUNT + ":policy/absent");
            return node;
        });

        assertDenied(UNABLE, CLIENT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"roleSessionName\":true}", "{\"instanceProperties\":\"host\"}",
            "{\"instanceProperties\":{\"host\":\"a\",\"cores\":4}}", "{\"instanceProperties\":{\"host\":{}}}"})
    void aMemberOfTheWrongTypeIsAValidationError(String body) {
        assertRefused("ValidationException", () -> create(CLIENT, query(), body));
        assertTrue(service.listSubjects(REGION, null, null).items().isEmpty());
    }

    @Test
    void purgedAccountsSubjectsAreForgotten() {
        create(CLIENT);

        service.purgeAccount("111111111111");
        assertEquals(1, service.subjectIds.size());

        service.purgeAccount(ACCOUNT);
        assertTrue(service.subjectIds.isEmpty());
        assertEquals(1, service.listSubjects(REGION, null, null).items().size());
    }

    @Test
    void oneSubjectHoldsTheCertificatesOfItsName() {
        Identity renewed = RolesAnywhereTestPki.endEntity(CA, "CN=alice,O=Floci");
        String subjectArn = create(CLIENT, query(), "{\"instanceProperties\":{\"host\":\"a\"}}").subjectArn();
        assertEquals(subjectArn, create(renewed).subjectArn());
        assertEquals(subjectArn, create(CLIENT).subjectArn());

        List<Subject> subjects = service.listSubjects(REGION, null, null).items();
        assertEquals(1, subjects.size());
        Subject subject = subjects.getFirst();
        assertEquals("CN=alice,O=Floci", subject.getX509Subject());
        assertEquals("arn:aws:rolesanywhere:us-east-1:" + ACCOUNT + ":subject/" + subject.getSubjectId(),
                subject.getSubjectArn());
        assertEquals(List.of(CLIENT.certificate().getSerialNumber().toString(),
                        renewed.certificate().getSerialNumber().toString()),
                subject.getCredentials().stream().map(CredentialSummary::getSerialNumber).toList());
        assertEquals(CLIENT.pem(), subject.getCredentials().getFirst().getX509CertificateData());
        assertFalse(subject.getCredentials().getFirst().isFailed());
        assertEquals(Map.of("host", "a"), subject.getInstanceProperties().getFirst().getProperties());

        service.disableProfile(profile.getProfileId(), REGION);
        assertRefused("AccessDeniedException", () -> create(CLIENT));
        assertTrue(service.getSubject(subject.getSubjectId(), REGION).getCredentials().getFirst().isFailed());
    }

    private RolesAnywhereSessionService sessionsAt(Clock clock) {
        return new RolesAnywhereSessionService(service, roleSessionsAt(clock), account -> false, clock);
    }

    private ServiceRoleSessions roleSessionsAt(Clock clock) {
        return new ServiceRoleSessions(iam, new AssumeRolePolicyEvaluator(MAPPER, new IamPolicyEvaluator(MAPPER)),
                clock);
    }

    private TrustAnchor trustAnchor(String bundle) {
        ObjectNode request = MAPPER.createObjectNode().put("name", "anchor").put("enabled", true)
                .put("aliasName", "anchor-alias");
        request.putObject("source").put("sourceType", "CERTIFICATE_BUNDLE")
                .putObject("sourceData").put("x509CertificateData", bundle);
        return service.createTrustAnchor(request, REGION);
    }

    private Profile profile(int durationSeconds, UnaryOperator<ObjectNode> change) {
        ObjectNode request = MAPPER.createObjectNode().put("name", "profile").put("enabled", true)
                .put("durationSeconds", durationSeconds).put("aliasName", "profile-alias");
        request.putArray("roleArns").add(ROLE_ARN);
        return service.createProfile(change.apply(request), REGION);
    }

    private Crl importCrl(byte[] data) {
        return service.importCrl(MAPPER.createObjectNode().put("name", "crl")
                .put("crlData", Base64.getEncoder().encodeToString(data))
                .put("trustAnchorArn", anchor.getTrustAnchorArn()), REGION);
    }

    private Map<String, String> query() {
        return Map.of("trustAnchorArn", anchor.getTrustAnchorArn(), "profileArn", profile.getProfileArn(),
                "roleArn", ROLE_ARN);
    }

    private CreatedSession create(Identity identity) {
        return create(identity, query(), "{}");
    }

    private CreatedSession create(Identity identity, Map<String, String> query, String body) {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        return send(RolesAnywhereTestPki.sign(identity, HOST, REGION, query, payload, Instant.now()), query, payload);
    }

    private CreatedSession send(Map<String, String> headers, Map<String, String> query, byte[] body) {
        return sessions.createSession(new SignedRequest("POST", "/sessions", RolesAnywhereTestPki.queryString(query),
                headers::get, body), body.length == 0 ? MAPPER.createObjectNode() : MAPPER.readTree(body));
    }

    private void assertDenied(String message, Identity identity) {
        AwsException refused = assertThrows(AwsException.class, () -> create(identity));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    private static void assertRefused(String code, Runnable request) {
        assertEquals(code, assertThrows(AwsException.class, request::run).getErrorCode());
    }

    private static Map<String, String> with(Map<String, String> values, String name, String value) {
        Map<String, String> changed = new HashMap<>(values);
        changed.put(name, value);
        return changed;
    }
}
