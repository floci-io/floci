package io.floci.aws.services.ses;

import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.ses.SesServiceAccess.DeliveryAccess;
import io.floci.aws.services.ses.SesServiceAccess.TopicAccess;
import io.floci.aws.services.sns.SnsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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

    private SnsService sns;
    private KmsService kms;
    private ServiceCallAuthorizer calls;
    private ServiceRoleAuthorizer roles;
    private SesServiceAccess access;

    @BeforeEach
    void setUp() {
        sns = mock(SnsService.class);
        kms = mock(KmsService.class);
        calls = mock(ServiceCallAuthorizer.class);
        roles = mock(ServiceRoleAuthorizer.class);
        when(calls.authorize(any(), any(), any(), any(), any())).thenReturn(Decision.ALLOW);
        access = new SesServiceAccess(sns, kms, calls, roles);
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
}
