package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DynamoDbKeySchemaChecksTest {

    // Keys are written as name:H or name:R, an index as name=keys, and OMP is "One or more parameter values were invalid".
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            a:H             | -       | -                 | -                       | Invalid KeySchema: Some index key attribute have no definition
            a:H b:R         | a       | -                 | -                       | Invalid KeySchema: Some index key attribute have no definition
            a:H a:R         | a       | -                 | -                       | Invalid KeySchema: Some index key attribute have no definition
            a:H             | b       | -                 | -                       | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a], AttributeDefinitions: [b]
            a:H b:R         | a c     | -                 | -                       | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a, b], AttributeDefinitions: [a, c]
            a:R             | b       | -                 | -                       | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a], AttributeDefinitions: [b]
            a:H a:R         | b c     | -                 | -                       | Both the Hash Key and the Range Key element in the KeySchema have the same name
            a:H             | a a     | -                 | -                       | Attribute Name is duplicated: a
            b:H             | a a     | -                 | -                       | Attribute Name is duplicated: a
            a:R             | a       | -                 | -                       | Invalid KeySchema: The first KeySchemaElement is not a HASH key type
            a:R b:H         | a b     | -                 | -                       | Invalid KeySchema: The first KeySchemaElement is not a HASH key type
            a:H b:H         | a b     | -                 | -                       | Invalid KeySchema: The second KeySchemaElement is not a RANGE key type
            a:H             | a b     | -                 | -                       | OMP: Number of attributes in KeySchema does not exactly match number of attributes defined in AttributeDefinitions
            a:H             | a       | -                 | gix=b:H                 | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [b], AttributeDefinitions: [a]
            a:H             | a       | -                 | gix=a:H b:R             | Invalid KeySchema: Some index key attribute have no definition
            a:H             | a b     | -                 | gix=b:H b:R             | Both the Hash Key and the Range Key element in the KeySchema have the same name
            a:H             | a b     | -                 | gix=b:R                 | Invalid KeySchema: The first KeySchemaElement is not a HASH key type
            a:H             | a b c d | -                 | gix=b:H c:R d:H         | OMP: All HASH key attributes must precede RANGE key attributes in the KeySchema
            a:H             | a b c   | -                 | gix=b:H b:H c:R         | The KeySchema contains multiple key attributes with the same name
            a:H             | a b c d e f   | -           | gix=b:H c:H d:H e:H f:H | OMP: The KeySchema exceeds the maximum allowed number of HASH key attributes
            a:H             | a b c d e f g | -           | gix=b:H c:R d:R e:R f:R g:R | OMP: The KeySchema exceeds the maximum allowed number of RANGE key attributes
            a:H             | a b c   | -                 | gix=b:H                 | OMP: Some AttributeDefinitions are not used. AttributeDefinitions: [a, b, c], keys used: [a, b]
            a:H             | c       | -                 | gix=b:H                 | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a], AttributeDefinitions: [c]
            a:H             | a b c   | -                 | gix=b:H,gix=a:H         | OMP: Duplicate index name: gix
            a:H             | a b     | -                 | gix=b:H,gix=z:H         | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [z], AttributeDefinitions: [a, b]
            a:H             | a       | lix=a:H b:R       | -                       | OMP: Table KeySchema does not have a range key, which is required when specifying a LocalSecondaryIndex
            a:H b:R         | a b     | lix=a:H c:R       | gix=d:H                 | OMP: Some index key attributes are not defined in AttributeDefinitions. Keys: [a, c], AttributeDefinitions: [a, b]
            a:H b:R         | a b     | lix=a:H b:H       | -                       | Invalid KeySchema: The second KeySchemaElement is not a RANGE key type
            a:H b:R         | a b     | lix=b:H           | -                       | OMP: Index KeySchema does not have a range key for index: lix
            a:H b:R         | a b c   | lix=c:H b:R       | -                       | OMP: Index KeySchema does not have the same leading hash key as table KeySchema for index: lix. index hash key: c, table hash key: a
            a:H b:R         | a b     | gix=a:H b:R       | gix=b:H                 | OMP: Duplicate index name: gix
            a:H b:R         | a b     | lix=a:H b:R,lix=a:H | -                     | OMP: Index KeySchema does not have a range key for index: lix
            """)
    void refusesATableInTheOrderOfDynamoDb(String keys, String definitions, String localIndexes, String globalIndexes,
                                           String message) {
        AwsException ex = assertThrows(AwsException.class,
                () -> check(keys, definitions, localIndexes, globalIndexes));

        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(message.replace("OMP", "One or more parameter values were invalid"), ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"a:H|a||", "a:H b:R|b a||", "a:H b:R|a b c|lix=a:H c:R|gix=c:H a:H b:R",
            "a:H|a b c d e f g h i||gix=b:H c:H d:H e:H f:R g:R h:R i:R"})
    void acceptsATable(String table) {
        String[] parts = table.split("\\|", -1);

        assertDoesNotThrow(() -> check(parts[0], parts[1], parts[2], parts[3]));
    }

    private static void check(String keys, String definitions, String localIndexes, String globalIndexes) {
        DynamoDbKeySchemaChecks.requireValidTable(keySchema(keys),
                words(definitions, " ").stream().map(name -> new AttributeDefinition(name, "S")).toList(),
                indexes(localIndexes, (name, schema) -> new LocalSecondaryIndex(name, schema, null, "ALL")),
                indexes(globalIndexes, (name, schema) -> new GlobalSecondaryIndex(name, schema, null, "ALL", List.of())),
                List.of());
    }

    private static <T> List<T> indexes(String indexes, BiFunction<String, List<KeySchemaElement>, T> index) {
        return words(indexes, ",").stream().map(text -> text.split("="))
                .map(parts -> index.apply(parts[0], keySchema(parts[1]))).toList();
    }

    private static List<KeySchemaElement> keySchema(String keys) {
        return words(keys, " ").stream().map(key -> key.split(":"))
                .map(parts -> new KeySchemaElement(parts[0], "H".equals(parts[1]) ? "HASH" : "RANGE")).toList();
    }

    private static List<String> words(String text, String separator) {
        return text == null || text.isEmpty() ? List.of() : Arrays.asList(text.split(separator));
    }
}
