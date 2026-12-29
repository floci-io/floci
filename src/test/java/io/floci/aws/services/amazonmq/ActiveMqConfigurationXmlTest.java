package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.amazonmq.ActiveMqConfigurationXml.Sanitized;
import io.floci.aws.services.amazonmq.ActiveMqConfigurationXml.Warning;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ActiveMqConfigurationXmlTest {

    private static final String DECLARATION = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n";
    private static final String OPEN = "<broker xmlns=\"http://activemq.apache.org/schema/core\">";

    @Test
    void anEmptyElementIsClosedInItsStartTagAsAwsStoresIt() {
        assertEquals(new Sanitized(DECLARATION + OPEN + "\n  <plugins/>\n</broker>\n", List.of()),
                ActiveMqConfigurationXml.sanitize(DECLARATION + OPEN + "\n  <plugins>\n  </plugins>\n</broker>\n"));
    }

    @Test
    void commentsAttributesAndTheirOrderAreKept() {
        String kept = DECLARATION + """
                <broker xmlns="http://activemq.apache.org/schema/core" schedulePeriodForDestinationPurge="10000">
                  <!-- a > b & c -->
                  <networkConnectors>
                    <networkConnector userName="me" name="q&gt;1" uri="static:(ssl://b-1:61617)"/>
                  </networkConnectors>
                </broker>
                """;
        assertEquals(new Sanitized(kept, List.of()), ActiveMqConfigurationXml.sanitize(kept));
    }

    @Test
    void anElementTheGuideDoesNotPermitIsRemovedWholeWithOneWarning() {
        Sanitized sanitized = ActiveMqConfigurationXml.sanitize(OPEN + "<managementContext><managementContext "
                + "createConnector=\"false\"/></managementContext>"
                + "<plugins><statisticsBrokerPlugin/></plugins></broker>");
        assertEquals(List.of(new Warning("managementContext", null, "DISALLOWED_ELEMENT_REMOVED")),
                sanitized.warnings());
        assertEquals(DECLARATION + OPEN + "\n  <plugins>\n    <statisticsBrokerPlugin/>\n  </plugins>\n</broker>\n",
                sanitized.xml());
    }

    @Test
    void anAttributeTheGuideDoesNotPermitOrThatIsNotStaticIsRemoved() {
        Sanitized sanitized = ActiveMqConfigurationXml.sanitize("<broker brokerName=\"mine\" persistent=\"${keep}\" "
                + "useVirtualTopics=\"true\"><destinations><queue physicalName=\"#other\"/></destinations></broker>");
        assertEquals(List.of(new Warning("broker", "brokerName", "DISALLOWED_ATTRIBUTE_REMOVED"),
                new Warning("broker", "persistent", "INVALID_ATTRIBUTE_VALUE_REMOVED"),
                new Warning("queue", "physicalName", "INVALID_ATTRIBUTE_VALUE_REMOVED")), sanitized.warnings());
        assertEquals(DECLARATION + "<broker useVirtualTopics=\"true\">\n  <destinations>\n    <queue/>\n"
                + "  </destinations>\n</broker>\n", sanitized.xml());
    }

    @Test
    void whatComesFromAnotherNamespaceIsRemovedExceptWhereTheSchemaIs() {
        String schema = "<broker xmlns=\"http://activemq.apache.org/schema/core\" "
                + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xmlns:x=\"urn:foreign\" "
                + "xsi:schemaLocation=\"http://activemq.apache.org/schema/core core.xsd\"";
        Sanitized sanitized = ActiveMqConfigurationXml.sanitize(
                schema + " x:persistent=\"true\"><x:plugins/><plugins/></broker>");
        assertEquals(List.of(new Warning("broker", "persistent", "DISALLOWED_ATTRIBUTE_REMOVED"),
                new Warning("plugins", null, "DISALLOWED_ELEMENT_REMOVED")), sanitized.warnings());
        assertEquals(DECLARATION + schema + ">\n  <plugins/>\n</broker>\n", sanitized.xml());
    }

    @Test
    void atMostTwentyWarningsAreGiven() {
        assertEquals(20, ActiveMqConfigurationXml.sanitize("<broker>" + "<bean/>".repeat(25) + "</broker>")
                .warnings().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "consumer_timeout = 1", "<broker>", "<beans/>",
            "<!DOCTYPE broker [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><broker><plugins>&x;</plugins></broker>"})
    void whatIsNotABrokerDocumentIsRefused(String xml) {
        AwsException refused = assertThrows(AwsException.class, () -> ActiveMqConfigurationXml.sanitize(xml));
        assertEquals("BadRequestException", refused.getErrorCode());
        assertTrue(refused.getMessage().matches(
                "(?s)The specified configuration data could not be parsed for reason \\[.+]\\. Check your syntax\\."),
                refused.getMessage());
    }
}
