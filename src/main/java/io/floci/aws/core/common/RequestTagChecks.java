package io.floci.aws.core.common;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * What a service checking its own resource policies with a request's tags (S3's bucket policies) checks, read from
 * the tag-on-create table as the enforcement filter reads it for identity policies ({@link TagOnCreate}): the
 * condition keys the operation's own action is checked with, one map for each reading of the tags ({@code own}, none
 * where the action takes no tags), and each tagging action the request also needs with the keys that action is
 * checked with, one map for each set of tags ({@code tagging}).
 */
public record RequestTagChecks(List<Map<String, List<String>>> own, List<TaggingCheck> tagging) {

    /** A tagging action a request needs, and the condition keys it is checked with, one map for each set of tags. */
    public record TaggingCheck(String action, List<Map<String, List<String>>> contexts) {
    }

    /**
     * The checks for {@code operation}'s request, from its headers, its query string and the text of its body where
     * the service read it, else null. Empty when the table does not read the operation or the request carries no tags.
     * Every tagging action is needed: an operation whose tags need any one of several, or whose member needs a
     * tagging action of its own, is refused, since this check takes neither (S3's operations need neither).
     */
    public static Optional<RequestTagChecks> of(String operation, Function<String, String> header,
                                                Map<String, List<String>> query, String body) {
        return TagOnCreate.ofRequest(operation, header, query, body).map(tagging -> {
            if (tagging.anyTagging() || !tagging.scoped().isEmpty()) {
                throw new IllegalArgumentException(operation + " needs any one of its tagging actions, or one of its "
                        + "own for a member, which a service's own policy check does not take");
            }
            List<TaggingCheck> checks = tagging.actions().stream().map(action -> new TaggingCheck(action,
                    tagging.checked().stream()
                            .map(set -> TagOnCreate.conditionContext(tagging, action, set, operation)).toList()))
                    .toList();
            return new RequestTagChecks(tagging.requestTags() ? TagOnCreate.requestTagContexts(tagging) : List.of(),
                    checks);
        });
    }

    /**
     * The checks for {@code operation} when its tags arrive as a {@code tags} map rather than in the header the table
     * gives them (a browser POST's {@code tagging} form field): the map is served as that header's query string, so
     * the tags are read as the operation's own request reads them. Empty when the table names no such header.
     */
    public static Optional<RequestTagChecks> ofTagSet(String operation, Map<String, String> tags) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        List<String> headers = entry == null ? List.of() : entry.members().stream()
                .filter(member -> member.header() != null && member.when() == null)
                .map(TagOnCreateMembers.Member::header).toList();
        if (headers.size() != 1) {
            return Optional.empty();
        }
        String encoded = UrlEncodedTags.encode(tags);
        return of(operation, name -> headers.getFirst().equals(name) ? encoded : null, Map.of(), null);
    }
}
