package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamAuthorizedActions;
import org.junit.jupiter.api.Test;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class XmlParserTest {

    // --- newStreamReader: the hardening this centralises ---

    /**
     * The reason three controllers stopped standing up their own XMLInputFactory. Each restated
     * these settings, and a copy that forgot one would be an XXE hole nothing would catch.
     */
    @Test
    void newStreamReaderIgnoresEntitiesDeclaredInADoctype() throws Exception {
        // The DTD is skipped rather than rejected, so the document itself still parses. What
        // protects us is that nothing in it takes effect: an entity it declares stays undefined,
        // so any reference to one fails instead of expanding.
        String declaredButUnused = """
                <!DOCTYPE root [ <!ENTITY x "expanded"> ]>
                <Root><Value>plain</Value></Root>
                """;

        XMLStreamReader r = XmlParser.newStreamReader(declaredButUnused);
        StringBuilder text = new StringBuilder();
        while (r.hasNext()) {
            if (r.next() == XMLStreamConstants.CHARACTERS) {
                text.append(r.getText());
            }
        }
        assertEquals("plain", text.toString().trim(), "the document parses, the DTD is ignored");

        String referenced = """
                <!DOCTYPE root [ <!ENTITY x "expanded"> ]>
                <Root><Value>&x;</Value></Root>
                """;

        XMLStreamException e = assertThrows(XMLStreamException.class, () -> {
            XMLStreamReader r2 = XmlParser.newStreamReader(referenced);
            while (r2.hasNext()) {
                r2.next();
            }
        }, "an entity from the skipped DTD must not expand");
        assertFailedOnUndeclaredEntity(e, "x");
    }

    @Test
    void newStreamReaderDoesNotExpandAnExternalEntity() {
        // Pointing at a path that does not exist: if the entity were resolved this would fail
        // by trying to read it. Refusing the DTD outright is the behaviour we want.
        String xml = """
                <!DOCTYPE root [ <!ENTITY secret SYSTEM "file:///nonexistent/secret"> ]>
                <Root><Value>&secret;</Value></Root>
                """;

        XMLStreamException e = assertThrows(XMLStreamException.class, () -> {
            XMLStreamReader r = XmlParser.newStreamReader(xml);
            while (r.hasNext()) {
                r.next();
            }
        }, "an external entity must never be resolved");
        assertFailedOnUndeclaredEntity(e, "secret");
        String message = String.valueOf(e.getMessage());
        assertFalse(message.contains("nonexistent"),
                "must fail without reading the file at all, was: " + message);
    }

    @Test
    void newStreamReaderIsNamespaceAwareAndReadsAttributes() throws Exception {
        // Attributes are why a caller reaches for a raw reader instead of the helpers here.
        String xml = "<Root xmlns=\"http://example.com/ns\"><Item id=\"7\" name=\"x\"/></Root>";

        XMLStreamReader r = XmlParser.newStreamReader(xml);
        String id = null;
        while (r.hasNext()) {
            if (r.next() == XMLStreamConstants.START_ELEMENT && "Item".equals(r.getLocalName())) {
                id = r.getAttributeValue(null, "id");
                assertEquals("http://example.com/ns", r.getNamespaceURI(),
                        "the reader must be namespace-aware");
            }
        }
        assertEquals("7", id);
    }

    // --- extractGroupsMulti: nested element resilience ---

    @Test
    void extractGroupsMultiSkipsNestedElementsAndParsesLeaves() {
        String xml = """
                <Root>
                  <Group>
                    <Id>g1</Id>
                    <Arn>arn:example</Arn>
                    <Event>event:one</Event>
                    <Nested>
                      <Deep>value</Deep>
                    </Nested>
                  </Group>
                </Root>
                """;

        List<Map<String, List<String>>> groups = XmlParser.extractGroupsMulti(xml, "Group");

        assertEquals(1, groups.size());
        assertEquals(List.of("g1"), groups.get(0).get("Id"));
        assertEquals(List.of("arn:example"), groups.get(0).get("Arn"));
        assertEquals(List.of("event:one"), groups.get(0).get("Event"));
        assertNull(groups.get(0).get("Nested"));
    }

    @Test
    void extractGroupsMultiNestedElementBeforeLeaves() {
        String xml = """
                <Root>
                  <Group>
                    <Nested><Child>x</Child></Nested>
                    <Name>after-nested</Name>
                  </Group>
                </Root>
                """;

        List<Map<String, List<String>>> groups = XmlParser.extractGroupsMulti(xml, "Group");

        assertEquals(1, groups.size());
        assertEquals(List.of("after-nested"), groups.get(0).get("Name"));
    }

    @Test
    void extractGroupsMultiMultipleGroupsWithAndWithoutNested() {
        String xml = """
                <Root>
                  <Group>
                    <Key>a</Key>
                  </Group>
                  <Group>
                    <Key>b</Key>
                    <Container><Inner>skip</Inner></Container>
                  </Group>
                </Root>
                """;

        List<Map<String, List<String>>> groups = XmlParser.extractGroupsMulti(xml, "Group");

        assertEquals(2, groups.size());
        assertEquals(List.of("a"), groups.get(0).get("Key"));
        assertEquals(List.of("b"), groups.get(1).get("Key"));
    }

    // --- extractGroups: same resilience for single-value variant ---

    @Test
    void extractGroupsSkipsNestedElements() {
        String xml = """
                <Root>
                  <Group>
                    <Name>test</Name>
                    <Nested><Deep>skip</Deep></Nested>
                    <Value>kept</Value>
                  </Group>
                </Root>
                """;

        List<Map<String, String>> groups = XmlParser.extractGroups(xml, "Group");

        assertEquals(1, groups.size());
        assertEquals("test", groups.get(0).get("Name"));
        assertEquals("kept", groups.get(0).get("Value"));
        assertNull(groups.get(0).get("Nested"));
    }

    // --- extractElementTree: scoped structured parsing ---

    @Test
    void extractElementTreePreservesNestedNamespaceQualifiedBlocks() {
        XmlParser.XmlElement root = XmlParser.extractElementTree("""
                <Envelope xmlns:cf="https://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <cf:Config>
                    <cf:First><cf:Value>one</cf:Value></cf:First>
                    <cf:Second><cf:Value><![CDATA[two]]></cf:Value></cf:Second>
                  </cf:Config>
                </Envelope>
                """, "Config");

        assertNotNull(root);
        assertEquals("Config", root.name());
        assertEquals("one", root.child("First").child("Value").text());
        assertEquals("two", root.child("Second").child("Value").text());
    }

    @Test
    void extractElementTreeReturnsNullForMalformedOrMissingElements() {
        assertNull(XmlParser.extractElementTree("<Root><Target></Root>", "Target"));
        assertNull(XmlParser.extractElementTree("<Root/>", "Target"));
        assertNull(XmlParser.extractElementTree(null, "Target"));
    }

    // --- parseDocumentElementTree: the whole document or nothing ---

    @Test
    void parseDocumentElementTreeReturnsTheDocumentElement() {
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree("""
                <?xml version="1.0" encoding="UTF-8"?>
                <Root xmlns="urn:test"><Item><Name>a</Name></Item></Root>
                <!-- a trailing comment is well-formed -->
                """);

        assertEquals("Root", root.name());
        assertEquals("a", root.child("Item").child("Name").text());
    }

    @Test
    void parseDocumentElementTreeRejectsMalformedContentAfterTheDocumentElement() {
        // extractElementTree stops at the end of the element it found; this keeps reading.
        String trailingElement = "<Root><Item>a</Item></Root><Item>b</Item>";
        String trailingText = "<Root><Item>a</Item></Root>junk";

        assertNotNull(XmlParser.extractElementTree(trailingElement, "Root"));
        assertNull(XmlParser.parseDocumentElementTree(trailingElement));
        assertNull(XmlParser.parseDocumentElementTree(trailingText));
        assertNull(XmlParser.parseDocumentElementTree("<Root><Item></Root>"));
        assertNull(XmlParser.parseDocumentElementTree("<Root><Item>a&unknown;</Item></Root>"));
        assertNull(XmlParser.parseDocumentElementTree(""));
        assertNull(XmlParser.parseDocumentElementTree(null));
    }

    // --- extractDeleteObjectEntries: batch delete Key/VersionId pairing ---

    @Test
    void extractDeleteObjectEntriesPairsKeyWithVersionId() {
        String xml = """
                <Delete>
                  <Object><Key>a.txt</Key><VersionId>v1</VersionId></Object>
                  <Object><Key>b.txt</Key><VersionId>v2</VersionId></Object>
                </Delete>
                """;

        List<XmlParser.KeyVersion> entries = XmlParser.extractDeleteObjectEntries(XmlParser.parseDocumentElementTree(xml));

        assertEquals(2, entries.size());
        assertEquals(new XmlParser.KeyVersion("a.txt", "v1"), entries.get(0));
        assertEquals(new XmlParser.KeyVersion("b.txt", "v2"), entries.get(1));
    }

    @Test
    void extractDeleteObjectEntriesKeepsEachObjectsETag() {
        String xml = """
                <Delete>
                  <Object><Key>a.txt</Key><ETag>"abc"</ETag></Object>
                  <Object><Key>b.txt</Key><VersionId>v2</VersionId></Object>
                  <Object><Key>c.txt</Key><ETag>*</ETag></Object>
                </Delete>
                """;

        List<XmlParser.KeyVersion> entries = XmlParser.extractDeleteObjectEntries(XmlParser.parseDocumentElementTree(xml));

        assertEquals(List.of(
                new XmlParser.KeyVersion("a.txt", null, "\"abc\""),
                new XmlParser.KeyVersion("b.txt", "v2", null),
                new XmlParser.KeyVersion("c.txt", null, "*")), entries);
    }

    /**
     * An entry's elements are read by the names botocore's model gives an {@code <Object>} block's members, which the
     * IAM table names to say what an entry needs; an element the entry does not keep is refused.
     */
    @Test
    void aDeleteObjectsEntryIsReadByItsElementsNames() {
        XmlParser.KeyVersion entry = new XmlParser.KeyVersion("a.txt", "v1", "\"abc\"");
        assertEquals("a.txt", entry.element("Key"));
        assertEquals("v1", entry.element("VersionId"));
        assertEquals("\"abc\"", entry.element("ETag"));
        assertNull(new XmlParser.KeyVersion("b.txt", null).element("VersionId"));
        assertThrows(IllegalArgumentException.class, () -> entry.element("Size"));
    }

    /** Every element the IAM table names of a DeleteObjects entry, for its version or a precondition, is one kept. */
    @Test
    void everyElementTheIamTableNamesOfADeleteObjectsEntryIsKept() {
        XmlParser.KeyVersion entry = new XmlParser.KeyVersion("a.txt", "v1", "\"abc\"");
        assertFalse(IamAuthorizedActions.perEntry("s3:DeleteObjects").isEmpty());
        IamAuthorizedActions.perEntry("s3:DeleteObjects")
                .forEach(each -> assertNotNull(entry.element(each.versionMember())));
        assertFalse(IamAuthorizedActions.preconditions("s3:DeleteObjects").isEmpty());
        IamAuthorizedActions.preconditions("s3:DeleteObjects")
                .forEach(each -> assertNotNull(entry.element(each.member())));
    }

    @Test
    void extractDeleteObjectEntriesVersionIdIsOptional() {
        String xml = """
                <Delete>
                  <Object><Key>no-version.txt</Key></Object>
                </Delete>
                """;

        List<XmlParser.KeyVersion> entries = XmlParser.extractDeleteObjectEntries(XmlParser.parseDocumentElementTree(xml));

        assertEquals(1, entries.size());
        assertEquals("no-version.txt", entries.get(0).key());
        assertNull(entries.get(0).versionId());
    }

    @Test
    void extractDeleteObjectEntriesMixedVersionedAndUnversioned() {
        String xml = """
                <Delete>
                  <Quiet>true</Quiet>
                  <Object><Key>versioned.txt</Key><VersionId>v1</VersionId></Object>
                  <Object><Key>plain.txt</Key></Object>
                </Delete>
                """;

        List<XmlParser.KeyVersion> entries = XmlParser.extractDeleteObjectEntries(XmlParser.parseDocumentElementTree(xml));

        assertEquals(2, entries.size());
        assertEquals("v1", entries.get(0).versionId());
        assertNull(entries.get(1).versionId());
    }

    @Test
    void extractDeleteObjectEntriesEmptyWhenNoObjects() {
        for (String xml : Arrays.asList("<Delete><Quiet>true</Quiet></Delete>", null, "")) {
            assertTrue(XmlParser.extractDeleteObjectEntries(XmlParser.parseDocumentElementTree(xml)).isEmpty());
        }
    }

    // --- extractPairsPerGroup ---

    @Test
    void extractPairsPerGroupBasic() {
        String xml = """
                <Root>
                  <Group>
                    <Leaf>text</Leaf>
                    <Wrapper>
                      <Pair>
                        <Key>color</Key>
                        <Val>red</Val>
                      </Pair>
                    </Wrapper>
                  </Group>
                </Root>
                """;

        List<Map<String, String>> pairs =
                XmlParser.extractPairsPerGroup(xml, "Group", "Pair", "Key", "Val");

        assertEquals(1, pairs.size());
        assertEquals("red", pairs.get(0).get("color"));
    }

    @Test
    void extractPairsPerGroupMultiplePairsPerGroup() {
        String xml = """
                <Root>
                  <Group>
                    <Wrapper>
                      <Rule><Name>prefix</Name><Value>images/</Value></Rule>
                      <Rule><Name>suffix</Name><Value>.jpg</Value></Rule>
                    </Wrapper>
                  </Group>
                </Root>
                """;

        List<Map<String, String>> pairs =
                XmlParser.extractPairsPerGroup(xml, "Group", "Rule", "Name", "Value");

        assertEquals(1, pairs.size());
        assertEquals("images/", pairs.get(0).get("prefix"));
        assertEquals(".jpg", pairs.get(0).get("suffix"));
    }

    @Test
    void extractPairsPerGroupMultipleGroups() {
        String xml = """
                <Root>
                  <Group>
                    <Tag><Key>env</Key><Val>prod</Val></Tag>
                  </Group>
                  <Group>
                    <Tag><Key>team</Key><Val>infra</Val></Tag>
                    <Tag><Key>cost</Key><Val>shared</Val></Tag>
                  </Group>
                </Root>
                """;

        List<Map<String, String>> pairs =
                XmlParser.extractPairsPerGroup(xml, "Group", "Tag", "Key", "Val");

        assertEquals(2, pairs.size());
        assertEquals(Map.of("env", "prod"), pairs.get(0));
        assertEquals(Map.of("team", "infra", "cost", "shared"), pairs.get(1));
    }

    @Test
    void extractPairsPerGroupEmptyWhenNoPairsFound() {
        String xml = """
                <Root>
                  <Group>
                    <Name>no-pairs-here</Name>
                  </Group>
                </Root>
                """;

        List<Map<String, String>> pairs =
                XmlParser.extractPairsPerGroup(xml, "Group", "Pair", "Key", "Value");

        assertEquals(1, pairs.size());
        assertTrue(pairs.get(0).isEmpty());
    }

    @Test
    void extractPairsPerGroupNullAndEmptyXml() {
        assertTrue(XmlParser.extractPairsPerGroup(null, "G", "P", "K", "V").isEmpty());
        assertTrue(XmlParser.extractPairsPerGroup("", "G", "P", "K", "V").isEmpty());
    }

    @Test
    void extractPairsPerGroupIndexAlignedWithExtractGroupsMulti() {
        String xml = """
                <Conf>
                  <QueueConfiguration>
                    <Queue>arn:q1</Queue>
                    <Event>s3:ObjectCreated:*</Event>
                  </QueueConfiguration>
                  <QueueConfiguration>
                    <Queue>arn:q2</Queue>
                    <Event>s3:ObjectRemoved:*</Event>
                    <Filter><S3Key>
                      <FilterRule><Name>prefix</Name><Value>logs/</Value></FilterRule>
                    </S3Key></Filter>
                  </QueueConfiguration>
                </Conf>
                """;

        List<Map<String, List<String>>> groups = XmlParser.extractGroupsMulti(xml, "QueueConfiguration");
        List<Map<String, String>> filters = XmlParser.extractPairsPerGroup(xml, "QueueConfiguration",
                "FilterRule", "Name", "Value");

        assertEquals(2, groups.size());
        assertEquals(2, filters.size());
        assertTrue(filters.get(0).isEmpty());
        assertEquals("logs/", filters.get(1).get("prefix"));
    }

    // --- rootElementName: root identification and well-formedness ---

    @Test
    void rootElementNameReturnsTheRootLocalName() {
        assertEquals("AccelerateConfiguration", XmlParser.rootElementName(
                "<AccelerateConfiguration><Status>Enabled</Status></AccelerateConfiguration>"));
        assertEquals("AccelerateConfiguration", XmlParser.rootElementName(
                "<ns:AccelerateConfiguration xmlns:ns=\"urn:x\"/>"));
        assertEquals("Wrapper", XmlParser.rootElementName(
                "<Wrapper><AccelerateConfiguration/></Wrapper>"));
    }

    @Test
    void rootElementNameReturnsNullForBodiesThatDoNotParse() {
        assertNull(XmlParser.rootElementName(null));
        assertNull(XmlParser.rootElementName(""));
        assertNull(XmlParser.rootElementName("garbage {} not xml"));
        assertNull(XmlParser.rootElementName("<AccelerateConfiguration><Status>Enabled"));
        assertNull(XmlParser.rootElementName("<AccelerateConfiguration/>trailing"));
    }

    /**
     * Asserts the parse stopped at an entity reference the document never declared. The parser
     * translates the sentence it reports, so a JVM with a non-English default locale spells this
     * failure differently, and on macOS that locale comes from system preferences rather than from
     * LANG. The entity name it quotes is the part no translation touches.
     */
    private static void assertFailedOnUndeclaredEntity(XMLStreamException e, String entityName) {
        String message = String.valueOf(e.getMessage());
        assertTrue(message.contains("\"" + entityName + "\""),
                "should fail on the undeclared entity " + entityName + ", was: " + message);
    }
}
