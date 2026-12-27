package io.floci.aws.services.ses;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.S3Service.NamedKmsKey;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.ses.SesServiceAccess.DeliveryAccess;
import io.floci.aws.services.ses.SesServiceAccess.TopicAccess;
import io.floci.aws.services.sns.SnsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What SES may do to another service's resource: each check asks the resource's policy, or the role's, for what the
 * guides give SES, naming what SES acts for as {@code aws:SourceArn}.
 */
class SesServiceAccessTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String TOPIC = "arn:aws:sns:us-east-1:111122223333:events";
    private static final String SET = "arn:aws:ses:us-east-1:111122223333:configuration-set/cs";
    private static final String RULE = "arn:aws:ses:us-east-1:111122223333:receipt-rule-set/in:receipt-rule/r1";
    private static final String KEY = "arn:aws:kms:us-east-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String ROLE = "arn:aws:iam::111122223333:role/ses-firehose";
    private static final String STREAM = "arn:aws:firehose:us-east-1:111122223333:deliverystream/ses-events";
    private static final String BUCKET = "arn:aws:s3:::imports";
    private static final String OBJECT = "arn:aws:s3:::imports/lists/list.csv";
    private static final Map<String, List<String>> REFERER = Map.of("aws:Referer", List.of(ACCOUNT));
    private static final Map<String, List<String>> SENT_THROUGH_S3 = Map.of(
            "kms:EncryptionContext:aws:s3:arn", List.of(OBJECT),
            "kms:ViaService", List.of("s3.us-east-1.amazonaws.com"));

    private EmulatorConfig config;
    private SnsService sns;
    private KmsService kms;
    private S3Service s3;
    private ServiceCallAuthorizer calls;
    private ServiceRoleAuthorizer roles;
    private IamConditionContextResolver conditions;
    private SesServiceAccess access;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        sns = mock(SnsService.class);
        kms = mock(KmsService.class);
        s3 = mock(S3Service.class);
        calls = mock(ServiceCallAuthorizer.class);
        roles = mock(ServiceRoleAuthorizer.class);
        conditions = mock(IamConditionContextResolver.class);
        when(calls.authorize(any(), any(), any(), any(), any())).thenReturn(Decision.ALLOW);
        access = new SesServiceAccess(config, sns, kms, s3, calls, roles, conditions);
    }

    @Test
    void aTopicWithoutAKeyNeedsOnlyItsPolicy() {
        when(sns.findTopicKey(TOPIC)).thenReturn(Optional.empty());

        assertEquals(TopicAccess.PUBLISHABLE, access.topicAccess(TOPIC, SET, ACCOUNT));

        verify(calls).authorize("ses", "sns:Publish", TOPIC, SET, ACCOUNT);
        verify(kms, never()).findKeyArnOfAccount(any(), any(), any());
    }

    @Test
    void aTopicWhosePolicyRefusesSesIsDeniedBeforeItsKeyIsRead() {
        when(calls.authorize("ses", "sns:Publish", TOPIC, SET, ACCOUNT)).thenReturn(Decision.DENY);

        assertEquals(TopicAccess.DENIED, access.topicAccess(TOPIC, SET, ACCOUNT));

        verify(sns, never()).findTopicKey(any());
    }

    @Test
    void anEncryptedTopicNeedsItsKeyToAllowSesEveryActionTheSnsGuideGives() {
        when(sns.findTopicKey(TOPIC)).thenReturn(Optional.of("alias/events"));
        when(kms.findKeyArnOfAccount("alias/events", ACCOUNT, REGION)).thenReturn(Optional.of(KEY));

        assertEquals(TopicAccess.PUBLISHABLE, access.topicAccess(TOPIC, SET, ACCOUNT));
        verify(calls).authorize("ses", "kms:GenerateDataKey", KEY, SET, ACCOUNT);
        verify(calls).authorize("ses", "kms:Decrypt", KEY, SET, ACCOUNT);

        when(calls.authorize("ses", "kms:Decrypt", KEY, SET, ACCOUNT)).thenReturn(Decision.DENY);
        assertEquals(TopicAccess.KEY_DENIED, access.topicAccess(TOPIC, SET, ACCOUNT));
    }

    @Test
    void sesOwnAwsManagedKeyNeedsNothingToStoreWith() {
        when(kms.findKeyArnOfAccount("arn:aws:kms:us-east-1:111122223333:alias/aws/ses", ACCOUNT, REGION))
                .thenReturn(Optional.of(KEY));
        when(kms.isAwsManagedKeyOf(KEY, "ses")).thenReturn(true);

        assertTrue(access.mayStoreWithKey("arn:aws:kms:us-east-1:111122223333:alias/aws/ses", ACCOUNT, REGION,
                List.of("kms:GenerateDataKey"), RULE, ACCOUNT));

        verify(calls, never()).authorize(any(), any(), any(), any(), any());
    }

    @Test
    void anotherServicesAwsManagedKeyMustAllowSesLikeAnyOther() {
        String sns = "arn:aws:kms:us-east-1:111122223333:alias/aws/sns";
        when(kms.findKeyArnOfAccount(sns, ACCOUNT, REGION)).thenReturn(Optional.of(KEY));
        when(kms.isAwsManagedKey(KEY)).thenReturn(true);
        when(calls.authorize("ses", "kms:GenerateDataKey", KEY, RULE, ACCOUNT)).thenReturn(Decision.DENY);

        assertFalse(access.mayStoreWithKey(sns, ACCOUNT, REGION, List.of("kms:GenerateDataKey"), RULE, ACCOUNT));
    }

    @Test
    void aCustomerManagedKeyMustAllowSesToStoreWithIt() {
        when(kms.findKeyArnOfAccount(KEY, ACCOUNT, REGION)).thenReturn(Optional.of(KEY));
        when(calls.authorize("ses", "kms:GenerateDataKey", KEY, RULE, ACCOUNT)).thenReturn(Decision.DENY);

        assertFalse(access.mayStoreWithKey(KEY, ACCOUNT, REGION, List.of("kms:GenerateDataKey"), RULE, ACCOUNT));
    }

    @Test
    void noActionToGrantIsNoGrant() {
        assertFalse(access.granted(List.of(), TOPIC, SET, ACCOUNT));
    }

    @Test
    void aRoleSesCannotAssumeIsToldApartFromOneThatMayNotPutRecords() {
        ServiceRoleAuthorizer.Permission put = new ServiceRoleAuthorizer.Permission("firehose:PutRecordBatch", STREAM);
        when(roles.refusal(ROLE, ACCOUNT, "ses.amazonaws.com", SET, List.of()))
                .thenReturn(Optional.of("The role does not trust ses.amazonaws.com."));
        assertEquals(DeliveryAccess.CANNOT_ASSUME, access.roleAccess(ROLE, ACCOUNT, SET, STREAM));

        when(roles.refusal(ROLE, ACCOUNT, "ses.amazonaws.com", SET, List.of())).thenReturn(Optional.empty());
        when(roles.refusal(ROLE, ACCOUNT, "ses.amazonaws.com", SET, List.of(put)))
                .thenReturn(Optional.of("The role is not authorized."));
        assertEquals(DeliveryAccess.CANNOT_ACCESS, access.roleAccess(ROLE, ACCOUNT, SET, STREAM));

        when(roles.refusal(ROLE, ACCOUNT, "ses.amazonaws.com", SET, List.of(put))).thenReturn(Optional.empty());
        assertEquals(DeliveryAccess.USABLE, access.roleAccess(ROLE, ACCOUNT, SET, STREAM));
    }

    @Test
    void onAResourceTheGuideGivesTheRoleNothingOnOnlyTheTrustDecides() {
        String queue = "arn:aws:sqs:us-east-1:111122223333:events";
        when(roles.refusal(ROLE, ACCOUNT, "ses.amazonaws.com", SET, List.of())).thenReturn(Optional.empty());

        assertEquals(DeliveryAccess.USABLE, access.roleAccess(ROLE, ACCOUNT, SET, queue));

        when(roles.refusal(ROLE, ACCOUNT, "ses.amazonaws.com", SET, List.of()))
                .thenReturn(Optional.of("The role does not trust ses.amazonaws.com."));
        assertEquals(DeliveryAccess.CANNOT_ASSUME, access.roleAccess(ROLE, ACCOUNT, SET, queue));
    }

    /** The object under the key named {@code name}, as S3 reads the key an object is encrypted with. */
    private static NamedKmsKey objectKey(String name) {
        return new NamedKmsKey(name, ACCOUNT, REGION, "imports", "lists/list.csv", false, Map.of());
    }

    @Test
    void anImportReadsItsObjectAsTheBucketPolicyAllowsSesForItsAccountAsReferer() {
        when(calls.authorize(any(), any(), any(), any(), any(), any())).thenReturn(Decision.ALLOW);

        assertTrue(access.mayReadForImport(OBJECT, null, ACCOUNT));
        verify(calls).authorize("ses", "s3:GetObject", OBJECT, null, null, REFERER);

        when(calls.authorize("ses", "s3:GetObject", OBJECT, null, null, REFERER)).thenReturn(Decision.DENY);
        assertFalse(access.mayReadForImport(OBJECT, null, ACCOUNT));
    }

    /**
     * S3 tells SES an object it holds none of only where the bucket's policy also lets SES list the bucket, the action
     * the S3 API reference gives the read SES is granted, for the same account as referer.
     */
    @Test
    void anImportTellsAMissingObjectAsTheBucketPolicyLetsSesListTheBucket() {
        when(calls.authorize(any(), any(), any(), any(), any(), any())).thenReturn(Decision.ALLOW);

        assertTrue(access.mayTellMissingForImport(BUCKET, ACCOUNT));
        verify(calls).authorize("ses", "s3:ListBucket", BUCKET, null, null, REFERER);

        when(calls.authorize("ses", "s3:ListBucket", BUCKET, null, null, REFERER)).thenReturn(Decision.DENY);
        assertFalse(access.mayTellMissingForImport(BUCKET, ACCOUNT));
    }

    /** The bucket's policy sees the tags of the version SES opened, as S3's own GetObject sees the current one's. */
    @Test
    void anImportReadsATaggedObjectAsTheBucketPolicyDecidesOnItsTags() {
        S3Object opened = new S3Object();
        opened.setTags(Map.of("classification", "private"));
        Map<String, List<String>> tagged = Map.of("aws:Referer", List.of(ACCOUNT),
                "s3:ExistingObjectTag/classification", List.of("private"));
        when(calls.authorize("ses", "s3:GetObject", OBJECT, null, null, tagged)).thenReturn(Decision.DENY);

        assertFalse(access.mayReadForImport(OBJECT, opened, ACCOUNT));
        verify(calls).authorize("ses", "s3:GetObject", OBJECT, null, null, tagged);
    }

    /**
     * The key's policy decides on the request S3's GetObject sends KMS for the object, made as SES: kms:Decrypt with
     * the condition keys that request carries, the object's encryption context and the S3 endpoint among them.
     */
    @Test
    void anObjectUnderAKeyIsDecryptedAsS3AsksKmsForSes() {
        NamedKmsKey key = objectKey("alias/imports");
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        when(kms.findKeyArnOfAccount("alias/imports", ACCOUNT, REGION)).thenReturn(Optional.of(KEY));
        when(s3.bucketPartition("imports")).thenReturn("aws");
        when(s3.forwardedKmsRequest(any(), eq(key))).thenReturn(request);
        when(conditions.forwardedConditions(any(), eq(KEY), eq(REGION), eq("aws"), eq(ACCOUNT), eq(request)))
                .thenReturn(SENT_THROUGH_S3);
        when(calls.authorize("ses", "kms:Decrypt", KEY, null, null, SENT_THROUGH_S3)).thenReturn(Decision.ALLOW);

        assertTrue(access.mayDecryptForImport(key, ACCOUNT));
        ArgumentCaptor<IamAuthorizedActions.Forwarded> sent =
                ArgumentCaptor.forClass(IamAuthorizedActions.Forwarded.class);
        verify(conditions).forwardedConditions(sent.capture(), eq(KEY), eq(REGION), eq("aws"), eq(ACCOUNT),
                eq(request));
        assertEquals(IamAuthorizedActions.forwarded("s3:GetObject"), List.of(sent.getValue()));
        verify(s3).forwardedKmsRequest(sent.getValue().context(), key);

        when(calls.authorize("ses", "kms:Decrypt", KEY, null, null, SENT_THROUGH_S3)).thenReturn(Decision.DENY);
        assertFalse(access.mayDecryptForImport(key, ACCOUNT));
    }

    @Test
    void withIamEnforcementOffAnImportAsksNothing() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertTrue(access.mayReadForImport(OBJECT, null, ACCOUNT));
        assertTrue(access.mayTellMissingForImport(BUCKET, ACCOUNT));
        assertTrue(access.mayDecryptForImport(objectKey(KEY), ACCOUNT));
        verifyNoInteractions(calls, kms, s3, conditions);
    }
}
