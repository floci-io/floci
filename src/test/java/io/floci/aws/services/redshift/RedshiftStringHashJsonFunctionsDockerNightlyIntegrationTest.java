package io.floci.aws.services.redshift;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** String, hash, and JSON text functions added to pg_catalog, checked against AWS Redshift examples. */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftStringHashJsonFunctionsDockerNightlyIntegrationTest extends RedshiftSqlFunctionsTestSupport {

    private Connection connect() throws SQLException {
        return connect("strhashjson");
    }

    private static String sha1Hex(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void lenCharindexAndStrtolMatchRedshiftSemantics() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("6", text(statement, "LEN('cat   ')"));
            assertEquals("8", text(statement, "LEN('  abc   ')"));
            assertEquals("3", text(statement, "LEN('   ')"));
            assertEquals("6", text(statement, "LEN('café  ')"));
            assertNull(text(statement, "LEN(NULL::text)"));
            statement.execute("CREATE TEMP TABLE len_t (c char(10))");
            statement.execute("INSERT INTO len_t VALUES ('hi')");
            assertEquals("2", text(statement, "SELECT LEN(c) FROM len_t"));
            assertEquals("3", text(statement, "LEN(TO_VARBYTE('abc', 'utf8'))"));
            assertEquals("5", text(statement, "LEN(TO_VARBYTE('café', 'utf8'))"));
            assertNull(text(statement, "LEN(NULL::pg_catalog.varbyte)"));

            assertEquals("8", text(statement, "CHARINDEX('Red', 'Amazon Redshift')"));
            assertEquals("0", text(statement, "CHARINDEX('xyz', 'Amazon Redshift')"));
            assertEquals("1", text(statement, "CHARINDEX('', 'abc')"));
            assertNull(text(statement, "CHARINDEX(NULL, 'abc')"));
            assertNull(text(statement, "CHARINDEX('a', NULL)"));

            assertEquals("15", text(statement, "STRTOL('0xf', 16)"));
            assertEquals("15", text(statement, "STRTOL('  0X0F  ', 16)"));
            assertEquals("53", text(statement, "STRTOL('110101', 2)"));
            assertEquals("-42", text(statement, "STRTOL('-101010', 2)"));
            assertEquals("35", text(statement, "STRTOL('Z', 36)"));
            assertEquals("9223372036854775807", text(statement, "STRTOL('9223372036854775807', 10)"));
            assertEquals("-9223372036854775808", text(statement, "STRTOL('-9223372036854775808', 10)"));
            assertNull(text(statement, "STRTOL(NULL, 10)"));
            assertNull(text(statement, "STRTOL('10', NULL)"));

            assertEquals("0", text(statement, "STRTOL('', 10)"));
            assertEquals("0", text(statement, "STRTOL('\\0abc', 10)"));
            assertEquals("22023", assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT STRTOL('10', 1)")).getSQLState());
            assertEquals("22023", assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT STRTOL('10', 37)")).getSQLState());
            assertEquals("22P02", assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT STRTOL('8', 8)")).getSQLState());
            assertEquals("22003", assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT STRTOL('9223372036854775808', 10)")).getSQLState());
        }
    }

    @Test
    void hashFunctionsMatchRedshiftAndStandardTestVectors() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            String sha256 = "15013dc10bc5b293f1f66ea28d818387f191cafeb26f89639fae0b4acf9c8772";
            assertEquals(sha256, text(statement, "SHA2('Amazon Redshift', 256)"));
            assertEquals(sha256, text(statement, "SHA2('Amazon Redshift', 0)"));
            assertEquals(sha256, text(statement, "SHA2(TO_VARBYTE('Amazon Redshift', 'utf8'), 256)"));
            assertEquals("56", text(statement, "length(SHA2('Amazon Redshift', 224))"));
            assertEquals("96", text(statement, "length(SHA2('Amazon Redshift', 384))"));
            assertEquals("128", text(statement, "length(SHA2('Amazon Redshift', 512))"));
            assertNull(text(statement, "SHA2(NULL::text, 256)"));
            assertEquals("", text(statement, "SHA2('Amazon Redshift', 128)"));

            String longInput = "The quick brown fox jumps over the lazy dog and repeats past sixty-four bytes!";
            assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", text(statement, "FUNC_SHA1('')"));
            assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", text(statement, "FUNC_SHA1('abc')"));
            assertEquals(sha1Hex("Amazon Redshift"), text(statement, "FUNC_SHA1('Amazon Redshift')"));
            assertEquals(sha1Hex(longInput), text(statement, "FUNC_SHA1('" + longInput + "')"));
            assertEquals(sha1Hex("abc"), text(statement, "FUNC_SHA1(TO_VARBYTE('abc', 'utf8'))"));
            assertNull(text(statement, "FUNC_SHA1(NULL::text)"));

            assertEquals("7783490368944507294", text(statement, "FNV_HASH('Amazon Redshift')"));
            assertEquals("-5968735742475085980", text(statement, "FNV_HASH(1)"));
            assertEquals("-2202602717770968555", text(statement, "FNV_HASH('Amazon Redshift', FNV_HASH(1))"));
            assertEquals("7783490368944507294",
                    text(statement, "FNV_HASH(TO_VARBYTE('Amazon Redshift', 'utf8'))"));
            assertNotEquals(text(statement, "FNV_HASH('a')"), text(statement, "FNV_HASH('a ')"));
            assertEquals("589727492704079044", text(statement, "FNV_HASH(1::smallint)"));
            assertEquals("-8517097267634966620", text(statement, "FNV_HASH(1::bigint)"));
            assertTrue(text(statement, "FNV_HASH(true)").matches("-?\\d+"));
            assertTrue(text(statement, "FNV_HASH(false, 1::bigint)").matches("-?\\d+"));
            assertNull(text(statement, "FNV_HASH(NULL::text)"));

            assertEquals("f2726906", text(statement, "CRC32('Amazon Redshift')"));
            assertEquals("00000000", text(statement, "CRC32('')"));
            assertEquals("f2726906", text(statement, "CRC32(TO_VARBYTE('Amazon Redshift', 'utf8'))"));
            assertNull(text(statement, "CRC32(NULL::text)"));
        }
    }

    @Test
    void funcSha1PadsInputsAroundTheBlockBoundary() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            for (int length : new int[] {55, 56, 62, 63, 64, 120}) {
                assertEquals(sha1Hex("a".repeat(length)),
                        text(statement, "FUNC_SHA1(repeat('a', " + length + "))"), "length " + length);
            }
        }
    }

    @Test
    void sha1ShaAndTextlenAreSynonyms() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            for (String name : new String[] {"SHA1", "SHA"}) {
                assertEquals(sha1Hex("Amazon Redshift"), text(statement, name + "('Amazon Redshift')"), name);
                assertEquals(sha1Hex("café"), text(statement, name + "(TO_VARBYTE('café', 'utf8'))"), name);
                assertNull(text(statement, name + "(NULL::text)"), name);
                assertNull(text(statement, name + "(NULL::pg_catalog.varbyte)"), name);
            }

            assertEquals("6", text(statement, "TEXTLEN('cat   ')"));
            assertEquals("3", text(statement, "TEXTLEN('cat   '::char(6))"));
            assertEquals("8", text(statement, "TEXTLEN('français')"));
            assertEquals("9", text(statement, "TEXTLEN(TO_VARBYTE('français', 'utf8'))"));
            assertNull(text(statement, "TEXTLEN(NULL::text)"));
            assertNull(text(statement, "TEXTLEN(NULL::pg_catalog.varbyte)"));
        }
    }

    @Test
    void charLengthAndCharacterLengthAreSynonymsOfLen() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            for (String name : new String[] {"CHAR_LENGTH", "CHARACTER_LENGTH"}) {
                assertEquals("6", text(statement, name + "('cat   ')"), name);
                assertEquals("6", text(statement, name + "('cat   '::varchar(6))"), name);
                assertEquals("3", text(statement, name + "('cat   '::char(6))"), name);
                assertEquals("8", text(statement, name + "('français')"), name);
                assertEquals("9", text(statement, name + "(TO_VARBYTE('français', 'utf8'))"), name);
                assertNull(text(statement, name + "(NULL::text)"), name);
                assertNull(text(statement, name + "(NULL::pg_catalog.varbyte)"), name);
            }
        }
    }

    @Test
    void fnvHashKeepsTrailingSpacesOfChar() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            String padded = text(statement, "FNV_HASH('café  '::varchar)");
            assertNotEquals(text(statement, "FNV_HASH('café'::varchar)"), padded);
            assertEquals(padded, text(statement, "FNV_HASH('café'::char(6))"));
            assertEquals(text(statement, "FNV_HASH('café  '::varchar, FNV_HASH(1))"),
                    text(statement, "FNV_HASH('café'::char(6), FNV_HASH(1))"));
            assertEquals(text(statement, "FNV_HASH('   '::varchar)"), text(statement, "FNV_HASH(''::char(3))"));

            statement.execute("CREATE TEMP TABLE fnv_t (c char(10))");
            statement.execute("INSERT INTO fnv_t VALUES ('hi')");
            assertEquals(text(statement, "FNV_HASH('hi        '::varchar)"),
                    text(statement, "SELECT FNV_HASH(c) FROM fnv_t"));
            assertNull(text(statement, "FNV_HASH(NULL::char(3))"));
        }
    }

    @Test
    void jsonTextFunctionsValidateAndExtractElements() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertEquals("true", text(statement, "IS_VALID_JSON('{\"temperature\": 54, \"humidity\": 1.2}')"));
            assertEquals("false", text(statement, "IS_VALID_JSON('{\"temperature\": 54; \"humidity\": 1.2}')"));
            assertEquals("false", text(statement, "IS_VALID_JSON('[1, 2, 3]')"));
            assertEquals("false", text(statement, "IS_VALID_JSON('123')"));
            assertEquals("false", text(statement, "IS_VALID_JSON('')"));
            assertNull(text(statement, "IS_VALID_JSON(NULL)"));

            assertEquals("true", text(statement, "IS_VALID_JSON_ARRAY('[\"a\", \"b\"]')"));
            assertEquals("false", text(statement, "IS_VALID_JSON_ARRAY('{\"a\": 1}')"));
            assertEquals("false", text(statement, "IS_VALID_JSON_ARRAY('123')"));
            assertEquals("false", text(statement, "IS_VALID_JSON_ARRAY('[\"a\", \"b\": 1]')"));
            assertEquals("false", text(statement, "IS_VALID_JSON_ARRAY('')"));
            assertNull(text(statement, "IS_VALID_JSON_ARRAY(NULL)"));

            String arr = "'[\"a\", 2, true, null, {\"x\":1}, [1,2]]'";
            assertEquals("b", text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT('[\"a\", \"b\", \"c\"]', 1)"));
            assertEquals("2", text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT(" + arr + ", 1)"));
            assertEquals("true", text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT(" + arr + ", 2)"));
            assertNull(text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT(" + arr + ", 3)"));
            assertEquals("{\"x\":1}", text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT(" + arr + ", 4)"));
            assertEquals("[1,2]", text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT(" + arr + ", 5)"));
            assertEquals("{\"a\":1,\"a\":2}", text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT('[{\"a\":1,\"a\":2}]', 0)"));
            assertEquals("1.00", text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT('[1.00, 1e2]', 0)"));
            assertEquals("1e2", text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT('[1.00, 1e2]', 1)"));
            assertNull(text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT(" + arr + ", -1)"));
            assertNull(text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT(" + arr + ", 6)"));
            assertNull(text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT(NULL, 0)"));
            assertNull(text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT(" + arr + ", NULL)"));
            assertNull(text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT('not json', 0, true)"));
            assertNull(text(statement, "JSON_EXTRACT_ARRAY_ELEMENT_TEXT('{\"a\":1}', 0, true)"));

            assertEquals("22023", assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT JSON_EXTRACT_ARRAY_ELEMENT_TEXT('not json', 0)"))
                    .getSQLState());
            assertEquals("22023", assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT JSON_EXTRACT_ARRAY_ELEMENT_TEXT('{\"a\":1}', 0)"))
                    .getSQLState());
        }
    }
}
