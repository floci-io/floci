package io.floci.aws.core.common;

import jakarta.ws.rs.core.MultivaluedMap;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a list from an AWS Query request. The protocol numbers a list's members under the list's
 * name, in the generic {@code List.member.N} form, or as {@code List.Name.N} when the list's shape
 * names its member (the real Redshift SDK sends {@code SubnetIds.SubnetIdentifier.N}, not
 * {@code SubnetIds.member.N}). A bare {@code List.N} is read too. Every N is read, in order, with no
 * stop at a gap.
 */
public final class AwsQueryLists {

    private static final int MAX_SKIPPED = 10;
    private static final long MAX_INDEX = 214_748_369;

    private AwsQueryLists() {
    }

    /**
     * The keys of the members of {@code list}, in the generic form or under {@code member}, the name
     * its shape gives them; with a null {@code member}, the generic form only.
     */
    public static Pattern memberKeys(String list, String member) {
        String names = member == null ? "\\.member" : "\\.member|\\." + Pattern.quote(member);
        return Pattern.compile(Pattern.quote(list) + "(" + names + ")?\\.\\d+");
    }

    /** The non-blank values of the members of {@code list}, as {@link #memberKeys} reads them, in order. */
    public static List<String> values(MultivaluedMap<String, String> params, String list, String member) {
        return sentValues(params, list, member).stream().filter(value -> !value.isBlank()).toList();
    }

    /** As {@link #values}, a blank value included, for a service that refuses one rather than passing over it. */
    public static List<String> sentValues(MultivaluedMap<String, String> params, String list, String member) {
        return sentValues(params, params.keySet(), list, member);
    }

    /** As {@link #sentValues(MultivaluedMap, String, String)}, among {@code keys} rather than a whole request's. */
    public static List<String> sentValues(MultivaluedMap<String, String> params, Collection<String> keys, String list,
                                          String member) {
        Pattern pattern = memberKeys(list, member);
        return keys.stream()
                .filter(key -> pattern.matcher(key).matches())
                .sorted(Comparator.comparingInt(AwsQueryLists::memberIndex))
                .map(params::getFirst)
                .filter(Objects::nonNull)
                .toList();
    }

    /**
     * One member of a Query list: the prefix its own parameters are named under, and the index the
     * request numbered it with, read back as it was spelled rather than as the number it reads as.
     */
    public record IndexedMember(String prefix, String index) {
    }

    /**
     * The members of {@code list}, in the order their indexes read, each with the prefix its own
     * parameters are named under. Unlike {@link #values}, a member of a list of structures counts:
     * its fields arrive under the prefix rather than at it, as {@code Tags.member.1.Key} does, and
     * a member present with an empty value is still a member.
     *
     * <p>The index is kept as the request spelled it, {@code 007} and all, and a segment that is no
     * number is not one: with a null {@code member}, {@code SubnetIds.SubnetIdentifier.4} is a list
     * naming its own member rather than a member numbered {@code SubnetIdentifier}, and this reads
     * the generic and bare forms only, as {@link #memberKeys} does.
     */
    public static List<IndexedMember> members(MultivaluedMap<String, String> params, String list,
                                              String member) {
        return members(params.keySet(), list, member);
    }

    /** As {@link #members(MultivaluedMap, String, String)}, among {@code keys} rather than a whole request's. */
    public static List<IndexedMember> members(Collection<String> keys, String list, String member) {
        Pattern pattern = memberPattern(list, member);
        return keys.stream()
                .map(pattern::matcher)
                .filter(Matcher::matches)
                .map(matcher -> new IndexedMember(matcher.group(1), matcher.group(2)))
                .distinct()
                .sorted(Comparator.comparingInt(one -> memberIndex(one.prefix())))
                .toList();
    }

    /**
     * {@code members}, as {@link #members} orders them, at the position their index names, with null for each index
     * the request skipped. AWS counts the skip from the last member's position, or from the first position of an
     * empty list.
     */
    public static List<IndexedMember> byPosition(List<IndexedMember> members) {
        List<IndexedMember> positions = new ArrayList<>();
        for (IndexedMember member : members) {
            String digits = member.index().replaceFirst("^0+", "");
            if (digits.length() > 18 || !digits.isEmpty() && Long.parseLong(digits) > MAX_INDEX) {
                throw new AwsException("MalformedInput", "Index " + member.index() + " is illegal", 400);
            }
            if (digits.isEmpty()) {
                throw new AwsException("MalformedInput", "0 is not a valid index", 400);
            }
            int position = Integer.parseInt(digits) - 1;
            int skipped = position - Math.max(positions.size() - 1, 0);
            if (skipped > MAX_SKIPPED) {
                throw new AwsException("MalformedInput", String.format(Locale.US,
                        "Excessively sparse input would skip %,d list elements", skipped), 400);
            }
            while (positions.size() <= position) {
                positions.add(null);
            }
            positions.set(position, member);
        }
        return positions;
    }

    /**
     * The members of {@code list}, a list of structures, each with the keys of its own fields, by the prefix those
     * fields arrive under, in the order the members' indexes read. One pass over {@code keys} groups them, so a list
     * nested in each member is read from that member's keys rather than from the whole request again for each one.
     */
    public static Map<String, List<String>> keysByMember(Collection<String> keys, String list) {
        Pattern pattern = memberPattern(list, null);
        Map<String, List<String>> byMember = new HashMap<>();
        for (String key : keys) {
            Matcher matcher = pattern.matcher(key);
            if (matcher.matches()) {
                byMember.computeIfAbsent(matcher.group(1), ignored -> new ArrayList<>()).add(key);
            }
        }
        Map<String, List<String>> ordered = new LinkedHashMap<>();
        byMember.keySet().stream()
                .sorted(Comparator.comparingInt(AwsQueryLists::memberIndex))
                .forEach(prefix -> ordered.put(prefix, List.copyOf(byMember.get(prefix))));
        return ordered;
    }

    /** A member's key, its first group the prefix the member's fields arrive under and its second the index. */
    private static Pattern memberPattern(String list, String member) {
        String names = member == null ? "" : "|\\." + Pattern.quote(member);
        return Pattern.compile("(" + Pattern.quote(list) + "(?:\\.member" + names + ")?\\.(\\d+))(?:\\..*)?");
    }

    /** The number a member's key ends in, or {@link Integer#MAX_VALUE} for a key that ends in none. */
    public static int memberIndex(String key) {
        int lastDot = key.lastIndexOf('.');
        if (lastDot < 0 || lastDot == key.length() - 1) {
            return Integer.MAX_VALUE;
        }
        try {
            return Integer.parseInt(key.substring(lastDot + 1));
        } catch (NumberFormatException expected) {
            // Not a number, or one too large for an index: the key sorts after every member.
            return Integer.MAX_VALUE;
        }
    }
}
