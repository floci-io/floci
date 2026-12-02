package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ses.model.CustomVerificationEmailTemplate;
import io.floci.aws.services.ses.model.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the helpers shared by the SES v2 controllers. Each helper's
 * accept / reject split and its wording were previously pinned only through the controller
 * integration tests; these pin them directly so the controllers can move without re-proving them.
 */
class SesV2JsonTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static AwsException assertAws(String code, int status, Executable call) {
        AwsException e = assertThrows(AwsException.class, call);
        assertEquals(code, e.getErrorCode());
        assertEquals(status, e.getHttpStatus());
        return e;
    }

    @Test
    void remapV1Exception_mapsEachV1FamilyAndPassesOthersThrough() {
        AwsException bad = SesV2Json.remapV1Exception(
                new AwsException("InvalidParameterValue", "m", 400));
        assertEquals("BadRequestException", bad.getErrorCode());
        assertEquals("m", bad.getMessage());
        assertEquals(400, bad.getHttpStatus());
        assertEquals("BadRequestException", SesV2Json.remapV1Exception(
                new AwsException("MissingRenderingAttribute", "m", 400)).getErrorCode());

        AwsException notFound = SesV2Json.remapV1Exception(
                new AwsException("ConfigurationSetDoesNotExist", "m", 400));
        assertEquals("NotFoundException", notFound.getErrorCode());
        assertEquals(404, notFound.getHttpStatus());

        assertEquals("AlreadyExistsException", SesV2Json.remapV1Exception(new AwsException(
                "CustomVerificationEmailTemplateAlreadyExists", "m", 400)).getErrorCode());
        assertEquals("SendingPausedException", SesV2Json.remapV1Exception(new AwsException(
                "ConfigurationSetSendingPausedException", "m", 400)).getErrorCode());
        assertEquals("SendingPausedException", SesV2Json.remapV1Exception(new AwsException(
                "AccountSendingPausedException", "m", 400)).getErrorCode());

        AwsException restatedByCallers = new AwsException(
                "CustomVerificationEmailTemplateDoesNotExist", "v1 sentence", 400);
        assertSame(restatedByCallers, SesV2Json.remapV1Exception(restatedByCallers));

        AwsException untouched = new AwsException("NotFoundException", "already v2", 404);
        assertSame(untouched, SesV2Json.remapV1Exception(untouched));
    }

    @Test
    void namesRawContent_readsTheContentMember() {
        assertTrue(SesV2Json.namesRawContent(MAPPER, "{\"Content\": {\"Raw\": {\"Data\": \"x\"}}}"));
        assertFalse(SesV2Json.namesRawContent(MAPPER, "{\"Content\": {\"Simple\": {}}}"));
        assertFalse(SesV2Json.namesRawContent(MAPPER, ""));
        assertFalse(SesV2Json.namesRawContent(MAPPER, "{not json"));
        assertFalse(SesV2Json.namesRawContent(MAPPER, "[]"));
    }

    @Test
    void remapCvetException_restatesAMissingTemplateAndRemapsTheRest() {
        AwsException missing = SesV2Json.remapCvetException(new AwsException(
                "CustomVerificationEmailTemplateDoesNotExist", "v1 sentence", 400), "welcome");
        assertEquals("NotFoundException", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
        assertEquals("Custom verification email template <welcome> does not exist", missing.getMessage());

        AwsException other = SesV2Json.remapCvetException(
                new AwsException("InvalidParameterValue", "m", 400), "welcome");
        assertEquals("BadRequestException", other.getErrorCode());
        assertEquals("m", other.getMessage());
    }

    @Test
    void remapCvetWriteException_restatesTheSenderAndUrlSentencesAndRemapsTheRest() {
        CustomVerificationEmailTemplate template = new CustomVerificationEmailTemplate();
        template.setTemplateName("welcome");
        template.setFromEmailAddress("alice@example.com");

        AwsException sender = SesV2Json.remapCvetWriteException(
                new AwsException("FromEmailAddressNotVerified", "v1 sentence", 400), template);
        assertEquals("NotFoundException", sender.getErrorCode());
        assertEquals(404, sender.getHttpStatus());
        assertEquals("The from email address <alice@example.com> is not verified", sender.getMessage());

        AwsException success = SesV2Json.remapCvetWriteException(
                new AwsException("InvalidParameterValue", SesService.CVET_SUCCESS_URL_INVALID, 400), template);
        assertEquals("BadRequestException", success.getErrorCode());
        assertEquals("The success redirection URL is invalid", success.getMessage());

        AwsException failure = SesV2Json.remapCvetWriteException(
                new AwsException("InvalidParameterValue", SesService.CVET_FAILURE_URL_INVALID, 400), template);
        assertEquals("BadRequestException", failure.getErrorCode());
        assertEquals("The failure redirection URL is invalid", failure.getMessage());

        AwsException missing = SesV2Json.remapCvetWriteException(new AwsException(
                "CustomVerificationEmailTemplateDoesNotExist", "v1 sentence", 400), template);
        assertEquals("Custom verification email template <welcome> does not exist", missing.getMessage());

        AwsException other = SesV2Json.remapCvetWriteException(
                new AwsException("InvalidParameterValue", "TemplateSubject is required.", 400), template);
        assertEquals("BadRequestException", other.getErrorCode());
        assertEquals("TemplateSubject is required.", other.getMessage());
    }

    @Test
    void requireJsonObject_rejectsNullAndNonObjects() {
        assertNull(assertAws("SerializationException", 400,
                () -> SesV2Json.requireJsonObject(null)).getMessage());
        assertEquals("Start of list found where not expected", assertAws("SerializationException", 400,
                () -> SesV2Json.requireJsonObject(json("[]"))).getMessage());
        for (String body : List.of("\"x\"", "1", "true", "null")) {
            assertNull(assertAws("SerializationException", 400,
                    () -> SesV2Json.requireJsonObject(json(body))).getMessage(), body);
        }
        SesV2Json.requireJsonObject(json("{}"));
    }

    @Test
    void parseTagsArray_absentIsNull_shapeErrorsAreWireErrors() {
        assertNull(SesV2Json.parseTagsArray(json("{}").path("Tags")));
        assertNull(SesV2Json.parseTagsArray(json("{\"Tags\":null}").path("Tags")));
        assertEquals("Tags must be an array.", assertAws("BadRequestException", 400,
                () -> SesV2Json.parseTagsArray(json("{\"Tags\":{}}").path("Tags"))).getMessage());
        assertAws("SerializationException", 400,
                () -> SesV2Json.parseTagsArray(json("[\"k=v\"]")));
        assertAws("SerializationException", 400,
                () -> SesV2Json.parseTagsArray(json("[{\"Key\":1,\"Value\":\"v\"}]")));
        assertAws("SerializationException", 400,
                () -> SesV2Json.parseTagsArray(json("[{\"Key\":\"k\",\"Value\":[]}]")));

        List<Tag> tags = SesV2Json.parseTagsArray(
                json("[{\"Key\":\"k\",\"Value\":\"v\"},{\"Key\":\"only\"}]"));
        assertEquals(2, tags.size());
        assertEquals("k", tags.get(0).key());
        assertEquals("v", tags.get(0).value());
        // A missing member is left to the downstream tag validation rather than rejected here.
        assertEquals("only", tags.get(1).key());
        assertNull(tags.get(1).value());
    }

    @Test
    void readOptionBody_onlyEmptyIsEmptyObject_unreadableBodiesAreSerializationExceptions() {
        assertTrue(SesV2Json.readOptionBody(MAPPER, null).isObject());
        assertTrue(SesV2Json.readOptionBody(MAPPER, "").isObject());
        assertTrue(SesV2Json.readOptionBody(MAPPER, " {} \n").isObject());
        assertEquals("REQUIRE", SesV2Json.readOptionBody(MAPPER, "{\"HttpsPolicy\":\"REQUIRE\"}")
                .path("HttpsPolicy").asString());
        assertEquals("Start of list found where not expected", assertAws("SerializationException", 400,
                () -> SesV2Json.readOptionBody(MAPPER, "[1]")).getMessage());
        for (String body : List.of("null", "  ", "{not json", "{", "{\"a\":}", "{} x", "{}{}")) {
            assertNull(assertAws("SerializationException", 400,
                    () -> SesV2Json.readOptionBody(MAPPER, body)).getMessage(), body);
        }
    }

    @Test
    void parseOptionString_absentIsNull_nonStringIs400() {
        JsonNode node = json("{\"TlsPolicy\":\"REQUIRE\",\"Bad\":true}");
        assertNull(SesV2Json.parseOptionString(node.path("Missing"), "Missing"));
        assertEquals("REQUIRE", SesV2Json.parseOptionString(node.path("TlsPolicy"), "TlsPolicy"));
        assertEquals("Bad must be a JSON string.", assertAws("BadRequestException", 400,
                () -> SesV2Json.parseOptionString(node.path("Bad"), "Bad")).getMessage());
    }

    @Test
    void coerceBoolean_matchesAwsCoercion() {
        JsonNode node = json(
                "{\"t\":true,\"f\":false,\"z\":null,\"n\":0,\"a\":[],\"o\":{}}");
        assertTrue(SesV2Json.coerceBoolean(node.path("t")));
        assertFalse(SesV2Json.coerceBoolean(node.path("f")));
        assertNull(assertAws("SerializationException", 400,
                () -> SesV2Json.coerceBoolean(node.path("z"))).getMessage());
        assertEquals("NUMBER_VALUE can not be converted to a Boolean",
                assertAws("SerializationException", 400,
                        () -> SesV2Json.coerceBoolean(node.path("n"))).getMessage());
        assertEquals("Start of list found where not expected",
                assertAws("SerializationException", 400,
                        () -> SesV2Json.coerceBoolean(node.path("a"))).getMessage());
        assertEquals("Start of structure or map found where not expected.",
                assertAws("SerializationException", 400,
                        () -> SesV2Json.coerceBoolean(node.path("o"))).getMessage());
    }

    @Test
    void coerceBoolean_coercesOnlyStringsThatNameABoolean() {
        // Probe-confirmed: the match is case-insensitive and exact, so padding is not trimmed.
        for (String text : List.of("true", "TRUE", "Yes", "y", "T", "1")) {
            assertTrue(SesV2Json.coerceBoolean(json("\"" + text + "\"")), text);
        }
        for (String text : List.of("false", "FALSE", "No", "n", "F", "0")) {
            assertFalse(SesV2Json.coerceBoolean(json("\"" + text + "\"")), text);
        }
        for (String text : List.of("abc", "", "on", "off", " true", "2")) {
            assertEquals("STRING_VALUE can not be converted to an Boolean",
                    assertAws("SerializationException", 400,
                            () -> SesV2Json.coerceBoolean(json("\"" + text + "\""))).getMessage(), text);
        }
    }

    @Test
    void stringMapMemberOrAbsent_rejectsANonObjectTheWayAwsDoes() {
        JsonNode node = json("{\"n\":null,\"a\":[],\"s\":\"x\",\"i\":1}");
        assertNull(SesV2Json.stringMapMemberOrAbsent(node, "n"));
        assertNull(SesV2Json.stringMapMemberOrAbsent(node, "missing"));
        assertEquals("Start of list found where not expected", assertAws("SerializationException", 400,
                () -> SesV2Json.stringMapMemberOrAbsent(node, "a")).getMessage());
        assertEquals("Expected map or null", assertAws("SerializationException", 400,
                () -> SesV2Json.stringMapMemberOrAbsent(node, "s")).getMessage());
        assertEquals("Expected map or null", assertAws("SerializationException", 400,
                () -> SesV2Json.stringMapMemberOrAbsent(node, "i")).getMessage());
    }

    @Test
    void stringMapMemberOrAbsent_keepsNullValues_andNamesTheWrongValueType() {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("s", "x");
        expected.put("n", null);
        assertEquals(expected, SesV2Json.stringMapMemberOrAbsent(json("{\"m\":{\"s\":\"x\",\"n\":null}}"), "m"));
        assertEquals("NUMBER_VALUE can not be converted to a String", assertAws("SerializationException", 400,
                () -> SesV2Json.stringMapMemberOrAbsent(json("{\"m\":{\"i\":1}}"), "m")).getMessage());
        assertEquals("TRUE_VALUE can not be converted to a String", assertAws("SerializationException", 400,
                () -> SesV2Json.stringMapMemberOrAbsent(json("{\"m\":{\"t\":true}}"), "m")).getMessage());
        assertEquals("FALSE_VALUE can not be converted to a String", assertAws("SerializationException", 400,
                () -> SesV2Json.stringMapMemberOrAbsent(json("{\"m\":{\"f\":false}}"), "m")).getMessage());
        assertEquals("Start of structure or map found where not expected.", assertAws("SerializationException",
                400, () -> SesV2Json.stringMapMemberOrAbsent(json("{\"m\":{\"o\":{}}}"), "m")).getMessage());
        assertEquals("Start of list found where not expected", assertAws("SerializationException", 400,
                () -> SesV2Json.stringMapMemberOrAbsent(json("{\"m\":{\"a\":[]}}"), "m")).getMessage());
    }

    @Test
    void unexpectedStartError_distinguishesListFromStructure() {
        assertEquals("Start of list found where not expected",
                SesV2Json.unexpectedStartError(json("[]")).getMessage());
        assertEquals("Start of structure or map found where not expected.",
                SesV2Json.unexpectedStartError(json("{}")).getMessage());
        assertEquals("Start of structure or map found where not expected.",
                SesV2Json.unexpectedStartError(json("1")).getMessage());
    }

    @Test
    void stringMemberOrAbsent_absentAndNullAreNull_wrongTypeIsWireError() {
        JsonNode node = json("{\"s\":\"x\",\"z\":null,\"n\":1}");
        assertEquals("x", SesV2Json.stringMemberOrAbsent(node, "s"));
        assertNull(SesV2Json.stringMemberOrAbsent(node, "z"));
        assertNull(SesV2Json.stringMemberOrAbsent(node, "missing"));
        assertAws("SerializationException", 400, () -> SesV2Json.stringMemberOrAbsent(node, "n"));
    }

    @Test
    void stringArrayOrAbsent_keepsEmptyListDistinctFromAbsent() {
        JsonNode node = json("{\"a\":[\"x\",\"y\"],\"e\":[],\"z\":null,\"s\":\"x\",\"m\":[1],\"n\":[null]}");
        assertEquals(List.of("x", "y"), SesV2Json.stringArrayOrAbsent(node, "a"));
        assertEquals(List.of(), SesV2Json.stringArrayOrAbsent(node, "e"));
        assertNull(SesV2Json.stringArrayOrAbsent(node, "z"));
        assertNull(SesV2Json.stringArrayOrAbsent(node, "missing"));
        assertAws("SerializationException", 400, () -> SesV2Json.stringArrayOrAbsent(node, "s"));
        assertAws("SerializationException", 400, () -> SesV2Json.stringArrayOrAbsent(node, "m"));
        assertAws("SerializationException", 400, () -> SesV2Json.stringArrayOrAbsent(node, "n"));
    }

    @Test
    void intMemberOrAbsent_truncatesAFractionAndSaturatesOutOfRange() {
        JsonNode node = json("{\"i\":5,\"f\":1.5,\"big\":4294967296,\"neg\":-4294967296,\"z\":null}");
        assertEquals(5, SesV2Json.intMemberOrAbsent(node, "i"));
        assertEquals(1, SesV2Json.intMemberOrAbsent(node, "f"));
        assertEquals(Integer.MAX_VALUE, SesV2Json.intMemberOrAbsent(node, "big"));
        assertEquals(Integer.MIN_VALUE, SesV2Json.intMemberOrAbsent(node, "neg"));
        assertNull(SesV2Json.intMemberOrAbsent(node, "z"));
        assertNull(SesV2Json.intMemberOrAbsent(node, "missing"));
    }

    @Test
    void intMemberOrAbsent_namesTheWrongJsonType() {
        JsonNode node = json("{\"s\":\"5\",\"t\":true,\"f\":false,\"o\":{},\"a\":[]}");
        assertEquals("STRING_VALUE can not be converted to an Integer", assertAws("SerializationException", 400,
                () -> SesV2Json.intMemberOrAbsent(node, "s")).getMessage());
        assertEquals("TRUE_VALUE can not be converted to an Integer", assertAws("SerializationException", 400,
                () -> SesV2Json.intMemberOrAbsent(node, "t")).getMessage());
        assertEquals("FALSE_VALUE can not be converted to an Integer", assertAws("SerializationException", 400,
                () -> SesV2Json.intMemberOrAbsent(node, "f")).getMessage());
        assertEquals("Start of structure or map found where not expected.", assertAws("SerializationException",
                400, () -> SesV2Json.intMemberOrAbsent(node, "o")).getMessage());
        assertEquals("Start of list found where not expected", assertAws("SerializationException", 400,
                () -> SesV2Json.intMemberOrAbsent(node, "a")).getMessage());
    }

    @Test
    void readRequiredStringField_missingNullOrNonStringIsRequiredError() {
        JsonNode node = json("{\"PoolName\":\"p\",\"Bad\":1,\"Nil\":null}");
        assertEquals("p", SesV2Json.readRequiredStringField(node, "PoolName"));
        for (String field : List.of("Missing", "Bad", "Nil")) {
            assertEquals(field + " is required.", assertAws("BadRequestException", 400,
                    () -> SesV2Json.readRequiredStringField(node, field)).getMessage());
        }
    }

    @Test
    void coerceBooleanOrFalse_missingIsFalse_otherwiseCoerces() {
        assertFalse(SesV2Json.coerceBooleanOrFalse(json("{}").path("SendingEnabled")));
        assertTrue(SesV2Json.coerceBooleanOrFalse(json("true")));
        assertTrue(SesV2Json.coerceBooleanOrFalse(json("\"yes\"")));
        assertFalse(SesV2Json.coerceBooleanOrFalse(json("\"no\"")));
        assertAws("SerializationException", 400, () -> SesV2Json.coerceBooleanOrFalse(json("null")));
        assertAws("SerializationException", 400, () -> SesV2Json.coerceBooleanOrFalse(json("0")));
    }

    @Test
    void putTimestamp_writesDecimalNumber() {
        ObjectNode node = MAPPER.createObjectNode();
        SesV2Json.putTimestamp(node, "CreatedTimestamp", Instant.ofEpochMilli(1_790_312_384_592L));

        assertEquals("{\"CreatedTimestamp\":1.790312384592E9}", node.toString());
    }

    @Test
    void putTimestamp_dropsSubMillisecondPrecision() {
        ObjectNode node = MAPPER.createObjectNode();
        SesV2Json.putTimestamp(node, "CreatedTimestamp",
                Instant.ofEpochSecond(1_790_312_384L, 592_999_999L));

        assertEquals(1_790_312_384.592, node.get("CreatedTimestamp").doubleValue());
    }

    @Test
    void putTimestamp_skipsNull() {
        ObjectNode node = MAPPER.createObjectNode();
        SesV2Json.putTimestamp(node, "CompletedTimestamp", null);

        assertFalse(node.has("CompletedTimestamp"));
    }
}
