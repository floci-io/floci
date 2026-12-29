package io.floci.aws.core.common;

import io.floci.aws.core.common.CrossAccountPassRoles.Answer;
import io.floci.aws.core.common.CrossAccountPassRoles.Kind;
import io.floci.aws.core.common.CrossAccountPassRoles.Passed;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrossAccountPassRolesTest {

    private static final String ACCOUNT = "000000000000";

    @Test
    void everyOperationTheTableRefusesARoleOfPassesOneTheTableOfPassedRolesReads() {
        assertFalse(CrossAccountPassRoles.table(Passed.ROLE).isEmpty());
        CrossAccountPassRoles.table(Passed.ROLE).keySet().forEach(operation ->
                assertNotNull(PassedRoleMembers.of(operation), operation));
    }

    @Test
    void everyOperationTheTableRefusesAConnectorOfNamesOneTheTableOfPassedConnectorsReads() {
        Map<String, Answer> table = CrossAccountPassRoles.table(Passed.NETWORK_CONNECTOR);
        assertFalse(table.isEmpty());
        table.keySet().forEach(operation -> assertTrue(PassedNetworkConnectors.table().containsKey(operation),
                operation));
        Answer revision = table.get("lambda:CreateWebFunctionRevision");
        assertEquals(new Answer("AccessDeniedException", 403,
                "Cross-account pass lambda-network-connector is not allowed.", Set.of(Kind.ANOTHER_ACCOUNT), true),
                revision);
        assertTrue(CrossAccountPassRoles.reads("lambda:CreateWebFunctionRevision"));
        assertFalse(CrossAccountPassRoles.reads("lambda:GetWebFunction"));
        assertFalse(CrossAccountPassRoles.reads(null));
    }

    @Test
    void theTableRefusesBothKindsOfValueAndHoldsAnOrderedRefusalWithItsStatus() {
        Map<String, Answer> table = CrossAccountPassRoles.table(Passed.ROLE);
        assertTrue(table.values().stream().anyMatch(answer -> answer.refuses().contains(Kind.ANOTHER_ACCOUNT)));
        assertTrue(table.values().stream().anyMatch(answer -> answer.refuses().contains(Kind.NOT_AN_ARN)));
        assertTrue(table.values().stream().anyMatch(Answer::ordered));
        table.values().stream().filter(Answer::ordered).forEach(answer -> assertNotNull(answer.status()));
    }

    @Test
    void aValueIsReadAsAnotherAccountsArnAsNoArnOrAsOneOfTheCallersAccount() {
        assertEquals(Kind.NOT_AN_ARN, CrossAccountPassRoles.kind("service-role", ACCOUNT));
        assertEquals(Kind.NOT_AN_ARN, CrossAccountPassRoles.kind("arn:aws:iam:role/r", ACCOUNT));
        assertEquals(Kind.ANOTHER_ACCOUNT, CrossAccountPassRoles.kind("arn:aws:iam::111122223333:role/r", ACCOUNT));
        assertEquals(Kind.ANOTHER_ACCOUNT, CrossAccountPassRoles.kind("arn:aws:iam:::role/r", ACCOUNT));
        assertNull(CrossAccountPassRoles.kind("arn:aws:iam::" + ACCOUNT + ":role/r", ACCOUNT));
        assertNull(CrossAccountPassRoles.kind("arn:aws-cn:iam::" + ACCOUNT + ":role/r", ACCOUNT));
    }

    @Test
    void anOperationRefusesOnlyTheKindsOfValueTheTableGivesIt() {
        String anotherAccountOnly = operationRefusing(Set.of(Kind.ANOTHER_ACCOUNT));
        String role = "arn:aws:iam::111122223333:role/r";
        assertTrue(CrossAccountPassRoles.refuses(Passed.ROLE, anotherAccountOnly, role, ACCOUNT));
        assertFalse(CrossAccountPassRoles.refuses(Passed.ROLE, anotherAccountOnly, "service-role", ACCOUNT));
        assertFalse(CrossAccountPassRoles.refuses(Passed.ROLE, anotherAccountOnly,
                "arn:aws:iam::" + ACCOUNT + ":role/r", ACCOUNT));
        assertFalse(CrossAccountPassRoles.refuses(Passed.ROLE, null, role, ACCOUNT));
        String connector = "arn:aws:lambda:us-east-1:111122223333:network-connector:nc-1:1";
        assertTrue(CrossAccountPassRoles.refuses(Passed.NETWORK_CONNECTOR, "lambda:CreateWebFunctionRevision",
                connector, ACCOUNT));
        assertFalse(CrossAccountPassRoles.refuses(Passed.NETWORK_CONNECTOR, "lambda:CreateWebFunctionRevision",
                "not-an-arn", ACCOUNT));
        assertFalse(CrossAccountPassRoles.refuses(Passed.NETWORK_CONNECTOR, "lambda:CreateWebFunctionRevision",
                "arn:aws:lambda:us-east-1:" + ACCOUNT + ":network-connector:nc-1:1", ACCOUNT));
    }

    @Test
    void anEntryNoValueOfIsReadIsSkippedAndOneWithoutACodeStopsTheRead() throws IOException {
        Map<Passed, Map<String, Answer>> read = CrossAccountPassRoles.parse(json("""
                {"operations":{
                  "example:Refused":{"code":"AccessDeniedException","status":403,"message":"m","refuses":["notAnArn"],
                    "order":"first"},
                  "example:Unread":{"code":"AccessDeniedException","status":403,"message":"m","refuses":[]}},
                 "networkConnectors":{
                  "example:Connected":{"code":"C","status":403,"message":"n","refuses":["anotherAccount"]}}}"""));

        assertEquals(Map.of("example:Refused",
                new Answer("AccessDeniedException", 403, "m", Set.of(Kind.NOT_AN_ARN), true)), read.get(Passed.ROLE));
        assertEquals(Map.of("example:Connected", new Answer("C", 403, "n", Set.of(Kind.ANOTHER_ACCOUNT), false)),
                read.get(Passed.NETWORK_CONNECTOR));
        assertThrows(IllegalStateException.class, () -> CrossAccountPassRoles.parse(json("""
                {"operations":{"example:Refused":{"message":"m","refuses":["anotherAccount"]}},
                 "networkConnectors":{}}""")));
        assertThrows(IllegalStateException.class, () -> CrossAccountPassRoles.parse(json("""
                {"operations":{"example:Refused":{"code":"C","message":"m","refuses":["somethingElse"]}},
                 "networkConnectors":{}}""")));
        assertThrows(IllegalStateException.class, () -> CrossAccountPassRoles.parse(json("""
                {"operations":{"example:Refused":{"code":"C","message":"m","refuses":["notAnArn"]}}}""")));
        // A refusal its service raises after checks of its own has no request's protocol to take a status from.
        assertThrows(IllegalStateException.class, () -> CrossAccountPassRoles.parse(json("""
                {"operations":{"example:Refused":{"code":"C","message":"m","refuses":["notAnArn"],"order":"first"}},
                 "networkConnectors":{}}""")));
    }

    // Catches: a refusal its service raises after checks of its own given only to a request its filter saw, so a
    // stack's provisioner or a state machine's task calling the service passes another account's role.
    @Test
    void anOrderedRefusalIsTheTablesAnswerForAValueOfAnotherAccountWhoeverCalls() {
        Map.Entry<String, Answer> entry = CrossAccountPassRoles.table(Passed.ROLE).entrySet().stream()
                .filter(each -> each.getValue().ordered()).findFirst().orElseThrow();
        String[] operation = entry.getKey().split(":", 2);
        String foreign = "arn:aws:iam::999999999999:role/r";

        Optional<CrossAccountPassRoles.Refusal> refused = CrossAccountPassRoles.ordered(Passed.ROLE, operation[0],
                operation[1], foreign, ACCOUNT);
        assertEquals(Optional.of(new CrossAccountPassRoles.Refusal(entry.getValue().code(), entry.getValue().message(),
                entry.getValue().status())), refused);
        AwsException raised = refused.orElseThrow().exception();
        assertEquals(entry.getValue().code(), raised.getErrorCode());
        assertEquals(entry.getValue().status().intValue(), raised.getHttpStatus());
        assertEquals(Optional.empty(), CrossAccountPassRoles.ordered(Passed.ROLE, operation[0], operation[1],
                "arn:aws:iam::" + ACCOUNT + ":role/r", ACCOUNT));
        assertEquals(Optional.empty(), CrossAccountPassRoles.ordered(Passed.ROLE, operation[0], operation[1], null,
                ACCOUNT));
        // An operation its filter refuses at the request, before any check of its own, is not the service's to raise.
        String[] unordered = CrossAccountPassRoles.table(Passed.ROLE).entrySet().stream()
                .filter(each -> !each.getValue().ordered()).findFirst().orElseThrow().getKey().split(":", 2);
        assertEquals(Optional.empty(), CrossAccountPassRoles.ordered(Passed.ROLE, unordered[0], unordered[1], foreign,
                ACCOUNT));
    }

    private static String operationRefusing(Set<Kind> kinds) {
        return CrossAccountPassRoles.table(Passed.ROLE).entrySet().stream()
                .filter(entry -> entry.getValue().refuses().equals(kinds))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
    }

    private static ByteArrayInputStream json(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
