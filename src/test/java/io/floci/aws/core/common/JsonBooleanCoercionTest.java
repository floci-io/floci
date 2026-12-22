package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JsonBooleanCoercionTest {

    @ParameterizedTest
    @CsvSource({"true,true", "YES,true", "y,true", "T,true", "1,true",
            "false,false", "No,false", "n,false", "F,false", "0,false"})
    void aStringNamingABooleanInAnyCaseIsThatBoolean(String value, boolean expected) {
        assertEquals(expected, JsonBooleanCoercion.fromString(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " true", "false ", "on", "2", "maybe"})
    void anyOtherStringIsRefusedAsTheDeserializerRefusesIt(String value) {
        AwsException error = assertThrows(AwsException.class, () -> JsonBooleanCoercion.fromString(value));
        assertEquals("SerializationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("STRING_VALUE can not be converted to an Boolean", error.getMessage());
        assertNull(JsonBooleanCoercion.named(value));
    }

    /** A member's JSON value deserializes as {@link JsonBooleanCoercion#fromJson} reads it, and null where it refuses. */
    @ParameterizedTest
    @CsvSource({"true,true", "false,false", "'\"yes\"',true", "'\"N\"',false"})
    void aJsonBooleanOrAStringNamingOneDeserializesToIt(String json, boolean expected) throws Exception {
        assertEquals(expected, JsonBooleanCoercion.deserialized(new ObjectMapper().readTree(json)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "0.5", "\"on\"", "[true]", "{}", "null"})
    void aValueTheDeserializerRefusesDeserializesToNothing(String json) throws Exception {
        assertNull(JsonBooleanCoercion.deserialized(new ObjectMapper().readTree(json)));
    }

    /**
     * A member a request check has passed is true only where IAM reads it as true, so a handler acting on it and a
     * policy's {@code Bool} condition on it agree.
     */
    @ParameterizedTest
    @CsvSource({"true,true", "'\"TRUE\"',true", "'\"true\"',true", "false,false", "'\"FALSE\"',false", "null,false"})
    void aCheckedMemberIsTrueWhereIamReadsItAsTrue(String json, boolean expected) throws Exception {
        assertEquals(expected, JsonBooleanCoercion.checked(new ObjectMapper().readTree(json)));
    }

    @Test
    void anAbsentCheckedMemberIsFalse() throws Exception {
        assertFalse(JsonBooleanCoercion.checked(new ObjectMapper().readTree("{}").path("Flag")));
    }
}
