package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ses.SesConfigurationSetService;
import io.floci.aws.services.ses.SesIdentityService;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.Identity;
import io.floci.aws.services.ses.model.MessageThreading;
import io.floci.aws.services.ses.model.SuppressionOptions;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.TrackingOptions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SesCfnProvisionerTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SesService ses = mock(SesService.class);
    private final SesIdentityService identities = mock(SesIdentityService.class);
    private final SesConfigurationSetService configurationSets = mock(SesConfigurationSetService.class);
    private final SesCfnProvisioner provisioner = new SesCfnProvisioner(ses, identities, configurationSets);

    @Test
    void domainCreationSetsRefAndAllDkimDnsAttributes() throws Exception {
        Identity identity = domain("example.com");
        when(ses.createEmailIdentity(eq("example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();

        provisioner.provision(resource, props("{\"EmailIdentity\":\"example.com\"}"), context(null));

        assertEquals("example.com", resource.getPhysicalId());
        for (int index = 1; index <= 3; index++) {
            String token = "token" + index;
            assertEquals(token + "._domainkey.example.com",
                    resource.getAttributes().get("DkimDNSTokenName" + index));
            assertEquals(token + ".dkim.amazonses.com",
                    resource.getAttributes().get("DkimDNSTokenValue" + index));
        }
    }

    @Test
    void updateReconcilesOptionsAndTagsWithoutCreatingAgain() throws Exception {
        Identity identity = domain("example.com");
        identity.setConfigurationSetName("old");
        identity.setFeedbackForwardingEnabled(true);
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1")))
                .thenReturn(List.of(new Tag("removed", "old"), new Tag("changed", "old"),
                        new Tag("external", "keep")));
        StackResource resource = resource();
        resource.getAttributes().put("__FlociSesManagedTags", """
                [{"Key":"removed","Value":"old"},{"Key":"changed","Value":"old"}]
                """);
        JsonNode props = props("""
                {"EmailIdentity":"example.com",
                 "ConfigurationSetAttributes":{"ConfigurationSetName":"new"},
                 "DkimSigningAttributes":{"NextSigningKeyLength":"RSA_1024_BIT"},
                 "DkimAttributes":{"SigningEnabled":false},
                 "MailFromAttributes":{"MailFromDomain":"mail.example.com",
                                       "BehaviorOnMxFailure":"REJECT_MESSAGE"},
                 "FeedbackAttributes":{"EmailForwardingEnabled":false},
                 "Tags":[{"Key":"changed","Value":"new"}]}
                """);

        provisioner.provision(resource, props, context("example.com"));

        assertTrue(provisioner.retainsFailedUpdateState(resource));
        verify(ses, never()).createEmailIdentity(anyString(), any(), any(), anyString());
        verify(ses).setEmailIdentityConfigurationSet("example.com", "new", "us-east-1");
        verify(identities).putDkimSigningAttributes("example.com", "AWS_SES", null,
                "RSA_1024_BIT", "us-east-1");
        verify(identities).setDkimAttributes("example.com", false, "us-east-1");
        verify(identities).setMailFromDomain("example.com", "mail.example.com",
                "RejectMessage", "us-east-1");
        verify(identities).setFeedbackForwardingEnabled("example.com", false, "us-east-1");
        String arn = "arn:aws:ses:us-east-1:000000000000:identity/example.com";
        verify(ses).untagResource(arn, "us-east-1", List.of("removed"));
        verify(ses).tagResource(arn, "us-east-1", List.of(new Tag("changed", "new")));
    }

    @Test
    void failedRollbackKeepsTheOriginalSnapshotForAnotherFailedUpdate() throws Exception {
        Identity identity = domain("example.com");
        identity.setTags(List.of(new Tag("purpose", "original")));
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(identity.getTags());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        String managedTags = "[{\"Key\":\"purpose\",\"Value\":\"original\"}]";
        resource.getAttributes().put("__FlociSesManagedTags", managedTags);
        JsonNode firstAttempt = props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":false},
                 "Tags":[{"Key":"purpose","Value":"first-attempt"}]}
                """);
        provisioner.provision(resource, firstAttempt, context("example.com"));
        identity.setFeedbackForwardingEnabled(false);
        identity.setTags(List.of(new Tag("purpose", "first-attempt")));
        doThrow(new AwsException("ServiceUnavailableException", "temporary restore failure", 503))
                .doAnswer(call -> {
                    Identity restoredIdentity = call.getArgument(0);
                    identity.setFeedbackForwardingEnabled(restoredIdentity.isFeedbackForwardingEnabled());
                    identity.setTags(restoredIdentity.getTags());
                    identity.setDkimTokens(restoredIdentity.getDkimTokens());
                    return null;
                }).when(identities).save(any(Identity.class), eq("us-east-1"));

        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        provisioner.provision(resource, props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":false},
                 "Tags":[{"Key":"purpose","Value":"second-attempt"}]}
                """), context("example.com"));
        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<Identity> restored = ArgumentCaptor.forClass(Identity.class);
        verify(identities, times(3)).save(restored.capture(), eq("us-east-1"));
        Identity recovered = restored.getValue();
        assertTrue(recovered.isFeedbackForwardingEnabled());
        assertEquals(List.of(new Tag("purpose", "original")), recovered.getTags());
        assertEquals(List.of("token1", "token2", "token3"), recovered.getDkimTokens());
        assertEquals("token1.dkim.amazonses.com", resource.getAttributes().get("DkimDNSTokenValue1"));
        assertEquals(managedTags, resource.getAttributes().get("__FlociSesManagedTags"));
        assertFalse(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void failedSnapshotRestoreRejectsReplacementBeforeCreatingAnotherIdentity() throws Exception {
        Identity identity = domain("example.com");
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        provisioner.provision(resource, props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":false}}
                """), context("example.com"));
        doThrow(new AwsException("ServiceUnavailableException", "restore unavailable", 503))
                .when(identities).save(any(Identity.class), eq("us-east-1"));
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));

        assertThrows(IllegalStateException.class, () -> provisioner.provision(resource,
                props("{\"EmailIdentity\":\"other.example.com\"}"), context("example.com")));

        verify(ses, never()).createEmailIdentity(anyString(), any(), any(), anyString());
        verify(ses, never()).deleteIdentity(anyString(), anyString());
        assertEquals("example.com", resource.getPhysicalId());
        assertTrue(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void committedCleanupCannotDiscardAnUnrestoredIdentitySnapshot() throws Exception {
        Identity identity = domain("example.com");
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        provisioner.provision(resource, props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":false}}
                """), context("example.com"));
        doThrow(new AwsException("ServiceUnavailableException", "restore unavailable", 503))
                .when(identities).save(any(Identity.class), eq("us-east-1"));
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));
        resource.setStatus("UPDATE_FAILED");

        assertThrows(AwsException.class, () -> provisioner.completeUpdate(resource));

        assertTrue(provisioner.retainsFailedUpdateState(resource));
        verify(ses, never()).deleteIdentity(anyString(), anyString());
    }

    @Test
    void deletingAfterFailedRollbackKeepsTheSnapshotUntilTheIdentityIsDeleted() throws Exception {
        Identity identity = domain("example.com");
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        provisioner.provision(resource, props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":false}}
                """), context("example.com"));
        doThrow(new AwsException("ServiceUnavailableException", "restore unavailable", 503))
                .when(identities).save(any(Identity.class), eq("us-east-1"));
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));
        resource.setStatus("UPDATE_FAILED");

        assertFalse(provisioner.completeDeleteCleanup(resource).applicable());
        provisioner.clearDeleteCleanup(resource);
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        doThrow(new AwsException("ServiceUnavailableException", "temporary delete failure", 503))
                .doNothing().when(ses).deleteIdentity("example.com", "us-east-1");
        assertThrows(AwsException.class, () -> provisioner.delete(resource, "us-east-1"));
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        provisioner.delete(resource, "us-east-1");
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        verify(ses, times(2)).deleteIdentity("example.com", "us-east-1");
    }

    @Test
    void restoredReplacementUsesTheRestoredPhysicalIdForTheNextUpdate() throws Exception {
        Identity original = domain("example.com");
        Identity replacement = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(replacement);
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(original);
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenReturn(replacement);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        provisioner.provision(resource, props("{\"EmailIdentity\":\"other.example.com\"}"),
                context("example.com"));

        provisioner.provision(resource, props("{\"EmailIdentity\":\"example.com\"}"),
                context("other.example.com"));

        verify(ses).deleteIdentity("other.example.com", "us-east-1");
        verify(ses, never()).createEmailIdentity(eq("example.com"), any(), any(), anyString());
        assertEquals("example.com", resource.getPhysicalId());
        assertEquals("token1._domainkey.example.com", resource.getAttributes().get("DkimDNSTokenName1"));
    }

    @Test
    void changedIdentityCreatesReplacementWithoutDeletingPriorEntity() throws Exception {
        Identity identity = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        String previousTags = "[{\"Key\":\"previous\",\"Value\":\"old\"}]";
        resource.getAttributes().put("__FlociSesManagedTags", previousTags);

        provisioner.provision(resource, props("{\"EmailIdentity\":\"other.example.com\"}"),
                context("example.com"));

        assertEquals("other.example.com", resource.getPhysicalId());
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        verify(ses, never()).deleteIdentity("example.com", "us-east-1");
        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals("example.com", resource.getPhysicalId());
        assertEquals(previousTags, resource.getAttributes().get("__FlociSesManagedTags"));
        verify(ses).deleteIdentity("other.example.com", "us-east-1");
    }

    @Test
    void unsupportedByodkimFailsBeforeCreatingAnIdentity() throws Exception {
        JsonNode props = props("""
                {"EmailIdentity":"example.com",
                 "DkimSigningAttributes":{"DomainSigningSelector":"selector",
                                          "DomainSigningPrivateKey":"secret"}}
                """);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props, context(null)));

        assertEquals("ValidationError", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("BYODKIM"));
        verify(ses, never()).createEmailIdentity(anyString(), any(), any(), anyString());
    }

    @Test
    void failedPostCreateConfigurationRemovesTheNewIdentity() throws Exception {
        Identity identity = domain("example.com");
        when(ses.createEmailIdentity(eq("example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        doThrow(new AwsException("BadRequestException", "MAIL FROM rejected", 400))
                .when(identities).setMailFromDomain("example.com", "mail.example.com",
                        "UseDefaultValue", "us-east-1");
        JsonNode props = props("""
                {"EmailIdentity":"example.com",
                 "MailFromAttributes":{"MailFromDomain":"mail.example.com"}}
                """);

        assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, context(null)));

        verify(ses).deleteIdentity("example.com", "us-east-1");
    }

    @Test
    void failedPostCreateReadRemovesTheNewIdentity() throws Exception {
        Identity identity = domain("example.com");
        when(ses.createEmailIdentity(eq("example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1"))
                .thenThrow(new AwsException("ServiceUnavailableException", "temporary", 503));
        StackResource resource = resource();

        assertThrows(AwsException.class, () -> provisioner.provision(resource,
                props("{\"EmailIdentity\":\"example.com\"}"), context(null)));

        verify(ses).deleteIdentity("example.com", "us-east-1");
        assertNull(resource.getPhysicalId());
        assertTrue(resource.getAttributes().isEmpty());
    }

    @Test
    void failedReplacementReadRestoresPriorResourceMetadata() throws Exception {
        Identity identity = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenThrow(new AwsException("ServiceUnavailableException", "temporary", 503));
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        resource.getAttributes().put("__FlociSesManagedTags", "old");

        assertThrows(AwsException.class, () -> provisioner.provision(resource,
                props("{\"EmailIdentity\":\"other.example.com\"}"), context("example.com")));

        verify(ses).deleteIdentity("other.example.com", "us-east-1");
        assertEquals("example.com", resource.getPhysicalId());
        assertEquals(Map.of("__FlociSesManagedTags", "old"), resource.getAttributes());
    }

    @Test
    void failedReplacementCleanupDoesNotRetainUnmutatedUpdateState() throws Exception {
        Identity identity = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenThrow(new AwsException("ServiceUnavailableException", "temporary read failure", 503));
        doThrow(new AwsException("ServiceUnavailableException", "temporary delete failure", 503))
                .doNothing().when(ses).deleteIdentity("other.example.com", "us-east-1");
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        resource.getAttributes().put("DkimDNSTokenName1", "prior-token._domainkey.example.com");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource,
                props("{\"EmailIdentity\":\"other.example.com\"}"), context("example.com")));

        assertEquals(1, failure.getSuppressed().length);
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        assertEquals("example.com", resource.getPhysicalId());
        assertEquals("prior-token._domainkey.example.com", resource.getAttributes().get("DkimDNSTokenName1"));
        provisioner.delete(resource, "us-east-1");
        verify(ses, times(2)).deleteIdentity("other.example.com", "us-east-1");
        verify(ses).deleteIdentity("example.com", "us-east-1");
    }

    @Test
    void failedPostCreateCleanupRetainsIdentityForStackRollback() throws Exception {
        Identity identity = domain("example.com");
        when(ses.createEmailIdentity(eq("example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        doThrow(new AwsException("BadRequestException", "MAIL FROM rejected", 400))
                .when(identities).setMailFromDomain("example.com", "mail.example.com",
                        "UseDefaultValue", "us-east-1");
        doThrow(new AwsException("ServiceUnavailableException", "temporary", 503))
                .doNothing().when(ses).deleteIdentity("example.com", "us-east-1");
        StackResource resource = resource();
        JsonNode props = props("""
                {"EmailIdentity":"example.com",
                 "MailFromAttributes":{"MailFromDomain":"mail.example.com"}}
                """);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, props, context(null)));

        assertEquals(1, failure.getSuppressed().length);
        assertEquals("example.com", resource.getPhysicalId());
        assertEquals("true", resource.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        provisioner.delete(resource, "us-east-1");
        verify(ses, times(2)).deleteIdentity("example.com", "us-east-1");
    }

    @Test
    void malformedOptionFailsBeforeCreatingAnIdentity() throws Exception {
        JsonNode props = props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":"false"}}
                """);

        assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, context(null)));
        verify(ses, never()).createEmailIdentity(anyString(), any(), any(), anyString());
    }

    @Test
    void aRecoveredUpdateSnapshotKeepsTheEnginesChangesOnTheRecordedContext() throws Exception {
        Identity identity = domain("example.com");
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        resource.getAttributes().put("__FlociSesUpdateSnapshot", "{\"managedTags\":\"[]\"}");
        ProvisionContext engineContext = CarriedChanges.withEngineStatement(context("example.com"));
        JsonNode desired = props("{\"EmailIdentity\":\"example.com\"}");

        ProvisionContext recorded = CarriedChanges.contextRecorded(
                () -> provisioner.provision(resource, desired, engineContext));

        assertSame(CarriedChanges.ENGINE_STATEMENT, recorded.changes("AWS::SES::EmailIdentity", null));
    }

    @Test
    void deleteDelegatesToSes() {
        provisioner.delete("AWS::SES::EmailIdentity", "example.com", "us-east-1");
        verify(ses).deleteIdentity("example.com", "us-east-1");
    }

    @Test
    void onlyFailedUpdatesWithPendingSnapshotsRequireRecovery() {
        StackResource resource = resource();
        resource.setStatus("UPDATE_FAILED");
        assertFalse(provisioner.requiresUpdateRecovery(resource));

        resource.getAttributes().put("__FlociSesUpdateSnapshot", "{\"managedTags\":\"[]\"}");
        assertTrue(provisioner.requiresUpdateRecovery(resource));

        resource.setStatus("UPDATE_COMPLETE");
        assertFalse(provisioner.requiresUpdateRecovery(resource));
    }

    @Test
    void recoveredReplacementFailureRetainsAttemptedResourceForRollbackWalker() {
        StackResource resource = resource();
        resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");

        assertTrue(provisioner.retainsFailedUpdateState(resource));

        resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
        assertFalse(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void failedDisplacedIdentityCleanupDoesNotReportStackDeleteSuccess() throws Exception {
        Identity replacement = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(replacement);
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenReturn(replacement);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        provisioner.provision(resource, props("{\"EmailIdentity\":\"other.example.com\"}"),
                context("example.com"));
        doThrow(new AwsException("ServiceUnavailableException", "temporary", 503))
                .when(ses).deleteIdentity("example.com", "us-east-1");

        assertThrows(AwsException.class, () -> provisioner.delete(resource, "us-east-1"));

        verify(ses, never()).deleteIdentity("other.example.com", "us-east-1");
    }

    @Test
    void exhaustedStackDeleteAbandonsEveryExhaustedIdentity() throws Exception {
        StackResource resource = resource();
        resource.setPhysicalId("current.example.com");
        resource.setUpdateReplacePolicy("Retain");
        resource.getAttributes().put("__FlociSesUpdateSnapshot", "{\"managedTags\":\"[]\"}");
        ReplacementCleanup.recordOrphan(resource, "orphan-one.example.com", resource.getResourceType(), "us-east-1");
        ReplacementCleanup.recordOrphan(resource, "orphan-two.example.com", resource.getResourceType(), "us-east-1");
        ReplacementCleanup.recordOrphan(resource, resource.getPhysicalId(), resource.getResourceType(), "us-east-1");
        doThrow(new AwsException("ServiceUnavailableException", "delete unavailable", 503))
                .when(ses).deleteIdentity("orphan-one.example.com", "us-east-1");
        doThrow(new AwsException("ServiceUnavailableException", "delete unavailable", 503))
                .when(ses).deleteIdentity("orphan-two.example.com", "us-east-1");

        for (int attempt = 1; attempt <= 3; attempt++) {
            UpdateCleanupResult failed = provisioner.completeDeleteCleanup(resource);
            assertFalse(failed.complete());
            assertEquals(attempt, failed.attempts());
        }
        provisioner.clearDeleteCleanup(resource);

        assertFalse(provisioner.hasReplacementUpdate(resource));
        assertNull(provisioner.updateCleanupPhysicalId(resource));
        assertFalse(provisioner.completeDeleteCleanup(resource).applicable());
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        provisioner.delete(resource, "us-east-1");
        assertFalse(provisioner.hasReplacementUpdate(resource));
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        verify(ses, times(3)).deleteIdentity("orphan-one.example.com", "us-east-1");
        verify(ses, times(3)).deleteIdentity("orphan-two.example.com", "us-east-1");
        verify(ses, times(1)).deleteIdentity("current.example.com", "us-east-1");
    }

    @Test
    void stackDeleteDoesNotRetryAnAlreadyExhaustedIdentity() throws Exception {
        StackResource resource = resource();
        resource.setPhysicalId("current.example.com");
        ReplacementCleanup.recordOrphan(resource, "reused.example.com", resource.getResourceType(), "us-east-1");
        for (int attempt = 0; attempt < 3; attempt++) {
            ReplacementCleanup.complete(resource, (type, id, region) -> {
                throw new IllegalStateException("historical delete unavailable");
            });
        }

        UpdateCleanupResult exhausted = provisioner.completeDeleteCleanup(resource);
        assertFalse(exhausted.complete());
        assertEquals(3, exhausted.attempts());
        assertThrows(AwsException.class, () -> provisioner.delete(resource, "us-east-1"));
        verify(ses, never()).deleteIdentity("reused.example.com", "us-east-1");
        verify(ses, never()).deleteIdentity("current.example.com", "us-east-1");

        provisioner.clearDeleteCleanup(resource);
        provisioner.delete(resource, "us-east-1");
        verify(ses, never()).deleteIdentity("reused.example.com", "us-east-1");
        verify(ses).deleteIdentity("current.example.com", "us-east-1");
    }

    @Test
    void stackDeleteKeepsCleanupEntriesWithAttemptsLeft() throws Exception {
        StackResource resource = resource();
        resource.setPhysicalId("current.example.com");
        resource.setUpdateReplacePolicy("Retain");
        resource.getAttributes().put("__FlociSesUpdateSnapshot", "{\"managedTags\":\"[]\"}");
        ReplacementCleanup.recordOrphan(resource, "exhausted.example.com", resource.getResourceType(), "us-east-1");
        for (int attempt = 0; attempt < 3; attempt++) {
            ReplacementCleanup.complete(resource, (type, id, region) -> {
                throw new IllegalStateException("historical delete unavailable");
            });
        }
        ReplacementCleanup.recordOrphan(resource, "pending.example.com", resource.getResourceType(), "us-east-1");

        provisioner.clearDeleteCleanup(resource);
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertEquals("pending.example.com", provisioner.updateCleanupPhysicalId(resource));
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        assertTrue(provisioner.completeDeleteCleanup(resource).complete());
        verify(ses).deleteIdentity("pending.example.com", "us-east-1");
        verify(ses, never()).deleteIdentity("exhausted.example.com", "us-east-1");
        provisioner.delete(resource, "us-east-1");
        verify(ses).deleteIdentity("current.example.com", "us-east-1");
        assertFalse(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void stackDeleteKeepsRetainedReplacementAndDeletesTheCurrentIdentity() throws Exception {
        Identity replacement = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(replacement);
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenReturn(replacement);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setUpdateReplacePolicy("Retain");
        provisioner.provision(resource, props("{\"EmailIdentity\":\"other.example.com\"}"),
                context("example.com"));

        assertTrue(provisioner.completeDeleteCleanup(resource).complete());
        provisioner.clearDeleteCleanup(resource);
        provisioner.delete(resource, "us-east-1");

        verify(ses, never()).deleteIdentity("example.com", "us-east-1");
        verify(ses).deleteIdentity("other.example.com", "us-east-1");
        assertFalse(provisioner.hasReplacementUpdate(resource));
    }

    @Test
    void createUsesNameAsRefAndDeletesTheBackingSet() throws Exception {
        StackResource resource = configurationSetResource(null);

        provisioner.provision(resource, props("{\"Name\":\"delivery\"}"), context(null));

        assertEquals("delivery", resource.getPhysicalId());
        verify(ses).createConfigurationSet(argThat(set -> "delivery".equals(set.getName())), eq("us-east-1"));
        provisioner.delete(resource, "us-east-1");
        verify(ses).deleteConfigurationSet("delivery", "us-east-1");
    }

    @Test
    void generatedNameRemainsStableOnAnInPlaceUpdate() throws Exception {
        when(configurationSets.get(anyString(), eq("us-east-1")))
                .thenAnswer(call -> new ConfigurationSet(call.getArgument(0)));
        StackResource resource = configurationSetResource(null);
        JsonNode properties = props("{}");
        provisioner.provision(resource, properties, context(null));
        String generated = resource.getPhysicalId();

        provisioner.provision(resource, properties, configurationSetUpdateContext(generated, properties));

        assertTrue(generated.startsWith("ses-stack-ConfigurationSet-"));
        assertTrue(generated.length() <= 64);
        assertEquals(generated, resource.getPhysicalId());
        verify(ses, times(1)).createConfigurationSet(any(ConfigurationSet.class), eq("us-east-1"));
    }

    @Test
    void declaringTheExistingGeneratedNameIsACustomNameThatCannotBeReplaced() throws Exception {
        StackResource resource = configurationSetResource(null);
        JsonNode previous = props("{}");
        provisioner.provision(resource, previous, context(null));
        String generated = resource.getPhysicalId();

        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, props("{\"Name\":\"" + generated + "\"}"),
                        configurationSetUpdateContext(generated, previous)));

        assertTrue(error.getMessage().contains("custom-named resource requires replacing"));
        assertEquals(generated, resource.getPhysicalId());
        verify(ses, never()).deleteConfigurationSet(any(), any());
    }

    @Test
    void renameCreatesReplacementAndDeletesOldSetAfterCommit() throws Exception {
        StackResource resource = configurationSetResource("old");
        JsonNode previous = props("{\"Name\":\"old\"}");

        provisioner.provision(resource, props("{\"Name\":\"new\"}"),
                configurationSetUpdateContext("old", previous));

        assertEquals("new", resource.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(resource));
        verify(ses).createConfigurationSet(argThat(set -> "new".equals(set.getName())), eq("us-east-1"));
        assertTrue(provisioner.completeUpdate(resource).complete());
        verify(ses).deleteConfigurationSet("old", "us-east-1");
    }

    @Test
    void removingAnExplicitNameGeneratesAReplacement() throws Exception {
        StackResource resource = configurationSetResource("old");

        provisioner.provision(resource, props("{}"),
                configurationSetUpdateContext("old", props("{\"Name\":\"old\"}")));

        assertNotEquals("old", resource.getPhysicalId());
        assertTrue(resource.getPhysicalId().startsWith("ses-stack-ConfigurationSet-"));
        assertTrue(provisioner.hasReplacementUpdate(resource));
        provisioner.completeUpdate(resource);
        verify(ses).deleteConfigurationSet("old", "us-east-1");
    }

    @Test
    void assigningAnExplicitNameReplacesAndDeletesTheGeneratedSet() throws Exception {
        StackResource resource = configurationSetResource(null);
        JsonNode previous = props("{}");
        provisioner.provision(resource, previous, context(null));
        String generated = resource.getPhysicalId();

        provisioner.provision(resource, props("{\"Name\":\"named\"}"),
                configurationSetUpdateContext(generated, previous));

        assertEquals("named", resource.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertTrue(provisioner.completeUpdate(resource).complete());
        verify(ses).deleteConfigurationSet(generated, "us-east-1");
    }

    @Test
    void assigningAnExplicitNameRollsBackToTheGeneratedSet() throws Exception {
        StackResource resource = configurationSetResource(null);
        JsonNode previous = props("{}");
        provisioner.provision(resource, previous, context(null));
        String generated = resource.getPhysicalId();

        provisioner.provision(resource, props("{\"Name\":\"named\"}"),
                configurationSetUpdateContext(generated, previous));

        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals(generated, resource.getPhysicalId());
        verify(ses).deleteConfigurationSet("named", "us-east-1");
        verify(ses, never()).deleteConfigurationSet(generated, "us-east-1");
    }

    @Test
    void failedStackUpdateRestoresOldRefAndDeletesOnlyTheNewSet() throws Exception {
        StackResource resource = configurationSetResource("old");

        provisioner.provision(resource, props("{\"Name\":\"new\"}"),
                configurationSetUpdateContext("old", props("{\"Name\":\"old\"}")));

        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals("old", resource.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(resource));
        verify(ses).deleteConfigurationSet("new", "us-east-1");
        verify(ses, never()).deleteConfigurationSet("old", "us-east-1");
    }

    @Test
    void retainPolicyLeavesDisplacedSetAndDeletesCurrentSet() throws Exception {
        StackResource resource = configurationSetResource("old");
        resource.setUpdateReplacePolicy("Retain");
        provisioner.provision(resource, props("{\"Name\":\"new\"}"),
                configurationSetUpdateContext("old", props("{\"Name\":\"old\"}")));

        provisioner.completeUpdate(resource);
        provisioner.delete(resource, "us-east-1");

        verify(ses, never()).deleteConfigurationSet("old", "us-east-1");
        verify(ses).deleteConfigurationSet("new", "us-east-1");
    }

    @Test
    void createForwardsTagsAndOptionsToTheConfigurationSet() throws Exception {
        StackResource resource = configurationSetResource(null);
        ArgumentCaptor<ConfigurationSet> created = ArgumentCaptor.forClass(ConfigurationSet.class);

        provisioner.provision(resource, props("""
                {"Name":"delivery",
                 "Tags":[{"Key":"team","Value":"mail"}],
                 "SendingOptions":{"SendingEnabled":false},
                 "ReputationOptions":{"ReputationMetricsEnabled":"false"},
                 "SuppressionOptions":{"SuppressedReasons":["BOUNCE"],
                   "ValidationOptions":{"ConditionThreshold":{"ConditionThresholdEnabled":"ENABLED"}}},
                 "TrackingOptions":{"CustomRedirectDomain":"track.example.com","HttpsPolicy":"REQUIRE"},
                 "DeliveryOptions":{"TlsPolicy":"REQUIRE","MaxDeliverySeconds":"600"},
                 "VdmOptions":{"DashboardOptions":{"EngagementMetrics":"ENABLED"}},
                 "ArchivingOptions":{"ArchiveArn":"arn:aws:ses:us-east-1:000000000000:mailmanager-archive/a"}}
                """), context(null));

        verify(ses).createConfigurationSet(created.capture(), eq("us-east-1"));
        ConfigurationSet set = created.getValue();
        assertEquals("delivery", set.getName());
        assertEquals(List.of(new Tag("team", "mail")), set.getTags());
        assertEquals(Boolean.FALSE, set.getSendingEnabled());
        assertEquals(Boolean.FALSE, set.getReputationMetricsEnabled());
        assertEquals(List.of("BOUNCE"), set.getSuppressionOptions().getSuppressedReasons());
        assertEquals("track.example.com", set.getTrackingOptions().getCustomRedirectDomain());
        assertEquals("REQUIRE", set.getTrackingOptions().getHttpsPolicy());
        assertEquals("REQUIRE", set.getDeliveryOptions().getTlsPolicy());
        assertEquals(600L, set.getDeliveryOptions().getMaxDeliverySeconds());
        assertEquals("ENABLED", set.getVdmOptions().getDashboardOptions().getEngagementMetrics());
        assertEquals("arn:aws:ses:us-east-1:000000000000:mailmanager-archive/a",
                set.getArchivingOptions().getArchiveArn());
        assertEquals("[\"team\"]", resource.getAttributes().get("__FlociSesConfigurationSetTagKeys"));
    }

    @Test
    void inPlaceUpdateAppliesChangedOptionsAndResetsDroppedOnes() throws Exception {
        ConfigurationSet live = new ConfigurationSet("delivery");
        live.setSendingEnabled(false);
        TrackingOptions tracking = new TrackingOptions();
        tracking.setCustomRedirectDomain("track.example.com");
        live.setTrackingOptions(tracking);
        SuppressionOptions suppression = new SuppressionOptions();
        suppression.setSuppressedReasons(List.of("BOUNCE"));
        live.setSuppressionOptions(suppression);
        live.setTags(List.of(new Tag("team", "mail"), new Tag("outside", "kept")));
        when(configurationSets.get("delivery", "us-east-1")).thenReturn(live);
        StackResource resource = configurationSetResource("delivery");
        resource.getAttributes().put("__FlociSesConfigurationSetTagKeys", "[\"team\"]");
        JsonNode previous = props("""
                {"Name":"delivery","Tags":[{"Key":"team","Value":"mail"}],
                 "SendingOptions":{"SendingEnabled":false},
                 "TrackingOptions":{"CustomRedirectDomain":"track.example.com"},
                 "SuppressionOptions":{"SuppressedReasons":["BOUNCE"]}}
                """);

        provisioner.provision(resource, props("""
                {"Name":"delivery","Tags":[{"Key":"owner","Value":"ops"}],
                 "SuppressionOptions":{"SuppressedReasons":["BOUNCE","COMPLAINT"]}}
                """), configurationSetUpdateContext("delivery", previous));

        verify(ses, never()).createConfigurationSet(any(ConfigurationSet.class), any());
        verify(configurationSets).setSendingEnabled("delivery", true, "us-east-1");
        verify(ses).setConfigurationSetTrackingOptions("delivery", null, "us-east-1");
        verify(configurationSets).putSuppressionOptions("delivery", List.of("BOUNCE", "COMPLAINT"), "us-east-1");
        String arn = "arn:aws:ses:us-east-1:000000000000:configuration-set/delivery";
        verify(ses).untagResource(arn, "us-east-1", List.of("team"));
        verify(ses).tagResource(arn, "us-east-1", List.of(new Tag("owner", "ops")));
        verify(configurationSets, never()).tag(any(), any(), any());
        verify(configurationSets, never()).setReputationMetricsEnabled(anyString(), any(Boolean.class), any());
        verify(configurationSets, never()).setVdmOptions(any(), any(), any());
        assertEquals("[\"owner\"]", resource.getAttributes().get("__FlociSesConfigurationSetTagKeys"));
        assertTrue(resource.getAttributes().containsKey("__FlociSesUpdateSnapshot"));
    }

    @Test
    void messageThreadingSetOutsideTheStackIsNoTrackingChange() throws Exception {
        ConfigurationSet live = new ConfigurationSet("delivery");
        TrackingOptions tracking = new TrackingOptions();
        tracking.setCustomRedirectDomain("track.example.com");
        tracking.setMessageThreading(new MessageThreading("DISABLED", null, null, null));
        live.setTrackingOptions(tracking);
        when(configurationSets.get("delivery", "us-east-1")).thenReturn(live);
        JsonNode template = props("""
                {"Name":"delivery","TrackingOptions":{"CustomRedirectDomain":"track.example.com"}}
                """);
        StackResource resource = configurationSetResource("delivery");

        provisioner.provision(resource, template, configurationSetUpdateContext("delivery", template));
        assertTrue(provisioner.rollbackUpdate(resource));

        verify(ses, never()).setConfigurationSetTrackingOptions(any(), any(), any());
        verify(configurationSets, never()).replaceTrackingOptions(any(), any(), any());
    }

    @Test
    void rollingBackTrackingOptionsLeavesMessageThreadingToTheService() throws Exception {
        ConfigurationSet live = new ConfigurationSet("delivery");
        when(configurationSets.get("delivery", "us-east-1")).thenReturn(live);
        StackResource resource = configurationSetResource("delivery");
        provisioner.provision(resource, props("""
                {"Name":"delivery","TrackingOptions":{"CustomRedirectDomain":"track.example.com"}}
                """), configurationSetUpdateContext("delivery", props("{\"Name\":\"delivery\"}")));
        TrackingOptions outside = new TrackingOptions();
        outside.setMessageThreading(new MessageThreading("DISABLED", null, null, null));
        live.setTrackingOptions(outside);

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(configurationSets).replaceTrackingOptions("delivery", null, "us-east-1");
        assertEquals("DISABLED", live.getTrackingOptions().getMessageThreading().status());
    }

    @Test
    void rollingBackAnInPlaceUpdateRestoresOnlyWhatTheUpdateChanged() throws Exception {
        ConfigurationSet live = new ConfigurationSet("delivery");
        live.setSendingEnabled(false);
        live.setTags(List.of(new Tag("team", "mail")));
        when(configurationSets.get("delivery", "us-east-1")).thenReturn(live);
        StackResource resource = configurationSetResource("delivery");
        resource.getAttributes().put("__FlociSesConfigurationSetTagKeys", "[\"team\"]");
        JsonNode previous = props("""
                {"Name":"delivery","Tags":[{"Key":"team","Value":"mail"}],"SendingOptions":{"SendingEnabled":false}}
                """);
        provisioner.provision(resource, props("{\"Name\":\"delivery\"}"),
                configurationSetUpdateContext("delivery", previous));
        // What the update wrote, then changes made outside the stack before the rollback.
        live.setSendingEnabled(true);
        live.setTags(List.of(new Tag("outside", "kept")));
        live.setReputationMetricsEnabled(false);

        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<ConfigurationSet> restored = ArgumentCaptor.forClass(ConfigurationSet.class);
        verify(configurationSets).save(restored.capture(), eq("us-east-1"));
        assertEquals(Boolean.FALSE, restored.getValue().getSendingEnabled());
        assertEquals(Boolean.FALSE, restored.getValue().getReputationMetricsEnabled());
        assertEquals(List.of(new Tag("outside", "kept"), new Tag("team", "mail")), restored.getValue().getTags());
        assertEquals("[\"team\"]", resource.getAttributes().get("__FlociSesConfigurationSetTagKeys"));
        assertFalse(resource.getAttributes().containsKey("__FlociSesUpdateSnapshot"));
    }

    @Test
    void aTagSesRefusesFailsTheUpdateBeforeAnyOtherWrite() throws Exception {
        ConfigurationSet live = new ConfigurationSet("delivery");
        live.setTags(List.of(new Tag("team", "mail")));
        when(configurationSets.get("delivery", "us-east-1")).thenReturn(live);
        doThrow(new AwsException("BadRequestException", "Invalid tag key", 400))
                .when(ses).checkTagChange(any(), any(), any());
        StackResource resource = configurationSetResource("delivery");
        resource.getAttributes().put("__FlociSesConfigurationSetTagKeys", "[\"team\"]");
        JsonNode previous = props("{\"Name\":\"delivery\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"mail\"}]}");

        assertThrows(AwsException.class, () -> provisioner.provision(resource, props("""
                {"Name":"delivery","Tags":[{"Key":"aws:bad","Value":"x"}],"SendingOptions":{"SendingEnabled":false}}
                """), configurationSetUpdateContext("delivery", previous)));

        verify(ses, never()).untagResource(any(), any(), any());
        verify(ses, never()).tagResource(any(), any(), any());
        verify(configurationSets, never()).setSendingEnabled(any(), any(Boolean.class), any());
        verify(configurationSets, never()).save(any(), any());
    }

    @Test
    void swappingATagKeyAtTheFiftyTagCeilingUntagsBeforeTaggingAndRollsBackToTheOriginalSet()
            throws Exception {
        List<Tag> fifty = new ArrayList<>();
        StringBuilder declared = new StringBuilder();
        StringBuilder owned = new StringBuilder();
        for (int index = 0; index < 50; index++) {
            fifty.add(new Tag("k" + index, "v"));
            declared.append(index == 0 ? "" : ",").append("{\"Key\":\"k").append(index).append("\",\"Value\":\"v\"}");
            owned.append(index == 0 ? "" : ",").append("\"k").append(index).append('"');
        }
        ConfigurationSet live = new ConfigurationSet("delivery");
        live.setTags(new ArrayList<>(fifty));
        when(configurationSets.get("delivery", "us-east-1")).thenReturn(live);
        StackResource resource = configurationSetResource("delivery");
        resource.getAttributes().put("__FlociSesConfigurationSetTagKeys", "[" + owned + "]");
        JsonNode previous = props("{\"Name\":\"delivery\",\"Tags\":[" + declared + "]}");
        String swapped = declared.toString().replace("\"k0\"", "\"replacement\"");

        provisioner.provision(resource, props("{\"Name\":\"delivery\",\"Tags\":[" + swapped + "]}"),
                configurationSetUpdateContext("delivery", previous));

        String arn = "arn:aws:ses:us-east-1:000000000000:configuration-set/delivery";
        verify(ses).checkTagChange(fifty, List.of("k0"), List.of(new Tag("replacement", "v")));
        InOrder order = inOrder(ses);
        order.verify(ses).untagResource(arn, "us-east-1", List.of("k0"));
        order.verify(ses).tagResource(arn, "us-east-1", List.of(new Tag("replacement", "v")));

        // What the update wrote, then the rollback.
        List<Tag> afterUpdate = new ArrayList<>(fifty.subList(1, 50));
        afterUpdate.add(new Tag("replacement", "v"));
        live.setTags(afterUpdate);
        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<ConfigurationSet> restored = ArgumentCaptor.forClass(ConfigurationSet.class);
        verify(configurationSets).save(restored.capture(), eq("us-east-1"));
        assertEquals(50, restored.getValue().getTags().size());
        assertEquals(new HashSet<>(fifty), new HashSet<>(restored.getValue().getTags()));
    }

    @Test
    void booleanOptionsAcceptEveryFormCloudFormationAccepts() throws Exception {
        ArgumentCaptor<ConfigurationSet> created = ArgumentCaptor.forClass(ConfigurationSet.class);

        provisioner.provision(configurationSetResource(null), props("""
                {"Name":"delivery","SendingOptions":{"SendingEnabled":"True"},
                 "ReputationOptions":{"ReputationMetricsEnabled":"FALSE"}}
                """), context(null));
        provisioner.provision(configurationSetResource(null), props("""
                {"Name":"other","SendingOptions":{"SendingEnabled":false},
                 "ReputationOptions":{"ReputationMetricsEnabled":true}}
                """), context(null));

        verify(ses, times(2)).createConfigurationSet(created.capture(), eq("us-east-1"));
        assertEquals(Boolean.TRUE, created.getAllValues().get(0).getSendingEnabled());
        assertEquals(Boolean.FALSE, created.getAllValues().get(0).getReputationMetricsEnabled());
        assertEquals(Boolean.FALSE, created.getAllValues().get(1).getSendingEnabled());
        assertEquals(Boolean.TRUE, created.getAllValues().get(1).getReputationMetricsEnabled());
    }

    @Test
    void unknownPropertiesAndMalformedOptionsFailBeforeCreation() throws Exception {
        for (String body : List.of(
                "{\"Name\":\"delivery\",\"Bogus\":true}",
                "{\"Name\":\"delivery\",\"SendingOptions\":\"off\"}",
                "{\"Name\":\"delivery\",\"SendingOptions\":{\"SendingEnabled\":\"maybe\"}}",
                "{\"Name\":\"delivery\",\"TrackingOptions\":{\"Domain\":\"x\"}}",
                "{\"Name\":\"delivery\",\"DeliveryOptions\":{\"MaxDeliverySeconds\":300.5}}",
                "{\"Name\":\"delivery\",\"VdmOptions\":{\"GuardianOptions\":{}}}",
                "{\"Name\":\"delivery\",\"Tags\":[{\"Key\":\"k\"}]}")) {
            AwsException failure = assertThrows(AwsException.class,
                    () -> provisioner.provision(configurationSetResource(null), props(body), context(null)), body);
            assertEquals("ValidationError", failure.getErrorCode(), body);
        }
        verify(ses, never()).createConfigurationSet(any(ConfigurationSet.class), any());
    }

    @Test
    void blankExplicitNameFailsBeforeCreation() throws Exception {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(
                configurationSetResource(null), props("{\"Name\":\"\"}"), context(null)));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(ses, never()).createConfigurationSet(any(ConfigurationSet.class), any());
    }

    @Test
    void deletionToleratesOnlyMissingConfigurationSet() {
        doThrow(new AwsException("ConfigurationSetDoesNotExist", "gone", 400))
                .when(ses).deleteConfigurationSet("gone", "us-east-1");
        doThrow(new AwsException("InternalFailure", "failed", 500))
                .when(ses).deleteConfigurationSet("failed", "us-east-1");

        assertDoesNotThrow(() -> provisioner.delete("AWS::SES::ConfigurationSet", "gone", "us-east-1"));
        assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::SES::ConfigurationSet", "failed", "us-east-1"));
    }

    private Identity domain(String name) {
        Identity identity = new Identity(name, "Domain");
        identity.setDkimEnabled(true);
        identity.setDkimTokens(List.of("token1", "token2", "token3"));
        return identity;
    }

    private StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Identity");
        resource.setResourceType("AWS::SES::EmailIdentity");
        resource.setAttributes(new HashMap<>());
        return resource;
    }

    private StackResource configurationSetResource(String physicalId) {
        StackResource resource = resource();
        resource.setLogicalId("ConfigurationSet");
        resource.setResourceType("AWS::SES::ConfigurationSet");
        resource.setPhysicalId(physicalId);
        return resource;
    }

    private ProvisionContext configurationSetUpdateContext(String priorPhysicalId, JsonNode priorProperties)
            throws Exception {
        return ProvisionContexts.update("us-east-1", "000000000000", "ses-stack",
                priorPhysicalId, priorProperties.toString());
    }

    private ProvisionContext context(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNode(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.resolve(any())).thenAnswer(call -> {
            JsonNode node = call.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        return new ProvisionContext(engine, "us-east-1", "000000000000", "ses-stack", priorPhysicalId);
    }

    private JsonNode props(String json) throws Exception {
        return mapper.readTree(json);
    }
}
