package io.floci.aws.core.common;

import io.floci.aws.core.common.RequestShapeCheck.ByPosition;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The walk every service's request check shares, with a message per point so each test shows
 * where the walk refused. The services' own tests pin their measured wording.
 */
class RequestShapeCheckTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final RequestShapeModel MODEL = parse("""
            {
              "operations": {"Put": "Request"},
              "shapes": {
                "Request": {"type": "structure", "members": {
                  "Name": "Text", "Count": "Number", "On": "Flag", "Data": "Bytes", "When": "Time", "Rate": "Fraction",
                  "Nested": "Request", "Items": "Requests", "Names": "Texts", "Labels": "Labelled", "Blobs": "Blobs"}},
                "Requests": {"type": "list", "member": "Request"},
                "Texts": {"type": "list", "member": "Text"},
                "Blobs": {"type": "list", "member": "Bytes"},
                "Labelled": {"type": "map", "value": "Request"},
                "Text": {"type": "string"},
                "Number": {"type": "integer"},
                "Flag": {"type": "boolean"},
                "Bytes": {"type": "blob"},
                "Time": {"type": "timestamp"},
                "Fraction": {"type": "double"}
              }
            }
            """);

    private static final RequestShapeCheck.Messages MESSAGES = new RequestShapeCheck.Messages("Refused",
            "object", "list", new ByPosition("structure member", "structure element"),
            new ByPosition("list member", "list element"), new ByPosition("map member", "map element"),
            "%s as %s", true, "boolean text", "blob", Set.of("string", "integer", "boolean", "blob"));

    @Test
    void nullsAndUnknownMembersPass() {
        assertAccepted("{\"Name\": null, \"Nested\": null, \"Items\": [null], \"Other\": [1, {}]}");
    }

    @Test
    void aContainerOfTheWrongKindNamesWhereItWasRead() {
        assertRefused("{\"Nested\": 5}", "structure member");
        assertRefused("{\"Items\": [5]}", "structure element");
        assertRefused("{\"Labels\": {\"a\": 5}}", "structure element");
        assertRefused("{\"Nested\": []}", "list");
        assertRefused("{\"Items\": 5}", "list member");
        assertRefused("{\"Items\": {}}", "object");
        assertRefused("{\"Labels\": 5}", "map member");
        assertRefused("{\"Labels\": []}", "list");
    }

    @Test
    void aScalarOfTheWrongKindIsNamedByItsToken() {
        assertRefused("{\"Name\": 5}", "NUMBER_VALUE as String");
        assertRefused("{\"Name\": 5.5}", "DECIMAL_VALUE as String");
        assertRefused("{\"Name\": true}", "TRUE_VALUE as String");
        assertRefused("{\"Count\": \"5\"}", "STRING_VALUE as Integer");
        assertRefused("{\"On\": 0}", "NUMBER_VALUE as Boolean");
        assertRefused("{\"Name\": {}}", "object");
        assertRefused("{\"Names\": [[\"a\"]]}", "list");
        assertRefused("{\"Data\": 5}", "blob");
    }

    @Test
    void aBooleanReadsTrueOrFalseTextInAnyCase() {
        assertAccepted("{\"On\": \"TRUE\", \"Nested\": {\"On\": \"false\"}}");
        assertRefused("{\"On\": \"yes\"}", "boolean text");
    }

    @Test
    void aScalarTypeTheServiceWasNotMeasuredOnPasses() {
        assertAccepted("{\"When\": \"not a number\", \"Nested\": {\"When\": {}}}");
    }

    /**
     * A service whose handler answers an operation its model lacks checks only the ones it has, with the unmeasured
     * wording; a whole-body check takes an operation the model lacks as Floci's wiring defect.
     */
    @Test
    void onlyAnOperationTheModelHasIsCheckedWhereTheHandlerAnswersTheRest() throws Exception {
        RequestShapeCheck.Operations shapes = new RequestShapeCheck.Operations("aws/codebuild-request-shapes.json",
                "CodeBuild request shapes", RequestShapeCheck.UNMEASURED_WORDING);
        JsonNode privileged = MAPPER.readTree("{\"environment\": {\"privilegedMode\": 1}}");

        AwsException refused = assertThrows(AwsException.class, () -> shapes.checkKnown("CreateProject", privileged));
        assertEquals("SerializationException", refused.getErrorCode());
        assertEquals("NUMBER_VALUE can not be converted to a Boolean", refused.getMessage());
        assertEquals("Start of list found where not expected", assertThrows(AwsException.class,
                () -> shapes.checkKnown("CreateProject", MAPPER.readTree("{\"environment\": []}"))).getMessage());
        assertDoesNotThrow(() -> shapes.checkKnown("NotAnOperation", privileged));
        assertEquals("InternalFailure", assertThrows(AwsException.class,
                () -> shapes.check("NotAnOperation", privileged)).getErrorCode());
    }

    @Test
    void aMessageLeftOutAnswersWithTheCodeAlone() {
        RequestShapeCheck.Messages silent = new RequestShapeCheck.Messages("Refused", "object", null,
                ByPosition.same("structure"), ByPosition.same("list"), ByPosition.same("map"), "%s as %s", false,
                "boolean text", null, Set.of("string", "blob"));
        AwsException e = assertThrows(AwsException.class,
                () -> RequestShapeCheck.check(MODEL, "Request", MAPPER.readTree("{\"Nested\": []}"), silent));
        assertEquals("Refused", e.getErrorCode());
        assertNull(e.getMessage());
        AwsException blob = assertThrows(AwsException.class,
                () -> RequestShapeCheck.check(MODEL, "Request", MAPPER.readTree("{\"Data\": 5}"), silent));
        assertEquals("NUMBER_VALUE as Blob", blob.getMessage());
    }

    @Test
    void aBlobSentAsTextGoesThroughTheServicesOwnCheckInBodyOrder() {
        RequestShapeCheck.Messages checked = new RequestShapeCheck.Messages("Refused", "object", "list",
                ByPosition.same("structure"), ByPosition.same("list"), ByPosition.same("map"), "%s as %s", false,
                "boolean text", "blob", Set.of("string", "blob"), Map.of(), Map.of(), false, text -> {
                    if (!text.startsWith("ok")) {
                        throw new AwsException("Refused", "blob text " + text, 400);
                    }
                    return text;
                });
        assertAccepted("{\"Data\": \"ok\", \"Items\": [{\"Data\": \"ok too\"}]}", checked);
        assertRefused("{\"Items\": [{\"Data\": \"ok\"}, {\"Data\": \"bad\"}]}", checked, "blob text bad");
        assertRefused("{\"Name\": 5, \"Data\": \"bad\"}", checked, "NUMBER_VALUE as String");
        assertRefused("{\"Data\": \"bad\", \"Name\": 5}", checked, "blob text bad");
        assertAccepted("{\"Data\": \"bad\"}");
    }

    @Test
    void theTextABlobHookReturnsIsReadInPlaceOfTheBlob() throws Exception {
        for (boolean sortedMembers : List.of(false, true)) {
            RequestShapeCheck.Messages rewriting = new RequestShapeCheck.Messages("Refused", "object", "list",
                    ByPosition.same("structure"), ByPosition.same("list"), ByPosition.same("map"), "%s as %s", false,
                    "boolean text", "blob", Set.of("string", "blob"), Map.of(), Map.of(), sortedMembers,
                    text -> text.endsWith("=") ? text : text + "=");
            JsonNode body = MAPPER.readTree("{\"Data\": \"a\", \"Name\": \"n\", \"Items\": [{\"Data\": \"b=\"}, "
                    + "{\"Data\": \"c\"}], \"Labels\": {\"x\": {\"Data\": \"d\"}}, \"Blobs\": [\"e\", \"f=\"]}");
            RequestShapeCheck.check(MODEL, "Request", body, rewriting);
            assertEquals(MAPPER.readTree("{\"Data\": \"a=\", \"Name\": \"n\", \"Items\": [{\"Data\": \"b=\"}, "
                    + "{\"Data\": \"c=\"}], \"Labels\": {\"x\": {\"Data\": \"d=\"}}, \"Blobs\": [\"e=\", \"f=\"]}"), body);
            assertEquals(List.of("Data", "Name", "Items", "Labels", "Blobs"), List.copyOf(body.propertyNames()));
        }
    }

    @Test
    void aScalarNameReplacesTheTokenItIsGivenForAndOnlyThatToken() {
        RequestShapeCheck.Messages named = new RequestShapeCheck.Messages("Refused", "object", "list",
                ByPosition.same("structure"), ByPosition.same("list"), ByPosition.same("map"), "%s as %s", true,
                "boolean text", "blob", Set.of("string", "integer"),
                Map.of("NUMBER_VALUE", "a number", "TRUE_VALUE", "a boolean"), Map.of(), false);
        assertRefused("{\"Name\": 5}", named, "a number as String");
        assertRefused("{\"Name\": true}", named, "a boolean as String");
        assertRefused("{\"Name\": 5.5}", named, "DECIMAL_VALUE as String");
        assertRefused("{\"Name\": false}", named, "FALSE_VALUE as String");
        assertRefused("{\"Count\": \"5\"}", named, "STRING_VALUE as Integer");
    }

    @Test
    void aTypeWithItsOwnWordingReplacesTheConversionForThatTypeOnly() {
        RequestShapeCheck.Messages worded = new RequestShapeCheck.Messages("Refused", "object", "list",
                ByPosition.same("structure"), ByPosition.same("list"), ByPosition.same("map"), "%s as %s", false,
                "boolean text", "blob", Set.of("string", "integer", "double"), Map.of("TRUE_VALUE", "a boolean"),
                Map.of("double", "%s is no %s here", "integer", "%s is not a count"), false);
        assertRefused("{\"Rate\": \"5.5\"}", worded, "STRING_VALUE is no Double here");
        assertRefused("{\"Rate\": true}", worded, "a boolean is no Double here");
        assertRefused("{\"Count\": \"5\"}", worded, "STRING_VALUE is not a count");
        assertRefused("{\"Name\": 5}", worded, "NUMBER_VALUE as String");
        assertAccepted("{\"Rate\": 5.5, \"Count\": 1.5}", worded);
    }

    @Test
    void sortedMembersReportTheFirstBadMemberInNameOrderRatherThanBodyOrder() {
        RequestShapeCheck.Messages sorted = new RequestShapeCheck.Messages("Refused", "object", "list",
                new ByPosition("structure member", "structure element"), new ByPosition("list member", "list element"),
                new ByPosition("map member", "map element"), "%s as %s", true, "boolean text", "blob",
                Set.of("string", "integer", "boolean", "blob"), Map.of(), Map.of(), true);
        String body = "{\"Name\": 5, \"Count\": \"5\"}";
        assertRefused(body, "NUMBER_VALUE as String");
        assertRefused(body, sorted, "STRING_VALUE as Integer");
        String nested = "{\"Nested\": {\"Name\": 5, \"Count\": \"5\"}, \"Items\": [{\"On\": 0, \"Data\": 5}]}";
        assertRefused(nested, "NUMBER_VALUE as String");
        assertRefused(nested, sorted, "blob");
    }

    @Test
    void sortedMembersReadAMapsEntriesInKeyOrderAndAListInItsOwnOrder() {
        RequestShapeCheck.Messages sorted = new RequestShapeCheck.Messages("Refused", "object", "list",
                ByPosition.same("structure"), ByPosition.same("list"), ByPosition.same("map"), "%s as %s", true,
                "boolean text", "blob", Set.of("string", "integer"), Map.of(), Map.of(), true);
        String map = "{\"Labels\": {\"z\": {\"Name\": 5}, \"a\": {\"Count\": \"5\"}}}";
        assertRefused(map, "NUMBER_VALUE as String");
        assertRefused(map, sorted, "STRING_VALUE as Integer");
        String list = "{\"Names\": [true, 5]}";
        assertRefused(list, "TRUE_VALUE as String");
        assertRefused(list, sorted, "TRUE_VALUE as String");
    }

    @Test
    void operationsWalkTheInputShapeOfAKnownOperation() throws Exception {
        RequestShapeCheck.Operations operations =
                new RequestShapeCheck.Operations("aws/fixture-request-shapes.json", "fixture request shapes", MESSAGES);
        AwsException e = assertThrows(AwsException.class,
                () -> operations.check(MODEL, "Put", MAPPER.readTree("{\"Name\": 5}")));
        assertEquals("Refused", e.getErrorCode());
        assertEquals("NUMBER_VALUE as String", e.getMessage());
        operations.check(MODEL, "Put", MAPPER.readTree("{\"Name\": \"n\"}"));
    }

    @Test
    void operationsAnswerAnUnknownOperationAsAnInternalFailure() {
        RequestShapeCheck.Operations operations =
                new RequestShapeCheck.Operations("aws/fixture-request-shapes.json", "fixture request shapes", MESSAGES);
        AwsException e = assertThrows(AwsException.class,
                () -> operations.check(MODEL, "NoSuchOperation", MAPPER.readTree("{}")));
        assertEquals("InternalFailure", e.getErrorCode());
        assertEquals(500, e.getHttpStatus());
        assertEquals("The request processing has failed because of an unknown error.", e.getMessage());
    }

    @Test
    void operationsLoadTheVendoredModelOnFirstCheckNotWhenBuilt() {
        RequestShapeCheck.Operations missing =
                new RequestShapeCheck.Operations("aws/no-such-request-shapes.json", "missing request shapes", MESSAGES);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> missing.check("Put", MAPPER.readTree("{}")));
        assertEquals("missing request shapes resource not found: aws/no-such-request-shapes.json", e.getMessage());
    }

    private static void assertRefused(String body, String message) {
        assertRefused(body, MESSAGES, message);
    }

    private static void assertRefused(String body, RequestShapeCheck.Messages messages, String message) {
        AwsException e = assertThrows(AwsException.class,
                () -> RequestShapeCheck.check(MODEL, "Request", MAPPER.readTree(body), messages), body);
        assertEquals("Refused", e.getErrorCode(), body);
        assertEquals(400, e.getHttpStatus(), body);
        assertEquals(message, e.getMessage(), body);
    }

    private static void assertAccepted(String body) {
        assertAccepted(body, MESSAGES);
    }

    private static void assertAccepted(String body, RequestShapeCheck.Messages messages) {
        assertDoesNotThrow(() -> RequestShapeCheck.check(MODEL, "Request", MAPPER.readTree(body), messages), body);
    }

    private static RequestShapeModel parse(String json) {
        try {
            return RequestShapeModel.parse(MAPPER.readTree(json));
        } catch (JacksonException e) {
            throw new IllegalArgumentException(json, e);
        }
    }
}
