package io.floci.aws.services.elbv2;

import io.floci.aws.services.elbv2.model.RuleCondition;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ElbV2QueryHandlerTest {

    @Test
    void conditionXmlEscapesConditionValues() throws Exception {
        RuleCondition condition = new RuleCondition();
        condition.setField("path-pattern");
        condition.setValues(List.of("/a&b*"));
        condition.setHostHeaderValues(List.of("a&b.example.com"));
        condition.setPathPatternValues(List.of("/x<y*"));
        condition.setHttpHeaderName("x-test");
        condition.setHttpHeaderValues(List.of("a<b"));
        condition.setHttpMethodValues(List.of("GET"));
        condition.setSourceIpValues(List.of("10.0.0.0/8"));

        Method method = ElbV2QueryHandler.class.getDeclaredMethod("conditionXml", RuleCondition.class);
        method.setAccessible(true);
        String xml = (String) method.invoke(new ElbV2QueryHandler(null), condition);

        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        Document document = factory.newDocumentBuilder()
                .parse(new InputSource(new StringReader("<root>" + xml + "</root>")));

        assertEquals("/a&b*", document.getElementsByTagName("Values").item(0)
                .getFirstChild().getTextContent());
        assertEquals("a&b.example.com", document.getElementsByTagName("HostHeaderConfig").item(0)
                .getFirstChild().getFirstChild().getTextContent());
        assertEquals("/x<y*", document.getElementsByTagName("PathPatternConfig").item(0)
                .getFirstChild().getFirstChild().getTextContent());
        assertEquals("a<b", document.getElementsByTagName("HttpHeaderConfig").item(0)
                .getLastChild().getFirstChild().getTextContent());
    }
}
