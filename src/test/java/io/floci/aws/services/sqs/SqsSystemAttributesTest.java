package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.sqs.SqsSystemAttributes.Attribute;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqsSystemAttributesTest {

    private static final String ROOT = "Root=1-5759e988-bd862e3fe1be46a994272793";

    @ParameterizedTest
    @ValueSource(strings = {
            ROOT,
            ROOT + ";Sampled=1",
            ROOT + ";Parent=53995c3f42cd8ad8",
            ROOT + ";Foo=bar",
            "Sampled=1;Root=1-5759e988-bd862e3fe1be46a994272793",
            "Root=2-5759e988-bd862e3fe1be46a994272793",
            "root=1-5759e988-bd862e3fe1be46a994272793",
            ROOT + "; Parent=53995c3f42cd8ad8",
            "Parent=53995c3f42cd8ad8;Sampled=1",
            ROOT + ";Lineage=a87bd80c:1|68fd508a:5",
            ROOT + ";",
            "Root=1-5759E988-BD862E3FE1BE46A994272793",
            " Root=1-5759e988-bd862e3fe1be46a994272793",
            ROOT + ";Sampled=?",
            ROOT + ";Foo=x=y",
            ROOT + ";Foo=",
            "Root=a-5759e988-bd862e3fe1be46a994272793",
            "Root=-5759e988-bd862e3fe1be46a994272793",
            "Root=1-5759e988-b",
            ROOT + ";Parent =53995c3f42cd8ad8",
            "Parent =xyz",
            "Root= 1-5759e988-bd862e3fe1be46a994272793",
            ROOT + " ",
            ";",
            "x=y",
            ROOT + "\t;Sampled=1",
            ROOT + ";Parent=0000000000000000"
    })
    void isTraceHeader_kept(String value) {
        assertTrue(SqsSystemAttributes.isTraceHeader(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "abc",
            "Root=1-zzzzzzzz-bd862e3fe1be46a994272793",
            ROOT + ";Parent=xyz",
            ROOT + ";Sampled=7",
            ROOT + ";Foo",
            ROOT + ";Parent=53995C3F42CD8AD8",
            ROOT + ";Parent=53995c3f42cd8ad",
            ROOT + "=",
            ROOT + ";=x",
            "Root=1-5759e988-x",
            "Root=1-5759e988",
            "Root=",
            ROOT + "-abc",
            "Root=1--bd862e3fe1be46a994272793",
            "Root=1-5759e988-",
            "root=1-zzzzzzzz-bd862e3fe1be46a994272793",
            " Root=1-zzzzzzzz-bd862e3fe1be46a994272793",
            ROOT + "; Parent=xyz",
            ROOT + ";parent=xyz",
            ROOT + ";Parent= 53995c3f42cd8ad8",
            ROOT + ";Sampled=",
            ROOT + ";Sampled=true",
            ";Root=1-5759e988-bd862e3fe1be46a994272793",
            ROOT + ";;Sampled=1",
            " ",
            "=",
            ROOT + "; ",
            ROOT + ";Parent=53995c3f42cd8ad8;Parent=xyz",
            "abc;Root=1-5759e988-bd862e3fe1be46a994272793"
    })
    void isTraceHeader_dropped(String value) {
        assertFalse(SqsSystemAttributes.isTraceHeader(value));
    }

    private static Attribute string(String name, String value) {
        return new Attribute(name, "String", value, null);
    }

    private static String message(Attribute... attributes) {
        AwsException e = assertThrows(AwsException.class, () -> SqsSystemAttributes.validate(List.of(attributes)));
        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        return e.getMessage();
    }

    @Test
    void validate_emptyAndNullPass() {
        SqsSystemAttributes.validate(null);
        SqsSystemAttributes.validate(List.of());
        SqsSystemAttributes.validate(List.of(string("AWSTraceHeader", ROOT)));
    }

    @Test
    void validate_emptyName() {
        assertEquals("The request must contain non-empty message system attribute names.",
                message(string("", "x")));
    }

    @Test
    void validate_unknownName() {
        assertEquals("Message system attribute name 'Foo' is invalid.", message(string("Foo", "x")));
    }

    @Test
    void validate_missingType() {
        assertEquals("Message system attribute 'AWSTraceHeader' must contain a non-empty attribute type.",
                message(new Attribute("AWSTraceHeader", null, "x", null)));
        assertEquals("Message system attribute 'AWSTraceHeader' must contain a non-empty attribute type.",
                message(new Attribute("AWSTraceHeader", "", "x", null)));
    }

    @Test
    void validate_invalidType() {
        String expected = "The type of message system attribute 'AWSTraceHeader' is invalid. "
                + "You must use only the following supported type prefixes: Binary, Number, String.";
        assertEquals(expected, message(new Attribute("AWSTraceHeader", "Foo", "x", null)));
        assertEquals(expected, message(new Attribute("AWSTraceHeader", "String.", "x", null)));
        assertEquals(expected, message(new Attribute("AWSTraceHeader", "string", "x", null)));
    }

    @Test
    void validate_valueShape() {
        assertEquals("Message system attribute 'AWSTraceHeader' must have a single value.",
                message(new Attribute("AWSTraceHeader", "String", "x", "eA==")));
        assertEquals("Message system attribute 'AWSTraceHeader' with type 'Binary' must use field 'Binary'.",
                message(new Attribute("AWSTraceHeader", "Binary", "x", null)));
        assertEquals("Message system attribute 'AWSTraceHeader' must contain a non-empty value of type 'Binary'.",
                message(new Attribute("AWSTraceHeader", "Binary", null, "")));
        assertEquals("Message system attribute 'AWSTraceHeader' with type 'String.x' must use field 'String'.",
                message(new Attribute("AWSTraceHeader", "String.x", null, "eA==")));
        assertEquals("Message system attribute 'AWSTraceHeader' must contain a non-empty value of type 'String'.",
                message(new Attribute("AWSTraceHeader", "String", "", null)));
        assertEquals("Message system attribute 'AWSTraceHeader' with type 'Number' must use field 'String'.",
                message(new Attribute("AWSTraceHeader", "Number", null, "eA==")));
    }

    @Test
    void validate_orderOfChecks() {
        assertEquals("Message system attribute 'AWSTraceHeader' must contain a non-empty value of type 'String'.",
                message(string("AWSTraceHeader", null)));
        assertEquals("Message system attribute name 'Foo' is invalid.",
                message(string("AWSTraceHeader", null), string("Foo", "x")));
        assertEquals("Message system attribute 'Bar' must contain a non-empty attribute type.",
                message(string("Foo", "x"), new Attribute("Bar", null, "x", null)));
        assertEquals("Message system attribute name 'Bar' is invalid.",
                message(string("Foo", "x"), string("Bar", "x")));
        assertEquals("The request must contain non-empty message system attribute names.",
                message(string("Foo", "x"), string("", "x")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "1.5", "-1", "+1", "1e5", ".5", "5.", "0"})
    void validate_numberPasses(String value) {
        SqsSystemAttributes.validate(List.of(new Attribute("AWSTraceHeader", "Number", value, null)));
    }

    @ParameterizedTest
    @ValueSource(strings = {" 1", "0x1", "NaN", "1,0", "1e"})
    void validate_numberFails(String value) {
        assertEquals("Can't cast the value of message system attribute 'AWSTraceHeader' to a number.",
                message(new Attribute("AWSTraceHeader", "Number", value, null)));
    }

    @Test
    void traceHeader_onlyForPlainStringType() {
        assertNull(SqsSystemAttributes.traceHeader(null));
        assertNull(SqsSystemAttributes.traceHeader(List.of(new Attribute("AWSTraceHeader", "Number", ROOT, null))));
        assertNull(SqsSystemAttributes.traceHeader(List.of(new Attribute("AWSTraceHeader", "Binary", ROOT, null))));
        assertNull(SqsSystemAttributes.traceHeader(List.of(new Attribute("AWSTraceHeader", "String.x", ROOT, null))));
        assertNull(SqsSystemAttributes.traceHeader(List.of(string("AWSTraceHeader", "abc"))));
        assertEquals(ROOT, SqsSystemAttributes.traceHeader(List.of(string("AWSTraceHeader", ROOT))));
    }

    @Test
    void size_sumsNameTypeAndValue() {
        assertEquals(0, SqsSystemAttributes.size(null));
        assertEquals(14 + 6 + 3, SqsSystemAttributes.size(List.of(string("AWSTraceHeader", "abc"))));
    }
}
