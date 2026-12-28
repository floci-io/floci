package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The refusals are the ones AWS answered to the same bodies. */
class Route53RequestShapesTest {

    private static final String INVALID_XML =
            "Invalid XML ; javax.xml.stream.XMLStreamException: org.xml.sax.SAXParseException; lineNumber: 1; ";
    private static final String CHANGE = "<member><LocationName>%s</LocationName><Action>%s</Action>"
            + "<CidrList><Cidr>198.51.100.0/24</Cidr></CidrList></member>";

    @Test
    void aBodyIsReadAsItsMembers() {
        JsonNode body = Route53RequestShapes.body("ChangeCidrCollection",
                change("<CollectionVersion>3</CollectionVersion>" + changes(CHANGE.formatted("edge_a", "PUT"))));

        assertEquals("""
                {"CollectionVersion":3,"Changes":[{"LocationName":"edge_a","Action":"PUT",\
                "CidrList":["198.51.100.0/24"]}]}""", body.toString());
    }

    @Test
    void aValueOutsideItsPatternIsRefusedWhereItsElementEnds() {
        assertRefused("ChangeCidrCollection", change(changes(CHANGE.formatted("edge.a", "PUT"))),
                INVALID_XML + "columnNumber: 121; cvc-pattern-valid: Value 'edge.a' is not facet-valid with respect to "
                        + "pattern '[0-9A-Za-z_\\-]+' for type 'CidrLocationNameDefaultNotAllowed'.");
    }

    @Test
    void aValueOverItsLengthIsRefusedWithBothLengths() {
        String name = "n".repeat(65);

        assertRefused("CreateCidrCollection", create(name, "reference"), INVALID_XML + "columnNumber: 155; "
                + "cvc-maxLength-valid: Value '" + name + "' with length = '65' is not facet-valid with respect to "
                + "maxLength '64' for type 'CollectionName'.");
    }

    @Test
    void aListOverItsLengthIsRefusedAtTheFirstElementTooMany() {
        String filler = CHANGE.formatted("edge_a", "PUT").repeat(1000);
        String body = change(changes(filler + CHANGE.formatted("edge_a", "PUT")));
        int column = body.indexOf("<Changes>") + "<Changes>".length() + filler.length() + "<member>".length() + 1;

        assertRefused("ChangeCidrCollection", body, INVALID_XML + "columnNumber: " + column
                + "; cvc-complex-type.2.4.d: Invalid content was found starting with element 'member'. "
                + "No child element is expected at this point.");
    }

    @Test
    void aReferenceOutsideAsciiPassesTheSchemaAndFailsTheRequestValidation() {
        JsonNode body = Route53RequestShapes.body("CreateCidrCollection", create("name", "réf"));
        assertFalse(body.path("CallerReference").isMissingNode());

        AwsException refused = assertThrows(AwsException.class,
                () -> Route53RequestShapes.requireMember("CreateCidrCollection", "CallerReference", "réf"));
        assertEquals("1 validation error detected: Value 'réf' at 'callerReference' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: \\p{ASCII}+", refused.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "<CollectionVersion>two</CollectionVersion>                 | 'two' is not a valid value for 'long'",
            "<CollectionVersion>0</CollectionVersion>                   | minInclusive '1' for type 'CollectionVersion'",
            "<CollectionVersion>1</CollectionVersion>                   | One of '{Changes}' is expected",
            "<Changes/>                                                 | One of '{member}' is expected",
            "<Changes><Change/></Changes>                               | starting with element 'Change'",
            "<Changes><member><Action>PUT</Action></member></Changes>   | One of '{LocationName}' is expected",
            "<Changes><member><Action>ADD</Action></member></Changes>   | enumeration '[PUT, DELETE_IF_EXISTS]'",
            "<CollectionVersion><b/></CollectionVersion>                | starting with element 'b'",
            "<Id>1</Id>                                                 | starting with element 'Id'",
            "<Changes>                                                  | must be a ChangeCidrCollectionRequest document",
    })
    void anythingElseTheShapeDoesNotAllowIsRefused(String members, String problem) {
        AwsException refused = assertThrows(AwsException.class,
                () -> Route53RequestShapes.body("ChangeCidrCollection", change(members)));

        assertEquals("InvalidInput", refused.getErrorCode());
        assertEquals(problem, refused.getMessage().contains(problem) ? problem : refused.getMessage());
    }

    @Test
    void aBodyOfAnotherOperationIsRefused() {
        assertRefused("ChangeCidrCollection", create("name", "reference"),
                "The request body must be a ChangeCidrCollectionRequest document.");
    }

    private static void assertRefused(String operation, String body, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> Route53RequestShapes.body(operation, body));
        assertEquals("InvalidInput", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    private static String changes(String members) {
        return "<Changes>" + members + "</Changes>";
    }

    private static String change(String members) {
        return document("ChangeCidrCollectionRequest", members);
    }

    private static String create(String name, String reference) {
        return document("CreateCidrCollectionRequest",
                "<Name>" + name + "</Name><CallerReference>" + reference + "</CallerReference>");
    }

    private static String document(String root, String members) {
        return "<" + root + " xmlns=\"https://route53.amazonaws.com/doc/2013-04-01/\">" + members + "</" + root + ">";
    }
}
