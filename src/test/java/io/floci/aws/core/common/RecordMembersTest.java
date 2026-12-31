package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RecordMembersTest {

    record Placement(String availabilityZone, String tenancy) {}

    record Held(String name, int size, boolean encrypted, List<String> groups, Placement placement, String blank,
                String absent, Instant created) {}

    private static final Held HELD = new Held("shared", 10, true, List.of("a", "", "b"),
            new Placement("us-east-1a", "default"), " ", null, Instant.parse("2026-12-21T00:00:00Z"));

    /**
     * Each member is read by the name botocore gives it, letter case aside, step by step into a structure the record
     * holds: a scalar's text, each text of a list in its order, and nothing for a member holding none.
     */
    @Test
    void eachMemberIsReadAsBotocoreNamesIt() {
        assertEquals(Map.of(
                "Name", List.of("shared"),
                "Size", List.of("10"),
                "Encrypted", List.of("true"),
                "Groups", List.of("a", "b"),
                "Placement.Tenancy", List.of("default")),
                RecordMembers.values(HELD, List.of("Name", "Size", "Encrypted", "Groups", "Placement.Tenancy",
                        "Blank", "Absent", "Missing", "Placement.Missing", "Placement")));
    }

    @Test
    void aMemberTheRecordDoesNotHoldIsNull() {
        assertEquals("us-east-1a",
                RecordMembers.member(RecordMembers.tree(HELD), "PLACEMENT.availabilityzone").asString());
        assertNull(RecordMembers.member(RecordMembers.tree(HELD), "Name.Nested"));
        assertNull(RecordMembers.member(RecordMembers.tree(HELD), "Missing"));
    }
}
