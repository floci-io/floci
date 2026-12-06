package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NoAuthOperationsTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "AWSCognitoIdentityProviderService.InitiateAuth",
            "AWSCognitoIdentityProviderService.GetUser",
            "AWSCognitoIdentityProviderService.ListUserSessions",
            "AWSCognitoIdentityService.GetId"})
    void aTargetBotocoreMarksNoAuthIsServedUnsigned(String target) {
        assertTrue(NoAuthOperations.target(target));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            // Cognito's administrator operations are signed.
            "AWSCognitoIdentityProviderService.AdminInitiateAuth",
            // SSO Admin's JSON target: the SSO portal's unsigned operations are REST, so none is opened here.
            "SWBExternalService.ListInstances",
            "SWBExternalService.ListAccounts",
            // An operation name alone, or a prefix alone, names nothing.
            "InitiateAuth",
            "AWSCognitoIdentityProviderService",
            "AWSCognitoIdentityProviderService.",
            // The prefix must be the whole of what precedes the operation.
            "XAWSCognitoIdentityProviderService.InitiateAuth"})
    void aTargetBotocoreSignsIsNot(String target) {
        assertFalse(NoAuthOperations.target(target));
    }

    @Test
    void aQueryOperationIsServedUnsignedByItsNameAlone() {
        assertTrue(NoAuthOperations.query("AssumeRoleWithWebIdentity"));
        assertTrue(NoAuthOperations.query("AssumeRoleWithSAML"));
        // IAM's GetUser is signed, though Cognito's operation of the same name is not.
        assertFalse(NoAuthOperations.query("GetUser"));
        assertFalse(NoAuthOperations.query("AssumeRole"));
        assertFalse(NoAuthOperations.query(null));
    }

    @Test
    void theRestOperationsTheFileAlsoListsAreNotRead() throws IOException {
        NoAuthOperations.Table table = NoAuthOperations.parse(json("""
                {"targets": {"PoolService": ["SignIn"]}, "query": [], "rest": {"portal": ["ListAccounts"]}}"""));
        assertEquals(new NoAuthOperations.Table(Map.of("PoolService", Set.of("SignIn")), Set.of()), table);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"targets\": {}, \"query\": []}",
            "{\"targets\": {\"PoolService\": \"SignIn\"}, \"query\": []}",
            "{\"targets\": {\"PoolService\": [\"SignIn\"]}}"})
    void aMalformedFileFailsToLoad(String document) {
        assertThrows(IllegalStateException.class, () -> NoAuthOperations.parse(json(document)));
    }

    private static InputStream json(String document) {
        return new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8));
    }
}
