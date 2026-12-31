package io.floci.aws.core.common;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestTagChecksTest {

    private static final Map<String, List<String>> TEAM_BLUE = Map.of("s3:RequestObjectTag/team", List.of("blue"),
            "s3:RequestObjectTagKeys", List.of("team"));

    /**
     * A created object's tags are checked on s3:PutObject and on the s3:PutObjectTagging it also needs, each with the
     * keys the table gives that action, so the tagging action is offered no Object Lock or encryption keys.
     */
    @Test
    void anObjectCreationsTagsAreCheckedOnItsOwnActionAndTheTaggingActionApart() {
        RequestTagChecks checks = RequestTagChecks.of("s3:PutObject",
                name -> "x-amz-tagging".equals(name) ? "team=blue" : null, Map.of(), null).orElseThrow();
        assertEquals(List.of(TEAM_BLUE), checks.own());
        assertEquals(List.of(new RequestTagChecks.TaggingCheck("s3:PutObjectTagging", List.of(TEAM_BLUE))),
                checks.tagging());
    }

    @Test
    void tagsGivenAsAMapAreCheckedAsTheHeaderTheTableGivesThemWouldBe() {
        RequestTagChecks checks = RequestTagChecks.ofTagSet("s3:PutObject", "x-amz-tagging", Map.of("team", "blue"))
                .orElseThrow();
        assertEquals(List.of(TEAM_BLUE), checks.own());
        assertEquals(List.of(new RequestTagChecks.TaggingCheck("s3:PutObjectTagging", List.of(TEAM_BLUE))),
                checks.tagging());
        assertEquals(Optional.empty(),
                RequestTagChecks.ofTagSet("s3:PutObjectTagging", "x-amz-tagging", Map.of("team", "blue")));
    }

    @Test
    void putObjectTaggingsBodyTagsAreCheckedOnItsOwnAction() {
        RequestTagChecks checks = RequestTagChecks.of("s3:PutObjectTagging", name -> null, Map.of(),
                "<Tagging><TagSet><Tag><Key>team</Key><Value>blue</Value></Tag></TagSet></Tagging>").orElseThrow();
        assertEquals(List.of(TEAM_BLUE), checks.own());
        assertEquals(List.of(), checks.tagging());
    }

    @Test
    void aRequestCarryingNoTagsOrAnOperationTheTableDoesNotReadHasNoChecks() {
        assertEquals(Optional.empty(), RequestTagChecks.of("s3:PutObject", name -> null, Map.of(), null));
        assertEquals(Optional.empty(), RequestTagChecks.of("s3:PutObject", name -> "", Map.of(), null));
        assertEquals(Optional.empty(), RequestTagChecks.of("s3:Unknown", name -> "team=blue", Map.of(), null));
    }

    /**
     * S3 checks its bucket policies with these, which refuse an operation needing any one of its tagging actions or
     * one of its own for a member: none of S3's does.
     */
    @TestFactory
    Stream<DynamicTest> everyS3OperationNeedsEveryTaggingActionAndNoneForAMember() {
        return TagOnCreateMembers.table().entries().entrySet().stream()
                .filter(entry -> entry.getKey().startsWith("s3:"))
                .map(entry -> DynamicTest.dynamicTest(entry.getKey(), () -> {
                    assertFalse(entry.getValue().anyTagging());
                    assertTrue(entry.getValue().members().stream().allMatch(member -> member.tagging().isEmpty()));
                }));
    }
}
