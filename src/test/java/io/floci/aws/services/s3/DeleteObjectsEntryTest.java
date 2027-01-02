package io.floci.aws.services.s3;

import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.core.xml.XmlParser;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeleteObjectsEntryTest {

    @Test
    void parseAllPairsKeyWithVersionId() {
        String xml = """
                <Delete>
                  <Object><Key>a.txt</Key><VersionId>v1</VersionId></Object>
                  <Object><Key>b.txt</Key><VersionId>v2</VersionId></Object>
                </Delete>
                """;

        List<DeleteObjectsEntry> entries = DeleteObjectsEntry.parseAll(XmlParser.parseDocumentElementTree(xml));

        assertEquals(2, entries.size());
        assertEquals(new DeleteObjectsEntry("a.txt", "v1"), entries.get(0));
        assertEquals(new DeleteObjectsEntry("b.txt", "v2"), entries.get(1));
    }

    @Test
    void parseAllKeepsEachObjectsETag() {
        String xml = """
                <Delete>
                  <Object><Key>a.txt</Key><ETag>"abc"</ETag></Object>
                  <Object><Key>b.txt</Key><VersionId>v2</VersionId></Object>
                  <Object><Key>c.txt</Key><ETag>*</ETag></Object>
                </Delete>
                """;

        List<DeleteObjectsEntry> entries = DeleteObjectsEntry.parseAll(XmlParser.parseDocumentElementTree(xml));

        assertEquals(List.of(
                new DeleteObjectsEntry("a.txt", null, "\"abc\""),
                new DeleteObjectsEntry("b.txt", "v2", null),
                new DeleteObjectsEntry("c.txt", null, "*")), entries);
    }

    /**
     * An entry's elements are read by the names botocore's model gives an {@code <Object>} block's members, which the
     * IAM table names to say what an entry needs; an element the entry does not keep is refused.
     */
    @Test
    void aDeleteObjectsEntryIsReadByItsElementsNames() {
        DeleteObjectsEntry entry = new DeleteObjectsEntry("a.txt", "v1", "\"abc\"");
        assertEquals("a.txt", entry.element("Key"));
        assertEquals("v1", entry.element("VersionId"));
        assertEquals("\"abc\"", entry.element("ETag"));
        assertNull(new DeleteObjectsEntry("b.txt", null).element("VersionId"));
        assertThrows(IllegalArgumentException.class, () -> entry.element("Size"));
    }

    /** Every element the IAM table names of a DeleteObjects entry, for its version or a precondition, is one kept. */
    @Test
    void everyElementTheIamTableNamesOfADeleteObjectsEntryIsKept() {
        DeleteObjectsEntry entry = new DeleteObjectsEntry("a.txt", "v1", "\"abc\"");
        assertFalse(IamAuthorizedActions.perEntry("s3:DeleteObjects").isEmpty());
        IamAuthorizedActions.perEntry("s3:DeleteObjects")
                .forEach(each -> assertNotNull(entry.element(each.versionMember())));
        assertFalse(IamAuthorizedActions.preconditions("s3:DeleteObjects").isEmpty());
        IamAuthorizedActions.preconditions("s3:DeleteObjects")
                .forEach(each -> assertNotNull(entry.element(each.member())));
    }

    @Test
    void parseAllVersionIdIsOptional() {
        String xml = """
                <Delete>
                  <Object><Key>no-version.txt</Key></Object>
                </Delete>
                """;

        List<DeleteObjectsEntry> entries = DeleteObjectsEntry.parseAll(XmlParser.parseDocumentElementTree(xml));

        assertEquals(1, entries.size());
        assertEquals("no-version.txt", entries.get(0).key());
        assertNull(entries.get(0).versionId());
    }

    @Test
    void parseAllMixedVersionedAndUnversioned() {
        String xml = """
                <Delete>
                  <Quiet>true</Quiet>
                  <Object><Key>versioned.txt</Key><VersionId>v1</VersionId></Object>
                  <Object><Key>plain.txt</Key></Object>
                </Delete>
                """;

        List<DeleteObjectsEntry> entries = DeleteObjectsEntry.parseAll(XmlParser.parseDocumentElementTree(xml));

        assertEquals(2, entries.size());
        assertEquals("v1", entries.get(0).versionId());
        assertNull(entries.get(1).versionId());
    }

    @Test
    void parseAllEmptyWhenNoObjects() {
        for (String xml : Arrays.asList("<Delete><Quiet>true</Quiet></Delete>", null, "")) {
            assertTrue(DeleteObjectsEntry.parseAll(XmlParser.parseDocumentElementTree(xml)).isEmpty());
        }
    }
}
