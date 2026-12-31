package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbPartiQLParser.Cond;
import io.floci.aws.services.dynamodb.DynamoDbPartiQLParser.PVal;
import io.floci.aws.services.dynamodb.DynamoDbPartiQLParser.PartiQLType;
import io.floci.aws.services.dynamodb.DynamoDbPartiQLParser.Path;
import io.floci.aws.services.dynamodb.DynamoDbPartiQLParser.Seg;
import io.floci.aws.services.dynamodb.DynamoDbPartiQLParser.Stmt;
import io.floci.aws.testing.LocaleTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbPartiQLParserTest {

    private static final String SELECT = "SELECT pk FROM \"t\" WHERE val ";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private JsonNode json(String raw) {
        try {
            return mapper.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Cond firstCond(String statement, String... params) {
        Stmt stmt = DynamoDbPartiQLParser.parse(statement, Arrays.stream(params).map(this::json).toList());
        return assertInstanceOf(Stmt.Select.class, stmt).where().get(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"B\":\"AQID\"}",
            "{\"SS\":[\"a\",\"b\"]}",
            "{\"NS\":[\"1\",\"2\"]}",
            "{\"BS\":[\"AQID\"]}",
            "{\"L\":[{\"S\":\"a\"}]}",
            "{\"M\":{\"a\":{\"S\":\"b\"}}}"
    })
    void bindsAParameterOfATypeWithNoLiteralSyntax(String param) {
        Cond cond = firstCond(SELECT + "= ?", param);

        PVal val = assertInstanceOf(Cond.Eq.class, cond).val();
        assertEquals(json(param), assertInstanceOf(PVal.Av.class, val).node());
    }

    // Parameter shape and base64 rules below were checked against real DynamoDB
    // (ap-northeast-1, 2026-09-10).
    @ParameterizedTest
    @ValueSource(strings = {"{\"Q\":\"x\"}", "{}"})
    void rejectsAParameterCarryingNoRecognisedType(String param) {
        AwsException e = assertThrows(AwsException.class, () -> firstCond(SELECT + "= ?", param));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("Supplied AttributeValue is empty, must contain exactly one of the supported datatypes",
                e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"S\":\"a\",\"N\":\"1\"}",
            "{\"B\":\"AQID\",\"SS\":[\"a\"]}",
            "{\"L\":[{\"S\":\"a\",\"N\":\"1\"}]}",
            "{\"M\":{\"k\":{\"S\":\"a\",\"N\":\"1\"}}}"
    })
    void rejectsAParameterCarryingMoreThanOneType(String param) {
        AwsException e = assertThrows(AwsException.class, () -> firstCond(SELECT + "= ?", param));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("Supplied AttributeValue has more than one datatypes set, "
                + "must contain exactly one of the supported datatypes", e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"B\":\"not base64!!\"}",
            "{\"BS\":[\"AQID\",\"not base64!!\"]}",
            "{\"L\":[{\"B\":\"not base64!!\"}]}",
            "{\"M\":{\"k\":{\"B\":\"not base64!!\"}}}",
            "{\"B\":123}"
    })
    void rejectsABinaryParameterThatIsNotBase64(String param) {
        AwsException e = assertThrows(AwsException.class, () -> firstCond(SELECT + "= ?", param));

        assertEquals("SerializationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void namesTheLengthOfBase64ThatIsNotAMultipleOfFour() {
        AwsException e = assertThrows(AwsException.class, () -> firstCond(SELECT + "= ?", "{\"B\":\"AQI\"}"));

        assertEquals("SerializationException", e.getErrorCode());
        assertEquals("Base64 encoded length is expected a multiple of 4 bytes but found: 3", e.getMessage());
    }

    @Test
    void acceptsAnEmptyBinaryParameter() {
        Cond cond = firstCond(SELECT + "= ?", "{\"B\":\"\"}");

        assertInstanceOf(PVal.Av.class, assertInstanceOf(Cond.Eq.class, cond).val());
    }

    // AWS reads every parameter before it looks at the statement, so one past the
    // last placeholder still fails the request.
    @Test
    void rejectsAMalformedParameterBeyondThePlaceholders() {
        AwsException e = assertThrows(AwsException.class,
                () -> firstCond(SELECT + "= ?", "{\"S\":\"a\"}", "{\"B\":\"not base64!!\"}"));

        assertEquals("SerializationException", e.getErrorCode());
    }

    @ParameterizedTest
    @CsvSource({
            "'<',  {\"BOOL\":true},          BOOL",
            "'<=', {\"NULL\":true},          NULL",
            "'>',  {\"L\":[]},               L",
            "'>=', {\"M\":{}},               M",
            "'<',  {\"SS\":[\"a\"]},         SS",
            "'<',  {\"NS\":[\"1\"]},         NS",
            "'<',  {\"BS\":[\"AQID\"]},      BS"
    })
    void rejectsAnOrderingOperatorOnATypeWithNoOrdering(String op, String param, String type) {
        AwsException e = assertThrows(AwsException.class, () -> firstCond(SELECT + op + " ?", param));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("Incorrect operand type for operator or function; "
                + "operator or function: " + op + ", operand type: " + type, e.getMessage());
    }

    @Test
    void namesBetweenAsTheOperatorWhenItsBoundIsUnordered() {
        AwsException e = assertThrows(AwsException.class,
                () -> firstCond(SELECT + "BETWEEN ? AND ?", "{\"BOOL\":true}", "{\"BOOL\":false}"));

        assertEquals("Incorrect operand type for operator or function; "
                + "operator or function: BETWEEN, operand type: BOOL", e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"=", "<>"})
    void acceptsEqualityOnATypeWithNoOrdering(String op) {
        assertDoesNotThrow(() -> firstCond(SELECT + op + " ?", "{\"SS\":[\"a\"]}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"S\":\"a\"}", "{\"N\":\"1\"}", "{\"B\":\"AQID\"}"})
    void acceptsAnOrderingOperatorOnAnOrderedType(String param) {
        Cond cond = firstCond(SELECT + "< ?", param);

        assertEquals("<", assertInstanceOf(Cond.Cmp.class, cond).op());
    }

    @Test
    void parsesADocumentPathInASelectColumn() {
        Stmt stmt = DynamoDbPartiQLParser.parse("SELECT a.b[2].c FROM \"t\" WHERE pk = 'p'", List.of());

        Path column = assertInstanceOf(Stmt.Select.class, stmt).columns().getFirst();
        assertEquals(List.of(new Seg.Name("a"), new Seg.Name("b"), new Seg.Index(2), new Seg.Name("c")),
                column.segments());
        assertEquals("a", column.root());
        assertEquals("c", column.leafName());
    }

    @Test
    void parsesADocumentPathInAnUpdateTarget() {
        Stmt stmt = DynamoDbPartiQLParser.parse(
                "UPDATE \"t\" SET profile.sub = 'x' REMOVE tags[0] WHERE pk = 'p'", List.of());

        Stmt.Update update = assertInstanceOf(Stmt.Update.class, stmt);
        assertEquals(List.of(new Seg.Name("profile"), new Seg.Name("sub")),
                update.sets().getFirst().path().segments());
        assertEquals(List.of(new Seg.Name("tags"), new Seg.Index(0)),
                update.removes().getFirst().segments());
    }

    @Test
    void parsesAFromFirstUpdateAsAnUpdate() {
        Stmt stmt = DynamoDbPartiQLParser.parse(
                "FROM \"t\" WHERE pk = 'p' AND a = 1 SET c = 1, d = 2 REMOVE b RETURNING ALL NEW *", List.of());

        Stmt.Update update = assertInstanceOf(Stmt.Update.class, stmt);
        assertEquals("t", update.table());
        assertEquals(2, update.where().size());
        assertEquals(2, update.sets().size());
        assertEquals("b", update.removes().getFirst().root());
        assertEquals(DynamoDbPartiQLParser.Returning.ALL_NEW, update.returning());
        assertEquals(Optional.of(new DynamoDbPartiQLParser.StatementTarget("UPDATE", "t", null)),
                DynamoDbPartiQLParser.target("FROM \"t\" WHERE pk = 'p' SET c = 1"));
    }

    /**
     * A statement's verb and the table and index it names, as IAM checks it, an EXISTS statement's those of the SELECT
     * it evaluates; none for a statement of another verb.
     */
    @Test
    void aStatementsTargetIsItsVerbTableAndIndex() {
        assertEquals(Optional.of(new DynamoDbPartiQLParser.StatementTarget("SELECT", "t", "byName")),
                DynamoDbPartiQLParser.target("SELECT * FROM \"t\".\"byName\" WHERE pk = 'p'"));
        assertEquals(Optional.of(new DynamoDbPartiQLParser.StatementTarget("SELECT", "t", "byName")),
                DynamoDbPartiQLParser.target("SELECT * FROM \"t\".\"byName\" WHERE pk = ?"));
        assertEquals(Optional.of(new DynamoDbPartiQLParser.StatementTarget("DELETE", "t", null)),
                DynamoDbPartiQLParser.target("DELETE FROM \"t\" WHERE pk = ? AND sk = ?"));
        assertEquals(Optional.of(new DynamoDbPartiQLParser.StatementTarget("SELECT", "t", null)),
                DynamoDbPartiQLParser.target("EXISTS(SELECT * FROM \"t\" WHERE pk = 'p' AND v = 1)"));
        assertEquals(Optional.of(new DynamoDbPartiQLParser.StatementTarget("SELECT", "t", null)),
                DynamoDbPartiQLParser.target("SELECT * FROM \"t\" WHERE pk = 'p'"));
        assertEquals(Optional.of(new DynamoDbPartiQLParser.StatementTarget("INSERT", "t", null)),
                DynamoDbPartiQLParser.target("INSERT INTO \"t\" VALUE {'pk': 'p'}"));
        assertEquals(Optional.of(new DynamoDbPartiQLParser.StatementTarget("DELETE", "t", null)),
                DynamoDbPartiQLParser.target("DELETE FROM \"t\" WHERE pk = 'p'"));
        assertEquals(Optional.empty(), DynamoDbPartiQLParser.target("not a statement \""));
        assertEquals(Optional.empty(), DynamoDbPartiQLParser.target(null));
    }

    @Test
    void parsesAFromFirstUpdateWithoutAWhere() {
        Stmt stmt = DynamoDbPartiQLParser.parse("FROM \"t\" SET c = 1", List.of());

        assertTrue(assertInstanceOf(Stmt.Update.class, stmt).where().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"FROM \"t\"", "FROM \"t\" WHERE pk = 'p'", "FROM \"t\" WHERE pk = 'p' RETURNING ALL OLD *",
            "UPDATE \"t\" WHERE pk = 'p'", "UPDATE \"t\" WHERE pk = 'p' SET c = 1"})
    void refusesAnUpdateWhoseSetOrRemoveDoesNotFollowTheTable(String statement) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("Statement wasn't well formed, can't be processed: Expected data manipulation", e.getMessage());
    }

    @Test
    void readsAWhereAfterTheSetOfAFromFirstUpdateAsALeftoverToken() {
        AwsException e = assertThrows(AwsException.class,
                () -> DynamoDbPartiQLParser.parse("FROM \"t\" SET c = 1 WHERE pk = 'p'", List.of()));

        assertEquals("Statement wasn't well formed, can't be processed: Unexpected token after expression",
                e.getMessage());
    }

    @Test
    void keepsABareAttributeNameAsARootOnlyPath() {
        Path path = assertInstanceOf(Cond.Eq.class, firstCond(SELECT + "= 'x'")).path();

        assertTrue(path.isRootOnly());
        assertEquals("val", path.root());
    }

    @Test
    void parsesAnInListAsOneCondition() {
        Cond.In in = assertInstanceOf(Cond.In.class, firstCond(SELECT + "IN ['a', 'b']"));

        assertEquals(2, in.values().size());
        assertEquals("val", in.path().root());
    }

    @ParameterizedTest
    @CsvSource({"IS MISSING, false", "IS NOT MISSING, true"})
    void parsesTheMissingPredicateWithItsNegation(String predicate, boolean negated) {
        Cond.Missing missing = assertInstanceOf(Cond.Missing.class, firstCond(SELECT + predicate));

        assertEquals(negated, missing.negated());
    }

    @ParameterizedTest
    @CsvSource({
            "IS BOOL,                 BOOLEAN, false",
            "is boolean,              BOOLEAN, false",
            "IS NOT STRING,           STRING,  true",
            "'IS NUMERIC(5, +2)',     NUMERIC, false",
            "IS BLOB,                 BLOB,    false",
            "IS TUPLE,                TUPLE,   false",
            "IS LIST,                 LIST,    false",
            "IS NULL,                 NULL,    false"
    })
    void parsesATypeTestWithItsNegation(String predicate, PartiQLType type, boolean negated) {
        Cond.IsType isType = assertInstanceOf(Cond.IsType.class, firstCond(SELECT + predicate));

        assertEquals(type, isType.type());
        assertEquals(negated, isType.negated());
    }

    @ParameterizedTest
    @CsvSource({
            "INT,                    IntegerType",
            "BIGINT,                 Integer8Type",
            "double  precision,      DoublePrecisionType",
            "CHAR VARYING(5),        CharacterVaryingType",
            "TIME(3) WITH TIME ZONE, TimeWithTimeZoneType",
            "'DECIMAL(5, 2)',        DecimalType"
    })
    void refusesATypeDynamoDbCannotTest(String type, String className) {
        AwsException e = assertThrows(AwsException.class, () -> firstCond(SELECT + "IS " + type));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("Unsupported data type for IS operator: " + className + ". Supported data types are "
                + "[MISSING, NULL, BOOLEAN, BLOB, STRING, NUMERIC, STRUCT, TUPLE, LIST] at 1:26:3", e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"NUMBER", "MAP", "DOUBLE", "DOUBLE FOO", "'BOOL'", "\"BOOL\"", "?", ""})
    void refusesANameThatIsNotAType(String type) {
        AwsException e = assertThrows(AwsException.class, () -> firstCond(SELECT + "IS " + type));

        assertEquals("Statement wasn't well formed, can't be processed: Expected type name", e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "IS INT(5)                       | is type argument integer must have arity of 0..0",
            "IS NOT DEC(1, 2, 3)             | is_not type argument decimal must have arity of 0..2",
            "IS CHAR VARYING(1, 2)           | is type argument character_varying must have arity of 0..1",
            "IS TIME(1, 2) WITH TIME ZONE    | is type argument time must have arity of 0..1",
            "IS NUMERIC(a, 1, 2)             | is type argument numeric must have arity of 0..2",
            "IS NUMERIC(-1)                  | Type parameter must be an unsigned integer literal",
            "IS NUMERIC(5.5)                 | Type parameter must be an unsigned integer literal",
            "IS NUMERIC(9223372036854775808) | Type parameter must be an unsigned integer literal",
            "IS NUMERIC(2147483648)          | Type parameter exceeded maximum value",
            "IS NUMERIC()                    | Unexpected term",
            "IS NUMERIC(5 5)                 | Expected RIGHT_PAREN",
            "IS TIME ZONE                    | Expected WITH keyword",
            "IS TIME WITH                    | Expected TIME keyword",
            "IS TIME WITH TIME               | Expected ZONE keyword"
    })
    void refusesAMalformedTypeName(String predicate, String message) {
        AwsException e = assertThrows(AwsException.class, () -> firstCond(SELECT + predicate));

        assertEquals("Statement wasn't well formed, can't be processed: " + message, e.getMessage());
    }

    @Test
    void refusesTheFirstUnsupportedTypeOnceTheWholeStatementParses() {
        AwsException parseError = assertThrows(AwsException.class,
                () -> firstCond(SELECT + "IS INT AND x IS FOO"));
        AwsException e = assertThrows(AwsException.class,
                () -> firstCond("SELECT pk FROM \"t\" WHERE x = 1 AND\n  \"val\".a IS INT OR val IS DECIMAL"));

        assertEquals("Statement wasn't well formed, can't be processed: Expected type name", parseError.getMessage());
        assertEquals("Unsupported data type for IS operator: IntegerType. Supported data types are "
                + "[MISSING, NULL, BOOLEAN, BLOB, STRING, NUMERIC, STRUCT, TUPLE, LIST] at 2:3:5", e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT pk FROM "t" WHERE                   | Unexpected term
            SELECT pk FROM "t" WHERE ;                 | Unexpected term
            SELECT pk FROM "t" WHERE NOT               | Unexpected term
            SELECT pk FROM "t" WHERE (                 | Unexpected term
            SELECT pk FROM "t" WHERE *                 | Unexpected term
            SELECT pk FROM "t" WHERE begins_with(      | Unexpected term
            SELECT pk FROM "t" WHERE pk IN ['a',       | Unexpected term
            SELECT pk FROM "t" WHERE pk = 'a' OR ;     | Unexpected term
            SELECT * FROM                              | Unexpected term
            ;                                          | Unexpected term
            UPDATE "t" SET a =                         | Unexpected term
            INSERT INTO "t"                            | Unexpected term
            INSERT INTO "t" VALUE {'pk':               | Unexpected term
            SELECT pk FROM "t" WHERE ORDER BY pk       | Unexpected keyword
            SELECT pk FROM "t" WHERE pk = - ORDER      | Unexpected keyword
            SELECT pk FROM "t" WHERE IS NULL           | Unexpected operator
            SELECT pk FROM "t" WHERE pk = LIKE         | Unexpected operator
            SELECT pk FROM "t" WHERE pk = 'a' AND      | Missing right-hand side expression of infix operator
            SELECT pk FROM "t" WHERE pk <              | Missing right-hand side expression of infix operator
            SELECT pk FROM "t" WHERE pk IN             | Missing right-hand side expression of infix operator
            UPDATE "t" SET a = a +                     | Missing right-hand side expression of infix operator
            SELECT pk FROM "t" WHERE pk BETWEEN 'a' AND | Expected expression after AND
            DELETE FROM                                | Expected identifier for simple path
            DELETE FROM WHERE pk = 'a'                 | Expected identifier for simple path
            UPDATE "t" SET a = 1,                      | Expected identifier for simple path
            INSERT INTO like VALUE {'pk': 'a'}         | Expected identifier for simple path
            SELECT FROM "t"                            | Expected identifier or an expression but found unexpected keyword 'from' in a select list.
            SELECT pk, * FROM "t" WHERE                | Other expressions may not be present in the select list when '*' is used without dot notation.
            SELECT *, pk FROM "t"                      | Other expressions may not be present in the select list when '*' is used without dot notation.
            """)
    void namesWhatItFoundWhereATermShouldStart(String statement, String message) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals("Statement wasn't well formed, can't be processed: " + message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT m.inner FROM "t"
            SELECT pk, l[0].VALUE FROM "t"
            SELECT pk FROM "t" WHERE m.a.size.b = 1
            SELECT pk FROM "t" WHERE attribute_exists(m.key)
            SELECT pk FROM "t" WHERE m.'a' = 1
            SELECT pk FROM "t" WHERE m.? = 1
            SELECT pk FROM "t" WHERE m.true = 1
            SELECT pk FROM "t" WHERE m.
            SELECT pk FROM "t" WHERE m.inner = <<>>
            SELECT pk FROM "t" WHERE m.inner = 1 AND n =
            SELECT pk FROM "t".inner
            UPDATE "t" SET m.select = 1 WHERE pk = 1
            UPDATE "t" SET a = m.null WHERE pk = 1
            UPDATE "t" REMOVE m.from WHERE pk = 1
            DELETE FROM "t".inner WHERE pk = 1
            INSERT INTO "t".inner VALUE {'pk': 1}
            """)
    void refusesAKeywordOrATermAfterAPathDot(String statement) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals("Statement wasn't well formed, can't be processed: Invalid path dot component", e.getMessage());
    }

    @Test
    void readsAQuotedKeywordAfterAPathDot() {
        assertDoesNotThrow(() -> DynamoDbPartiQLParser.parse(
                "SELECT m.\"inner\", m.foo FROM \"t\" WHERE m.attribute_exists = 1", List.of()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT * FROM "t" WHERE foo(1)                                 | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE EXISTS(pk) = 1                         | Unrecognized function: exists at 1:25:6
            SELECT * FROM "t" WHERE "FOO"(1)                               | Unrecognized function: foo at 1:25:5
            SELECT * FROM "t" WHERE pk = set_add(a, <<1>>)                 | Unrecognized function: set_add at 1:30:7
            SELECT * FROM "t" WHERE foo(bar(1))                            | Unrecognized function: bar at 1:29:3
            SELECT * FROM "t" WHERE foo(1) AND pk = <<>>                   | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE foo(1) < pk                            | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE foo(1) BETWEEN 1 AND 2                 | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE foo(1) IN [bar(2)]                     | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE NOT (foo(1) = bar(2))                  | Unrecognized function: foo at 1:30:3
            SELECT * FROM "t" WHERE pk IN [foo(1)]                         | Unrecognized function: foo at 1:32:3
            SELECT * FROM "t" WHERE pk < foo(1)                            | Unrecognized function: foo at 1:30:3
            SELECT * FROM "t" WHERE true = foo(1)                          | Unrecognized function: foo at 1:32:3
            SELECT * FROM "t" WHERE pk = size(foo(1))                      | Unrecognized function: foo at 1:35:3
            SELECT * FROM "t" WHERE foo(size(a))                           | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE foo(attribute_exists(a))               | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE pk = <<>> AND foo(1)                   | Empty bags are not supported
            SELECT * FROM "t" WHERE foo(<<>>)                              | Empty bags are not supported
            SELECT * FROM "t" WHERE pk = [foo(1), <<>>]                    | Unsupported data type: Call under key root[0] at 1:31:3
            SELECT * FROM "t" WHERE pk = {'a': [foo(1)]}                   | Unsupported data type: Call under key root.a[0] at 1:37:3
            SELECT * FROM "t" WHERE pk = <<foo(1)>>                        | Unsupported data type in Bag. DynamoDB only supports either numbers or strings in bags at 1:32:3
            SELECT * FROM "t" WHERE pk = <<'a', foo(1)>>                   | Unsupported data type: Call under key root at 1:37:3
            SELECT * FROM "t" WHERE foo(1).a = 1                           | Unexpected path component at 1:25:3
            SELECT * FROM "t" WHERE foo(<<>>)[0]                           | Unexpected path component at 1:25:3
            SELECT * FROM "t" WHERE pk = foo(1).a                          | Unexpected path component at 1:30:3
            SELECT * FROM "t" WHERE foo(<<>>) IS NULL                      | The left hand side argument to IS must be a Variable Reference, Literal, or Path
            SELECT * FROM "t" WHERE count(*) IS NULL                       | The left hand side argument to IS must be a Variable Reference, Literal, or Path
            SELECT * FROM "t" WHERE list_append(a, [foo(1)]) AND pk = <<>> | Unsupported data type: Call under key root[0] at 1:41:3
            SELECT * FROM "t" WHERE pk = list_append(a, [1])               | The function is not allowed in a condition expression; function: list_append
            SELECT * FROM "t" WHERE count(<<>>) = 1                        | Unsupported token in expression: count at 1:25:5
            SELECT * FROM "t" WHERE foo(1) AND SUM(DISTINCT a)             | Unrecognized function: foo at 1:25:3
            UPDATE "t" SET a = foo(1) WHERE pk = 1                         | Unrecognized function: foo at 1:20:3
            UPDATE "t" SET a = 'x' + foo(1) WHERE pk = 1                   | Unrecognized function: foo at 1:26:3
            UPDATE "t" SET a = foo(list_append(b, [1])) WHERE pk = 1       | Unrecognized function: foo at 1:20:3
            UPDATE "t" SET a = list_append(foo(1), [1]) WHERE pk = 1       | Unrecognized function: foo at 1:32:3
            UPDATE "t" SET a = foo(1) WHERE bar(2)                         | Unrecognized function: bar at 1:33:3
            UPDATE "t" SET a = foo(1) WHERE pk = <<>>                      | Empty bags are not supported
            UPDATE "t" SET a = size(b), c = foo(1) WHERE pk = 1            | The function is not allowed in an update expression; function: size
            UPDATE "t" SET a = foo(attribute_exists(b)) WHERE pk = 1       | The function is not allowed in an update expression; function: attribute_exists
            UPDATE "t" SET a = [size(b)] WHERE pk = 1                      | Unsupported data type: Call under key root[0] at 1:21:4
            UPDATE "t" SET a = count(*) WHERE pk = 1                       | Unsupported token in expression: count at 1:20:5
            SELECT foo(<<>>) FROM "t" WHERE bar(1)                         | Unexpected path component at 1:8:3
            SELECT pk, COUNT(*) FROM "t"                                   | Unexpected path component at 1:12:5
            SELECT COUNT(DISTINCT pk) FROM "t"                             | Unexpected path component at 1:8:5
            SELECT foo(1).a FROM "t"                                       | Unexpected path component at 1:8:3
            SELECT foo(1) FROM a.b.c                                       | A path may contain at most 2 components in the FROM clause
            INSERT INTO "t" VALUE {'pk': foo(<<>>)}                        | Unsupported data type: foo under key root at 1:30:3
            INSERT INTO "t" VALUE {'pk': 'a', 'x': LOWER(1), 'y': <<>>}    | Unsupported data type: lower under key root at 1:40:5
            INSERT INTO "t" VALUE {'pk': 'a', 'x': {'y': foo(<<>>)}}       | Unsupported data type: Call under key root.y at 1:46:3
            INSERT INTO "t" VALUE {'pk': 'a', 'x': <<>>, 'y': foo(1)}      | Empty bags are not supported
            """)
    void refusesACallByWhereItStands(String statement, String message) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT * FROM "t" WHERE foo(*)         | foo(*) is not allowed
            SELECT * FROM "t" WHERE FOO(*, 1)      | FOO(*) is not allowed
            SELECT * FROM "t" WHERE SUM(*)         | sum(*) is not allowed
            SELECT COUNT() FROM "t"                | Aggregate functions are always unary
            SELECT * FROM "t" WHERE foo(1 2)       | Expected RIGHT_PAREN
            SELECT foo(1 FROM "t"                  | Expected RIGHT_PAREN
            SELECT * FROM "t" WHERE foo(           | Unexpected term
            SELECT * FROM "t" WHERE foo(1,)        | Unexpected term
            SELECT * FROM "t" WHERE foo(m.inner)   | Invalid path dot component
            SELECT * FROM "t" WHERE foo(1) =       | Missing right-hand side expression of infix operator
            INSERT INTO "t" VALUE {'pk': foo(1 2)} | Expected RIGHT_PAREN
            """)
    void aSyntaxErrorInACallWinsOverTheCall(String statement, String message) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals("Statement wasn't well formed, can't be processed: " + message, e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"f(", "(", "NOT "})
    void answersAStatementNestedTooDeepWithAnInternalFailure(String nesting) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(
                "SELECT * FROM \"t\" WHERE " + nesting.repeat(1_000_000), List.of()));

        assertEquals("InternalFailure", e.getErrorCode());
        assertEquals(500, e.getHttpStatus());
    }

    @Test
    void stillRefusesAConditionFunctionAsAValue() {
        AwsException e = assertThrows(AwsException.class,
                () -> DynamoDbPartiQLParser.parse("SELECT * FROM \"t\" WHERE pk = size(a)", List.of()));

        assertEquals("Expected value literal or ?, got: size", e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            attribute_exists()                      | attribute_exists     | 0
            ATTRIBUTE_EXISTS(a, b)                  | attribute_exists     | 2
            "attribute_not_exists"()                | attribute_not_exists | 0
            attribute_exists('x', 'y')              | attribute_exists     | 2
            attribute_exists(?, ?, 1)               | attribute_exists     | 3
            a = 1 AND size()                        | size                 | 0
            size(a, b) = 1                          | size                 | 2
            size() < true                           | size                 | 0
            size() IN [1]                           | size                 | 0
            size() BETWEEN 1 AND 2                  | size                 | 0
            begins_with(a)                          | begins_with          | 1
            contains(a, b, c)                       | contains             | 3
            attribute_type()                        | attribute_type       | 0
            NOT attribute_exists()                  | attribute_exists     | 0
            (attribute_exists())                    | attribute_exists     | 0
            a = 'x' OR attribute_exists()           | attribute_exists     | 0
            a = attribute_exists()                  | attribute_exists     | 0
            a = size()                              | size                 | 0
            a IN [attribute_exists()]               | attribute_exists     | 0
            attribute_exists() < 1                  | attribute_exists     | 0
            attribute_exists() BETWEEN 1 AND 2      | attribute_exists     | 0
            attribute_exists() = attribute_exists() | attribute_exists     | 0
            attribute_exists(size())                | size                 | 0
            attribute_exists(size(), size())        | size                 | 0
            begins_with(size(), 'x')                | size                 | 0
            """)
    void refusesTheWrongNumberOfOperands(String condition, String function, int operands) {
        assertEquals("Incorrect number of operands for operator or function; operator or function: " + function
                + ", number of operands: " + operands, refusal(condition, 2));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            attribute_exists('x')                                     | attribute_exists
            attribute_exists(?)                                       | attribute_exists
            attribute_not_exists(1)                                   | attribute_not_exists
            attribute_exists(true)                                    | attribute_exists
            attribute_exists(null)                                    | attribute_exists
            attribute_exists([1])                                     | attribute_exists
            attribute_exists({'x': 1})                                | attribute_exists
            attribute_exists(<<'x'>>)                                 | attribute_exists
            attribute_not_exists(size(a))                             | attribute_not_exists
            attribute_exists(attribute_exists(a))                     | attribute_exists
            attribute_exists(attribute_exists(1), attribute_exists()) | attribute_exists
            a = attribute_exists(1)                                   | attribute_exists
            attribute_exists(a) = attribute_exists('x')               | attribute_exists
            """)
    void requiresADocumentPath(String condition, String function) {
        assertEquals("Operator or function requires a document path; operator or function: " + function,
                refusal(condition, 1));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            size(1) = 1                 | size           | N
            a = 1 AND size(1)           | size           | N
            size(-1) = 1                | size           | N
            size(true) = 1              | size           | BOOL
            size(null) = 1              | size           | NULL
            size(size(a)) = 1           | size           | N
            size(attribute_exists(a))=1 | size           | BOOL
            a < size(1)                 | size           | N
            a IN [size(1)]              | size           | N
            a BETWEEN size(1) AND 2     | size           | N
            contains(size(1), 'x')      | size           | N
            attribute_exists(size(1))   | size           | N
            begins_with(a, 1)           | begins_with    | N
            begins_with(1, 'x')         | begins_with    | N
            begins_with('x', 1)         | begins_with    | N
            begins_with(1, true)        | begins_with    | N
            begins_with(true, 1)        | begins_with    | BOOL
            begins_with(1, a)           | begins_with    | N
            begins_with(null, 'x')      | begins_with    | NULL
            begins_with(a, [1])         | begins_with    | L
            begins_with(a, {'x': 1})    | begins_with    | M
            begins_with(a, <<'x'>>)     | begins_with    | SS
            begins_with(a, size(a))     | begins_with    | N
            attribute_type(a, 1)        | attribute_type | N
            attribute_type(1, 1)        | attribute_type | N
            attribute_type(true, true)  | attribute_type | BOOL
            attribute_type(a, null)     | attribute_type | NULL
            attribute_type(a, [1])      | attribute_type | L
            attribute_type(a, size(a))  | attribute_type | N
            """)
    void refusesAnOperandOfTheWrongType(String condition, String function, String type) {
        assertEquals("Incorrect operand type for operator or function; operator or function: " + function
                + ", operand type: " + type, refusal(condition, 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            contains(a, a)                 | contains       | [a]
            contains("a", a)               | contains       | [a]
            begins_with(m.a, m.a)          | begins_with    | [m, a]
            begins_with(m."a".b, m.a.b)    | begins_with    | [m, a, b]
            attribute_type(a, a)           | attribute_type | [a]
            attribute_type(l[0].a, l[0].a) | attribute_type | [l, [0], a]
            contains(m."x y", m."x y")     | contains       | [m, x y]
            """)
    void refusesTheSamePathAsBothOperands(String condition, String function, String path) {
        assertEquals("The first operand must be distinct from the remaining operands for this operator or function; "
                + "operator: " + function + ", first operand: " + path, refusal(condition, 0));
    }

    private String refusal(String condition, int parameters) {
        return statementRefusal("SELECT * FROM \"t\" WHERE " + condition, parameters);
    }

    private String statementRefusal(String statement, int parameters) {
        return statementRefusal(statement, parameters, false);
    }

    private String statementRefusal(String statement, int parameters, boolean transaction) {
        List<JsonNode> values = IntStream.range(0, parameters).mapToObj(i -> json("{\"S\":\"x\"}")).toList();
        AwsException e = assertThrows(AwsException.class,
                () -> DynamoDbPartiQLParser.parse(statement, values, transaction));
        return e.getMessage();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT * FROM "t" WHERE foo(1) AND attribute_exists()             | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE attribute_exists() AND foo(1)             | Unrecognized function: foo at 1:48:3
            SELECT * FROM "t" WHERE attribute_exists(foo(1))                  | Unrecognized function: foo at 1:42:3
            SELECT * FROM "t" WHERE attribute_exists(foo(1), size())          | Unrecognized function: foo at 1:42:3
            SELECT * FROM "t" WHERE size(foo(1)) = 1                          | Unrecognized function: foo at 1:30:3
            SELECT * FROM "t" WHERE foo(size(1))                              | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE foo(attribute_exists())                   | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE attribute_exists(<<>>)                    | Empty bags are not supported
            SELECT * FROM "t" WHERE attribute_exists() AND a = <<>>           | Empty bags are not supported
            SELECT * FROM "t" WHERE a < true AND foo(1)                       | Unrecognized function: foo at 1:38:3
            SELECT * FROM "t" WHERE a < true AND a = <<>>                     | Empty bags are not supported
            SELECT * FROM "t" WHERE begins_with(a, 1) AND foo(1)              | Unrecognized function: foo at 1:47:3
            SELECT * FROM "t" WHERE attribute_type(a, 1) AND foo(1)           | Unrecognized function: foo at 1:50:3
            SELECT * FROM "t" WHERE attribute_type(a, 'BAD') AND foo(1)       | Unrecognized function: foo at 1:54:3
            SELECT * FROM "t" WHERE attribute_exists(a) < 1 AND foo(1)        | Unrecognized function: foo at 1:53:3
            SELECT * FROM "t" WHERE attribute_exists(a) BETWEEN 1 AND 2 AND foo(1) | Unrecognized function: foo at 1:65:3
            SELECT * FROM "t" WHERE a BETWEEN true AND 2 AND foo(1)           | Unrecognized function: foo at 1:50:3
            SELECT * FROM "t" WHERE a < true AND m[99999999999] = 1           | List index is not within the allowable range; index: [99999999999] at 1:40:11
            SELECT * FROM "t" WHERE attribute_exists() AND m[-1] = 1          | List index is not within the allowable range; index: [-1] at 1:51:1
            SELECT * FROM "t" WHERE m[99999999999] = 1 AND foo(1)             | List index is not within the allowable range; index: [99999999999] at 1:27:11
            SELECT * FROM "t" WHERE foo(1) AND m[99999999999] = 1             | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE a = <<>> AND m[99999999999] = 1           | Empty bags are not supported
            SELECT * FROM "t" WHERE foo(l[99999999999])                       | List index is not within the allowable range; index: [99999999999] at 1:31:11
            SELECT l[99999999999] FROM "t" WHERE foo(1)                       | List index is not within the allowable range; index: [99999999999] at 1:10:11
            SELECT foo(1), l[99999999999] FROM "t"                            | Unexpected path component at 1:8:3
            SELECT * FROM "t" WHERE foo(1) AND a = b                          | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE a = m.b AND foo(1)                        | Unrecognized function: foo at 1:37:3
            SELECT * FROM "t" WHERE a = l[99999999999]                        | List index is not within the allowable range; index: [99999999999] at 1:31:11
            SELECT * FROM "t" WHERE attribute_exists() IS NULL                | The left hand side argument to IS must be a Variable Reference, Literal, or Path
            SELECT * FROM "t" WHERE size(1) IS NULL                           | The left hand side argument to IS must be a Variable Reference, Literal, or Path
            SELECT * FROM "t" WHERE attribute_exists(a) IS NULL               | The left hand side argument to IS must be a Variable Reference, Literal, or Path
            SELECT * FROM "t" WHERE attribute_exists().a = 1                  | Unexpected path component at 1:25:16
            SELECT * FROM "t" WHERE size(a)[0] = 1                            | Unexpected path component at 1:25:4
            SELECT * FROM a.b.c WHERE attribute_exists()                      | A path may contain at most 2 components in the FROM clause
            SELECT * FROM a.b.c WHERE a < true                                | A path may contain at most 2 components in the FROM clause
            SELECT * FROM a.b.c WHERE m[99999999999] = 1                      | A path may contain at most 2 components in the FROM clause
            """)
    void reportsTheOperandChecksLast(String statement, String message) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            attribute_exists('x') AND a < true       | Operator or function requires a document path; operator or function: attribute_exists
            a < true AND b = c                       | Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            a < true AND attribute_exists('x')       | Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            attribute_exists() AND begins_with(a, a) | Incorrect number of operands for operator or function; operator or function: attribute_exists, number of operands: 0
            begins_with(a, a) AND attribute_exists() | The first operand must be distinct from the remaining operands for this operator or function; operator: begins_with, first operand: [a]
            attribute_exists(a) < 1 AND size()       | Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            size() AND attribute_exists(a) < 1       | Incorrect number of operands for operator or function; operator or function: size, number of operands: 0
            attribute_type(a, 1) AND size()          | Incorrect operand type for operator or function; operator or function: attribute_type, operand type: N
            """)
    void reportsTheFirstOperandCheckInTheStatement(String condition, String message) {
        assertEquals(message, refusal(condition, 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            UPDATE "t" SET l[99999999999] = 1 WHERE foo(1)                  | Unrecognized function: foo at 1:41:3
            UPDATE "t" REMOVE l[99999999999] WHERE attribute_exists()       | Incorrect number of operands for operator or function; operator or function: attribute_exists, number of operands: 0
            UPDATE "t" SET a = foo(1) WHERE a < true                        | Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            UPDATE "t" SET a = size(b) WHERE attribute_exists('x')          | Operator or function requires a document path; operator or function: attribute_exists
            UPDATE "t" SET a = 'x' + 1 WHERE foo(1)                         | Unrecognized function: foo at 1:34:3
            UPDATE "t" SET a = 'x' + 1, b = foo(1) WHERE pk = 1             | Unrecognized function: foo at 1:33:3
            UPDATE "t" SET a = 'x' + 1, b = <<>> WHERE pk = 1               | Empty bags are not supported
            UPDATE "t" SET a = 'x' + 1 REMOVE l[99999999999] WHERE pk = 1   | List index is not within the allowable range; index: [99999999999] at 1:37:11
            UPDATE "t" SET a = set_add(b, <<'x'>>), c = foo(1) WHERE pk = 1 | The first argument to SET_ADD must equal the assignment value at 1:20:7
            FROM "t" WHERE attribute_exists('x') SET a = size(b)            | Operator or function requires a document path; operator or function: attribute_exists
            FROM "t" WHERE a < true SET a = foo(1)                          | Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            FROM "t" WHERE foo(1) SET a = bar(1)                            | Unrecognized function: foo at 1:16:3
            DELETE FROM "t" WHERE pk = 1 AND a < true RETURNING ALL NEW *   | Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            DELETE FROM "t" WHERE attribute_exists() RETURNING ALL NEW *    | Incorrect number of operands for operator or function; operator or function: attribute_exists, number of operands: 0
            """)
    void checksTheWhereClauseBeforeTheEdits(String statement, String message) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            UPDATE "t" SET a = set_add() WHERE pk = 1                     | SET_ADD must have exactly two arguments at 1:20:7
            UPDATE "t" SET a = set_add(a) WHERE pk = 1                    | SET_ADD must have exactly two arguments at 1:20:7
            UPDATE "t" SET a = set_delete(a, <<1>>, <<2>>) WHERE pk = 1   | SET_DELETE must have exactly two arguments at 1:20:10
            UPDATE "t" SET a = "SET_ADD"(a) WHERE pk = 1                  | SET_ADD must have exactly two arguments at 1:20:9
            UPDATE "t" SET a = set_add(foo(1)) WHERE pk = 1               | SET_ADD must have exactly two arguments at 1:20:7
            UPDATE "t" SET a = set_add(a, <<>>, 1) WHERE pk = 1           | SET_ADD must have exactly two arguments at 1:20:7
            UPDATE "t" SET a = 'x' + 1, b = set_add(b) WHERE pk = 1       | SET_ADD must have exactly two arguments at 1:33:7
            UPDATE "t" SET a = list_append(b), c = set_add(c) WHERE pk = 1 | SET_ADD must have exactly two arguments at 1:40:7
            UPDATE "t" SET a = foo(1), b = set_add(b) WHERE pk = 1        | Unrecognized function: foo at 1:20:3
            UPDATE "t" SET a = set_add(a), b = foo(1) WHERE pk = 1        | SET_ADD must have exactly two arguments at 1:20:7
            UPDATE "t" SET a = set_add(b, 1), c = set_add(c) WHERE pk = 1 | The first argument to SET_ADD must equal the assignment value at 1:20:7
            UPDATE "t" SET a = set_add(a) WHERE foo(1)                    | Unrecognized function: foo at 1:37:3
            FROM "t" WHERE attribute_exists('x') SET a = set_add(a)       | Operator or function requires a document path; operator or function: attribute_exists
            UPDATE "t" SET a = set_add(a).b WHERE pk = 1                  | Unexpected path component at 1:20:7
            UPDATE "t" SET a = set_add(foo(1))[0] WHERE pk = 1            | Unexpected path component at 1:20:7
            UPDATE "t" SET a = set_add(*) WHERE pk = 1                    | Statement wasn't well formed, can't be processed: set_add(*) is not allowed
            UPDATE "t" SET a = set_add(a WHERE pk = 1                     | Statement wasn't well formed, can't be processed: Expected RIGHT_PAREN
            """)
    void refusesTheWrongNumberOfArgumentsToASetFunction(String statement, String message) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            UPDATE "t" SET a = set_add(<<'a'>>, <<'b'>>) WHERE pk = 1     | The first argument to SET_ADD must equal the assignment value at 1:20:7
            UPDATE "t" SET a = set_delete('a', 'b') WHERE pk = 1          | The first argument to SET_DELETE must equal the assignment value at 1:20:10
            UPDATE "t" SET a = set_add(1, 2) WHERE pk = 1                 | The first argument to SET_ADD must equal the assignment value at 1:20:7
            UPDATE "t" SET a = set_add(list_append(a, [1]), 1) WHERE pk = 1 | The first argument to SET_ADD must equal the assignment value at 1:20:7
            UPDATE "t" SET a = set_add(list_append(1, 2), 1) WHERE pk = 1 | The first argument to SET_ADD must equal the assignment value at 1:20:7
            UPDATE "t" SET a = set_add(foo(1), <<'b'>>) WHERE pk = 1      | Unrecognized function: foo at 1:28:3
            UPDATE "t" SET a = set_add(a, foo(1)) WHERE pk = 1            | Unrecognized function: foo at 1:31:3
            UPDATE "t" SET a = set_add(b, foo(1)) WHERE pk = 1            | Unrecognized function: foo at 1:31:3
            UPDATE "t" SET a = set_add(<<>>, <<'b'>>) WHERE pk = 1        | Empty bags are not supported
            UPDATE "t" SET a = set_add(b, <<>>) WHERE pk = 1              | Empty bags are not supported
            UPDATE "t" SET a = set_add(set_add(a, <<'a'>>), <<'b'>>) WHERE pk = 1 | Unrecognized function: set_add at 1:28:7
            UPDATE "t" SET a = set_add(size(a), <<'b'>>) WHERE pk = 1     | The function is not allowed in an update expression; function: size
            UPDATE "t" SET a = set_add(a, size(b)) WHERE pk = 1           | The function is not allowed in an update expression; function: size
            UPDATE "t" SET a = set_add(a, list_append(b, [1])) WHERE pk = 1 | The second argument to SET_ADD must be a value with type SET at 1:28:1
            UPDATE "t" SET a = set_add(a, list_append(1, 2)) WHERE pk = 1 | The second argument to SET_ADD must be a value with type SET at 1:28:1
            UPDATE "t" SET a = set_add(a, b) WHERE pk = 1                 | The second argument to SET_ADD must be a value with type SET at 1:28:1
            UPDATE "t" SET a = set_add(a, b.c) WHERE pk = 1               | The second argument to SET_ADD must be a value with type SET at 1:28:1
            """)
    void refusesASetFunctionArgumentByItsKind(String statement, String message) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            UPDATE "t" SET a = set_add(a) + 1 WHERE pk = 1                | Unrecognized function: set_add at 1:20:7
            UPDATE "t" SET a = set_delete(a, <<'b'>>) - 1 WHERE pk = 1    | Unrecognized function: set_delete at 1:20:10
            UPDATE "t" SET a = set_add(<<>>) + 1 WHERE pk = 1             | Empty bags are not supported
            UPDATE "t" SET a = set_add(foo(1)) + 1 WHERE pk = 1           | Unrecognized function: foo at 1:28:3
            UPDATE "t" SET a = set_add(a) + foo(1) WHERE pk = 1           | Unrecognized function: set_add at 1:20:7
            UPDATE "t" SET a = set_add(b, 1) + 'x' WHERE pk = 1           | Unrecognized function: set_add at 1:20:7
            UPDATE "t" SET a = 1 - set_add(a) WHERE pk = 1                | Unrecognized function: set_add at 1:24:7
            """)
    void readsASetFunctionBesideAnOperatorAsAnUnknownFunction(String statement, String message) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            list_append()                         | 0
            list_append(a)                        | 1
            list_append([1])                      | 1
            LIST_APPEND(1)                        | 1
            "list_append"('a')                    | 1
            list_append(a [1])                    | 1
            list_append(a, [1], [2])              | 3
            list_append(1, 2, 3, 4)               | 4
            """)
    void refusesTheWrongNumberOfListAppendOperands(String call, String count) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(
                "UPDATE \"t\" SET a = " + call + " WHERE pk = 1", List.of()));

        assertEquals("Incorrect number of operands for operator or function; operator or function: list_append, "
                + "number of operands: " + count, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            list_append(1, 2)                     | N
            list_append(a, 'x')                   | S
            list_append('x', a)                   | S
            list_append(true, a)                  | BOOL
            list_append(a, null)                  | NULL
            list_append(<<'x'>>, a)               | SS
            list_append(a, <<1>>)                 | NS
            list_append({'x': 1}, a)              | M
            LIST_APPEND(1, 2)                     | N
            list_append(list_append(1, 2))        | N
            list_append(a, b, list_append(1, 2))  | N
            list_append(list_append(a, [1]), 1)   | N
            """)
    void refusesAListAppendOperandThatIsNotAList(String call, String type) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(
                "UPDATE \"t\" SET a = " + call + " WHERE pk = 1", List.of()));

        assertEquals("Incorrect operand type for operator or function; operator or function: list_append, "
                + "operand type: " + type, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            UPDATE "t" SET a = list_append(foo(1)) WHERE pk = 1             | Unrecognized function: foo at 1:32:3
            UPDATE "t" SET a = list_append(a, foo(1), 1) WHERE pk = 1       | Unrecognized function: foo at 1:35:3
            UPDATE "t" SET a = list_append(<<>>) WHERE pk = 1               | Empty bags are not supported
            UPDATE "t" SET a = list_append(size(b)) WHERE pk = 1            | The function is not allowed in an update expression; function: size
            UPDATE "t" SET a = list_append(l[99999999999]) WHERE pk = 1     | List index is not within the allowable range; index: [99999999999] at 1:34:11
            UPDATE "t" SET a = list_append(b), c = foo(1) WHERE pk = 1      | Unrecognized function: foo at 1:40:3
            UPDATE "t" SET a = list_append(1, 2), c = <<>> WHERE pk = 1     | Empty bags are not supported
            UPDATE "t" SET a = list_append(b) WHERE foo(1)                  | Unrecognized function: foo at 1:41:3
            FROM "t" WHERE a < true SET a = list_append(b)                  | Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            UPDATE "t" SET a = 'x' + 1, b = list_append(c) WHERE pk = 1     | Incorrect operand type for operator or function; operator or function: +, operand type: S
            UPDATE "t" SET a = list_append(b), c = 'x' + 1 WHERE pk = 1     | Incorrect number of operands for operator or function; operator or function: list_append, number of operands: 1
            UPDATE "t" SET a = list_append(1, 2), b = list_append(c) WHERE pk = 1 | Incorrect operand type for operator or function; operator or function: list_append, operand type: N
            UPDATE "t" SET a = list_append(list_append(b)) WHERE pk = 1     | Incorrect number of operands for operator or function; operator or function: list_append, number of operands: 1
            UPDATE "t" SET a = list_append(1, list_append(b)) WHERE pk = 1  | Incorrect number of operands for operator or function; operator or function: list_append, number of operands: 1
            UPDATE "t" SET a = list_append(b).c WHERE pk = 1                | Unexpected path component at 1:20:11
            UPDATE "t" SET a = list_append(foo(1))[0] WHERE pk = 1          | Unexpected path component at 1:20:11
            UPDATE "t" SET a = list_append(*) WHERE pk = 1                  | Statement wasn't well formed, can't be processed: list_append(*) is not allowed
            UPDATE "t" SET a = list_append(b WHERE pk = 1                   | Statement wasn't well formed, can't be processed: Expected RIGHT_PAREN
            """)
    void reportsAListAppendOperandCheckInItsStage(String statement, String message) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            UPDATE "t" SET a = list_append(b, [1]) + 1 WHERE pk = 1         | +, operand type: L
            UPDATE "t" SET a = 1 - list_append(b, [1]) WHERE pk = 1         | -, operand type: L
            UPDATE "t" SET a = list_append(b, [1]) + 'x' WHERE pk = 1       | +, operand type: L
            UPDATE "t" SET a = 'x' + list_append(b, [1]) WHERE pk = 1       | +, operand type: S
            UPDATE "t" SET a = list_append(1, 2) + 1 WHERE pk = 1           | list_append, operand type: N
            """)
    void refusesAListAppendBesideAnOperator(String statement, String operand) {
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals("Incorrect operand type for operator or function; operator or function: " + operand,
                e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            if_not_exists()                           | Incorrect number of operands for operator or function; operator or function: if_not_exists, number of operands: 0
            if_not_exists(1)                          | Incorrect number of operands for operator or function; operator or function: if_not_exists, number of operands: 1
            if_not_exists(a, 1, 2)                    | Incorrect number of operands for operator or function; operator or function: if_not_exists, number of operands: 3
            if_not_exists(1, 2)                       | Operator or function requires a document path; operator or function: if_not_exists
            IF_NOT_EXISTS('a', 2)                     | Operator or function requires a document path; operator or function: if_not_exists
            if_not_exists(list_append(b, b), 2)       | Operator or function requires a document path; operator or function: if_not_exists
            if_not_exists(if_not_exists(a, 1), 2)     | Operator or function requires a document path; operator or function: if_not_exists
            if_not_exists(a, a)                       | The first operand must be distinct from the remaining operands for this operator or function; operator: if_not_exists, first operand: [a]
            if_not_exists(1, 2), b = list_append(c)   | Operator or function requires a document path; operator or function: if_not_exists
            if_not_exists(a), b = if_not_exists(1, 2) | Incorrect number of operands for operator or function; operator or function: if_not_exists, number of operands: 1
            if_not_exists(1, 2), b = foo(1)           | Unrecognized function: foo at 1:45:3
            if_not_exists(a, <<>>)                    | Empty bags are not supported
            if_not_exists(a, size(b))                 | The function is not allowed in an update expression; function: size
            if_not_exists(a, 1).b                     | Unexpected path component at 1:20:13
            1 WHERE pk = if_not_exists(a, 1)          | The function is not allowed in a condition expression; function: if_not_exists
            """)
    void refusesAMisusedIfNotExists(String value, String message) {
        String statement = "UPDATE \"t\" SET a = " + value + (value.contains("WHERE") ? "" : " WHERE pk = 1");
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            b < 5                       | <
            b != 5                      | <>
            b * 2 + 3                   | *
            b + 2 * 3                   | *
            b BETWEEN 1 AND 5           | between
            b BETWEEN 1 AND 5 AND true  | and
            b IN (1, 2)                 | in
            b LIKE 'x'                  | like
            b NOT LIKE 'x'              | not
            NOT b < 5                   | not
            b IS NOT MISSING            | not
            b < 5 OR size(c) = 1        | or
            size(b) < 'x' + 1           | <
            foo(b < 5)                  | <
            'x' + 1, c = b < 5          | <
            b < 5, c = foo(1)           | <
            if_not_exists(b < 5, 1)     | <
            set_add(a, <<'b'>>) < 1     | <
            """)
    void namesTheOutermostOperatorSetCannotRun(String value, String operator) {
        assertSetRefused(value, "Unsupported operator in Update Expression. Operator: " + operator);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            (b IS MISSING) = true         | IS operator is not supported in update expressions
            size(b) IS MISSING            | IS operator is not supported in update expressions
            foo(1), c = b < 5             | Unrecognized function: foo at 1:20:3
            set_add(a, <<'b'>>) + 1       | Unrecognized function: set_add at 1:20:7
            (set_add(a, <<'b'>>)) = 1     | Unrecognized function: set_add at 1:21:7
            (b + 1).c                     | Unexpected path component at 1:23:1
            (b = 1).c                     | Unexpected path component at 1:23:1
            (1).c                         | Unexpected path component at 1:21:1
            -b                            | Incorrect number of operands for operator or function; operator or function: -, number of operands: 1
            +(b + 1)                      | Incorrect number of operands for operator or function; operator or function: +, number of operands: 1
            b + 1 + 'x'                   | Incorrect operand type for operator or function; operator or function: +, operand type: S
            1 - (b = 1)                   | Incorrect operand type for operator or function; operator or function: -, operand type: BOOL
            list_append(b, c + 1)         | Incorrect operand type for operator or function; operator or function: list_append, operand type: {DECIMAL,FLOAT,INT,N,HD,DOUBLE}
            (b) = (b)                     | The first operand must be distinct from the remaining operands for this operator or function; operator: =, first operand: [b]
            if_not_exists(b, (b))         | The first operand must be distinct from the remaining operands for this operator or function; operator: if_not_exists, first operand: [b]
            if_not_exists(b = 1, 1)       | Operator or function requires a document path; operator or function: if_not_exists
            (b                            | Statement wasn't well formed, can't be processed: Expected RIGHT_PAREN
            ()                            | Statement wasn't well formed, can't be processed: Unexpected term
            b =                           | Statement wasn't well formed, can't be processed: Unexpected keyword
            """)
    void refusesAMisusedOperatorInSet(String value, String message) {
        assertSetRefused(value, message);
    }

    @Test
    void countsTheOperatorsAndFunctionsOfEverySet() {
        String most = "if_not_exists(b, 1" + " + 1".repeat(149) + "), c = 1" + " = 1".repeat(150);

        assertDoesNotThrow(() -> DynamoDbPartiQLParser.parse(
                "UPDATE \"t\" SET a = " + most + " WHERE pk = 1 AND d = 2", List.of()));
        assertSetRefused(most + " = 1 = 1", "The expression contains too many operators; operator count: 301");
        assertSetRefused(most + " = 1 + 'x'",
                "Incorrect operand type for operator or function; operator or function: +, operand type: S");
    }

    @Test
    void readsSetAddInParentheses() {
        Stmt.Update update = assertInstanceOf(Stmt.Update.class, DynamoDbPartiQLParser.parse(
                "UPDATE \"t\" SET a = ((set_add((a), (<<'b'>>)))), c = (1) WHERE pk = 1", List.of()));

        assertEquals(2, update.sets().size());
        assertInstanceOf(DynamoDbPartiQLParser.SetAdd.class, update.sets().getFirst());
    }

    private static void assertSetRefused(String value, String message) {
        String statement = "UPDATE \"t\" SET a = " + value + " WHERE pk = 1";
        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals(message, e.getMessage());
    }

    @Test
    void checksAParameterAsTheOperandOfAnUpdateFunction() {
        List<JsonNode> string = List.of(json("{\"S\":\"x\"}"));
        List<JsonNode> list = List.of(json("{\"L\":[]}"));
        List<JsonNode> stringSet = List.of(json("{\"SS\":[\"x\"]}"));
        String append = "UPDATE \"t\" SET a = list_append(a, ?) WHERE pk = 1";
        String add = "UPDATE \"t\" SET a = set_add(a, ?) WHERE pk = 1";

        assertDoesNotThrow(() -> DynamoDbPartiQLParser.parse(append, list));
        assertDoesNotThrow(() -> DynamoDbPartiQLParser.parse(add, stringSet));
        assertEquals("Incorrect operand type for operator or function; operator or function: list_append, "
                + "operand type: S",
                assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(append, string)).getMessage());
        assertEquals("The second argument to SET_ADD must be a value with type SET at 1:28:1",
                assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(add, string)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT * FROM "t" WHERE pk = ?                           | 0 | COUNT
            SELECT * FROM "t" WHERE pk = ? AND x = ?                 | 1 | COUNT
            DELETE FROM "t" WHERE pk = ?                             | 0 | COUNT
            INSERT INTO "t" VALUE {'pk': ?}                          | 0 | COUNT
            UPDATE "t" SET a = ? WHERE pk = 1                        | 0 | COUNT
            UPDATE "t" SET a = 1 WHERE pk = ?                        | 0 | COUNT
            SELECT * FROM "t" WHERE pk = ? AND foo(1)                | 0 | COUNT
            SELECT * FROM "t" WHERE foo(1) AND pk = ?                | 0 | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE pk = ? AND foo(1) AND x = ?      | 1 | Unrecognized function: foo at 1:36:3
            SELECT * FROM "t" WHERE pk = ? AND x = ? AND foo(1)      | 1 | COUNT
            SELECT * FROM "t" WHERE foo(?)                           | 0 | COUNT
            SELECT * FROM "t" WHERE pk = ? AND x = <<>>              | 0 | COUNT
            SELECT * FROM "t" WHERE x = <<>> AND pk = ?              | 0 | Empty bags are not supported
            SELECT * FROM "t" WHERE attribute_exists('a') AND pk = ? | 0 | COUNT
            SELECT * FROM "t" WHERE pk = ? AND                       | 0 | NWF Missing right-hand side expression of infix operator
            SELECT * FROM "" WHERE pk = ?                            | 0 | Path component cannot be an empty string
            SELECT * FROM "t" WHERE x = [?]                          | 0 | Unsupported data type: Parameter under key root[0] at 1:30:1
            SELECT * FROM "t" WHERE x = <<?>>                        | 0 | BAG at 1:31:1
            SELECT * FROM "t" WHERE x = <<?>>                        | 1 | BAG at 1:31:1
            SELECT * FROM "t" WHERE x = <<1, ?>>                     | 0 | Unsupported data type: Parameter under key root at 1:34:1
            SELECT * FROM "t" WHERE foo(?).a = 1                     | 0 | Unexpected path component at 1:25:3
            SELECT * FROM "t" WHERE foo(?) IS NULL                   | 0 | IS_LEFT
            SELECT * FROM "t" WHERE size(?)                          | 0 | COUNT
            UPDATE "t" SET a = ? WHERE foo(1)                        | 0 | Unrecognized function: foo at 1:28:3
            UPDATE "t" SET a = ? WHERE attribute_exists('a')         | 0 | DOCUMENT_PATH
            UPDATE "t" SET a = foo(1) WHERE pk = ?                   | 0 | COUNT
            UPDATE "t" SET a = ?, b = foo(1) WHERE pk = ?            | 1 | COUNT
            UPDATE "t" SET a = foo(1), b = ? WHERE pk = 1            | 0 | Unrecognized function: foo at 1:20:3
            UPDATE "t" SET a = ? REMOVE l[99999999999] WHERE pk = 1  | 0 | COUNT
            UPDATE "t" REMOVE l[99999999999] SET a = ? WHERE pk = 1  | 0 | LIST_INDEX at 1:21:11
            FROM "t" WHERE foo(1) SET a = ?                          | 0 | Unrecognized function: foo at 1:16:3
            FROM "t" WHERE pk = ? SET a = foo(1)                     | 0 | COUNT
            FROM "t" WHERE pk = ? SET a = foo(1), b = ?              | 1 | Unrecognized function: foo at 1:31:3
            UPDATE "t" SET ss = set_add(?) WHERE pk = 1              | 0 | SET_ADD must have exactly two arguments at 1:21:7
            UPDATE "t" SET ss = set_add(ss, ?) WHERE pk = 1          | 0 | COUNT
            UPDATE "t" SET ss = set_add(ss, ?).a WHERE pk = 1        | 0 | Unexpected path component at 1:21:7
            UPDATE "t" SET ss = set_add(ss, ?) + 1 WHERE pk = 1      | 0 | COUNT
            UPDATE "t" SET l = list_append(?) WHERE pk = 1           | 0 | COUNT
            INSERT INTO "t" ?                                        | 0 | MULTIPLE_ITEMS
            INSERT INTO "t" VALUE {'pk': 1, 'x': <<>>, 'y': ?}       | 0 | Empty bags are not supported
            INSERT INTO "t" VALUE {'pk': 1, 'y': ?, 'x': <<>>}       | 0 | COUNT
            """)
    void reportsAMissingParameterInStatementOrder(String statement, int parameters, String message) {
        String expected = message
                .replace("COUNT", "Number of parameters in request and statement don't match.")
                .replace("NWF ", "Statement wasn't well formed, can't be processed: ")
                .replace("BAG", "Unsupported data type in Bag. DynamoDB only supports either numbers or strings in bags")
                .replace("IS_LEFT", "The left hand side argument to IS must be a Variable Reference, Literal, or Path")
                .replace("DOCUMENT_PATH", "Operator or function requires a document path; operator or function: "
                        + "attribute_exists")
                .replace("LIST_INDEX", "List index is not within the allowable range; index: [99999999999]")
                .replace("MULTIPLE_ITEMS", "Unsupported operation: Inserting multiple items in a single statement "
                        + "is not supported, use \"INSERT INTO tableName VALUE item\" instead");

        assertEquals(expected, statementRefusal(statement, parameters));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM \"t\" WHERE pk = 'a'", "SELECT * FROM \"t\" WHERE pk = ?"})
    void ignoresAParameterTheStatementDoesNotUse(String statement) {
        assertDoesNotThrow(() -> DynamoDbPartiQLParser.parse(statement,
                List.of(json("{\"S\":\"x\"}"), json("{\"S\":\"y\"}"))));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            EXISTS(SELECT * FROM "t" WHERE pk = ?)                | 0 | EXISTS | COUNT
            EXISTS(SELECT * FROM "t" WHERE pk = ? AND foo(1))     | 0 | EXISTS | COUNT
            EXISTS(SELECT * FROM "t" WHERE foo(1) AND pk = ?)     | 0 | EXISTS | Unrecognized function: foo at 1:32:3
            EXISTS(SELECT * FROM "t" WHERE pk = <<>>)             | 0 | EXISTS | Empty bags are not supported
            EXISTS(SELECT * FROM "t" WHERE x = [?])               | 0 | EXISTS | Unsupported data type: Parameter under key root[0] at 1:37:1
            EXISTS(SELECT * FROM "t" WHERE l[99999999999] = 1)    | 0 | EXISTS | List index is not within the allowable range; index: [99999999999] at 1:34:11
            EXISTS(SELECT * FROM "t" WHERE pk = 1 AND x = 99e999) | 0 | EXISTS | Number overflow. Attempting to store a number with magnitude larger than supported range under root
            EXISTS(SELECT * FROM "t" WHERE attribute_exists(1))   | 0 | EXISTS | Operator or function requires a document path; operator or function: attribute_exists
            EXISTS(SELECT * FROM "t" WHERE pk = 1 AND s < true)   | 0 | EXISTS | Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            EXISTS(SELECT * FROM "t"."i"."x" WHERE pk = 1)        | 0 | EXISTS | A path may contain at most 2 components in the FROM clause
            EXISTS(SELECT * FROM "t" AS x WHERE pk = 1)           | 0 | EXISTS | Aliasing is not supported
            EXISTS(SELECT * FROM "t"."" WHERE pk = 1)             | 0 | EXISTS | Path component cannot be an empty string
            EXISTS(SELECT * FROM "t" WHERE pk = )                 | 0 | NWF    | NWF
            """)
    void refusesExistsOutsideATransactionOnceTheStatementParses(String statement, int parameters, String outside,
                                                               String inTransaction) {
        UnaryOperator<String> expand = message -> message
                .replace("EXISTS", "EXISTS can only be used in ExecuteTransaction write requests.")
                .replace("COUNT", "Number of parameters in request and statement don't match.")
                .replace("NWF", "Statement wasn't well formed, can't be processed: Unexpected term");

        assertEquals(expand.apply(outside), statementRefusal(statement, parameters));
        assertEquals(expand.apply(inTransaction), statementRefusal(statement, parameters, true));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            foo(1)               | CALL
            foo()                | CALL
            "foo"(1)             | CALL
            FOO (1)              | CALL
            foo(?)               | CALL
            foo(<<>>)            | CALL
            foo(1e999999)        | CALL
            foo(foo(1), a.b[0])  | CALL
            size(1)              | CALL
            attribute_exists(a)  | CALL
            upper('a')           | CALL
            EXISTS()             | CALL
            EXISTS(1, 2)         | CALL
            exists(foo(1))       | CALL
            ((foo(1)));          | CALL
            count(1)             | Unsupported operation: CallAgg
            count(*)             | Unsupported operation: CallAgg
            count(DISTINCT a)    | Unsupported operation: CallAgg
            foo(1).a             | Unsupported operation: Path
            foo(1)[0]            | Unsupported operation: Path
            foo(1) IS MISSING    | Unsupported operation: IsType
            foo(1)(2)            | NWF Unexpected token after expression
            foo(1 2)             | NWF Expected RIGHT_PAREN
            foo(1,)              | NWF Unexpected term
            foo(a, *)            | NWF Unexpected term
            foo(*)               | NWF foo(*) is not allowed
            count()              | NWF Aggregate functions are always unary
            """)
    void refusesACallStatementOnceItParses(String statement, String message) {
        String expected = message.replace("NWF ", "Statement wasn't well formed, can't be processed: ");

        assertEquals(expected.replace("CALL", "EXISTS can only be used in ExecuteTransaction write requests."),
                statementRefusal(statement, 0));
        assertEquals(expected.replace("CALL", "Unsupported operation in transaction."),
                statementRefusal(statement, 0, true));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            foo(SELECT * FROM "t" AS x)                                         | CALL
            foo((SELECT * FROM "t" WHERE pk = ?))                               | CALL
            EXISTS(SELECT * FROM "t" WHERE pk = 1, 1)                           | CALL
            EXISTS(SELECT * FROM "t" WHERE pk = 1).a                            | Unsupported operation: Path
            EXISTS(SELECT * FROM "t" WHERE pk = 1) IS MISSING                   | Unsupported operation: IsType
            foo(DELETE FROM "u" WHERE pk = 1)                                   | KEYWORD delete
            foo(UPDATE "u" SET a = 1 WHERE pk = 1)                              | KEYWORD null
            foo(INSERT INTO "u" VALUE {'pk': 1})                                | NWF Unable to parse statement
            foo((INSERT INTO "u" VALUE {'pk': 1}))                              | NWF Unable to parse statement
            count(INSERT INTO "u" VALUE {'pk': 1})                              | NWF Unable to parse statement
            [INSERT INTO "u" VALUE {'pk': 1}]                                   | NWF Unable to parse statement
            foo(foo(INSERT INTO "u" VALUE {'pk': 1}))                           | KEYWORD insert_into
            {'a': INSERT INTO "u" VALUE {'pk': 1}}                              | KEYWORD insert_into
            foo(INSERT INTO "u" VALUE {'pk': 1}).a                              | KEYWORD insert_into
            foo(INSERT INTO "u" VALUE {'pk': 1}, DELETE FROM "u" WHERE pk = 1)  | KEYWORD delete
            foo(SELECT * FROM "u" WHERE a = (INSERT INTO "u" VALUE {'pk': 1}))  | KEYWORD insert_into
            SELECT * FROM "t" WHERE a = (UPDATE "u" SET a = 1 WHERE pk = 1)     | KEYWORD null
            SELECT (DELETE FROM "u" WHERE pk = 1) FROM "t"                      | KEYWORD delete
            UPDATE "t" SET a = INSERT INTO "u" VALUE {'pk': 1} WHERE pk = 1     | KEYWORD insert_into
            foo(DELETE FROM "u" WHERE pk = 1) x                                 | NWF Unexpected token after expression
            foo(DELETE FROM "u" WHERE pk = 1, 1 2)                              | NWF Expected RIGHT_PAREN
            foo(SELECT * FROM "t" WHERE pk = )                                  | NWF Unexpected term
            EXISTS(SELECT * FROM "t" WHERE pk = 1                               | NWF Expected RIGHT_PAREN
            EXISTS(SELECT * FROM "t" WHERE pk = 1 AND a = (DELETE FROM "u" WHERE pk = 1)) | KEYWORD delete
            """)
    void refusesANestedStatementOnceTheWholeStatementParses(String statement, String message) {
        String expected = message
                .replaceAll("KEYWORD (\\S+)", "NWF Keyword $1 only expected at the top level in the query")
                .replace("NWF ", "Statement wasn't well formed, can't be processed: ");

        assertEquals(expected.replace("CALL", "EXISTS can only be used in ExecuteTransaction write requests."),
                statementRefusal(statement, 0));
        assertEquals(expected.replace("CALL", "Unsupported operation in transaction."),
                statementRefusal(statement, 0, true));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT * FROM "t" WHERE a = (SELECT * FROM "u")                     | Unsupported token in expression: SELECT at 1:30:6
            SELECT * FROM "t" WHERE (SELECT * FROM "u") = 1                     | Unsupported token in expression: SELECT at 1:26:6
            SELECT * FROM "t" WHERE a = select * from "u" WHERE pk = 1          | Unsupported token in expression: SELECT at 1:29:6
            SELECT * FROM "t" WHERE a IN [SELECT a FROM "u"]                    | Unsupported token in expression: SELECT at 1:31:6
            SELECT * FROM "t" WHERE attribute_exists(1) AND a = (SELECT * FROM "u" AS x WHERE foo(1)) | Unsupported token in expression: SELECT at 1:54:6
            SELECT * FROM "t" WHERE foo(1) AND a = (SELECT * FROM "u")          | Unrecognized function: foo at 1:25:3
            SELECT * FROM "t" WHERE a = <<>> AND b = (SELECT * FROM "u")        | Empty bags are not supported
            SELECT * FROM "t" AS x WHERE a = (SELECT * FROM "u")                | Aliasing is not supported
            SELECT * FROM "t" WHERE a = (SELECT a FROM "u").b                   | Unexpected path component at 1:30:6
            SELECT * FROM "t" WHERE a = [SELECT * FROM "u"]                     | Unsupported data type: Select under key root[0] at 1:30:6
            SELECT * FROM "t" WHERE a = <<SELECT * FROM "u">>                   | Unsupported data type in Bag. DynamoDB only supports either numbers or strings in bags at 1:31:6
            SELECT * FROM "t" WHERE a = <<1, SELECT * FROM "u">>                | Unsupported data type: Select under key root at 1:34:6
            UPDATE "t" SET a = (SELECT * FROM "u") + 1 WHERE pk = 1             | Unsupported token in expression: SELECT at 1:21:6
            UPDATE "t" SET a = (SELECT * FROM "u") WHERE foo(1)                 | Unrecognized function: foo at 1:46:3
            INSERT INTO "t" VALUE {'pk': (SELECT * FROM "u")}                   | Unsupported data type: SELECT under key root at 1:31:6
            SELECT (SELECT * FROM "u") FROM "t"                                 | Unexpected path component at 1:9:6
            SELECT * FROM "t" WHERE a = (SELECT * FROM "u"                      | Statement wasn't well formed, can't be processed: Expected RIGHT_PAREN
            """)
    void refusesANestedSelectWhereItsTermIsChecked(String statement, String message) {
        assertEquals(message, statementRefusal(statement, 0));
    }

    @Test
    void countsInOperandsWithTheOperandChecks() {
        String tooMany = "The IN operator is provided with too many operands; number of operands: 101";
        String in = "a IN [" + inValues(101) + "]";
        int foo = "SELECT * FROM \"t\" WHERE ".length() + in.length() + " AND ".length() + 1;

        assertEquals(tooMany, refusal(in + " AND a < true", 0));
        assertEquals(tooMany, refusal(in + " AND attribute_exists()", 0));
        assertEquals("Incorrect operand type for operator or function; operator or function: <, operand type: BOOL",
                refusal("a < true AND " + in, 0));
        assertEquals("Unrecognized function: foo at 1:" + foo + ":3", refusal(in + " AND foo(1)", 0));
    }

    @Test
    void readsAFunctionNameWithoutParenthesesAsAPath() {
        assertDoesNotThrow(() -> DynamoDbPartiQLParser.parse(
                "SELECT * FROM \"t\" WHERE begins_with = 1 AND contains.a = 1", List.of()));
    }

    @Test
    void namesWhatFollowsALongRunOfSigns() {
        AwsException e = assertThrows(AwsException.class,
                () -> DynamoDbPartiQLParser.parse(SELECT + "= " + "+ ".repeat(300_000), List.of()));

        assertEquals("Statement wasn't well formed, can't be processed: Unexpected term", e.getMessage());
    }

    @Test
    void refusesAStarStringInTheSelectListAsAValidationError() {
        AwsException e = assertThrows(AwsException.class,
                () -> DynamoDbPartiQLParser.parse("SELECT '*' FROM \"t\"", List.of()));

        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void parsesNotAheadOfThePredicateItNegates() {
        Stmt stmt = DynamoDbPartiQLParser.parse(
                "SELECT pk FROM \"t\" WHERE NOT begins_with(val, 'a')", List.of());

        Cond.Not not = assertInstanceOf(Cond.Not.class,
                assertInstanceOf(Stmt.Select.class, stmt).where().getFirst());
        assertInstanceOf(Cond.BeginsWith.class, not.operand());
    }

    @Test
    void parsesAGroupedOrAsASingleTopLevelCondition() {
        Stmt stmt = DynamoDbPartiQLParser.parse(
                "SELECT pk FROM \"t\" WHERE (pk = 'a' AND v = 1) OR (pk = 'b')", List.of());

        List<Cond> where = assertInstanceOf(Stmt.Select.class, stmt).where();
        assertEquals(1, where.size());
        Cond.Or or = assertInstanceOf(Cond.Or.class, where.getFirst());
        assertEquals(2, or.operands().size());
        assertInstanceOf(Cond.And.class, or.operands().getFirst());
    }

    @Test
    void rejectsAListIndexThatIsNotAWholeNumber() {
        AwsException e = assertThrows(AwsException.class,
                () -> DynamoDbPartiQLParser.parse("SELECT a[1.5] FROM \"t\" WHERE pk = 'p'", List.of()));

        assertEquals("ValidationException", e.getErrorCode());
    }

    @ParameterizedTest
    @CsvSource({
            ".73e1,    .73e1",
            "-.73e1,   -.73e1",
            "+.73e1,   .73e1",
            "5.,       5.",
            "5.e1,     5.e1",
            "7.31E+6,  7.31E+6",
            "-7,       -7"
    })
    void readsANumberLiteralWithALeadingPointOrAnExponent(String literal, String value) {
        Cond cond = firstCond(SELECT + "= " + literal);

        PVal val = assertInstanceOf(Cond.Eq.class, cond).val();
        assertEquals(value, assertInstanceOf(PVal.Num.class, val).v());
    }

    @Test
    void keepsAPointAfterANameAsAPathStep() {
        Cond cond = firstCond("SELECT pk FROM \"t\" WHERE a.b = 1");

        Path path = assertInstanceOf(Cond.Eq.class, cond).path();
        assertEquals(List.of(new Seg.Name("a"), new Seg.Name("b")), path.segments());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e2147483648", "1e-2147483648", "1.5e-2147483647", "1e99999999999"})
    void refusesAnExponentThatDoesNotFitAnInt(String literal) {
        AwsException e = assertThrows(AwsException.class, () -> firstCond(SELECT + "= " + literal));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("Statement wasn't well formed, can't be processed: ", e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM \"t\" WHERE pk = 1 # note",
            "SELECT FROM WHERE #",
            "SELECT * FROM \"t\" WHERE pk = 1e200 #",
            "SELECT * FROM \"t\" WHERE pk = 1 ~",
            "SELECT * FROM \"t\" WHERE pk = 1 !",
            "SELECT * FROM \"t\" WHERE pk = 1 `",
            "SELECT * FROM \"t\" WHERE é = 1",
            "SELECT * FROM \"t\" WHERE pk = 1١",
            "SELECT * FROM \"t\" WHERE pk = 1 ",
            "SELECT * FROM \"t\" WHERE pk = 1\u001c",
            "\0SELECT * FROM \"t\" WHERE pk = 1",
            "SELECT * FROM \"t\" WHERE pk = 'abc",
            "SELECT * FROM \"t\" WHERE pk = 'a''",
            "SELECT * FROM \"t\" WHERE \"pk = 1",
            "SELECT * FROM \"t"})
    void refusesAStatementTheLexerCannotRead(String statement) {
        assertEquals("Statement wasn't well formed, can't be processed: ", refusal(statement));
    }

    @ParameterizedTest
    @ValueSource(strings = {"$x", "x$", "$", "a$1"})
    void readsADollarSignInAName(String name) {
        Cond cond = firstCond("SELECT pk FROM \"t\" WHERE " + name + " = 1");

        Path path = assertInstanceOf(Cond.Eq.class, cond).path();
        assertEquals(List.of(new Seg.Name(name)), path.segments());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT * FROM "t" WHERE pk = 1e126                                        | OVERFLOW under root
            SELECT * FROM "t" WHERE pk = -1e-131                                      | UNDERFLOW under root
            SELECT * FROM "t" WHERE pk = 0e126                                        | OVERFLOW under root
            SELECT * FROM "t" WHERE pk = 0e-131                                       | UNDERFLOW under root
            SELECT * FROM "t" WHERE pk = 1e2147483646                                 | UNDERFLOW under root
            SELECT * FROM "t" WHERE pk = 0.01e2147483647                              | OVERFLOW under root
            SELECT * FROM "t" WHERE pk = 9.99999999999999999999999999999999999999e125 | OVERFLOW under root
            SELECT * FROM "t" WHERE pk = 123456789012345678901234567890123456789      | DIGITS under root
            SELECT * FROM "t" WHERE pk IN [1, 1e126]                                  | OVERFLOW under root
            SELECT * FROM "t" WHERE a = [1, 1e126]                                    | OVERFLOW under root[1]
            INSERT INTO "t" VALUE {'pk': 1, 'm': {'x': [1e126]}}                      | OVERFLOW under root.x[0]
            INSERT INTO "t" VALUE {'pk': 1, 'l': [{'x': <<1e126>>}]}                  | OVERFLOW under root[0].x
            SELECT * FROM "t" WHERE a = <<1e126, 1e126>>                              | OVERFLOW under root
            SELECT * FROM "t" WHERE pk = 1e126 AND a = <<1, 1>>                       | OVERFLOW under root
            SELECT * FROM "t" WHERE a = <<1, 1>> AND pk = 1e126                       | DUPLICATES
            UPDATE "t" SET a = 1e126 WHERE pk = 1e-131                                | UNDERFLOW under root
            UPDATE "t" SET a = <<1, 1>> WHERE pk = 1e126                              | OVERFLOW under root
            UPDATE "t" SET a = set_add(a, <<true>>) WHERE pk = 1e126                  | OVERFLOW under root
            UPDATE "t" SET a = set_add(a, <<true>>) WHERE pk = 1 AND                  | MISSING_RIGHT_HAND_SIDE
            SELECT * FROM "t" WHERE pk = 1e126 AND a < [1]                            | OVERFLOW under root
            SELECT * FROM "t" WHERE pk = 1e126 AND a = 1 AND                          | MISSING_RIGHT_HAND_SIDE
            SELECT * FROM "t" WHERE a = <<1, 1>> AND                                  | MISSING_RIGHT_HAND_SIDE
            """)
    void refusesALiteralItCannotStoreOnceTheStatementParses(String statement, String message) {
        String expected = message
                .replace("UNDERFLOW", "Number underflow. Attempting to store a number with magnitude smaller than "
                        + "supported range")
                .replace("OVERFLOW", "Number overflow. Attempting to store a number with magnitude larger than "
                        + "supported range")
                .replace("DIGITS", "Attempting to store more than 38 significant digits in a Number")
                .replace("DUPLICATES", "One or more parameter values were invalid: Input collection [1, 1] "
                        + "contains duplicates! under root")
                .replace("MISSING_RIGHT_HAND_SIDE", "Statement wasn't well formed, can't be processed: "
                        + "Missing right-hand side expression of infix operator");

        AwsException e = assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of()));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(expected, e.getMessage());
    }

    @Test
    void checksTheDepthOfALiteralOnceTheStatementParses() {
        String deep = "[".repeat(40) + "1" + "]".repeat(40);

        assertEquals("Statement wasn't well formed, can't be processed: Unexpected token after expression",
                refusal("INSERT INTO \"t\" VALUE {'pk': 1, 'a': " + deep + "} foo"));
        assertEquals("Number overflow. Attempting to store a number with magnitude larger than supported range under root",
                refusal("UPDATE \"t\" SET a = " + deep + " WHERE pk = 1e126"));
        assertEquals("Nesting Levels have exceeded supported limits under root" + "[0]".repeat(32),
                refusal("SELECT * FROM \"t\" WHERE a = " + "[".repeat(100_000) + "1" + "]".repeat(100_000)));
        assertTrue(refusal("SELECT * FROM \"t\" WHERE a = " + "<<".repeat(100_000) + "1" + ">>".repeat(100_000))
                .startsWith("Unsupported data type in Bag."));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT * FROM "t" a WHERE pk = 1                        | ALIASING
            SELECT * FROM "t" AS "a"                                | ALIASING
            SELECT * FROM "t"."i" AS a AT i BY b                    | ALIASING
            SELECT * FROM "t" at i ORDER BY pk                      | ALIASING
            UPDATE "t" a SET b = 1e126 WHERE pk = 1e126             | ALIASING
            FROM "t" a WHERE pk = 1 SET b = 1                       | ALIASING
            DELETE FROM "t" a WHERE pk = 1 RETURNING ALL NEW *      | ALIASING
            SELECT * FROM ""."i"."x" a WHERE b < [1]                | ALIASING
            SELECT * FROM "t" a WHERE pk =                          | NWF Missing right-hand side expression of infix operator
            SELECT * FROM "t" AS WHERE pk = 1                       | NWF Expected identifier for AS-alias
            SELECT * FROM "t" AS exists                             | NWF Expected identifier for AS-alias
            SELECT * FROM "t" a AT                                  | NWF Expected identifier for AT-alias
            SELECT * FROM "t" BY old                                | NWF Expected identifier for BY-alias
            SELECT * FROM "t" a AS b                                | LEFTOVER
            SELECT * FROM "t" size WHERE pk = 1                     | LEFTOVER
            SELECT * FROM "t"."i"."x" WHERE pk =                    | NWF Missing right-hand side expression of infix operator
            SELECT * FROM "t"."i"."" WHERE pk = 1e126               | Path component cannot be an empty string
            SELECT * FROM "t"."i"."x" WHERE b < [1]                 | A path may contain at most 2 components in the FROM clause
            DELETE FROM "" WHERE pk = 1 RETURNING ALL NEW *         | Path component cannot be an empty string
            DELETE FROM "t" WHERE pk = 1e126 RETURNING ALL NEW *    | OVERFLOW
            DELETE FROM "t" WHERE pk = 1 RETURNING ALL NEW * x      | LEFTOVER
            INSERT INTO "t" a VALUE {'pk': 1}                       | LEFTOVER
            INSERT INTO "t" {'pk': 1e126};                          | MULTIPLE_ITEMS
            INSERT INTO "t" list_append(a)                          | MULTIPLE_ITEMS
            INSERT INTO "t" AS a VALUE {'pk': 1}                    | NWF Unexpected term
            SELECT * FROM "t" WHERE at = 1                          | NWF Unexpected term
            UPDATE "t" SET as = 1 WHERE pk = 1                      | NWF Expected identifier for simple path
            """)
    void refusesATableAliasOnceTheStatementParses(String statement, String message) {
        String expected = message
                .replace("ALIASING", "Aliasing is not supported")
                .replace("LEFTOVER", "NWF Unexpected token after expression")
                .replace("NWF ", "Statement wasn't well formed, can't be processed: ")
                .replace("OVERFLOW", "Number overflow. Attempting to store a number with magnitude larger than "
                        + "supported range under root")
                .replace("MULTIPLE_ITEMS", "Unsupported operation: Inserting multiple items in a single statement "
                        + "is not supported, use \"INSERT INTO tableName VALUE item\" instead");

        assertEquals(expected, refusal(statement));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            x IS INT4                               | Unsupported operation: IsType
            x is character varying;                 | Unsupported operation: IsType
            ((x) IS NULL) IS TIME WITH TIME ZONE    | Unsupported operation: IsType
            "size"                                  | Unsupported operation: Id
            begins_with                             | Unsupported operation: Id
            x.y[0]                                  | Unsupported operation: Path
            (x).y                                   | Unsupported operation: Path
            'a'[0]                                  | Unsupported operation: Path
            ?.x                                     | Unsupported operation: Path
            <<1>>[0]                                | Unsupported operation: Path
            (-1).x                                  | Unsupported operation: Path
            (x IS NOT NULL).y                       | Unsupported operation: Path
            - 1                                     | Unsupported operation: Lit
            - + 1                                   | Unsupported operation: Lit
            -((1))                                  | Unsupported operation: Lit
            1e126                                   | Unsupported operation: Lit
            NULL                                    | Unsupported operation: Lit
            MISSING                                 | Unsupported operation: Missing
            ?                                       | Unsupported operation: Parameter
            [1e126]                                 | Unsupported operation: List
            {}                                      | Unsupported operation: Struct
            <<1, 1>>                                | Unsupported operation: Bag
            x IS NOT NULL IS NULL                   | Unsupported operation: IsType
            -x IS NULL                              | Unsupported operation: IsType
            -(1) IS NULL                            | Unsupported operation: IsType
            (x).y IS NULL                           | Unsupported operation: IsType
            x IS FOO                                | NWF Expected type name
            x IS NOT                                | NWF Expected type name
            x IS INT4(1)                            | NWF is type argument integer4 must have arity of 0..0
            x IS INT4 y                             | NWF Unexpected token after expression
            x AS y                                  | NWF Unexpected token after expression
            x IS NOT NULL y                         | NWF Unexpected token after expression
            -x y                                    | NWF Unexpected token after expression
            x IS NULL.y                             | NWF Unexpected token after expression
            (x) (1)                                 | NWF Unexpected token after expression
            ()                                      | NWF Unexpected term
            (WHERE                                  | NWF Unexpected keyword
            ((x)                                    | NWF Expected RIGHT_PAREN
            (x IS NOT NULL                          | NWF Expected RIGHT_PAREN
            SLECT * FROM "t" WHERE pk = 'a'         | NWF Expected data manipulation
            """)
    void refusesAStatementThatIsOneTermByItsKind(String statement, String message) {
        assertEquals(message.replace("NWF ", "Statement wasn't well formed, can't be processed: "), refusal(statement));
    }

    private static final String ITEM_HEAD =
            "INSERT INTO \"pl1t0000000000000\" VALUE {'pk': 'p', 'sk': '000000', ";

    private static String tupleKeyMessage(String message) {
        return message
                .replace("KEY ", "Tuple keys must be of type String. Actual type: ")
                .replace("DUP ", "Duplicate keys in tuple. Key: ")
                .replace("EMPTY", "Path component cannot be an empty string")
                .replace("OVERFLOW", "Number overflow. Attempting to store a number with magnitude larger than "
                        + "supported range")
                .replace("NWF ", "Statement wasn't well formed, can't be processed: ");
    }

    private static String valueMessage(String message) {
        return tupleKeyMessage(message
                .replace("UDT ", "Unsupported data type: ")
                .replace("BAG", "Unsupported data type in Bag. DynamoDB only supports either numbers or strings in bags"));
    }

    private static String tupleKeyRefusal(String statement) {
        JsonNode parameter = JacksonConfig.jsonMapper().readTree("{\"S\":\"k\"}");
        List<JsonNode> values = statement.chars().filter(c -> c == '?').mapToObj(c -> parameter).toList();
        return assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, values)).getMessage();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            foo: 1                     | KEY Id under root at 1:67:3
            Foo: 1                     | KEY Id under root at 1:67:3
            begins_with: 1             | KEY Id under root at 1:67:11
            pk: 1                      | KEY Id under root at 1:67:2
            "value": 1                 | KEY Id under root at 1:67:7
            "": 1                      | KEY Id under root at 1:67:2
            $a: 1                      | KEY Id under root at 1:67:2
            _a: 1                      | KEY Id under root at 1:67:2
            null: 1                    | KEY NULL under root at 1:67:4
            NULL: 1                    | KEY NULL under root at 1:67:4
            true: 1                    | KEY BOOL under root at 1:67:4
            TRUE: 1                    | KEY BOOL under root at 1:67:4
            false: 1                   | KEY BOOL under root at 1:67:5
            missing: 1                 | KEY Missing under root at 1:67:7
            MISSING: 1                 | KEY Missing under root at 1:67:7
            1: 1                       | KEY INT under root at 1:67:1
            -1: 1                      | KEY INT under root at 1:68:1
            +1: 1                      | KEY INT under root at 1:68:1
            - 1: 1                     | KEY INT under root at 1:69:1
            1.5: 1                     | KEY DECIMAL under root at 1:67:3
            -1.5: 1                    | KEY DECIMAL under root at 1:68:3
            1e2: 1                     | KEY DECIMAL under root at 1:67:3
            1e200: 1                   | KEY DECIMAL under root at 1:67:5
            ?: 1                       | KEY Parameter under root at 1:67:1
            [1]: 1                     | KEY List under root at 1:67:1
            [foo]: 1                   | KEY List under root at 1:67:1
            <<1>>: 1                   | KEY Bag under root at 1:67:2
            <<>>: 1                    | KEY Bag under root at 1:67:2
            {'a': 1}: 1                | KEY Struct under root at 1:67:1
            {foo: 1}: 1                | KEY Struct under root at 1:67:1
            foo.bar: 1                 | KEY Path under root at 1:67:3
            foo[0]: 1                  | KEY Path under root at 1:67:3
            foo.bar.baz: 1             | KEY Path under root at 1:67:3
            "a"."b": 1                 | KEY Path under root at 1:67:3
            'a'.b: 1                   | KEY Path under root at 1:67:3
            'a'[0]: 1                  | KEY Path under root at 1:67:3
            'it''s'.b: 1               | KEY Path under root at 1:67:7
            foo(1): 1                  | KEY Call under root at 1:67:3
            size(a): 1                 | KEY Call under root at 1:67:4
            count(*): 1                | KEY CallAgg under root at 1:67:5
            SELECT a FROM "pl1t0000000000000": 1 | KEY Select under root at 1:67:6
            'm': {foo: 1}              | KEY Id under root at 1:73:3
            'm': {1: 1}                | KEY INT under root at 1:73:1
            'm': {"foo": 1}            | KEY Id under root at 1:73:5
            'l': [{foo: 1}]            | KEY Id under root[0] at 1:74:3
            'm': {'a': {foo: 1}}       | KEY Id under root.a at 1:79:3
            - - 1: 1                   | KEY INT under root at 1:71:1
            +-1: 1                     | KEY INT under root at 1:69:1
            -+1: 1                     | KEY INT under root at 1:69:1
            + + 1: 1                   | KEY INT under root at 1:71:1
            - -1: 1                    | KEY INT under root at 1:70:1
            - + - 1: 1                 | KEY INT under root at 1:73:1
            - 1.5: 1                   | KEY DECIMAL under root at 1:69:3
            -1e200: 1                  | KEY DECIMAL under root at 1:68:5
            1e400: 1                   | KEY DECIMAL under root at 1:67:5
            """)
    void refusesATupleKeyThatIsNotAString(String member, String message) {
        assertEquals(tupleKeyMessage(message), tupleKeyRefusal(ITEM_HEAD + member + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            foo: bar                   | KEY Id under root at 1:67:3
            foo: {'a': bar}            | KEY Id under root at 1:67:3
            foo: 1, 'a': 1e200         | KEY Id under root at 1:67:3
            'a': 1e200, foo: 1         | OVERFLOW under root
            foo: 1, 'a': nope(1)       | KEY Id under root at 1:67:3
            's': <<>>, foo: 1          | Empty bags are not supported
            foo: 1, foo: 2             | KEY Id under root at 1:67:3
            'foo': 1, foo: 2           | KEY Id under root at 1:77:3
            '1': 1, 1: 2               | KEY INT under root at 1:75:1
            null: 1, null: 2           | KEY NULL under root at 1:67:4
            foo: 1, 'foo': 2, 'foo': 3 | KEY Id under root at 1:67:3
            '': 1                      | EMPTY
            'm': {'': 1}               | EMPTY
            'l': [{'': 1}]             | EMPTY
            '': bar                    | EMPTY
            '': 1, foo: 1              | EMPTY
            foo: 1, '': 1              | KEY Id under root at 1:67:3
            '': 1, 'a': 1e200          | EMPTY
            'a': 1e200, '': 1          | OVERFLOW under root
            '': 1, '': 2               | EMPTY
            '': 1, 'a': 1, 'a': 2      | EMPTY
            - 1: 1, - 1: 2             | KEY INT under root at 1:69:1
            +1: 1, +1: 2               | KEY INT under root at 1:68:1
            -1: 1, -1: 2               | KEY INT under root at 1:68:1
            'm': {- 1: 1, - 1: 2}      | KEY INT under root at 1:75:1
            ?: 1, ?: 2                 | KEY Parameter under root at 1:67:1
            [1]: 1, [1]: 2             | KEY List under root at 1:67:1
            'm': {foo: 1, foo: 2}      | KEY Id under root at 1:73:3
            1: 1, 'a': 1, 'a': 2       | KEY INT under root at 1:67:1
            """)
    void refusesTupleKeysInStatementOrder(String member, String message) {
        assertEquals(tupleKeyMessage(message), tupleKeyRefusal(ITEM_HEAD + member + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            'a': 1, 'a': 2                        | DUP a under root at 1:75:3
            'pk': 'q'                             | DUP pk under root at 1:67:4
            'a': 1, 'a': 2, 'a': 3                | DUP a under root at 1:75:3
            'a': 1, 'b': 2, 'b': 3, 'a': 4        | DUP b under root at 1:83:3
            'it''s': 1, 'it''s': 2                | DUP it's under root at 1:79:7
            'a b': 1, 'a b': 2                    | DUP a b under root at 1:77:5
            'a': 1, 'a': 2, foo: 1                | DUP a under root at 1:75:3
            foo: 1, 'a': 1, 'a': 2                | KEY Id under root at 1:67:3
            'a': 1, 'a': 2, '': 1                 | DUP a under root at 1:75:3
            'a': 1, 'b': 1e200, 'a': 2            | OVERFLOW under root
            'a': 1, 'a': 1e200                    | OVERFLOW under root
            'a': 1, 'a': 2, 'b': 1e200            | DUP a under root at 1:75:3
            'm': {'a': 1, 'a': 2}                 | DUP a under root at 1:72:1
            'l': [{'a': 1, 'a': 2}]               | DUP a under root[0] at 1:73:1
            'm': {'x': {'a': 1, 'a': 2}}          | DUP a under root.x at 1:78:1
            'm': {'a': 1, 'a': 2, 'a': 3}         | DUP a under root at 1:72:1
            'm': {'a': 1, 'b': 2, 'b': 3, 'a': 4} | DUP b under root at 1:72:1
            'm': {'a': 1, 'a': 2}, foo: 1         | DUP a under root at 1:72:1
            'm': {'a': 1, 'a': 2, foo: 1}         | DUP a under root at 1:72:1
            'm': {'a': 1, 'a': 1e200}             | OVERFLOW under root.a
            'm': {'a': 1, 'a': 2, 'b': 1e200}     | DUP a under root at 1:72:1
            'm': {'b': 1e200, 'a': 1, 'a': 2}     | OVERFLOW under root.b
            'a': 1, 'a': {'b': 1, 'b': 2}         | DUP b under root at 1:80:1
            'a': {'b': 1, 'b': 2}, 'a': 1         | DUP b under root at 1:72:1
            """)
    void refusesARepeatedTupleKey(String member, String message) {
        assertEquals(tupleKeyMessage(message), tupleKeyRefusal(ITEM_HEAD + member + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            select: 1                  | NWF Unexpected term
            update: 1                  | NWF Expected identifier for simple path
            *: 1                       | NWF Unexpected term
            """)
    void keepsTheErrorsOfANestedStatementUsedAsAKey(String member, String message) {
        assertEquals(tupleKeyMessage(message), tupleKeyRefusal(ITEM_HEAD + member + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            'a' 'b': 1 | NWF Expected COLON
            a b: 1 | NWF Expected COLON
            'a'(1): 1 | NWF Expected COLON
            foo 'a': 1 | NWF Expected COLON
            1 foo: 1 | NWF Expected COLON
            true foo: 1 | NWF Expected COLON
            ? foo: 1 | NWF Expected COLON
            [1] foo: 1 | NWF Expected COLON
            foo | NWF Expected COLON
            'a' 1 | NWF Expected COLON
            """)
    void requiresAColonAfterATupleKey(String member, String message) {
        assertEquals(tupleKeyMessage(message), tupleKeyRefusal(ITEM_HEAD + member + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            INSERT INTO "pl1t0000000000000" VALUE {pk: 'p', 'sk': 'x'}                            | KEY Id under root at 1:40:2
            UPDATE "pl1t0000000000000" SET m = {foo: 1} WHERE pk = 'p' AND sk = 'u'               | KEY Id under root at 1:37:3
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND m = {foo: 1}                     | KEY Id under root at 1:59:3
            UPDATE "pl1t0000000000000" SET m = {'a': 1, 'a': 2} WHERE pk = 'p' AND sk = 'u'       | DUP a under root at 1:36:1
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND m = {'a': 1, 'a': 2}             | DUP a under root at 1:58:1
            UPDATE "pl1t0000000000000" SET m = {'': 1} WHERE pk = 'p' AND sk = 'u'                | EMPTY
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND m = {'': 1}                      | EMPTY
            """)
    void refusesTupleKeysInAnyStatement(String statement, String message) {
        assertEquals(tupleKeyMessage(message), tupleKeyRefusal(statement));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            UPDATE "pl1t0000000000000" SET m = {foo: 1} WHERE pk = 1e200                                             | OVERFLOW under root
            UPDATE "pl1t0000000000000" SET m = {foo: 1} WHERE pk = 'p' AND sk = 'u' AND a = {bar: 1}                 | KEY Id under root at 1:82:3
            UPDATE "pl1t0000000000000" SET m = {'a': 1, 'a': 2} WHERE pk = 'p' AND sk = 'u' AND a = {'b': 1, 'b': 2} | DUP b under root at 1:89:1
            UPDATE "pl1t0000000000000" SET m = 1e200 WHERE pk = 'p' AND sk = 'u' AND a = {bar: 1}                    | KEY Id under root at 1:79:3
            UPDATE "pl1t0000000000000" SET m = {foo: 1}, n = 1e200 WHERE pk = 'p' AND sk = 'u'                       | KEY Id under root at 1:37:3
            UPDATE "pl1t0000000000000" SET n = 1e200, m = {foo: 1} WHERE pk = 'p' AND sk = 'u'                       | OVERFLOW under root
            FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND a = {bar: 1} SET m = {foo: 1}                   | KEY Id under root at 1:63:3
            """)
    void refusesTheWhereClauseBeforeTupleKeysInSet(String statement, String message) {
        assertEquals(tupleKeyMessage(message), tupleKeyRefusal(statement));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        'v': yes       | UDT yes under key root at 1:72:3
        'v': Yes       | UDT Yes under key root at 1:72:3
        'v': "foo"     | UDT foo under key root at 1:72:5
        'v': $a        | UDT $a under key root at 1:72:2
        'v': a1        | UDT a1 under key root at 1:72:2
        'v': a_b       | UDT a_b under key root at 1:72:3
        'v': "select"  | UDT select under key root at 1:72:8
        'v': foo.bar   | UDT PATH under key root at 1:72:3
        'v': foo[0]    | UDT PATH under key root at 1:72:3
        'v': foo[0][1] | UDT PATH under key root at 1:72:3
        'v': a.b.c     | UDT PATH under key root at 1:72:1
        'v': a[0].b    | UDT PATH under key root at 1:72:1
        'v': "a"."b"   | UDT PATH under key root at 1:72:3
        'v': "foo"[0]  | UDT PATH under key root at 1:72:5
        'v': foo."bar" | UDT PATH under key root at 1:72:3
        'v': missing   | UDT MISSING under key root at 1:72:7
        'v': MISSING   | UDT MISSING under key root at 1:72:7
            """)
    void refusesAnItemValueThatIsNotALiteral(String member, String message) {
        assertEquals(valueMessage(message), tupleKeyRefusal(ITEM_HEAD + member + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        'm': {'a': foo}          | UDT Id under key root.a at 1:78:3
        'm': {'a': 1, 'b': foo}  | UDT Id under key root.b at 1:86:3
        'm': {'a': {'b': foo}}   | UDT Id under key root.a.b at 1:84:3
        'l': [foo]               | UDT Id under key root[0] at 1:73:3
        'l': [1, foo]            | UDT Id under key root[1] at 1:76:3
        'l': [[foo]]             | UDT Id under key root[0][0] at 1:74:3
        'm': {'a': [foo]}        | UDT Id under key root.a[0] at 1:79:3
        'l': [{'a': foo}]        | UDT Id under key root[0].a at 1:79:3
        'l': [[foo], [bar]]      | UDT Id under key root[0][0] at 1:74:3
        'm': {'a': [{'b': foo}]} | UDT Id under key root.a[0].b at 1:85:3
        'm': {'a': "foo"}        | UDT Id under key root.a at 1:78:5
        'l': ["foo"]             | UDT Id under key root[0] at 1:73:5
        'l': [$a]                | UDT Id under key root[0] at 1:73:2
        'm': {'a': FOO}          | UDT Id under key root.a at 1:78:3
        'm': {'a': _x}           | UDT Id under key root.a at 1:78:2
        'm': {'a': "select"}     | UDT Id under key root.a at 1:78:8
        'm': {'a': foo.bar}      | UDT Path under key root.a at 1:78:3
        'm': {'a': foo[0]}       | UDT Path under key root.a at 1:78:3
        'm': {'a': foo[0].b}     | UDT Path under key root.a at 1:78:3
        'l': [foo.bar]           | UDT Path under key root[0] at 1:73:3
        'l': [foo.bar[0]]        | UDT Path under key root[0] at 1:73:3
        'm': {'a': "a"."b"}      | UDT Path under key root.a at 1:78:3
        'l': ["a"."b"]           | UDT Path under key root[0] at 1:73:3
        'm': {'a': missing}      | UDT Missing under key root.a at 1:78:7
        'm': {'a': MISSING}      | UDT Missing under key root.a at 1:78:7
        'l': [missing]           | UDT Missing under key root[0] at 1:73:7
            """)
    void refusesAMemberThatIsNotALiteral(String member, String message) {
        assertEquals(valueMessage(message), tupleKeyRefusal(ITEM_HEAD + member + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        's': <<foo>>                | BAG at 1:74:3
        's': <<foo, 'a'>>           | BAG at 1:74:3
        's': <<"foo">>              | BAG at 1:74:5
        's': <<"foo", 'a'>>         | BAG at 1:74:5
        's': <<foo.bar>>            | BAG at 1:74:3
        's': <<foo.bar, 1>>         | BAG at 1:74:3
        's': <<foo[0]>>             | BAG at 1:74:3
        's': <<missing>>            | BAG at 1:74:7
        's': <<missing, 'a'>>       | BAG at 1:74:7
        's': <<true>>               | BAG at 1:74:4
        's': <<null>>               | BAG at 1:74:4
        's': <<null, 'a'>>          | BAG at 1:74:4
        's': <<[1]>>                | BAG at 1:74:1
        's': <<{'a': 1}>>           | BAG at 1:74:1
        's': <<<<1>>>>              | BAG at 1:74:2
        's': <<<<>>>>               | BAG at 1:74:2
        's': <<[foo]>>              | BAG at 1:74:1
        's': <<[1e200]>>            | BAG at 1:74:1
        's': <<foo, bar>>           | BAG at 1:74:3
        's': <<true, foo>>          | BAG at 1:74:4
        's': <<foo, true>>          | BAG at 1:74:3
        'm': {'a': <<foo>>}         | BAG at 1:80:3
        'l': [<<true>>]             | BAG at 1:75:4
        'm': {'a': {'b': <<true>>}} | BAG at 1:86:4
            """)
    void reportsTheFirstSetMemberWithItsPosition(String member, String message) {
        assertEquals(valueMessage(message), tupleKeyRefusal(ITEM_HEAD + member + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        's': <<'a', foo>>           | UDT Id under key root at 1:79:3
        's': <<1, foo>>             | UDT Id under key root at 1:77:3
        's': <<'a', "foo">>         | UDT Id under key root at 1:79:5
        's': <<1, "foo">>           | UDT Id under key root at 1:77:5
        's': <<'a', foo.bar>>       | UDT Path under key root at 1:79:3
        's': <<1, foo.bar>>         | UDT Path under key root at 1:77:3
        's': <<1, foo[0]>>          | UDT Path under key root at 1:77:3
        's': <<'a', missing>>       | UDT Missing under key root at 1:79:7
        's': <<1, missing>>         | UDT Missing under key root at 1:77:7
        's': <<'a', foo, true>>     | UDT Id under key root at 1:79:3
        's': <<1, foo, 'a'>>        | UDT Id under key root at 1:77:3
        's': <<'a', foo, null>>     | UDT Id under key root at 1:79:3
        's': <<'a', missing, null>> | UDT Missing under key root at 1:79:7
        's': <<1, missing, null>>   | UDT Missing under key root at 1:77:7
        's': <<1, foo, 1e200>>      | UDT Id under key root at 1:77:3
        's': <<'a', 'a', foo>>      | UDT Id under key root at 1:84:3
        's': <<1, 1, foo>>          | UDT Id under key root at 1:80:3
        'm': {'a': <<'a', foo>>}    | UDT Id under key root.a at 1:85:3
        'l': [<<'a', foo>>]         | UDT Id under key root[0] at 1:80:3
        's': <<1, 'a', foo>>        | BAG
            """)
    void refusesALaterSetMemberThatIsNotALiteral(String member, String message) {
        assertEquals(valueMessage(message), tupleKeyRefusal(ITEM_HEAD + member + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        'a': 1e200, 'b': bar             | OVERFLOW under root
        'a': bar, 'b': 1e200             | UDT bar under key root at 1:72:3
        'm': {'x': foo}, 'b': bar        | UDT Id under key root.x at 1:78:3
        'a': bar, 'm': {'x': foo}        | UDT bar under key root at 1:72:3
        'm': {foo: 1}, 'b': bar          | KEY Id under root at 1:73:3
        'a': bar, foo: 1                 | UDT bar under key root at 1:72:3
        'a': bar, 'm': {foo: 1}          | UDT bar under key root at 1:72:3
        's': <<>>, 'b': bar              | Empty bags are not supported
        'a': bar, 's': <<>>              | UDT bar under key root at 1:72:3
        'a': foo(1), 'b': bar            | UDT foo under key root at 1:72:3
        'a': bar, 'b': foo(1)            | UDT bar under key root at 1:72:3
        'a': missing, 'b': 1e200         | UDT MISSING under key root at 1:72:7
        'a': 1e200, 'b': missing         | OVERFLOW under root
        'a': foo.bar, 'b': bar           | UDT PATH under key root at 1:72:3
        'l': [foo, 1e200]                | UDT Id under key root[0] at 1:73:3
        'l': [1e200, foo]                | OVERFLOW under root[0]
        'l': [missing, foo]              | UDT Missing under key root[0] at 1:73:7
        'm': {'a': 1e200, 'b': foo}      | OVERFLOW under root.a
        's': <<true>>, 'b': bar          | BAG at 1:74:4
        'a': bar, 's': <<true>>          | UDT bar under key root at 1:72:3
        's': <<true>>, 'n': 1e200        | BAG at 1:74:4
        'n': 1e200, 's': <<true>>        | OVERFLOW under root
        's': <<'a', foo>>, 'm': {bar: 1} | UDT Id under key root at 1:79:3
        's': <<foo>>, 'm': {bar: 1}      | BAG at 1:74:3
        'a': 1, 'a': bar                 | UDT bar under key root at 1:80:3
        'a': bar, 'a': 1                 | UDT bar under key root at 1:72:3
        'a': 1, 'b': bar, 'a': 2         | UDT bar under key root at 1:80:3
        'v': missing, 'v': 1             | UDT MISSING under key root at 1:72:7
        'm': {'a': 1, 'a': foo}          | UDT Id under key root.a at 1:86:3
        'm': {'a': foo, 'a': 1}          | UDT Id under key root.a at 1:78:3
        'm': {'a': missing, 'a': 1}      | UDT Missing under key root.a at 1:78:7
        'l': [bar, {'a': 1, 'a': 2}]     | UDT Id under key root[0] at 1:73:3
        'a': bar, '': 1                  | UDT bar under key root at 1:72:3
        'm': {'a': foo, '': 1}           | UDT Id under key root.a at 1:78:3
        'm': {'': 1, 'a': foo}           | EMPTY
            """)
    void refusesValuesThatAreNotLiteralsInStatementOrder(String member, String message) {
        assertEquals(valueMessage(message), tupleKeyRefusal(ITEM_HEAD + member + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        INSERT INTO "pl1t0000000000000" VALUE {'pk': foo, 'sk': 's'}                                     | UDT foo under key root at 1:46:3
        INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': missing}                                 | UDT MISSING under key root at 1:57:7
        UPDATE "pl1t0000000000000" SET m = {'a': foo} WHERE pk = 'p' AND sk = 'u'                        | UDT Id under key root.a at 1:42:3
        UPDATE "pl1t0000000000000" SET l = [foo] WHERE pk = 'p' AND sk = 'u'                             | UDT Id under key root[0] at 1:37:3
        UPDATE "pl1t0000000000000" SET l = [missing] WHERE pk = 'p' AND sk = 'u'                         | UDT Missing under key root[0] at 1:37:7
        UPDATE "pl1t0000000000000" SET m = {'a': missing} WHERE pk = 'p' AND sk = 'u'                    | UDT Missing under key root.a at 1:42:7
        UPDATE "pl1t0000000000000" SET m = {'a': foo.bar} WHERE pk = 'p' AND sk = 'u'                    | UDT Path under key root.a at 1:42:3
        UPDATE "pl1t0000000000000" SET s = <<foo>> WHERE pk = 'p' AND sk = 'u'                           | BAG at 1:38:3
        UPDATE "pl1t0000000000000" SET s = <<'a', foo>> WHERE pk = 'p' AND sk = 'u'                      | UDT Id under key root at 1:43:3
        UPDATE "pl1t0000000000000" SET l = list_append(l, [foo]) WHERE pk = 'p' AND sk = 'u'             | UDT Id under key root[0] at 1:52:3
        UPDATE "pl1t0000000000000" SET s = set_add(s, <<foo>>) WHERE pk = 'p' AND sk = 'u'               | BAG at 1:49:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND m = {'a': foo}                              | UDT Id under key root.a at 1:64:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = <<foo>>                                 | BAG at 1:60:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = <<true>>                                | BAG at 1:60:4
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = <<'a', foo>>                            | UDT Id under key root at 1:65:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = [foo]                                   | UDT Id under key root[0] at 1:59:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = [missing]                               | UDT Missing under key root[0] at 1:59:7
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = [foo, missing]             | UDT Id under key root[0] at 1:72:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = {'a': missing}             | UDT Missing under key root.a at 1:77:7
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v IN [[missing]]               | UDT Missing under key root[0] at 1:74:7
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v IN [[foo]]                   | UDT Id under key root[0] at 1:74:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v IN [{'a': foo.bar}]          | UDT Path under key root.a at 1:79:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v IN [<<foo>>]                 | BAG at 1:75:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v BETWEEN [foo] AND [1]        | UDT Id under key root[0] at 1:78:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND contains(v, [foo])             | UDT Id under key root[0] at 1:80:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND begins_with(v, {'a': missing}) | UDT Missing under key root.a at 1:88:7
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND contains(v, <<foo>>)           | BAG at 1:81:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND size([foo]) = 1                | UDT Id under key root[0] at 1:73:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND NOT v = [foo]                  | UDT Id under key root[0] at 1:76:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND (v = [foo] OR v = 1)           | UDT Id under key root[0] at 1:73:3
        DELETE FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = [foo]                        | UDT Id under key root[0] at 1:70:3
            """)
    void refusesMembersThatAreNotLiteralsInAnyStatement(String statement, String message) {
        assertEquals(valueMessage(message), tupleKeyRefusal(statement));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = [foo] AND a = 1e200    | UDT Id under key root[0] at 1:72:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND a = 1e200 AND v = [foo]    | OVERFLOW under root
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = [foo] AND w = <<true>> | UDT Id under key root[0] at 1:72:3
        SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND w = <<true>> AND v = [foo] | BAG at 1:73:4
        UPDATE "pl1t0000000000000" SET l = [foo] WHERE pk = 'p' AND sk = 'u' AND v = [bar]           | UDT Id under key root[0] at 1:79:3
        UPDATE "pl1t0000000000000" SET l = [foo] WHERE pk = 'p' AND sk = 'u' AND v = <<true>>        | BAG at 1:80:4
        UPDATE "pl1t0000000000000" SET s = <<true>> WHERE pk = 'p' AND sk = 'u' AND a = 1e200        | OVERFLOW under root
            """)
    void refusesMembersThatAreNotLiteralsInClauseOrder(String statement, String message) {
        assertEquals(valueMessage(message), tupleKeyRefusal(statement));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT * FROM "pl1t0000000000000" WHERE pk = foo AND v = [bar]                                         | UDT Id under key root[0] at 1:59:3
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = foo AND w = [bar]                | UDT Id under key root[0] at 1:84:3
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND w = [bar] AND v = foo                | UDT Id under key root[0] at 1:72:3
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = foo.bar AND w = {'a': bar}       | UDT Id under key root.a at 1:93:3
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v IN [foo] AND w = <<bar>>           | BAG at 1:88:3
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = foo AND w = <<'a', bar>>         | UDT Id under key root at 1:90:3
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND attribute_exists(a, c) AND v = [bar] | UDT Id under key root[0] at 1:99:3
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = [bar] AND attribute_exists(a, c) | UDT Id under key root[0] at 1:72:3
            DELETE FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = foo AND w = [bar]                  | UDT Id under key root[0] at 1:82:3
            UPDATE "pl1t0000000000000" SET x = 1 WHERE pk = 'p' AND sk = 'u' AND v = foo AND w = [bar]             | UDT Id under key root[0] at 1:87:3
            UPDATE "pl1t0000000000000" SET x = foo WHERE pk = 'p' AND sk = 'u' AND w = [bar]                       | UDT Id under key root[0] at 1:77:3
            """)
    void refusesAMemberBeforeAnEarlierNameOperand(String statement, String message) {
        assertEquals(valueMessage(message), tupleKeyRefusal(statement));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "absolute", "action", "add", "all", "allocate", "alter", "any", "are", "assertion", "authorization",
            "avg", "bag", "begin", "bigint", "bit", "bit_length", "blob", "bool", "boolean", "cascade", "cascaded",
            "catalog", "char", "char_length", "character", "character_length", "check", "clob", "close", "collate",
            "collation", "column", "commit", "conflict", "connect", "connection", "constraint", "constraints",
            "continue", "convert", "corresponding", "count", "cross", "current", "current_date", "current_time",
            "current_timestamp", "current_user", "cursor", "deallocate", "dec", "decimal", "declare", "default",
            "deferrable", "deferred", "describe", "descriptor", "diagnostics", "disconnect", "distinct", "do",
            "domain", "double", "else", "end", "escape", "exception", "execute", "exists", "external", "fetch",
            "float", "foreign", "found", "full", "get", "global", "go", "goto", "grant", "group", "having",
            "identity", "immediate", "index", "indicator", "initially", "inner", "input", "insensitive", "insert",
            "int", "int2", "int4", "int8", "integer", "integer2", "integer4", "integer8", "interval", "into",
            "isolation", "join", "key", "language", "left", "let", "level", "limit", "list", "local", "lower",
            "match", "max", "min", "modified", "module", "names", "national", "natural", "nchar", "new", "next",
            "no", "nothing", "numeric", "octet_length", "of", "offset", "old", "on", "only", "open", "option",
            "order", "outer", "output", "overlaps", "pad", "partial", "position", "precision", "prepare", "preserve",
            "primary", "prior", "privileges", "procedure", "public", "read", "real", "references", "relative",
            "restrict", "returning", "revoke", "right", "rollback", "rows", "schema", "scroll", "section", "session",
            "session_user", "sexp", "size", "smallint", "some", "space", "sql", "sqlcode", "sqlerror", "sqlstate",
            "string", "struct", "sum", "symbol", "system_user", "table", "temporary", "then", "timestamp", "to",
            "transaction", "translate", "translation", "tuple", "unique", "unknown", "unpivot", "upper", "usage",
            "user", "using", "value", "varchar", "varying", "view", "when", "whenever", "where", "with", "work",
            "write", "zone"
    })
    void refusesAKeywordAsAKeyOrAValue(String word) {
        String message = "Statement wasn't well formed, can't be processed: Unexpected keyword";

        assertEquals(message, refusal(ITEM_HEAD + word + ": 1}"));
        assertEquals(message, refusal(ITEM_HEAD + "'v': " + word + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            and               | NWF Unexpected operator                                                                    | NWF Unexpected operator
            as                | NWF Unexpected term                                                                        | NWF Unexpected term
            asc               | NWF Unexpected term                                                                        | NWF Unexpected term
            at                | NWF Unexpected term                                                                        | NWF Unexpected term
            between           | NWF Unexpected operator                                                                    | NWF Unexpected operator
            by                | NWF Unexpected term                                                                        | NWF Unexpected term
            can_cast          | NWF Missing left parenthesis after can_cast                                                | NWF Missing left parenthesis after can_cast
            can_lossless_cast | NWF Missing left parenthesis after can_lossless_cast                                       | NWF Missing left parenthesis after can_lossless_cast
            case              | NWF Unexpected term                                                                        | NWF Unexpected term
            cast              | NWF Missing left parenthesis after cast                                                    | NWF Missing left parenthesis after cast
            coalesce          | NWF Missing left parenthesis after coalesce                                                | NWF Missing left parenthesis after coalesce
            create            | NWF Unexpected token following CREATE                                                      | NWF Unexpected token following CREATE
            date              | NWF Expected date string followed by the keyword DATE, found SYMBOL                        | NWF Expected date string followed by the keyword DATE, found SYMBOL
            date_add          | NWF Expected LEFT_PAREN                                                                    | NWF Expected LEFT_PAREN
            date_diff         | NWF Expected LEFT_PAREN                                                                    | NWF Expected LEFT_PAREN
            delete            | NWF Expected FROM after DELETE                                                             | NWF Expected FROM after DELETE
            desc              | NWF Unexpected term                                                                        | NWF Unexpected term
            drop              | NWF Unexpected token following DROP                                                        | NWF Unexpected token following DROP
            except            | NWF Unexpected operator                                                                    | NWF Unexpected operator
            extract           | NWF Expected LEFT_PAREN                                                                    | NWF Expected LEFT_PAREN
            first             | NWF Unexpected term                                                                        | NWF Unexpected term
            for               | NWF Unexpected term                                                                        | NWF Unexpected term
            from              | NWF Unexpected term                                                                        | NWF Unexpected term
            in                | NWF Unexpected operator                                                                    | NWF Unexpected operator
            intersect         | NWF Unexpected operator                                                                    | NWF Unexpected operator
            is                | NWF Unexpected operator                                                                    | NWF Unexpected operator
            last              | NWF Unexpected term                                                                        | NWF Unexpected term
            like              | NWF Unexpected operator                                                                    | NWF Unexpected operator
            not               | NWF Unexpected term                                                                        | NWF Unexpected term
            nullif            | NWF Missing left parenthesis after nullif                                                  | NWF Missing left parenthesis after nullif
            or                | NWF Unexpected operator                                                                    | NWF Unexpected operator
            pivot             | NWF Unexpected term                                                                        | NWF Unexpected term
            remove            | NWF Expected identifier for simple path                                                    | NWF Expected identifier for simple path
            select            | NWF Unexpected term                                                                        | NWF Unexpected term
            set               | NWF Expected identifier for simple path                                                    | NWF Expected identifier for simple path
            substring         | NWF Expected LEFT_PAREN                                                                    | NWF Expected LEFT_PAREN
            time              | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            trim              | NWF Expected LEFT_PAREN                                                                    | NWF Expected LEFT_PAREN
            union             | NWF Unexpected operator                                                                    | NWF Unexpected operator
            update            | NWF Expected identifier for simple path                                                    | NWF Expected identifier for simple path
            values            | NWF Expected LEFT_PAREN for row value constructor                                          | NWF Expected LEFT_PAREN for row value constructor
            """)
    void refusesASpecialKeywordAsAKeyOrAValue(String word, String keyAnswer, String valueAnswer) {
        assertEquals(valueMessage(keyAnswer), refusal(ITEM_HEAD + word + ": 1}"));
        assertEquals(valueMessage(valueAnswer), refusal(ITEM_HEAD + "'v': " + word + "}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', CAST: 1}                        | NWF Missing left parenthesis after cast
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', DATE: 1}                        | NWF Expected date string followed by the keyword DATE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', VALUES: 1}                      | NWF Expected LEFT_PAREN for row value constructor
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date 1}                    | NWF Expected date string followed by the keyword DATE, found INT
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date true}                 | NWF Expected date string followed by the keyword DATE, found BOOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date foo}                  | NWF Expected date string followed by the keyword DATE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time 1}                    | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found INT
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date null}                 | NWF Expected date string followed by the keyword DATE, found NULL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date 1.5}                  | NWF Expected date string followed by the keyword DATE, found DECIMAL
            SELECT size FROM "pl1t0000000000000" WHERE pk = 'p'                                               | NWF Unexpected keyword
            SELECT table FROM "pl1t0000000000000" WHERE pk = 'p'                                              | NWF Unexpected keyword
            SELECT union FROM "pl1t0000000000000" WHERE pk = 'p'                                              | NWF Unexpected operator
            SELECT substring FROM "pl1t0000000000000" WHERE pk = 'p'                                          | NWF Expected LEFT_PAREN
            SELECT first FROM "pl1t0000000000000" WHERE pk = 'p'                                              | NWF Unexpected term
            SELECT count FROM "pl1t0000000000000" WHERE pk = 'p'                                              | NWF Unexpected keyword
            SELECT user FROM "pl1t0000000000000" WHERE pk = 'p'                                               | NWF Unexpected keyword
            SELECT key FROM "pl1t0000000000000" WHERE pk = 'p'                                                | NWF Unexpected keyword
            SELECT timestamp FROM "pl1t0000000000000" WHERE pk = 'p'                                          | NWF Unexpected keyword
            DELETE "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u'                                            | NWF Expected FROM after DELETE
            DELETE                                                                                            | NWF Expected FROM after DELETE
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'a': 1, 'a': 2, size: 1}        | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', '': 1, size: 1}                 | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'm': {size: 1}}                 | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'm': {'a': size}}               | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'l': [size]}                    | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 's': <<size>>}                  | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 's': <<'a', size>>}             | NWF Unexpected keyword
            UPDATE "pl1t0000000000000" SET m = {size: 1} WHERE pk = 'p' AND sk = 'u'                          | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND m = {'a': size}                              | NWF Unexpected keyword
            UPDATE "pl1t0000000000000" SET v = values WHERE pk = 'p' AND sk = 'u'                             | NWF Expected LEFT_PAREN for row value constructor
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = values                                   | NWF Expected LEFT_PAREN for row value constructor
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND values = 1                                   | NWF Expected LEFT_PAREN for row value constructor
            SELECT values FROM "pl1t0000000000000" WHERE pk = 'p'                                             | NWF Expected LEFT_PAREN for row value constructor
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' ORDER BY values                                  | NWF Expected LEFT_PAREN for row value constructor
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v IN [values]                                | NWF Expected LEFT_PAREN for row value constructor
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v BETWEEN values AND 1                       | NWF Expected LEFT_PAREN for row value constructor
            UPDATE "pl1t0000000000000" SET v = cast WHERE pk = 'p' AND sk = 'u'                               | NWF Missing left parenthesis after cast
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = cast                                     | NWF Missing left parenthesis after cast
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND cast = 1                                     | NWF Missing left parenthesis after cast
            SELECT cast FROM "pl1t0000000000000" WHERE pk = 'p'                                               | NWF Missing left parenthesis after cast
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' ORDER BY cast                                    | NWF Missing left parenthesis after cast
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v IN [cast]                                  | NWF Missing left parenthesis after cast
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v BETWEEN cast AND 1                         | NWF Missing left parenthesis after cast
            UPDATE "pl1t0000000000000" SET v = date WHERE pk = 'p' AND sk = 'u'                               | NWF Expected date string followed by the keyword DATE, found SYMBOL
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = date                                     | NWF Expected date string followed by the keyword DATE, found SYMBOL
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND date = 1                                     | NWF Expected date string followed by the keyword DATE, found SYMBOL
            SELECT date FROM "pl1t0000000000000" WHERE pk = 'p'                                               | NWF Expected date string followed by the keyword DATE, found SYMBOL
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' ORDER BY date                                    | NWF Expected date string followed by the keyword DATE, found SYMBOL
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v IN [date]                                  | NWF Expected date string followed by the keyword DATE, found SYMBOL
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v BETWEEN date AND 1                         | NWF Expected date string followed by the keyword DATE, found SYMBOL
            UPDATE "pl1t0000000000000" SET v = time WHERE pk = 'p' AND sk = 'u'                               | NWF Expected WITH keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = time                                     | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND time = 1                                     | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            SELECT time FROM "pl1t0000000000000" WHERE pk = 'p'                                               | NWF Expected WITH keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' ORDER BY time                                    | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v IN [time]                                  | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v BETWEEN time AND 1                         | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            UPDATE "pl1t0000000000000" SET v = create WHERE pk = 'p' AND sk = 'u'                             | NWF Unexpected token following CREATE
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = create                                   | NWF Unexpected token following CREATE
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND create = 1                                   | NWF Unexpected token following CREATE
            SELECT create FROM "pl1t0000000000000" WHERE pk = 'p'                                             | NWF Unexpected token following CREATE
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' ORDER BY create                                  | NWF Unexpected token following CREATE
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v IN [create]                                | NWF Unexpected token following CREATE
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v BETWEEN create AND 1                       | NWF Unexpected token following CREATE
            UPDATE "pl1t0000000000000" SET values = 1 WHERE pk = 'p' AND sk = 'u'                             | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" REMOVE values WHERE pk = 'p' AND sk = 'u'                              | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" SET cast = 1 WHERE pk = 'p' AND sk = 'u'                               | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" REMOVE cast WHERE pk = 'p' AND sk = 'u'                                | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" SET date = 1 WHERE pk = 'p' AND sk = 'u'                               | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" REMOVE date WHERE pk = 'p' AND sk = 'u'                                | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" SET time = 1 WHERE pk = 'p' AND sk = 'u'                               | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" REMOVE time WHERE pk = 'p' AND sk = 'u'                                | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" SET case = 1 WHERE pk = 'p' AND sk = 'u'                               | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" REMOVE case WHERE pk = 'p' AND sk = 'u'                                | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" SET create = 1 WHERE pk = 'p' AND sk = 'u'                             | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" REMOVE create WHERE pk = 'p' AND sk = 'u'                              | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" SET exec = 1 WHERE pk = 'p' AND sk = 'u'                               | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" REMOVE exec WHERE pk = 'p' AND sk = 'u'                                | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" SET v = case WHERE pk = 'p' AND sk = 'u'                               | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = case                                     | NWF Unexpected term
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND case = 1                                     | NWF Unexpected operator
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' ORDER BY case                                    | NWF Unexpected term
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v IN [case]                                  | NWF Unexpected term
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v BETWEEN case AND 1                         | NWF Unexpected operator
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': case when}                 | NWF Unexpected term
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time foo}                  | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time null}                 | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found NULL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time zone}                 | NWF Expected WITH keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time with}                 | NWF Expected TIME keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND v = case when                                | NWF Unexpected term
            SELECT a, size FROM "pl1t0000000000000" WHERE pk = 'p'                                            | NWF Unexpected keyword
            create                                                                                            | NWF Unexpected token following CREATE
            time                                                                                              | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            date                                                                                              | NWF Expected date string followed by the keyword DATE, found SYMBOL
            substring                                                                                         | NWF Expected LEFT_PAREN
            cast                                                                                              | NWF Missing left parenthesis after cast
            values                                                                                            | NWF Expected LEFT_PAREN for row value constructor
            pivot                                                                                             | NWF Unexpected term
            case                                                                                              | NWF Unexpected term
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND begins_with(size, 'a')                       | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND attribute_exists(size)                       | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND contains(v, size)                            | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND NOT size                                     | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND (size) = 1                                   | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND size IS NULL                                 | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND SIZE = 1                                     | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE size                                                      | NWF Unexpected keyword
            UPDATE "pl1t0000000000000" SET a = a + size WHERE pk = 'p' AND sk = 'u'                           | NWF Unexpected keyword
            UPDATE "pl1t0000000000000" SET a = size + 1 WHERE pk = 'p' AND sk = 'u'                           | NWF Unexpected keyword
            UPDATE "pl1t0000000000000" SET a = list_append(size, [1]) WHERE pk = 'p' AND sk = 'u'             | NWF Unexpected keyword
            SELECT * FROM size WHERE pk = 'p'                                                                 | NWF Unexpected keyword
            UPDATE size SET a = 1 WHERE pk = 'p'                                                              | NWF Expected identifier for simple path
            DELETE FROM size WHERE pk = 'p'                                                                   | NWF Expected identifier for simple path
            INSERT INTO size VALUE {'pk': 'p'}                                                                | NWF Expected identifier for simple path
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date missing}              | NWF Expected date string followed by the keyword DATE, found NULL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date 1e5}                  | NWF Expected date string followed by the keyword DATE, found DECIMAL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date "foo"}                | NWF Expected date string followed by the keyword DATE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date -1}                   | NWF Expected date string followed by the keyword DATE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date [1]}                  | NWF Expected date string followed by the keyword DATE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date <<1>>}                | NWF Expected date string followed by the keyword DATE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date {'a': 1}}             | NWF Expected date string followed by the keyword DATE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date *}                    | NWF Expected date string followed by the keyword DATE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date size}                 | NWF Expected date string followed by the keyword DATE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': DATE 1}                    | NWF Expected date string followed by the keyword DATE, found INT
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time missing}              | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found NULL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time 1e5}                  | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found DECIMAL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time "foo"}                | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time first}                | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time for}                  | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time last}                 | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time as}                   | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time asc}                  | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time union}                | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time and}                  | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time is}                   | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time not}                  | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time size}                 | NWF Expected WITH keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time select}               | NWF Expected WITH keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time value}                | NWF Expected WITH keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time returning}            | NWF Expected WITH keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time insert}               | NWF Expected WITH keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time true}                 | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found BOOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time with time}            | NWF Expected ZONE keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time with time zone}       | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time with time zone 1}     | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found INT
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time with zone}            | NWF Expected TIME keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time with time '10:00:00'} | NWF Expected ZONE keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time with time foo}        | NWF Expected ZONE keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time with time zone foo}   | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': TIME WITH TIME ZONE 1}     | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found INT
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': case size}                 | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': case when size}            | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': case first}                | NWF Unexpected term
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': case values}               | NWF Expected LEFT_PAREN for row value constructor
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': case when first}           | NWF Unexpected term
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': case case}                 | NWF Unexpected term
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': case when when}            | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': pivot size}                | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': pivot values}              | NWF Expected LEFT_PAREN for row value constructor
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': from size}                 | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': from values}               | NWF Expected LEFT_PAREN for row value constructor
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': from}                      | NWF Unexpected term
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': create foo}                | NWF Unexpected token following CREATE
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': create index}              | NWF Expected ON
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': create table size}         | NWF Expected identifier!
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': drop table}                | NWF Expected identifier!
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': drop foo}                  | NWF Unexpected token following DROP
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': CREATE}                    | NWF Unexpected token following CREATE
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': drop table size}           | NWF Expected identifier!
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': set size}                  | NWF Expected identifier for simple path
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': remove size}               | NWF Expected identifier for simple path
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': set 1}                     | NWF Expected identifier for simple path
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': remove first}              | NWF Expected identifier for simple path
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': size.x}                    | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': size[0]}                   | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': values.x}                  | NWF Expected LEFT_PAREN for row value constructor
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': key(1)}                    | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date(1)}                   | NWF Expected date string followed by the keyword DATE, found SYMBOL
            INSERT "pl1t0000000000000" VALUE {'pk': 'p', 'sk': 'u'}                                           | NWF Unexpected keyword
            INSERT                                                                                            | NWF Unexpected keyword
            INSERT foo INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': 'u'}                                  | NWF Unexpected keyword
            delete                                                                                            | NWF Expected FROM after DELETE
            DELETE size                                                                                       | NWF Expected FROM after DELETE
            INSERT INTO "pl1t0000000000000" VALUE size                                                        | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUES {'pk': 'p', 'sk': 'u'}                                     | NWF Expected LEFT_PAREN for row value constructor
            INSERT INTO "pl1t0000000000000" size                                                              | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' ORDER BY size                       | NWF Unexpected keyword
            SELECT first FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u'                                 | NWF Unexpected term
            SELECT * FROM key WHERE pk = 'p' AND sk = 'u'                                                     | NWF Unexpected keyword
            size                                                                                              | NWF Unexpected keyword
            key.x                                                                                             | NWF Unexpected keyword
            trim                                                                                              | NWF Expected LEFT_PAREN
            first                                                                                             | NWF Unexpected term
            union                                                                                             | NWF Unexpected operator
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = first                       | NWF Unexpected term
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = union                       | NWF Unexpected operator
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v IN size                       | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v BETWEEN 1 AND size            | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = trim                        | NWF Expected LEFT_PAREN
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = coalesce                    | NWF Missing left parenthesis after coalesce
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = key                         | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND key = 1                         | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND size(key) = 1                   | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = insert                      | NWF Unexpected keyword
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = delete                      | NWF Expected FROM after DELETE
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = set                         | NWF Expected identifier for simple path
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = remove                      | NWF Expected identifier for simple path
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = from                        | NWF Unexpected term
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = pivot                       | NWF Unexpected term
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = drop                        | NWF Unexpected token following DROP
            SELECT * FROM "pl1t0000000000000" WHERE pk = 'p' AND sk = 'u' AND v = [1, key]                    | NWF Unexpected keyword
            UPDATE "pl1t0000000000000" SET count = 1 WHERE pk = 'p' AND sk = 'u'                              | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" SET first = 1 WHERE pk = 'p' AND sk = 'u'                              | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" SET union = 1 WHERE pk = 'p' AND sk = 'u'                              | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" SET key.a = 1 WHERE pk = 'p' AND sk = 'u'                              | NWF Expected identifier for simple path
            UPDATE "pl1t0000000000000" SET v = key WHERE pk = 'p' AND sk = 'u'                                | NWF Unexpected keyword
            UPDATE "pl1t0000000000000" SET v = first WHERE pk = 'p' AND sk = 'u'                              | NWF Unexpected term
            UPDATE "pl1t0000000000000" SET v = 1 + key WHERE pk = 'p' AND sk = 'u'                            | NWF Unexpected keyword
            UPDATE "pl1t0000000000000" REMOVE key WHERE pk = 'p' AND sk = 'u'                                 | NWF Expected identifier for simple path
            UPDATE key SET a = 1 WHERE pk = 'p' AND sk = 'u'                                                  | NWF Expected identifier for simple path
            DELETE FROM first WHERE pk = 'p' AND sk = 'u'                                                     | NWF Expected identifier for simple path
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': tuple(1)}                  | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': struct(1)}                 | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': char(1)}                   | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': int(1)}                    | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': user(1)}                   | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': position(1)}               | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time(1)}                   | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': first(1)}                  | NWF Unexpected term
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': union(1)}                  | NWF Unexpected operator
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': current_date(1)}           | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': KEY(1)}                    | NWF Unexpected keyword
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': key (1)}                   | NWF Unexpected keyword
            """)
    void refusesAKeywordWhereATermStarts(String statement, String message) {
        assertEquals(valueMessage(message), refusal(statement));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': date ?} | NWF Expected date string followed by the keyword DATE, found INT
            INSERT INTO "pl1t0000000000000" VALUE {'pk': 'p', 'sk': '000000', 'v': time ?} | NWF Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found INT
            """)
    void namesAParameterAfterDateOrTimeAsAnInteger(String statement, String message) {
        assertEquals(valueMessage(message), tupleKeyRefusal(statement));
    }

    private static String selectList(String list) {
        return "SELECT " + list + " FROM \"tbl\" WHERE pk = 'p'";
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            x, x             | x
            x, a, x          | x
            pk, pk           | pk
            a, "a"           | a
            "a", a           | a
            "a b", "a b"     | a b
            a.b, a.b         | b
            a.b, c.b         | b
            a.b, b           | b
            b, a.b           | b
            a."b", c.b       | b
            a, c.a           | a
            a.b, c.b.b       | b
            l[0], l[0]       | l[0]
            l[00], l[0]      | l[0]
            l[0], "l[0]"     | l[0]
            a.l[0], l[0]     | l[0]
            l[0].a[1], a[1]  | a[1]
            l[3][1], l[3][1] | l[3][1]
            l[2].x, m[1].x   | x
            l[2].x, x        | x
            x, b, x, b       | x
            x, b, b, x       | b
            a, a.b, x, x     | x
            a.b, a, a.b      | b
            a, a.b, a        | a
            l[0], l.x, x     | x
            """)
    void refusesASelectListThatRepeatsAName(String list, String name) {
        assertEquals("Duplicate identifiers in select clause: " + name, refusal(selectList(list)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            a, a.b            | overlap  | [a, b]        | [a]
            a.b, a            | overlap  | [a]           | [a, b]
            "a", a.b          | overlap  | [a, b]        | [a]
            a.b, a.b.c        | overlap  | [a, b, c]     | [a, b]
            a.b.c, a          | overlap  | [a]           | [a, b, c]
            l, l[0]           | overlap  | [l, [0]]      | [l]
            l[0], l           | overlap  | [l]           | [l, [0]]
            l[2], l[2].x      | overlap  | [l, [2], x]   | [l, [2]]
            l[3][0], l[3]     | overlap  | [l, [3]]      | [l, [3], [0]]
            a, a.b, a.c       | overlap  | [a, b]        | [a]
            a.b, a.b.c, a     | overlap  | [a, b, c]     | [a, b]
            a.b.c, x, a.b     | overlap  | [a, b]        | [a, b, c]
            a, a.b, l[0], l.x | overlap  | [a, b]        | [a]
            l[0], l.x         | conflict | [l, x]        | [l, [0]]
            l.x, l[0]         | conflict | [l, [0]]      | [l, x]
            l.x.y, l[0].z     | conflict | [l, [0], z]   | [l, x, y]
            a.l[0], a.l.x     | conflict | [a, l, x]     | [a, l, [0]]
            l[0], b, l.x      | conflict | [l, x]        | [l, [0]]
            l[0], l.x, a, a.b | conflict | [l, x]        | [l, [0]]
            """)
    void refusesASelectListWithClashingPaths(String list, String clash, String pathOne, String pathTwo) {
        assertEquals("Two document paths " + clash + " with each other; must remove or rewrite one of these paths; "
                + "path one: " + pathOne + ", path two: " + pathTwo, refusal(selectList(list)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "l[0], m[0]", "l[0], l[1]", "x, X", "a.b, a.c", "l[3][1], m[2][1]", "l[3][0], l[3][1]", "a.b, \"a.b\""
    })
    void readsASelectListOfDifferentNames(String list) {
        Stmt.Select select = assertInstanceOf(Stmt.Select.class,
                DynamoDbPartiQLParser.parse(selectList(list), List.of()));

        assertEquals(2, select.columns().size());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT x, x, l[-1] FROM "tbl" WHERE pk = 'p'                 | List index is not within the allowable range; index: [-1] at 1:17:1
            SELECT a, a.b, size(x) FROM "tbl" WHERE pk = 'p'             | Unexpected path component at 1:16:4
            SELECT x, x FROM "tbl" a WHERE pk = 'p'                      | Aliasing is not supported
            SELECT x, x FROM "tbl" WHERE pk =                            | Statement wasn't well formed, can't be processed: Missing right-hand side expression of infix operator
            SELECT x, x FROM "tbl" WHERE pk = 'p' AND sk = 1e200         | Duplicate identifiers in select clause: x
            SELECT x, x FROM "tbl" WHERE pk = 'p' AND nope(sk)           | Duplicate identifiers in select clause: x
            SELECT x, x FROM "tbl" WHERE pk = 'p' AND begins_with(sk, 1) | Duplicate identifiers in select clause: x
            SELECT x, x FROM "tbl" WHERE pk = ? AND sk = ?               | Duplicate identifiers in select clause: x
            SELECT x FROM "tbl" WHERE pk = 'p' AND sk = (SELECT x, x FROM "tbl") | Unsupported token in expression: SELECT at 1:46:6
            """)
    void reportsASelectListErrorInOrder(String statement, String message) {
        assertEquals(message, refusal(statement));
    }

    @ParameterizedTest
    @ValueSource(strings = {"x, x", "a, a.b", "l[0], l.x", "l[-1]", "size(x)", "nope(x)", "size(1e200)"})
    void skipsTheSelectListOfExists(String list) {
        assertInstanceOf(Stmt.Exists.class, DynamoDbPartiQLParser.parse(existsStatement(list, "x = 1"), List.of(), true));
    }

    @Test
    void refusesAWhereErrorInExistsAfterARepeatedName() {
        AwsException ex = assertThrows(AwsException.class, () ->
                DynamoDbPartiQLParser.parse(existsStatement("x, x", "x = 1e200"), List.of(), true));

        assertEquals("Number overflow. Attempting to store a number with magnitude larger than supported range "
                + "under root", ex.getMessage());
    }

    private static String existsStatement(String list, String condition) {
        return "EXISTS(SELECT " + list + " FROM \"tbl\" WHERE pk = 'p' AND sk = 's' AND " + condition + ")";
    }

    @Test
    void keepsTupleKeysThatDifferOnlyInCase() {
        Stmt.Insert insert = assertInstanceOf(Stmt.Insert.class,
                DynamoDbPartiQLParser.parse(ITEM_HEAD + "'a': 1, 'A': 2}", List.of()));

        assertTrue(insert.item().containsKey("a"));
        assertTrue(insert.item().containsKey("A"));
    }

    private static String refusal(String statement) {
        return assertThrows(AwsException.class, () -> DynamoDbPartiQLParser.parse(statement, List.of())).getMessage();
    }

    @ParameterizedTest
    @CsvSource({
            "0.123456789123456789123456789123456789125,  0.12345678912345678912345678912345678912",
            "0.123456789123456789123456789123456789135,  0.12345678912345678912345678912345678914",
            "12345678912345678912345678912345678917.5,   12345678912345678912345678912345678918",
            "123456789123456789123456789123456789123.1,  123456789123456789123456789123456789120",
            "-0.999999999999999999999999999999999999999, -1"
    })
    void roundsADecimalLiteralToThirtyEightDigits(String literal, String value) {
        Cond cond = firstCond(SELECT + "= " + literal);

        PVal val = assertInstanceOf(Cond.Eq.class, cond).val();
        assertEquals(0, new BigDecimal(value).compareTo(new BigDecimal(assertInstanceOf(PVal.Num.class, val).v())));
    }

    @Test
    void readsASecondPointAsALeftoverToken() {
        AwsException e = assertThrows(AwsException.class, () -> firstCond(SELECT + "= 1.2.3"));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("Statement wasn't well formed, can't be processed: Unexpected token after expression",
                e.getMessage());
    }

    @Test
    void rejectsAnInOperatorWithMoreThan100Operands() {
        AwsException e = assertThrows(AwsException.class,
                () -> DynamoDbPartiQLParser.parse("SELECT a FROM \"t\" WHERE pk IN [" + inValues(101) + "]", List.of()));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("The IN operator is provided with too many operands; number of operands: 101", e.getMessage());
        assertDoesNotThrow(() -> DynamoDbPartiQLParser.parse(
                "SELECT a FROM \"t\" WHERE pk IN [" + inValues(100) + "]", List.of()));
    }

    @Test
    void readsTheWholeStatementBeforeItCountsInOperands() {
        AwsException e = assertThrows(AwsException.class,
                () -> DynamoDbPartiQLParser.parse("SELECT a FROM \"t\" WHERE pk IN [" + inValues(101) + "] AND", List.of()));

        assertEquals("ValidationException", e.getErrorCode());
        assertNotEquals("The IN operator is provided with too many operands; number of operands: 101", e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "abc", "\n", "\nab", "ab\n", "a\n\nb", "\n\nab\n\ncd\n\n\nefg\n"})
    void namesTheSamePositionAsCountingTheLineBreaksBeforeIt(String text) {
        DynamoDbPartiQLParser.LineIndex index = new DynamoDbPartiQLParser.LineIndex(text);

        for (int start = 0; start <= text.length(); start++) {
            int lineStart = text.lastIndexOf('\n', start - 1) + 1;
            long line = text.substring(0, start).chars().filter(c -> c == '\n').count() + 1;
            assertEquals(line + ":" + (start - lineStart + 1) + ":7", index.position(start, 7), "offset " + start);
        }
    }

    private static String inValues(int count) {
        return IntStream.range(0, count).mapToObj(i -> "'v" + i + "'").collect(Collectors.joining(","));
    }

    @Test
    @ResourceLock(Resources.GLOBAL)
    void parsesLowercasePartiQLKeywordsUnderTurkishLocale() {
        LocaleTestSupport.withTurkishLocale(() -> {
            Stmt insert = DynamoDbPartiQLParser.parse("insert into \"music\" value {'pk': 'a'}", List.of());
            Stmt.Insert insertStmt = assertInstanceOf(Stmt.Insert.class, insert);
            assertEquals("music", insertStmt.table());

            Stmt select = DynamoDbPartiQLParser.parse(
                    "select * from \"music\" where pk is not missing and pk in ['a']", List.of());
            assertInstanceOf(Stmt.Select.class, select);
        });
    }
}
