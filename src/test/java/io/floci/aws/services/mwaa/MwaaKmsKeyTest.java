package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsJsonHandler;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The key checks and the grants, against the real KMS service. */
class MwaaKmsKeyTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String PRINCIPAL = "airflow.us-east-1.amazonaws.com";

    private final RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
    private final KmsService kms = new KmsService(new InMemoryStorageFactory(ACCOUNT), regionResolver);
    private final IamEnforcementFilter iam = Mockito.mock(IamEnforcementFilter.class);
    private final MwaaKmsKey kmsKeys = keysOn(kms);

    private MwaaKmsKey keysOn(KmsService service) {
        return new MwaaKmsKey(new CallerKeyRequests(iam, service, new KmsJsonHandler(service,
                JacksonConfig.jsonMapper(), regionResolver, null, null)), service, regionResolver);
    }

    private static Environment environment(String name, String kmsKey) {
        Environment environment = new Environment();
        environment.setName(name);
        environment.setAccountId(ACCOUNT);
        environment.setArn("arn:aws:airflow:" + REGION + ":" + ACCOUNT + ":environment/" + name);
        environment.setKmsKey(kmsKey);
        return environment;
    }

    private String refusal(String kmsKey) {
        AwsException refused = assertThrows(AwsException.class, () -> kmsKeys.check(kmsKey, REGION));
        assertEquals("ValidationException", refused.getErrorCode());
        return refused.getMessage();
    }

    @Test
    void anEnabledCustomerKeyIsTakenByItsIdOrArn() {
        KmsKey key = kms.createKey("mwaa", REGION);

        assertDoesNotThrow(() -> kmsKeys.check(null, REGION));
        assertDoesNotThrow(() -> kmsKeys.check(key.getKeyId(), REGION));
        assertDoesNotThrow(() -> kmsKeys.check("key/" + key.getKeyId(), REGION));
        assertDoesNotThrow(() -> kmsKeys.check(key.getArn(), REGION));
    }

    @Test
    void aKeyThatCannotEncryptTheEnvironmentIsRefused() {
        KmsKey key = kms.createKey("mwaa", REGION);
        kms.createAlias("alias/mwaa", key.getKeyId(), REGION);
        KmsKey rsa = kms.createKey("rsa", "ENCRYPT_DECRYPT", "RSA_2048", null, Map.of(), REGION);

        assertTrue(refusal("alias/mwaa").contains("is an alias"));
        assertTrue(refusal("arn:aws:kms:us-east-1:000000000000:alias/mwaa").contains("is an alias"));
        assertTrue(refusal("11111111-2222-3333-4444-555555555555").contains("cannot be used"));
        assertTrue(refusal(key.getArn().replace(REGION, "eu-west-1")).contains("cannot be used"));
        assertTrue(refusal(key.getArn().replace("arn:aws:", "arn:aws-cn:")).contains("cannot be used"));
        assertTrue(refusal(rsa.getKeyId()).contains("symmetric"));
        assertTrue(refusal(kms.describeKey("alias/aws/s3", REGION).getKeyId()).contains("customer managed"));

        kms.disableKey(key.getKeyId(), REGION);
        assertTrue(refusal(key.getKeyId()).contains("Disabled"));
        kms.enableKey(key.getKeyId(), REGION);
        kms.scheduleKeyDeletion(key.getKeyId(), 7, REGION);
        assertTrue(refusal(key.getKeyId()).contains("PendingDeletion"));
    }

    @Test
    void theKeyGetsTheFourGrantsOfTheUserGuide() {
        KmsKey key = kms.createKey("mwaa", REGION);

        kmsKeys.attachGrants(environment("etl", "key/" + key.getKeyId()));

        Map<String, KmsGrant> grants = kms.findKeyGrants(key.getArn()).stream()
                .collect(Collectors.toMap(KmsGrant::getName, grant -> grant));
        assertEquals(List.of("mwaa-fargate-access-for-etl", "mwaa-grant-for-cfn-mgmt-etl",
                "mwaa-grant-for-env-mgmt-role-etl", "mwaa-grant-for-lambda-exec-etl"),
                grants.keySet().stream().sorted().toList());
        grants.values().forEach(grant -> {
            assertEquals(PRINCIPAL, grant.getGranteePrincipal());
            assertEquals(PRINCIPAL, grant.getRetiringPrincipal());
            assertTrue(grant.getOperations().containsAll(List.of("Encrypt", "Decrypt", "ReEncryptFrom", "ReEncryptTo",
                    "GenerateDataKey", "GenerateDataKeyWithoutPlaintext", "DescribeKey")));
        });
        assertTrue(grants.get("mwaa-grant-for-env-mgmt-role-etl").getOperations().contains("CreateGrant"));
        assertFalse(grants.get("mwaa-grant-for-lambda-exec-etl").getOperations().contains("CreateGrant"));
        assertFalse(grants.get("mwaa-grant-for-cfn-mgmt-etl").getOperations().contains("RetireGrant"));
        assertTrue(grants.get("mwaa-fargate-access-for-etl").getOperations().contains("RetireGrant"));
    }

    /** Each of the requests the table gives is decided as the caller, a grant with the name it will have. */
    @Test
    void theCallerNeedsEachRequestMadeForTheKey() {
        String key = "arn:aws:kms:us-east-1:111122223333:key/11111111-2222-3333-4444-555555555555";
        when(iam.enforces()).thenReturn(true);
        when(iam.forwardedRefusal(any(), any(), any(), any(), any(), any())).thenReturn(Optional.empty());

        kmsKeys.authorize("etl", key, REGION, "signed");

        ArgumentCaptor<IamAuthorizedActions.Forwarded> uses = ArgumentCaptor.captor();
        ArgumentCaptor<JsonNode> sent = ArgumentCaptor.captor();
        verify(iam, times(5)).forwardedRefusal(eq("signed"), uses.capture(), eq(key), eq("111122223333"), eq(REGION),
                sent.capture());
        assertEquals("kms:DescribeKey", uses.getAllValues().getFirst().action());
        assertEquals("mwaa-grant-for-env-mgmt-role-etl", sent.getAllValues().get(1).path("Name").asString());
        assertEquals(PRINCIPAL, sent.getAllValues().get(1).path("GranteePrincipal").asString());

        when(iam.forwardedRefusal(any(), any(), any(), any(), any(), any())).thenReturn(Optional.of("not authorized"));
        AwsException refused = assertThrows(AwsException.class,
                () -> kmsKeys.authorize("etl", key, REGION, "signed"));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> kmsKeys.authorize("etl", "alias/mwaa", REGION, "signed")).getErrorCode());
    }

    @Test
    void nothingIsDecidedWithoutAKeyOrWithEnforcementOff() {
        kmsKeys.authorize("etl", null, REGION, "signed");
        kmsKeys.authorize("etl", "11111111-2222-3333-4444-555555555555", REGION, "signed");

        verify(iam, never()).forwardedRefusal(any(), any(), any(), any(), any(), any());
    }

    /** Another grant on the key stays, even one of the same name and principal. */
    @Test
    void onlyTheEnvironmentsOwnGrantsAreRetired() {
        KmsKey key = kms.createKey("mwaa", REGION);
        KmsGrant sameName = kms.createGrant(key.getKeyId(), PRINCIPAL, List.of("Decrypt"), PRINCIPAL,
                "mwaa-fargate-access-for-etl", null, REGION);
        Environment environment = environment("etl", key.getKeyId());
        List<String> grantIds = kmsKeys.attachGrants(environment);
        assertEquals(5, kms.findKeyGrants(key.getArn()).size());

        kmsKeys.retireGrants(environment, grantIds);

        assertEquals(List.of(sameName.getGrantId()),
                kms.findKeyGrants(key.getArn()).stream().map(KmsGrant::getGrantId).toList());
    }

    /** A service principal has the same suffix in every partition, unlike the endpoint a request is sent from. */
    @Test
    void aGrantInAChinaRegionNamesTheServicePrincipal() {
        when(iam.enforces()).thenReturn(true);
        when(iam.forwardedRefusal(any(), any(), any(), any(), any(), any())).thenReturn(Optional.empty());

        kmsKeys.authorize("etl", "11111111-2222-3333-4444-555555555555", "cn-north-1", "signed");

        ArgumentCaptor<JsonNode> sent = ArgumentCaptor.captor();
        verify(iam, times(5)).forwardedRefusal(any(), any(), any(), any(), eq("cn-north-1"), sent.capture());
        assertEquals("airflow.cn-north-1.amazonaws.com",
                sent.getAllValues().get(1).path("GranteePrincipal").asString());
    }

    @Test
    void aGrantThatCannotBeTakenOffDoesNotHideWhyTheEnvironmentFailed() {
        KmsKey key = kms.createKey("mwaa", REGION);
        KmsService failing = Mockito.spy(kms);
        doThrow(new AwsException("LimitExceededException", "Too many grants", 400)).when(failing)
                .createGrant(any(), any(), any(), any(), startsWith("mwaa-grant-for-cfn-mgmt-"), any(), any(),
                        anyBoolean());
        doThrow(new AwsException("KMSInternalException", "Try again", 500)).when(failing)
                .retireGrant(any(), any(), any(), any());

        AwsException failure = assertThrows(AwsException.class,
                () -> keysOn(failing).attachGrants(environment("etl", key.getArn())));

        assertEquals("LimitExceededException", failure.getErrorCode());
    }

    @Test
    void aGrantThatCannotBeMadeTakesTheOnesBeforeItOff() {
        KmsKey key = kms.createKey("mwaa", REGION);
        KmsService failing = Mockito.spy(kms);
        doThrow(new AwsException("LimitExceededException", "Too many grants", 400)).when(failing)
                .createGrant(any(), any(), any(), any(), startsWith("mwaa-grant-for-cfn-mgmt-"), any(), any(),
                        anyBoolean());
        MwaaKmsKey withFailingKms = keysOn(failing);

        AwsException failure = assertThrows(AwsException.class,
                () -> withFailingKms.attachGrants(environment("etl", key.getArn())));

        assertEquals("LimitExceededException", failure.getErrorCode());
        assertEquals(List.of(), kms.findKeyGrants(key.getArn()));
    }

    @Test
    void aKeyThatIsGoneOrNoKeyAtAllDoesNotStopADelete() {
        assertDoesNotThrow(() -> kmsKeys.retireGrants(environment("etl", null), List.of()));
        assertDoesNotThrow(() -> kmsKeys.retireGrants(
                environment("etl", "11111111-2222-3333-4444-555555555555"), List.of("grant")));
        assertEquals(List.of(), kmsKeys.attachGrants(environment("etl", null)));
    }

    @Test
    void theArnOfAKeyNamedByItsIdIsInTheEnvironmentsAccountAndRegion() {
        Environment china = environment("etl", "11111111-2222-3333-4444-555555555555");
        china.setArn("arn:aws-cn:airflow:cn-north-1:111111111111:environment/etl");

        assertEquals("arn:aws-cn:kms:cn-north-1:111111111111:key/11111111-2222-3333-4444-555555555555",
                MwaaKmsKey.arnOf(china));
        assertNull(MwaaKmsKey.arnOf(environment("etl", null)));
    }
}
