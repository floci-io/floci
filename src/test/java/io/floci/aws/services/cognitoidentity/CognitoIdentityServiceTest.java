package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CognitoIdentityServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private final InMemoryStorage<String, IdentityPool> raw = new InMemoryStorage<>();
    private final CognitoIdentityService service = new CognitoIdentityService(
            new InMemoryStorageFactory(ACCOUNT).withStore("cognitoidentity-pools.json",
                    new AccountAwareStorageBackend<>(raw, null, ACCOUNT)),
            new RegionResolver(REGION, ACCOUNT),
            JacksonConfig.jsonMapper());

    /**
     * IAM's tag lookup reads the tags of the identity pool whose ARN it is given, as tag calls leave them, a tag call
     * giving the pool a new map rather than changing the one a reader holds, and those of a pool stored before storage
     * was account-aware, in place, without migrating it; nothing for an ARN of another account or Region, or of no
     * pool.
     */
    @Test
    void storedTagsAreTheTagsOfTheIdentityPoolTheArnNamesAndTaggingPutsANewMap() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("tagged");
        spec.setIdentityPoolTags(new LinkedHashMap<>(Map.of("env", "dev")));
        String arn = service.createIdentityPool(spec, REGION).getArn();
        Map<String, String> held = service.listTagsForResource(arn, REGION);
        service.tagResource(arn, Map.of("team", "data"), REGION);
        service.untagResource(arn, List.of("env"), REGION);

        String legacyId = REGION + ":0b6b2c1e-1f6e-4d7a-9a51-3c1f7f0e2d4a";
        String legacyArn = "arn:aws:cognito-identity:" + REGION + ":" + ACCOUNT + ":identitypool/" + legacyId;
        IdentityPool legacy = new IdentityPool();
        legacy.setIdentityPoolId(legacyId);
        legacy.setIdentityPoolName("legacy");
        legacy.setArn(legacyArn);
        legacy.setIdentityPoolTags(Map.of("tier", "web"));
        raw.put(REGION + "::" + legacyId, legacy);

        assertEquals(Map.of("env", "dev"), held);
        assertEquals(Map.of("team", "data"), service.storedTags(arn));
        assertEquals(Map.of("tier", "web"), service.storedTags(legacyArn));
        assertTrue(raw.get(REGION + "::" + legacyId).isPresent());
        assertEquals(Map.of(), service.storedTags(arn.replace(":" + ACCOUNT + ":", ":111122223333:")));
        assertEquals(Map.of(), service.storedTags(arn.replace(":" + REGION + ":" + ACCOUNT, ":eu-west-1:" + ACCOUNT)));
        assertEquals(Map.of(), service.storedTags(arn + "0"));
        assertEquals(Map.of(), service.storedTags("arn:aws:cognito-idp:" + REGION + ":" + ACCOUNT + ":userpool/x"));
    }

    @Test
    void getOpenIdTokenForDeveloperIdentity_mintsSignedJwtAndReusesIdentityId() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("fed-pool");
        spec.setDeveloperProviderName("login.example.com");
        IdentityPool pool = service.createIdentityPool(spec, REGION);

        CognitoIdentityService.DeveloperOpenIdToken first = service.getOpenIdTokenForDeveloperIdentity(
                pool.getIdentityPoolId(), null, Map.of("login.example.com", "workload-1"),
                Map.of("env", "test"), null, REGION);
        CognitoIdentityService.DeveloperOpenIdToken second = service.getOpenIdTokenForDeveloperIdentity(
                pool.getIdentityPoolId(), null, Map.of("login.example.com", "workload-1"),
                Map.of(), 3600L, REGION);

        assertEquals(first.identityId(), second.identityId());
        assertTrue(first.identityId().startsWith(REGION + ":"));

        String[] parts = second.token().split("\\.");
        assertEquals(3, parts.length);

        JsonNode header = mapper.readTree(Base64Url.decode(parts[0]));
        assertEquals("RS512", header.get("alg").asString());
        assertEquals("JWT", header.get("typ").asString());
        assertEquals(pool.getIdentityPoolId() + ":1", header.get("kid").asString());

        JsonNode payload = mapper.readTree(Base64Url.decode(parts[1]));
        assertEquals("https://cognito-identity.amazonaws.com", payload.get("iss").asString());
        assertEquals(pool.getIdentityPoolId(), payload.get("aud").asString());
        assertEquals(first.identityId(), payload.get("sub").asString());
        assertEquals(3600L, payload.get("exp").longValue() - payload.get("iat").longValue());
        assertEquals(List.of("authenticated", "login.example.com",
                "login.example.com:" + pool.getIdentityPoolId() + ":workload-1"),
                List.of(payload.get("amr").get(0).asString(),
                        payload.get("amr").get(1).asString(),
                        payload.get("amr").get(2).asString()));
        JsonNode firstPayload = mapper.readTree(Base64Url.decode(first.token().split("\\.")[1]));
        assertEquals("test",
                firstPayload.path("https://aws.amazon.com/tags").path("principal_tags").path("env").get(0).asString());

        IdentityPool stored = service.describeIdentityPool(pool.getIdentityPoolId(), REGION);
        byte[] pubBytes = Base64.getDecoder().decode(stored.getSigningPublicKey());
        PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(pubBytes));
        Signature verifier = Signature.getInstance("SHA512withRSA");
        verifier.initVerify(publicKey);
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(parts[2])));
    }

    @Test
    void getOpenIdTokenForDeveloperIdentity_usesRegionSpecificIssuerRules() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        IdentityPool cnSpec = new IdentityPool();
        cnSpec.setIdentityPoolName("cn-pool");
        cnSpec.setDeveloperProviderName("login.example.com");
        IdentityPool cnPool = service.createIdentityPool(cnSpec, "cn-north-1");

        CognitoIdentityService.DeveloperOpenIdToken cnResult = service.getOpenIdTokenForDeveloperIdentity(
                cnPool.getIdentityPoolId(), null, Map.of("login.example.com", "workload-1"),
                Map.of(), 900L, "cn-north-1");
        JsonNode cnPayload = mapper.readTree(Base64Url.decode(cnResult.token().split("\\.")[1]));
        assertEquals("https://cognito-identity.cn-north-1.amazonaws.com.cn", cnPayload.get("iss").asString());

        IdentityPool euSouthSpec = new IdentityPool();
        euSouthSpec.setIdentityPoolName("eu-south-pool");
        euSouthSpec.setDeveloperProviderName("login.example.com");
        IdentityPool euSouthPool = service.createIdentityPool(euSouthSpec, "eu-south-1");

        CognitoIdentityService.DeveloperOpenIdToken euSouthResult = service.getOpenIdTokenForDeveloperIdentity(
                euSouthPool.getIdentityPoolId(), null, Map.of("login.example.com", "workload-1"),
                Map.of(), 900L, "eu-south-1");
        JsonNode euSouthPayload = mapper.readTree(Base64Url.decode(euSouthResult.token().split("\\.")[1]));
        assertEquals("https://cognito-identity.eu-south-1.amazonaws.com", euSouthPayload.get("iss").asString());
    }

    @Test
    void getOpenIdTokenForDeveloperIdentity_validatesInputs() {
        IdentityPool withoutDev = new IdentityPool();
        withoutDev.setIdentityPoolName("no-dev-provider");
        IdentityPool poolWithoutDev = service.createIdentityPool(withoutDev, REGION);

        IdentityPool withDev = new IdentityPool();
        withDev.setIdentityPoolName("with-dev-provider");
        withDev.setDeveloperProviderName("login.example.com");
        IdentityPool poolWithDev = service.createIdentityPool(withDev, REGION);

        AwsException missingPool = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        "us-east-1:00000000-0000-0000-0000-000000000000", null,
                        Map.of("login.example.com", "workload-1"), Map.of(), null, REGION));
        assertEquals("ResourceNotFoundException", missingPool.getErrorCode());

        AwsException emptyLogins = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null, Map.of(), Map.of(), null, REGION));
        assertEquals("InvalidParameterException", emptyLogins.getErrorCode());

        AwsException noDevProvider = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithoutDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "workload-1"), Map.of(), null, REGION));
        assertEquals("InvalidParameterException", noDevProvider.getErrorCode());

        AwsException wrongProvider = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("other.example.com", "workload-1"), Map.of(), null, REGION));
        assertEquals("InvalidParameterException", wrongProvider.getErrorCode());

        AwsException badDurationLow = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "workload-1"), Map.of(), 0L, REGION));
        assertEquals("InvalidParameterException", badDurationLow.getErrorCode());

        AwsException badDurationHigh = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "workload-1"), Map.of(), 86401L, REGION));
        assertEquals("InvalidParameterException", badDurationHigh.getErrorCode());

        Map<String, String> tooManyLogins = new LinkedHashMap<>();
        tooManyLogins.put("login.example.com", "workload-1");
        for (int i = 0; i < 10; i++) {
            tooManyLogins.put("provider-" + i, "token-" + i);
        }
        AwsException loginsOverflow = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null, tooManyLogins, Map.of(), null, REGION));
        assertEquals("InvalidParameterException", loginsOverflow.getErrorCode());

        Map<String, String> tooManyTags = new LinkedHashMap<>();
        for (int i = 0; i < 51; i++) {
            tooManyTags.put("k" + i, "v" + i);
        }
        AwsException tagsOverflow = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "workload-1"), tooManyTags, null, REGION));
        assertEquals("InvalidParameterException", tagsOverflow.getErrorCode());

        CognitoIdentityService.DeveloperOpenIdToken registered = service.getOpenIdTokenForDeveloperIdentity(
                poolWithDev.getIdentityPoolId(), null,
                Map.of("login.example.com", "registered-user"), Map.of(), null, REGION);
        CognitoIdentityService.DeveloperOpenIdToken otherIdentity = service.getOpenIdTokenForDeveloperIdentity(
                poolWithDev.getIdentityPoolId(), null,
                Map.of("login.example.com", "other-user"), Map.of(), null, REGION);

        AwsException unknownIdentityId = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), "us-east-1:aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
                        Map.of("login.example.com", "new-user"), Map.of(), null, REGION));
        assertEquals("ResourceNotFoundException", unknownIdentityId.getErrorCode());

        AwsException emptyIdentityId = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), "   ",
                        Map.of("login.example.com", "new-user"), Map.of(), null, REGION));
        assertEquals("InvalidParameterException", emptyIdentityId.getErrorCode());

        AwsException conflictingId = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), otherIdentity.identityId(),
                        Map.of("login.example.com", "registered-user"), Map.of(), null, REGION));
        assertEquals("DeveloperUserAlreadyRegisteredException", conflictingId.getErrorCode());

        CognitoIdentityService.DeveloperOpenIdToken linkedNewUser = service.getOpenIdTokenForDeveloperIdentity(
                poolWithDev.getIdentityPoolId(), registered.identityId(),
                Map.of("login.example.com", "second-alias"), Map.of(), null, REGION);
        assertEquals(registered.identityId(), linkedNewUser.identityId());

        CognitoIdentityService.DeveloperOpenIdToken sameExplicit = service.getOpenIdTokenForDeveloperIdentity(
                poolWithDev.getIdentityPoolId(), registered.identityId(),
                Map.of("login.example.com", "registered-user"), Map.of(), null, REGION);
        assertEquals(registered.identityId(), sameExplicit.identityId());

        AwsException unconfiguredAdditionalProvider = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "registered-user", "graph.facebook.com", "fb-token"),
                        Map.of(), null, REGION));
        assertEquals("InvalidParameterException", unconfiguredAdditionalProvider.getErrorCode());

        AwsException longTagKey = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "registered-user"),
                        Map.of("k".repeat(129), "v"), null, REGION));
        assertEquals("InvalidParameterException", longTagKey.getErrorCode());

        AwsException longTagValue = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "registered-user"),
                        Map.of("k", "v".repeat(257)), null, REGION));
        assertEquals("InvalidParameterException", longTagValue.getErrorCode());

        IdentityPool withOidc = new IdentityPool();
        withOidc.setIdentityPoolName("with-oidc-provider");
        withOidc.setDeveloperProviderName("login.example.com");
        withOidc.setOpenIdConnectProviderArns(
                List.of("not-an-arn", "arn:aws:iam::" + ACCOUNT + ":oidc-provider/oidc.example.com"));
        IdentityPool poolWithOidc = service.createIdentityPool(withOidc, REGION);

        CognitoIdentityService.DeveloperOpenIdToken linkedOidc = service.getOpenIdTokenForDeveloperIdentity(
                poolWithOidc.getIdentityPoolId(), null,
                Map.of("login.example.com", "user-a", "oidc.example.com", "oidc-token-1"),
                Map.of(), null, REGION);
        assertTrue(linkedOidc.identityId().startsWith(REGION + ":"));

        AwsException oidcConflict = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithOidc.getIdentityPoolId(), null,
                        Map.of("login.example.com", "user-b", "oidc.example.com", "oidc-token-1"),
                        Map.of(), null, REGION));
        assertEquals("ResourceConflictException", oidcConflict.getErrorCode());
        assertEquals(400, oidcConflict.getHttpStatus());

        // Refreshed JWTs for the same OIDC subject reuse the subject-keyed link instead of
        // storing per-token entries, and conflict when another developer user presents a fresh JWT.
        String jwtHeader = Base64Url.encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
        String jwt1 = jwtHeader + "." + Base64Url.encode("{\"sub\":\"oidc-sub-42\",\"iat\":1000,\"jti\":\"t1\"}") + ".sig1";
        String jwt2 = jwtHeader + "." + Base64Url.encode("{\"sub\":\"oidc-sub-42\",\"iat\":2000,\"jti\":\"t2\"}") + ".sig2";
        String jwt3 = jwtHeader + "." + Base64Url.encode("{\"sub\":\"oidc-sub-42\",\"iat\":3000,\"jti\":\"t3\"}") + ".sig3";

        CognitoIdentityService.DeveloperOpenIdToken jwtFirst = service.getOpenIdTokenForDeveloperIdentity(
                poolWithOidc.getIdentityPoolId(), null,
                Map.of("login.example.com", "jwt-user-a", "oidc.example.com", jwt1),
                Map.of(), null, REGION);
        int entriesAfterFirstJwt = service.describeIdentityPool(poolWithOidc.getIdentityPoolId(), REGION)
                .getDeveloperIdentities().size();

        CognitoIdentityService.DeveloperOpenIdToken jwtRefreshed = service.getOpenIdTokenForDeveloperIdentity(
                poolWithOidc.getIdentityPoolId(), null,
                Map.of("login.example.com", "jwt-user-a", "oidc.example.com", jwt2),
                Map.of(), null, REGION);
        assertEquals(jwtFirst.identityId(), jwtRefreshed.identityId());
        IdentityPool reloadedPool = service.describeIdentityPool(poolWithOidc.getIdentityPoolId(), REGION);
        assertEquals(entriesAfterFirstJwt, reloadedPool.getDeveloperIdentities().size());
        assertEquals(jwtFirst.identityId(), reloadedPool.getDeveloperIdentities().get("oidc.example.com:oidc-sub-42"));

        AwsException refreshedJwtConflict = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithOidc.getIdentityPoolId(), null,
                        Map.of("login.example.com", "jwt-user-b", "oidc.example.com", jwt3),
                        Map.of(), null, REGION));
        assertEquals("ResourceConflictException", refreshedJwtConflict.getErrorCode());
        assertEquals(400, refreshedJwtConflict.getHttpStatus());

        // A 3-part JWT payload without a `sub` claim falls back to the raw token instead of throwing NPE.
        String jwtWithoutSub = jwtHeader + "." + Base64Url.encode("{}") + ".sig4";
        CognitoIdentityService.DeveloperOpenIdToken noSubResult = service.getOpenIdTokenForDeveloperIdentity(
                poolWithOidc.getIdentityPoolId(), null,
                Map.of("login.example.com", "jwt-user-c", "oidc.example.com", jwtWithoutSub),
                Map.of(), null, REGION);
        assertEquals(noSubResult.identityId(),
                service.describeIdentityPool(poolWithOidc.getIdentityPoolId(), REGION)
                        .getDeveloperIdentities().get("oidc.example.com:" + jwtWithoutSub));
    }
}
