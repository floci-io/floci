package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDbAttributeValueValidatorTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"S":"a"}              | S
            {"N":"1"}              | N
            {"B":"YQ=="}           | B
            {"BOOL":false}         | BOOL
            {"NULL":true}          | NULL
            {"SS":["a"]}           | SS
            {"NS":["1"]}           | NS
            {"BS":["YQ=="]}        | BS
            {"L":[]}               | L
            {"M":{}}               | M
            {"S":null}             | S
            {"N":"1","S":"a"}      | S N
            {"S":"a","Unknown":1}  | S
            {"Unknown":1}          | ``
            {}                     | ``
            ["S"]                  | ``
            "S"                    | ``
            """)
    void typesAreTheKnownMembersInTheirFixedOrder(String value, String types) {
        assertEquals(types.isEmpty() ? List.of() : List.of(types.split(" ")),
                DynamoDbAttributeValueValidator.typesOf(MAPPER.readTree(value)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"S":"a"}                                | false
            {"SS":["a","b"]}                         | false
            {"L":[{"M":{"a":{"NS":["1"]}}},{"L":[]}]} | false
            "text"                                   | false
            null                                     | true
            {}                                       | true
            {"S":null}                               | true
            {"Unknown":"a"}                          | true
            {"S":"a","N":"1"}                        | true
            {"SS":["a",null]}                        | true
            {"NS":[null]}                            | true
            {"BS":[null]}                            | true
            {"L":[{"S":"a"},{"S":null}]}             | true
            {"M":{"a":{"L":[{"BS":["YQ==",null]}]}}} | true
            {"M":{"a":{"S":"a"},"b":{}}}             | true
            {"M":"text"}                             | false
            {"SS":"text"}                            | false
            """)
    void anEmptyOrUnknownOrSecondTypeAtAnyLevelNeedsTheOlderValidator(String value, boolean older) {
        JsonNode read = MAPPER.readTree(value);

        assertEquals(older, DynamoDbAttributeValueValidator.needsOlderValidator(read));
    }
}
