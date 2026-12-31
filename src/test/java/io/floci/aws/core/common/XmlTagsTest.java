package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class XmlTagsTest {

    @Test
    void parseReadsEveryTagAnywhereAndKeepsALaterValue() {
        assertEquals(Map.of("team", "blue", "owner", "x"), XmlTags.parse("<Tagging><Tags><Tag><Key>team</Key>"
                + "<Value>red</Value><Value>blue</Value></Tag></Tags><Other><Tag><Key>owner</Key><Value>x</Value>"
                + "</Tag></Other></Tagging>", "Tag", "Key", "Value"));
    }

    @Test
    void parseAtReadsTheElementsAtThePathAlone() {
        String body = "<CreateJobRequest><Manifest><Spec><Fields><member>Bucket</member></Fields></Spec></Manifest>"
                + "<Tags><member><Key>team</Key><Value>red</Value><Value>blue</Value></member>"
                + "<member><Key>env</Key></member></Tags></CreateJobRequest>";
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("team", "blue");
        tags.put("env", "");
        assertEquals(tags, XmlTags.parseAt(body, "Tags.member", "Key", "Value"));
    }

    @Test
    void parseAtRefusesATagWithNoKey() {
        AwsException error = assertThrows(AwsException.class, () -> XmlTags.parseAt(
                "<R><Tags><member><Value>blue</Value></member></Tags></R>", "Tags.member", "Key", "Value"));
        assertEquals("InvalidTagging", error.getErrorCode());
    }

    @Test
    void parseAtReadsNothingFromABodyThatDoesNotParse() {
        assertEquals(Map.of(), XmlTags.parseAt("<R><Tags><member><Key>team</Key>", "Tags.member", "Key", "Value"));
        assertEquals(Map.of(), XmlTags.parseAt("", "Tags.member", "Key", "Value"));
    }
}
