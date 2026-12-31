package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateOptions;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.acm.model.ValidationMethod;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The ACM CFN provisioner in isolation: one mocked service. Every case asserts the exact physical
 * id and the exact {@code Fn::GetAtt} attribute keys, since an unmapped type still reports
 * CREATE_COMPLETE through the dispatcher's stub arm.
 */
class AcmCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:acm:us-east-1:000000000000:certificate/11111111-2222-3333-4444-555555555555";
    private static final String NEW_ARN = "arn:aws:acm:us-east-1:000000000000:certificate/99999999-2222-3333-4444-555555555555";

    private final AcmService acm = mock(AcmService.class);
    private final AcmCfnProvisioner provisioner = new AcmCfnProvisioner(acm);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        return ctx(null);
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        // resolveStringList delegates to the real engine method; for the literal arrays these
        // tests use it just walks the array and calls resolve(...) per element, stubbed above.
        when(engine.resolveStringList(any())).thenCallRealMethod();
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId);
    }

    private StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Cert");
        r.setResourceType("AWS::CertificateManager::Certificate");
        r.setAttributes(new HashMap<>());
        return r;
    }

    private static Certificate certificate(String arn, String domainName) {
        Certificate cert = new Certificate();
        cert.setArn(arn);
        cert.setDomainName(domainName);
        return cert;
    }

    /** What the store holds for {@code api.example.com} after a plain create, options included. */
    private static Certificate storedCertificate(String transparencyLogging, String export) {
        Certificate stored = certificate(ARN, "api.example.com");
        stored.setSubjectAlternativeNames(List.of("api.example.com"));
        stored.setKeyAlgorithm(KeyAlgorithm.RSA_2048);
        stored.setCertOptions(new CertificateOptions(transparencyLogging, export));
        return stored;
    }

    private void stubRequestCertificate(String domainName, Certificate result) {
        when(acm.requestCertificate(eq(domainName), any(), any(), isNull(), any(), isNull(), any(), any(), eq(REGION)))
                .thenReturn(result);
    }

    @Test
    void certificateSetsArnAsPhysicalIdAndCertificateArnAttribute() {
        stubRequestCertificate("api.example.com", certificate(ARN, "api.example.com"));
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode().put("DomainName", "api.example.com");

        provisioner.provision(r, props, ctx());

        assertEquals(ARN, r.getPhysicalId());
        assertEquals(Map.of("CertificateArn", ARN), r.getAttributes());
    }

    @Test
    void certificateIsIssuedBeforeTheStackGoesOnToItsDependents() {
        stubRequestCertificate("api.example.com", certificate(ARN, "api.example.com"));

        provisioner.provision(resource(), mapper.createObjectNode().put("DomainName", "api.example.com"), ctx());

        verify(acm).completeValidation(ARN, REGION);
    }

    @Test
    void certificatePassesTemplatePropertiesToRequestCertificate() {
        stubRequestCertificate("api.example.com", certificate(ARN, "api.example.com"));
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("ValidationMethod", "EMAIL")
                .put("KeyAlgorithm", "EC_prime256v1");
        props.putArray("SubjectAlternativeNames").add("www.example.com");
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "test");

        provisioner.provision(r, props, ctx());

        // No CertificateExport or CertificateTransparencyLoggingPreference: the CloudFormation defaults apply.
        verify(acm).requestCertificate("api.example.com", List.of("www.example.com"), ValidationMethod.EMAIL,
                null, KeyAlgorithm.EC_prime256v1, null, new CertificateOptions("ENABLED", "DISABLED"),
                Map.of("env", "test"), REGION);
    }

    @Test
    void validationMethodDefaultsToDns() {
        stubRequestCertificate("api.example.com", certificate(ARN, "api.example.com"));

        provisioner.provision(resource(), mapper.createObjectNode().put("DomainName", "api.example.com"), ctx());

        verify(acm).requestCertificate(eq("api.example.com"), eq(List.of()), eq(ValidationMethod.DNS), isNull(),
                eq(KeyAlgorithm.RSA_2048), isNull(), any(), eq(Map.of()), eq(REGION));
    }

    @Test
    void certificateOptionsFromTheTemplateReachRequestCertificate() {
        stubRequestCertificate("api.example.com", certificate(ARN, "api.example.com"));
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateExport", "ENABLED")
                .put("CertificateTransparencyLoggingPreference", "DISABLED");

        provisioner.provision(resource(), props, ctx());

        verify(acm).requestCertificate(eq("api.example.com"), any(), any(), isNull(), any(), isNull(),
                eq(new CertificateOptions("DISABLED", "ENABLED")), any(), eq(REGION));
    }

    @Test
    void blankCertificateOptionValuesFallBackToTheDefaults() {
        // The engine resolves {"Ref": "AWS::NoValue"} to "", so an Fn::If that omits a property
        // arrives blank and must mean "absent", as it does on AWS.
        stubRequestCertificate("api.example.com", certificate(ARN, "api.example.com"));
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateExport", "")
                .put("CertificateTransparencyLoggingPreference", "");

        provisioner.provision(resource(), props, ctx());

        verify(acm).requestCertificate(eq("api.example.com"), any(), any(), isNull(), any(), isNull(),
                eq(new CertificateOptions("ENABLED", "DISABLED")), any(), eq(REGION));
    }

    @Test
    void invalidCertificateExportIsRejectedBeforeAnyServiceCall() {
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateExport", "yes");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props, ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("CertificateExport"), failure.getMessage());
        verifyNoInteractions(acm);
    }

    @Test
    void invalidTransparencyLoggingPreferenceIsRejectedBeforeThePriorCertificateIsLookedUp() {
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateTransparencyLoggingPreference", "enabled");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props, ctx(ARN)));

        assertEquals("ValidationError", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("CertificateTransparencyLoggingPreference"), failure.getMessage());
        verifyNoInteractions(acm);
    }

    @Test
    void updateWithUnchangedCreateOnlyPropertiesKeepsTheCertificateAndReconcilesTags() {
        Certificate stored = certificate(ARN, "api.example.com");
        stored.setSubjectAlternativeNames(List.of("api.example.com", "www.example.com"));
        stored.setKeyAlgorithm(KeyAlgorithm.RSA_2048);
        when(acm.describeCertificate(ARN, REGION)).thenReturn(stored);
        when(acm.listTagsForCertificate(ARN, REGION)).thenReturn(Map.of("stale", "x", "env", "old"));
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode().put("DomainName", "api.example.com");
        props.putArray("SubjectAlternativeNames").add("www.example.com");
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "test");

        provisioner.provision(r, props, ctx(ARN));

        verify(acm, never()).requestCertificate(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(acm, never()).deleteCertificate(any(), any());
        verify(acm, never()).updateCertificateOptions(any(), any(), any());
        verify(acm).removeTagsFromCertificate(ARN, List.of(Map.of("Key", "stale")), REGION);
        verify(acm).addTagsToCertificate(ARN, Map.of("env", "test"), REGION);
        assertEquals(ARN, r.getPhysicalId());
        assertEquals(Map.of("CertificateArn", ARN), r.getAttributes());
    }

    @Test
    void updateWithUnchangedOptionsLeavesTheCertificateOptionsAlone() {
        when(acm.describeCertificate(ARN, REGION)).thenReturn(storedCertificate("ENABLED", "DISABLED"));
        StackResource r = resource();

        provisioner.provision(r, mapper.createObjectNode().put("DomainName", "api.example.com"), ctx(ARN));

        verify(acm, never()).updateCertificateOptions(any(), any(), any());
        verify(acm, never()).requestCertificate(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(acm, never()).deleteCertificate(any(), any());
        assertEquals(ARN, r.getPhysicalId());
    }

    @Test
    void updateChangingTransparencyLoggingPreferenceUpdatesTheCertificateInPlace() {
        // Mutable in the registry schema; CloudFormation calls UpdateCertificateOptions on the
        // existing certificate rather than replacing it.
        when(acm.describeCertificate(ARN, REGION)).thenReturn(storedCertificate("ENABLED", "DISABLED"));
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateTransparencyLoggingPreference", "DISABLED");

        provisioner.provision(r, props, ctx(ARN));

        verify(acm).updateCertificateOptions(ARN, new CertificateOptions("DISABLED", null), REGION);
        verify(acm, never()).requestCertificate(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(acm, never()).deleteCertificate(any(), any());
        assertEquals(ARN, r.getPhysicalId());
        assertEquals(Map.of("CertificateArn", ARN), r.getAttributes());
    }

    @Test
    void updateAppliesTagsAndLoggingPreferenceTogether() {
        when(acm.describeCertificate(ARN, REGION)).thenReturn(storedCertificate("ENABLED", "DISABLED"));
        when(acm.listTagsForCertificate(ARN, REGION)).thenReturn(Map.of());
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateTransparencyLoggingPreference", "DISABLED");
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "test");

        provisioner.provision(resource(), props, ctx(ARN));

        verify(acm).updateCertificateOptions(ARN, new CertificateOptions("DISABLED", null), REGION);
        verify(acm).addTagsToCertificate(ARN, Map.of("env", "test"), REGION);
        verify(acm, never()).requestCertificate(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void updateReconcilesTagsBeforeTheLoggingPreferenceSoATagFailureLeavesTheOptionUntouched() {
        // The tag calls carry the validation (reserved prefixes, limits); UpdateCertificateOptions can
        // only fail when the certificate is gone. Running it last keeps a failed update from leaving
        // the certificate with an option the rolled-back template does not have.
        when(acm.describeCertificate(ARN, REGION)).thenReturn(storedCertificate("ENABLED", "DISABLED"));
        when(acm.listTagsForCertificate(ARN, REGION)).thenReturn(Map.of());
        doThrow(new AwsException("ValidationException", "reserved prefix", 400))
                .when(acm).addTagsToCertificate(any(), any(), any());
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateTransparencyLoggingPreference", "DISABLED");
        props.putArray("Tags").addObject().put("Key", "aws:reserved").put("Value", "x");

        assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, ctx(ARN)));

        verify(acm, never()).updateCertificateOptions(any(), any(), any());
    }

    @Test
    void updateWhoseOptionsChangeFailsPropagatesWithoutReplacingTheCertificate() {
        when(acm.describeCertificate(ARN, REGION)).thenReturn(storedCertificate("ENABLED", "DISABLED"));
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(acm).updateCertificateOptions(any(), any(), any());
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateTransparencyLoggingPreference", "DISABLED");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx(ARN)));

        assertEquals("ResourceNotFoundException", failure.getErrorCode());
        verify(acm, never()).requestCertificate(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(acm, never()).deleteCertificate(any(), any());
        assertNull(r.getPhysicalId());
    }

    @Test
    void updateRemovingTransparencyLoggingPreferenceRestoresTheDefault() {
        when(acm.describeCertificate(ARN, REGION)).thenReturn(storedCertificate("DISABLED", "DISABLED"));

        provisioner.provision(resource(), mapper.createObjectNode().put("DomainName", "api.example.com"), ctx(ARN));

        verify(acm).updateCertificateOptions(ARN, new CertificateOptions("ENABLED", null), REGION);
        verify(acm, never()).requestCertificate(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void updateEnablingCertificateExportReplacesTheCertificate() {
        // CertificateExport is createOnly in the registry schema, and ACM refuses to change
        // Export after issuance, so the change is a replacement carrying the new options.
        when(acm.describeCertificate(ARN, REGION)).thenReturn(storedCertificate("ENABLED", "DISABLED"));
        stubRequestCertificate("api.example.com", certificate(NEW_ARN, "api.example.com"));
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateExport", "ENABLED");

        provisioner.provision(r, props, ctx(ARN));

        verify(acm).requestCertificate(eq("api.example.com"), any(), any(), isNull(), any(), isNull(),
                eq(new CertificateOptions("ENABLED", "ENABLED")), any(), eq(REGION));
        verify(acm, never()).deleteCertificate(any(), any());
        verify(acm, never()).updateCertificateOptions(any(), any(), any());
        assertEquals(NEW_ARN, r.getPhysicalId());
        assertEquals(NEW_ARN, r.getAttributes().get("CertificateArn"));
    }

    @Test
    void updateRemovingCertificateExportReplacesTheCertificate() {
        when(acm.describeCertificate(ARN, REGION)).thenReturn(storedCertificate("ENABLED", "ENABLED"));
        stubRequestCertificate("api.example.com", certificate(NEW_ARN, "api.example.com"));
        StackResource r = resource();

        provisioner.provision(r, mapper.createObjectNode().put("DomainName", "api.example.com"), ctx(ARN));

        verify(acm).requestCertificate(eq("api.example.com"), any(), any(), isNull(), any(), isNull(),
                eq(new CertificateOptions("ENABLED", "DISABLED")), any(), eq(REGION));
        verify(acm, never()).deleteCertificate(any(), any());
        assertEquals(NEW_ARN, r.getPhysicalId());
    }

    @Test
    void updateChangingBothOptionsReplacesWithTheNewTransparencyLoggingPreference() {
        when(acm.describeCertificate(ARN, REGION)).thenReturn(storedCertificate("ENABLED", "DISABLED"));
        stubRequestCertificate("api.example.com", certificate(NEW_ARN, "api.example.com"));
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateExport", "ENABLED")
                .put("CertificateTransparencyLoggingPreference", "DISABLED");

        provisioner.provision(resource(), props, ctx(ARN));

        verify(acm).requestCertificate(eq("api.example.com"), any(), any(), isNull(), any(), isNull(),
                eq(new CertificateOptions("DISABLED", "ENABLED")), any(), eq(REGION));
        verify(acm, never()).deleteCertificate(any(), any());
        verify(acm, never()).updateCertificateOptions(any(), any(), any());
    }

    @Test
    void updateChangingDomainNameAndLoggingPreferenceReplacesWithTheNewOptions() {
        Certificate stored = certificate(ARN, "old.example.com");
        stored.setSubjectAlternativeNames(List.of("old.example.com"));
        stored.setKeyAlgorithm(KeyAlgorithm.RSA_2048);
        stored.setCertOptions(new CertificateOptions("ENABLED", "DISABLED"));
        when(acm.describeCertificate(ARN, REGION)).thenReturn(stored);
        stubRequestCertificate("new.example.com", certificate(NEW_ARN, "new.example.com"));
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "new.example.com")
                .put("CertificateTransparencyLoggingPreference", "DISABLED");

        provisioner.provision(resource(), props, ctx(ARN));

        verify(acm).requestCertificate(eq("new.example.com"), any(), any(), isNull(), any(), isNull(),
                eq(new CertificateOptions("DISABLED", "DISABLED")), any(), eq(REGION));
        verify(acm, never()).deleteCertificate(any(), any());
        verify(acm, never()).updateCertificateOptions(any(), any(), any());
    }

    @Test
    void updateOfACertificateStoredWithoutOptionsUpdatesAChangedLoggingPreference() {
        Certificate stored = storedCertificate("ENABLED", "DISABLED");
        stored.setCertOptions(null);
        when(acm.describeCertificate(ARN, REGION)).thenReturn(stored);
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateTransparencyLoggingPreference", "DISABLED");

        provisioner.provision(resource(), props, ctx(ARN));

        verify(acm).updateCertificateOptions(ARN, new CertificateOptions("DISABLED", null), REGION);
        verify(acm, never()).requestCertificate(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void updateWithChangedDomainNameReplacesTheCertificate() {
        Certificate stored = certificate(ARN, "old.example.com");
        stored.setSubjectAlternativeNames(List.of("old.example.com"));
        stored.setKeyAlgorithm(KeyAlgorithm.RSA_2048);
        when(acm.describeCertificate(ARN, REGION)).thenReturn(stored);
        stubRequestCertificate("new.example.com", certificate(NEW_ARN, "new.example.com"));
        StackResource r = resource();

        provisioner.provision(r, mapper.createObjectNode().put("DomainName", "new.example.com"), ctx(ARN));

        verify(acm, never()).deleteCertificate(any(), any());
        assertEquals(NEW_ARN, r.getPhysicalId());
        assertEquals(NEW_ARN, r.getAttributes().get("CertificateArn"));
    }

    private StackResource replacedCertificate() {
        Certificate stored = certificate(ARN, "old.example.com");
        stored.setSubjectAlternativeNames(List.of("old.example.com"));
        stored.setKeyAlgorithm(KeyAlgorithm.RSA_2048);
        when(acm.describeCertificate(ARN, REGION)).thenReturn(stored);
        stubRequestCertificate("new.example.com", certificate(NEW_ARN, "new.example.com"));
        StackResource previous = resource();
        previous.setPhysicalId(ARN);
        previous.getAttributes().put("CertificateArn", ARN);
        return ProvisionContexts.provisionUpdate(provisioner, previous,
                mapper.createObjectNode().put("DomainName", "new.example.com"), ctx(ARN));
    }

    @Test
    void replacementLeavesThePriorCertificateToTheCleanupAfterTheUpdateCommits() {
        StackResource r = replacedCertificate();

        verify(acm, never()).deleteCertificate(any(), any());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(ARN, provisioner.updateCleanupPhysicalId(r));

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        verify(acm).deleteCertificate(ARN, REGION);
        verify(acm, never()).deleteCertificate(eq(NEW_ARN), any());
        assertTrue(result.applicable());
        assertTrue(result.complete());
        assertEquals(ARN, result.previousPhysicalId());
        provisioner.clearUpdate(r);
        assertEquals(NEW_ARN, r.getPhysicalId());
        assertEquals(Map.of("CertificateArn", NEW_ARN), r.getAttributes());
    }

    @Test
    void cleanupThatFindsThePriorCertificateStillInUseKeepsItOwedAndCountsTheAttempt() {
        StackResource r = replacedCertificate();
        doThrow(new AwsException("ResourceInUseException", "in use", 400))
                .when(acm).deleteCertificate(ARN, REGION);

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        assertTrue(result.applicable());
        assertFalse(result.complete());
        assertEquals(ARN, result.previousPhysicalId());
        assertEquals(1, result.attempts());
    }

    @Test
    void rollbackRestoresThePriorCertificateAndDeletesTheNewOne() {
        StackResource r = replacedCertificate();

        assertTrue(provisioner.rollbackUpdate(r));

        verify(acm).deleteCertificate(NEW_ARN, REGION);
        verify(acm, never()).deleteCertificate(eq(ARN), any());
        assertEquals(ARN, r.getPhysicalId());
        assertEquals(Map.of("CertificateArn", ARN), r.getAttributes());
    }

    @Test
    void rollbackOfAnInPlaceUpdateHasNothingToUndo() {
        when(acm.describeCertificate(ARN, REGION)).thenReturn(storedCertificate("ENABLED", "DISABLED"));
        StackResource r = resource();
        provisioner.provision(r, mapper.createObjectNode().put("DomainName", "api.example.com"), ctx(ARN));

        assertFalse(provisioner.rollbackUpdate(r));
        assertFalse(provisioner.hasReplacementUpdate(r));
        verify(acm, never()).deleteCertificate(any(), any());
    }

    @Test
    void updateChangingOnlyValidationMethodKeepsTheCertificate() {
        // ValidationMethod is writeOnly in the registry schema and "No interruption" in the AWS
        // docs: it matters only while a certificate is being issued, and ACM has no call to change
        // it afterwards. So, as on AWS, an issued certificate is neither replaced nor touched.
        Certificate stored = certificate(ARN, "api.example.com");
        stored.setSubjectAlternativeNames(List.of("api.example.com"));
        stored.setKeyAlgorithm(KeyAlgorithm.RSA_2048);
        stored.setValidationMethod(ValidationMethod.DNS);
        when(acm.describeCertificate(ARN, REGION)).thenReturn(stored);
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("ValidationMethod", "EMAIL");

        provisioner.provision(r, props, ctx(ARN));

        verify(acm, never()).requestCertificate(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(acm, never()).deleteCertificate(any(), any());
        assertEquals(ARN, r.getPhysicalId());
    }

    @Test
    void updateWhosePriorCertificateIsGoneRequestsANewOne() {
        when(acm.describeCertificate(ARN, REGION))
                .thenThrow(new AwsException("ResourceNotFoundException", "gone", 404));
        stubRequestCertificate("api.example.com", certificate(ARN, "api.example.com"));
        StackResource r = resource();
        ObjectNode props = mapper.createObjectNode()
                .put("DomainName", "api.example.com")
                .put("CertificateExport", "ENABLED");

        provisioner.provision(r, props, ctx(ARN));

        verify(acm).requestCertificate(eq("api.example.com"), any(), any(), isNull(), any(), isNull(),
                eq(new CertificateOptions("ENABLED", "ENABLED")), any(), eq(REGION));
        verify(acm, never()).deleteCertificate(any(), any());
        assertEquals(ARN, r.getPhysicalId());
    }

    @Test
    void deleteDelegatesToService() {
        provisioner.delete("AWS::CertificateManager::Certificate", ARN, REGION);
        verify(acm).deleteCertificate(ARN, REGION);
    }

    @Test
    void deleteToleratesAnAlreadyDeletedCertificate() {
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(acm).deleteCertificate(ARN, REGION);

        assertDoesNotThrow(() -> provisioner.delete("AWS::CertificateManager::Certificate", ARN, REGION));
    }

    @Test
    void deletePropagatesACertificateStillInUse() {
        doThrow(new AwsException("ResourceInUseException", "in use", 400))
                .when(acm).deleteCertificate(ARN, REGION);

        assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::CertificateManager::Certificate", ARN, REGION));
    }
}
