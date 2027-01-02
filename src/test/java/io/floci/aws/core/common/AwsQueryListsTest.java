package io.floci.aws.core.common;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AwsQueryListsTest {

    @Test
    void aMemberKeyIsGenericNamedByItsShapeOrBare() {
        Pattern keys = AwsQueryLists.memberKeys("IamRoles", "IamRoleArn");

        assertTrue(keys.matcher("IamRoles.member.1").matches());
        assertTrue(keys.matcher("IamRoles.IamRoleArn.2").matches());
        assertTrue(keys.matcher("IamRoles.10").matches());
        assertFalse(keys.matcher("IamRoles.Other.1").matches());
        assertFalse(keys.matcher("AddIamRoles.member.1").matches());
        assertFalse(keys.matcher("IamRolesExtra.1").matches());
        assertFalse(keys.matcher("IamRoles.member.1.Arn").matches());
        assertFalse(keys.matcher("IamRoles").matches());
    }

    @Test
    void aListWhoseShapeNamesNoMemberTakesOnlyTheGenericForm() {
        Pattern keys = AwsQueryLists.memberKeys("LogExports", null);

        assertTrue(keys.matcher("LogExports.member.1").matches());
        assertTrue(keys.matcher("LogExports.1").matches());
        assertFalse(keys.matcher("LogExports.LogExport.1").matches());
    }

    @Test
    void valuesAreEveryNonBlankMemberInNumericOrderPastAGap() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("SubnetIds.SubnetIdentifier.10", "tenth");
        params.putSingle("SubnetIds.member.2", "second");
        params.putSingle("SubnetIds.5", " ");
        params.putSingle("SubnetIds.1", "first");
        params.putSingle("VpcSecurityGroupIds.member.3", "other list");

        assertEquals(List.of("first", "second", "tenth"),
                AwsQueryLists.values(params, "SubnetIds", "SubnetIdentifier"));
        assertEquals(List.of(), AwsQueryLists.values(params, "TagKeys", "TagKey"));
    }

    @Test
    void sentValuesKeepABlankMember() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Subnets.member.4", "last");
        params.putSingle("Subnets.member.1", "");
        params.putSingle("Subnets.member.2.SubnetId", "a field");

        assertEquals(List.of("", "last"), AwsQueryLists.sentValues(params, "Subnets", null));
        assertEquals(List.of("last"),
                AwsQueryLists.sentValues(params, List.of("Subnets.member.4"), "Subnets", null));
    }

    @Test
    void anIndexOfZeroOrPastTheLastAListCanHaveIsRefused() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Conditions.member.2.Values.member.214748369", "last");
        AwsQueryLists.requireIndexes(params);

        params.putSingle("Conditions.member.2.Values.member.0", "zero");
        assertEquals("0 is not a valid index",
                assertThrows(AwsException.class, () -> AwsQueryLists.requireIndexes(params)).getMessage());
        params.remove("Conditions.member.2.Values.member.0");
        params.putSingle("Tags.member.99999999999999999999.Key", "far");
        assertEquals("MalformedInput",
                assertThrows(AwsException.class, () -> AwsQueryLists.requireIndexes(params)).getErrorCode());
    }

    @Test
    void aRequiredFieldIsNamedForEachMemberWithoutIt() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Tags.member.1.Key", "team");
        params.putSingle("Tags.member.3.Value", "lost");
        params.putSingle("Tags.member.4.Key", "owner");
        params.putSingle("Tags.member.4.Value", "me");

        assertEquals("1 validation error detected: Value null at 'tags.2.member.key' failed to satisfy constraint: "
                        + "Member must not be null",
                assertThrows(AwsException.class, () -> AwsQueryLists.requireField(params, "Tags", "Key"))
                        .getMessage());
        assertEquals(Map.of("team", "", "owner", "me"), AwsQueryLists.keyValues(params, "Tags"));
    }

    @Test
    void membersCarryThePrefixTheirFieldsArriveUnderAndTheIndexAsSpelled() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Tags.member.7.Key", "team");
        params.putSingle("Tags.member.7.Value", "platform");
        params.putSingle("Tags.member.2.Key", "owner");
        params.putSingle("Audience.1", "");
        params.putSingle("Audience.member.3", "second");
        params.putSingle("OtherTags.member.1.Key", "another list");

        assertEquals(List.of(new AwsQueryLists.IndexedMember("Tags.member.2", "2"),
                        new AwsQueryLists.IndexedMember("Tags.member.7", "7")),
                AwsQueryLists.members(params, "Tags", null),
                "one member per index, in the order the indexes read");
        assertEquals(List.of(new AwsQueryLists.IndexedMember("Audience.1", "1"),
                        new AwsQueryLists.IndexedMember("Audience.member.3", "3")),
                AwsQueryLists.members(params, "Audience", null),
                "the bare numbered form is a member too, empty value and all");
        assertEquals(List.of(), AwsQueryLists.members(params, "Filter", null));
    }

    @Test
    void eachMemberKeepsItsOwnKeysInTheOrderTheIndexesReadPastAGap() {
        List<String> keys = List.of("Queries.member.3.Id", "Queries.member.1.Id",
                "Queries.member.3.Dimensions.member.2.Name", "Queries.member.1.Label", "OtherQueries.member.1.Id");

        Map<String, List<String>> byMember = AwsQueryLists.keysByMember(keys, "Queries");

        assertEquals(List.of("Queries.member.1", "Queries.member.3"), List.copyOf(byMember.keySet()));
        assertEquals(Set.of("Queries.member.1.Id", "Queries.member.1.Label"),
                Set.copyOf(byMember.get("Queries.member.1")));
        assertEquals(List.of(new AwsQueryLists.IndexedMember("Queries.member.3.Dimensions.member.2", "2")),
                AwsQueryLists.members(byMember.get("Queries.member.3"), "Queries.member.3.Dimensions", null),
                "a nested list is read from its own member's keys");
    }

    @Test
    void aMemberIsReadUnderTheNameItsShapeGivesItToo() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("SubnetIds.SubnetIdentifier.4", "fourth");

        assertEquals(List.of(new AwsQueryLists.IndexedMember("SubnetIds.SubnetIdentifier.4", "4")),
                AwsQueryLists.members(params, "SubnetIds", "SubnetIdentifier"));
        assertEquals(List.of(), AwsQueryLists.members(params, "SubnetIds", null),
                "without the name, the generic and bare forms only");
    }

    @Test
    void byPositionPutsEachMemberAtItsIndexAndNullWhereOneIsSkipped() {
        assertEquals(Arrays.asList(member(1), null, member(3)), AwsQueryLists.byPosition(List.of(member(1), member(3))));
        assertEquals(Arrays.asList(null, member(2)), AwsQueryLists.byPosition(List.of(member(2))));
        assertEquals(List.of(member(1), member(2)), AwsQueryLists.byPosition(List.of(member(1), member(2))));
        assertEquals(List.of(new AwsQueryLists.IndexedMember("L.member.01", "01")),
                AwsQueryLists.byPosition(List.of(new AwsQueryLists.IndexedMember("L.member.01", "01"))));
    }

    @Test
    void byPositionCountsASkipFromTheLastMemberOrFromTheFirstPositionOfAnEmptyList() {
        assertEquals(11, AwsQueryLists.byPosition(List.of(member(1), member(11))).size());
        assertEquals(11, AwsQueryLists.byPosition(List.of(member(11))).size());
        assertEquals(12, AwsQueryLists.byPosition(List.of(member(1), member(2), member(12))).size());
        assertMalformed("Excessively sparse input would skip 11 list elements", member(1), member(12));
        assertMalformed("Excessively sparse input would skip 11 list elements", member(12));
        assertMalformed("Excessively sparse input would skip 11 list elements", member(1), member(5), member(16));
        assertMalformed("Excessively sparse input would skip 214,748,368 list elements", member(214_748_369));
    }

    @Test
    void byPositionRefusesIndexZeroAndAnIndexPastTheLimit() {
        assertMalformed("0 is not a valid index", new AwsQueryLists.IndexedMember("L.member.0", "0"), member(2));
        assertMalformed("Index 214748370 is illegal", member(1), member(214_748_370));
        assertMalformed("Index 99999999999 is illegal", member(1),
                new AwsQueryLists.IndexedMember("L.member.99999999999", "99999999999"));
    }

    @Test
    void aMemberIndexIsTheNumberTheKeyEndsIn() {
        assertEquals(12, AwsQueryLists.memberIndex("Filters.Filter.3.Values.Value.12"));
        assertEquals(Integer.MAX_VALUE, AwsQueryLists.memberIndex("Name"));
        assertEquals(Integer.MAX_VALUE, AwsQueryLists.memberIndex("List.member."));
        assertEquals(Integer.MAX_VALUE, AwsQueryLists.memberIndex("List.member.99999999999"));
    }

    private static AwsQueryLists.IndexedMember member(int index) {
        return new AwsQueryLists.IndexedMember("L.member." + index, String.valueOf(index));
    }

    private static void assertMalformed(String message, AwsQueryLists.IndexedMember... members) {
        AwsException e = assertThrows(AwsException.class, () -> AwsQueryLists.byPosition(List.of(members)));
        assertEquals("MalformedInput", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals(message, e.getMessage());
    }

    @Test
    void entriesPutAreTheListsMembersAReadOfThemFinds() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        AwsQueryLists.putEntries(params, "PolicyArns", "arn", List.of("arn:aws:iam::aws:policy/A", "arn:b"));

        assertEquals("arn:aws:iam::aws:policy/A", params.getFirst("PolicyArns.member.1.arn"));
        assertEquals("arn:b", params.getFirst("PolicyArns.member.2.arn"));
        assertEquals(List.of("PolicyArns.member.1", "PolicyArns.member.2"),
                AwsQueryLists.members(params, "PolicyArns", null).stream().map(AwsQueryLists.IndexedMember::prefix)
                        .toList());
    }
}
