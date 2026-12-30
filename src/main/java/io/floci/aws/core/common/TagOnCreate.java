package io.floci.aws.core.common;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The tagging actions a request that tags what it creates also needs, and the tags it attaches.
 *
 * <p>AWS checks the service's tagging action as well as the operation's own when the request carries
 * tags: the SNS API reference has "To be able to tag a topic on creation, you must have the
 * {@code sns:CreateTopic} and {@code sns:TagResource} permissions." Which action each operation needs and
 * where its request carries the tags come from {@link TagOnCreateMembers}, generated from AWS's Service
 * Reference and botocore. The operation's own action is checked with the tags too, where the Service
 * Reference lists {@code aws:RequestTag} or {@code aws:TagKeys} for it. An operation the table gives several
 * tagging actions needs every one of them, each checked as the one action of any other is, unless the table says any
 * one will do ({@link Tagging#anyTagging}), as CreateLogGroup's API reference says of its two.
 *
 * <p>The tags are read as an SDK sends them, as the table gives the member: a form's tag list under its Query name,
 * numbered as the Query serializer numbers it, from 1 to the first number with no key, and a body's member under its
 * own name. Each resource's tags are a set of their own, checked apart: a member's, or a tag specification's for each
 * type of resource it names. The tags under any other spelling a handler might read, the member's name in the model
 * among them, are checked too, each spelling alone and all of them together, so no tag a handler applies goes
 * unchecked whichever spelling it reads.
 *
 * <p>A request that removes tags carries their keys alone, as SQS's UntagQueue does, and its own action is checked with
 * them as {@code aws:TagKeys}: the list the table names, in a form, a body or the query string, under its name in any
 * case, each spelling a list of its own and all of them one more, so a deny on a key holds whichever one a handler
 * reads.
 */
final class TagOnCreate {

    /** Numbers in number order, however many digits and leading zeros they are written with. */
    private static final Comparator<String> BY_NUMBER = Comparator.comparing((String number) ->
            number.replaceFirst("^0+(?=.)", ""), Comparator.comparingInt(String::length)
            .thenComparing(Comparator.naturalOrder())).thenComparing(Comparator.naturalOrder());

    /**
     * The tags one resource gets, and the type of that resource where a tag specification names it, else null.
     */
    record TagSet(String resourceType, Map<String, String> tags) {
    }

    /**
     * The tagging actions a request needs, every one of them, each set of tags it attaches as an SDK sends them, the
     * further sets it carries under spellings a handler might read, each alone and all together, whether a tagging
     * action takes
     * the CreateAction key, whether the operation's own action takes the tags as well, the keys naming a resource
     * type's tags that take them too ({@code s3tables:TableBucketTag/} for a table bucket's create),
     * the keys of its namespace for a request's tags the operation's own action takes ({@code ownTagKeys},
     * {@code rds:req-tag/} for a DB instance's create), whether AWS grants the tagging actions on any resource
     * ({@code *}), whether any one of the actions allowing every set will do ({@code anyTagging}) rather than every one
     * of them, the keys of the tags a request removing them lists, once as an SDK sends them, once under each other
     * spelling and once all together, and the sets of a member AWS checks a tagging action of its own for ({@code
     * scoped}), one holding no tags where the request sends the member empty, which none of the others is checked for
     * nor the operation's own action takes. {@code names} are the keys the tags are checked under ({@link
     * TagOnCreateMembers.RequestTagNames}). {@code through} gives, of the actions, each one the tags need as the
     * namespace's tagging operation needs them, for a request of an API it is needed for ({@link
     * TagOnCreateMembers.Through}), with that operation, which places its check where it would check it for the
     * resource tagged ({@link RequestResources#taggedThrough}). {@code resourceTagsOnCreate} says a tagging action's
     * check also reads the request's tags as the tags of the resource being made.
     */
    record Tagging(List<String> actions, List<TagSet> sets, List<TagSet> otherSpellings, boolean createAction,
                   boolean requestTags, List<String> requestTagKeys, List<String> ownTagKeys, boolean anyResource,
                   boolean anyTagging, List<List<String>> tagKeys, List<Scoped> scoped,
                   TagOnCreateMembers.RequestTagNames names, boolean onOperation, boolean resourceTagsOnCreate,
                   Map<String, String> through) {

        Tagging(List<String> actions, List<TagSet> sets, List<TagSet> otherSpellings, boolean createAction,
                boolean requestTags, List<String> requestTagKeys, boolean anyResource, boolean anyTagging,
                List<List<String>> tagKeys, List<Scoped> scoped) {
            this(actions, sets, otherSpellings, createAction, requestTags, requestTagKeys, List.of(), anyResource,
                    anyTagging, tagKeys, scoped, TagOnCreateMembers.RequestTagNames.AWS, false, false, Map.of());
        }

        /** Every set each tagging action is checked for, so no tag a handler might apply goes unchecked. */
        List<TagSet> checked() {
            List<TagSet> checked = new ArrayList<>(sets);
            checked.addAll(otherSpellings);
            return checked;
        }
    }

    /**
     * A tagging action AWS checks only for one member's tags, and each set of them, as an SDK sends them and under
     * any other spelling: {@code batch:SetCapacityTags}, which "AWS Batch evaluates [...] as an additional
     * authorization check whenever a CreateComputeEnvironment or UpdateComputeEnvironment request includes
     * capacityTags", for the {@code computeResources.capacityTags} a compute environment's instances get.
     */
    record Scoped(String action, List<TagSet> sets) {
    }

    /** The prefix an SDK numbers a tag list or map under, and its tags' key and value. */
    private record Reading(String prefix, String key, String value) {
    }

    private TagOnCreate() {
    }

    /**
     * What a request for {@code operation}, as {@code <namespace>:<Operation>}, needs to tag what it creates:
     * empty when the table does not read the operation or the request carries no tags. A tag's key given
     * twice keeps its last value, as the services keep it, and each value it replaced is checked too
     * ({@link ReadTags}).
     */
    static Optional<Tagging> of(String operation, ContainerRequestContext ctx) {
        return of(operation, ctx, false);
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, for a request to a service speaking REST-XML when
     * {@code restXml}, whose body is read as XML: CloudFront's tags are at {@code Tags/Items/Tag} below its document
     * element, Route 53's at {@code AddTags/Tag}. A body is read only for a member it carries, so an S3 object's
     * content, whose tags are in a header, is not.
     */
    static Optional<Tagging> of(String operation, ContainerRequestContext ctx, boolean restXml) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        if (entry == null) {
            return Optional.empty();
        }
        Map<String, List<String>> query = ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters();
        if (restXml) {
            boolean inBody = !entry.tagKeys().isEmpty()
                    || entry.members().stream().anyMatch(member -> member.header() == null);
            String xml = inBody ? IamConditionContextResolver.bodyText(ctx) : null;
            return of(operation, entry, Map.of(), null, query, xml == null || xml.isBlank() ? null : xml,
                    ctx::getHeaderString, needed -> RequestResources.readFor(operation, ctx, needed.apis(),
                            needed.endpoints()));
        }
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        return of(operation, entry, form, form.isEmpty() ? PassedRoles.jsonBody(ctx) : null, query, null,
                ctx::getHeaderString, needed -> RequestResources.readFor(operation, ctx, needed.apis(),
                        needed.endpoints()));
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, for a service checking its own resource policies with the
     * request's tags ({@link RequestTagChecks}), from the request's headers and query string, and the text of its body
     * where the service read it, else null.
     */
    static Optional<Tagging> ofRequest(String operation, Function<String, String> header,
                                       Map<String, List<String>> query, String body) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        if (entry == null) {
            return Optional.empty();
        }
        return of(operation, entry, Map.of(), null, query, body == null || body.isBlank() ? null : body, header,
                needed -> true);
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, for a JSON request that is not an HTTP request of its own (a
     * state machine's task to its integrated service).
     */
    static Optional<Tagging> ofBody(String operation, JsonNode body) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        return entry == null ? Optional.empty()
                : of(operation, entry, Map.of(), body, null, null, null, needed -> true);
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, for a Query request an operation reads itself from its form (an
     * AssumeRole whose role's trust policy STS evaluates).
     */
    static Optional<Tagging> ofForm(String operation, Map<String, String> form) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        return entry == null ? Optional.empty() : of(operation, entry, form, null, null, null, null, needed -> true);
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, from the request's form, its body where the form is empty, and
     * its query string, null where it has none of its own (a state machine's task, whose body holds every member);
     * {@code xml} the text of a REST-XML request's body, or null for any other; {@code header} reads a request header,
     * null where the request has none of its own; {@code readFor} says whether the request is one an action its tags
     * need as the tagging operation does is needed for ({@link TagOnCreateMembers.Through}), true for each where
     * neither its API nor the client serving it is known.
     */
    private static Optional<Tagging> of(String operation, TagOnCreateMembers.Entry entry, Map<String, String> form,
                                        JsonNode body, Map<String, List<String>> query, String xml,
                                        Function<String, String> header,
                                        Predicate<TagOnCreateMembers.Through> readFor) {
        Set<TagSet> sets = new LinkedHashSet<>();
        Set<TagSet> otherSpellings = new LinkedHashSet<>();
        Map<String, Set<TagSet>> scoped = new LinkedHashMap<>();
        for (TagOnCreateMembers.Member member : entry.members()) {
            if (member.header() != null) {
                sets.addAll(inHeader(member, header, query));
                continue;
            }
            boolean own = !member.tagging().isEmpty();
            Set<TagSet> read = new LinkedHashSet<>();
            Set<TagSet> spelled = new LinkedHashSet<>();
            if (!form.isEmpty()) {
                if (member.inForm()) {
                    read.addAll(fromForm(form, member));
                }
                spelled.addAll(anySpellingInForm(form, member));
            } else if (xml != null) {
                read.addAll(anyElement(xml, member));
            } else if (body != null && body.isObject()) {
                Map<String, Map<String, String>> byType = new LinkedHashMap<>();
                collect(body.get(member.steps().getFirst().name()), member, 0, null, byType);
                byType.forEach((type, tags) -> add(read, type, tags));
                if (own) {
                    // AWS checks the member's own action whenever the request includes the member, empty too.
                    byType.forEach((type, tags) -> {
                        if (tags.isEmpty()) {
                            read.add(new TagSet(type, Map.of()));
                        }
                    });
                }
                spelled.addAll(anySpellingInBody(body, member));
            }
            withoutRepeats(spelled, read);
            spelled.addAll(together(read, spelled));
            withoutRepeats(spelled, read);
            if (own) {
                read.addAll(spelled);
                member.tagging().forEach(action -> scoped.computeIfAbsent(action, ignored -> new LinkedHashSet<>())
                        .addAll(read));
            } else {
                sets.addAll(read);
                otherSpellings.addAll(spelled);
            }
        }
        withoutRepeats(otherSpellings, sets);
        // Two lists the table names, read where a request holds both under one name, are one list.
        Set<List<String>> tagKeys = new LinkedHashSet<>();
        for (TagOnCreateMembers.KeyList list : entry.tagKeys()) {
            if (!form.isEmpty()) {
                tagKeys.addAll(keysInForm(form, list));
                continue;
            }
            if (list.inQueryString() && query != null) {
                tagKeys.addAll(keysInQuery(query, list));
            }
            // A list the model gives in the query string is in the body where the operation is sent over the JSON
            // protocol its service also serves it by (Athena's UntagResource), and in a state machine's task.
            if (body != null && body.isObject()) {
                tagKeys.addAll(keysInBody(body, list));
            }
            // No REST-XML service takes a list the model gives in the query string in its body.
            if (xml != null && !list.inQueryString()) {
                tagKeys.addAll(keysAt(xml, list));
            }
        }
        if (tagKeys.size() > 1) {
            // A handler reading several spellings as one list removes their keys together, so a deny naming keys
            // listed under different spellings holds.
            tagKeys.add(distinct(tagKeys.stream().flatMap(List::stream).toList()));
        }
        List<Scoped> scopedSets = new ArrayList<>();
        scoped.forEach((action, read) -> {
            if (!read.isEmpty()) {
                scopedSets.add(new Scoped(action, List.copyOf(read)));
            }
        });
        Map<String, String> through = new LinkedHashMap<>();
        entry.through().stream().filter(readFor)
                .forEach(needed -> through.putIfAbsent(needed.action(), needed.operation()));
        List<String> actions = new ArrayList<>(entry.tagging());
        through.keySet().stream().filter(action -> !actions.contains(action)).forEach(actions::add);
        return sets.isEmpty() && otherSpellings.isEmpty() && tagKeys.isEmpty() && scopedSets.isEmpty()
                ? Optional.empty()
                : Optional.of(new Tagging(List.copyOf(actions), List.copyOf(sets), List.copyOf(otherSpellings),
                        entry.createAction(), entry.requestTags(), entry.requestTagKeys(), entry.ownTagKeys(),
                        entry.anyResource(), entry.anyTagging(), List.copyOf(tagKeys), List.copyOf(scopedSets),
                        entry.requestTagNames(), entry.onOperation(), entry.resourceTagsOnCreate(),
                        Collections.unmodifiableMap(through)));
    }

    /**
     * The tags of a member in a header holding them as a query string, as S3's handler reads an object's
     * {@code x-amz-tagging} and IoT's a topic rule's: the header, or where the request has none, the query parameter
     * of its name, which an SDK presigner hoists the header into, parsed as the handlers parse it
     * ({@link UrlEncodedTags#pairs}), each service's own limit on how many tags it takes left to its handler, which
     * checks it once IAM has authorized the request, as a principal "can perform actions or operations on resources"
     * only "once authorized" (IAM User Guide, "Understanding how IAM works"). None for a member the service applies
     * only when another header has a value it does not have, case aside: a CopyObject's {@code x-amz-tagging} under
     * any {@code x-amz-tagging-directive} but {@code REPLACE}.
     */
    private static List<TagSet> inHeader(TagOnCreateMembers.Member member, Function<String, String> header,
                                         Map<String, List<String>> query) {
        if (header == null || member.when() != null
                && !member.when().value().equalsIgnoreCase(header.apply(member.when().header()))) {
            return List.of();
        }
        Map<String, String> tags = UrlEncodedTags.pairs(
                UrlEncodedTags.headerOrQuery(header.apply(member.header()), query, member.header()));
        return tags.isEmpty() ? List.of() : List.of(new TagSet(null, tags));
    }

    /**
     * The tags of every element anywhere in a REST-XML body named as the member's list names its elements, as the
     * handlers read them ({@link XmlTags#parse}): CloudFront's and Route 53's apply each {@code Tag} they find,
     * wherever it sits, its {@code Key} and its {@code Value}, empty when it has none, a key given again keeping its
     * last value, and CloudFront's refuses one with no key as {@code InvalidTagging}, as this does; S3's
     * {@code CreateBucket} and S3 Control's {@code TagResource} read theirs the same way. A list whose model names no
     * elements holds {@code member} ones, as REST-XML serializes it (S3 Control's {@code CreateJob} {@code Tags}), and
     * is read at its path alone ({@link XmlTags#parseAt}): an unnamed list elsewhere in the body, such as a job
     * manifest's {@code Fields}, holds {@code member} elements too. None for a member that is no list of tags, which
     * {@code regen_iam_tag_on_create.py} gives no XML body.
     */
    private static List<TagSet> anyElement(String xml, TagOnCreateMembers.Member member) {
        PassedRoleMembers.Step last = member.steps().getLast();
        if (last.into() != PassedRoleMembers.Into.LIST || member.key() == null) {
            return List.of();
        }
        if (last.key().isEmpty()) {
            return PassedRoles.xmlPath(member.steps())
                    .map(path -> setsOf(null, XmlTags.parseAt(xml, path, member.key(), member.value())))
                    .orElse(List.of());
        }
        return setsOf(null, XmlTags.parse(xml, last.key(), member.key(), member.value()));
    }

    /**
     * The keys a REST-XML body lists at the list's path below its document element, read as the handlers removing them
     * read them ({@link XmlParser#valuesAt}): CloudFront's at {@code Items/Key}, Route 53's at
     * {@code RemoveTagKeys/Key}. None where the body lists none or does not parse.
     */
    private static List<List<String>> keysAt(String xml, TagOnCreateMembers.KeyList list) {
        return PassedRoles.xmlPath(List.of(list.step())).map(elements -> list.key() == null ? elements
                : elements + "." + list.key()).map(path -> {
            Map<String, List<String>> values = XmlParser.valuesAt(xml, List.of(path));
            List<String> keys = values == null ? List.of() : values.getOrDefault(path, List.of());
            return keys.isEmpty() ? List.<List<String>>of() : List.of(distinct(keys));
        }).orElse(List.of());
    }

    /**
     * Every tag a member carries under any spelling, by resource type, as one set: a handler reading several spellings
     * as one list applies their tags together, so a deny naming tags given under different spellings holds. None
     * where the member gives no other spelling than the one read.
     */
    private static List<TagSet> together(Set<TagSet> read, Set<TagSet> spelled) {
        if (spelled.isEmpty()) {
            return List.of();
        }
        Map<String, Map<String, String>> byType = new LinkedHashMap<>();
        for (Set<TagSet> each : List.of(read, spelled)) {
            each.forEach(set -> set.tags().forEach((key, value) -> byType
                    .computeIfAbsent(set.resourceType(), ignored -> new ReadTags()).put(key, value)));
        }
        List<TagSet> found = new ArrayList<>();
        byType.forEach((type, tags) -> found.addAll(setsOf(type, tags)));
        return found;
    }

    /**
     * Drops each of {@code spelled} that {@code read} holds, of the same resource type with the same tags: it adds
     * nothing to check. A set holding fewer tags is kept, as a condition on a tag's absence may hold for it alone.
     */
    private static void withoutRepeats(Set<TagSet> spelled, Set<TagSet> read) {
        spelled.removeAll(read);
    }

    /**
     * The tag keys a form lists: the list an SDK sends, as the table gives its Query name and numbering
     * ({@link #keyReading}), and, apart, the list under each other spelling a handler might read, the list's name in
     * any case and with a trailing {@code s} dropped, bare or under any one word, every number under it in number
     * order. Each is a list of its own, so keys a handler ignores are never checked
     * in one list with the keys it removes; a spelling's list the same as the SDK's adds nothing to check, while one
     * holding fewer keys is kept, as a condition on every key may hold for it alone.
     */
    private static List<List<String>> keysInForm(Map<String, String> form, TagOnCreateMembers.KeyList list) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>(form);
        List<List<String>> read = new ArrayList<>();
        List<String> sent = keyReading(list, params);
        if (!sent.isEmpty()) {
            read.add(distinct(sent));
        }
        Pattern name = Pattern.compile("(?<spelling>" + anyCase(list.modelStep().name(), list.step().name(),
                list.queryStep().name())
                + "(?:\\.[A-Za-z]+)?)\\.(?<index>\\d+)" + (list.key() == null ? "" : "\\." + anyCase(list.key())));
        Map<String, List<Map.Entry<String, String>>> spellings = new LinkedHashMap<>();
        form.forEach((parameter, value) -> {
            Matcher matcher = name.matcher(parameter);
            if (matcher.matches() && value != null) {
                spellings.computeIfAbsent(matcher.group("spelling"), ignored -> new ArrayList<>())
                        .add(Map.entry(matcher.group("index"), value));
            }
        });
        List<List<String>> found = new ArrayList<>(read);
        for (List<Map.Entry<String, String>> keys : spellings.values()) {
            List<String> listed = distinct(keys.stream().sorted(Map.Entry.comparingByKey(BY_NUMBER))
                    .map(Map.Entry::getValue).toList());
            if (!read.contains(listed)) {
                found.add(listed);
            }
        }
        return found;
    }

    /**
     * The keys of the tags a form lists as an SDK sends them: the list's Query name, numbered under the name its shape
     * gives elements, or {@code member}, or right under its name where the table says the serializer flattens it, from
     * 1 to the first number with no key. A handler reading the list under another spelling is read apart
     * ({@link #keysInForm}).
     */
    private static List<String> keyReading(TagOnCreateMembers.KeyList list, MultivaluedMap<String, String> params) {
        return numberedToFirstGap(params, sdkPrefix(list.queryStep(), list.flattened()),
                list.key() == null ? "" : "." + list.key());
    }

    /**
     * The values of {@code prefix.N} followed by {@code suffix}, from 1 to the first number with none: with a suffix
     * naming a field, that field of each numbered structure, as an SDK sends Classic Elastic Load Balancing's
     * RemoveTags its {@code Tags.member.N.Key}.
     */
    private static List<String> numberedToFirstGap(MultivaluedMap<String, String> params, String prefix,
                                                   String suffix) {
        List<String> values = new ArrayList<>();
        for (int i = 1; ; i++) {
            String value = params.getFirst(prefix + "." + i + suffix);
            if (value == null) {
                return values;
            }
            values.add(value);
        }
    }

    /**
     * The tag keys a query string lists under the list's name, as the request sends it or as the model gives it, in
     * any case: one list for each spelling.
     */
    /** Whether a parameter or a body's member names the list, as the request sends it or as the model gives it. */
    private static boolean namedAs(String name, TagOnCreateMembers.KeyList list) {
        return name.equalsIgnoreCase(list.step().name()) || name.equalsIgnoreCase(list.modelStep().name());
    }

    private static List<List<String>> keysInQuery(Map<String, List<String>> query, TagOnCreateMembers.KeyList list) {
        List<List<String>> found = new ArrayList<>();
        query.forEach((parameter, values) -> {
            if (namedAs(parameter, list) && values != null && !values.isEmpty()) {
                found.add(distinct(values.stream().filter(Objects::nonNull).toList()));
            }
        });
        return found;
    }

    /**
     * The tag keys a body lists under the list's name in any case, each element as text: a list for each spelling. An
     * object's values are read as its elements, as the CloudWatch Logs and KMS handlers iterate whichever they get.
     */
    private static List<List<String>> keysInBody(JsonNode body, TagOnCreateMembers.KeyList list) {
        List<List<String>> found = new ArrayList<>();
        body.properties().forEach(member -> {
            if (namedAs(member.getKey(), list) && member.getValue().isContainer()
                    && !member.getValue().isEmpty()) {
                List<String> keys = new ArrayList<>();
                member.getValue().forEach(element -> {
                    if (list.key() == null && !element.isNull()) {
                        keys.add(JsonNodes.asText(element));
                    } else if (list.key() != null) {
                        // A structure holding the key alone, under its name in any case.
                        element.properties().stream().filter(field -> field.getKey().equalsIgnoreCase(list.key())
                                && !field.getValue().isNull()).forEach(field -> keys.add(JsonNodes.asText(
                                field.getValue())));
                    }
                });
                // A list of structures none of which holds a key lists no key to check.
                if (list.key() == null || !keys.isEmpty()) {
                    found.add(distinct(keys));
                }
            }
        });
        return found;
    }

    private static List<String> distinct(Collection<String> keys) {
        return List.copyOf(new LinkedHashSet<>(keys));
    }

    /**
     * The tags a form carries at the member under any spelling a handler might read: its names, as the model and as
     * the Query protocol give them, in any case and a trailing {@code s} dropped, any one word between a list's name
     * and its numbers, and the tag's key and value under either name in any case. Each spelling is read at every
     * number and from 1 to its first gap, and each two spellings under the words a handler falling back from one to
     * the other reads ({@link #words}) number by number, one taking each number the other gives no tag at, at every
     * number and to the first number neither gives one at; the spellings each read to its first gap are read together
     * too. One set for
     * each reading, and for a tag specification each resource type.
     */
    private static List<TagSet> anySpellingInForm(Map<String, String> form, TagOnCreateMembers.Member member) {
        List<PassedRoleMembers.Step> steps = member.querySteps();
        if (!member.inForm()) {
            return List.of();
        }
        String key = anyCase(member.key() == null ? "key" : member.key(), member.queryKey());
        String value = anyCase(member.value() == null ? "value" : member.value(), member.queryValue());
        String field = "\\.(?<field>(?<key>" + key + ")|" + value + ")";
        String tag = "(?<spelling>" + names(member, steps.size() - 1) + "(?:\\.[A-Za-z]+)?)\\.(?<number>\\d+)";
        Pattern name = Pattern.compile(steps.size() == 1 ? tag + field
                : "(?<specification>(?<specifications>" + names(member, 0) + "(?:\\.[A-Za-z]+)?)\\.(?<at>\\d+))\\."
                        + tag + field);
        // By resource type (none outside a tag specification), then spelling: each tag specification's number (none
        // outside one), and under it each tag's number, with the tag's key and value.
        Map<String, Map<String, Map<String, Map<String, String[]>>>> byType = new LinkedHashMap<>();
        // The form's parameters by name in lower case, the first of each kept, to find a specification's resource
        // type without reading the form again for each tag.
        Map<String, String> anyCase = new HashMap<>();
        if (steps.size() == 2 && member.resourceType() != null) {
            form.forEach((parameter, given) -> anyCase.putIfAbsent(parameter.toLowerCase(Locale.ROOT), given));
        }
        form.forEach((parameter, given) -> {
            Matcher matcher = name.matcher(parameter);
            if (!matcher.matches()) {
                return;
            }
            String spelling = matcher.group("spelling").toLowerCase(Locale.ROOT);
            String specification = "";
            String type = null;
            if (steps.size() == 2) {
                String at = matcher.group("specification");
                type = member.resourceType() == null ? null
                        : anyCase.get((at + "." + member.resourceType()).toLowerCase(Locale.ROOT));
                spelling = matcher.group("specifications").toLowerCase(Locale.ROOT) + "|" + spelling;
                specification = matcher.group("at");
            }
            byType.computeIfAbsent(type, ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(spelling, ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(specification, ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(matcher.group("number"), ignored -> new String[2])
                    [matcher.group("key") != null ? 0 : 1] = given;
        });
        // The tag specifications a handler reading to the first gap reads: from 1 to the first number no parameter
        // under any spelling of the member's specifications has, its tags or its resource type alike.
        Set<String> toFirstSpecificationGap = new HashSet<>(Set.of(""));
        if (steps.size() == 2) {
            Pattern specification = Pattern.compile(names(member, 0) + "(?:\\.[A-Za-z]+)?\\.(?<at>\\d+)\\..+");
            Set<String> numbered = new HashSet<>();
            form.keySet().forEach(parameter -> {
                Matcher matcher = specification.matcher(parameter);
                if (matcher.matches()) {
                    numbered.add(matcher.group("at"));
                }
            });
            toFirstSpecificationGap.clear();
            for (int at = 1; numbered.contains(String.valueOf(at)); at++) {
                toFirstSpecificationGap.add(String.valueOf(at));
            }
        }
        // The spellings read in pairs: the member's names under the words the protocol and the model give alone, so
        // the pairs are as few as the model makes them, however many words a request sends.
        Pattern paired = Pattern.compile(steps.size() == 1 ? names(member, 0) + words(member, 0)
                : names(member, 0) + words(member, 0) + "\\|" + names(member, 1) + words(member, 1));
        List<TagSet> found = new ArrayList<>();
        byType.forEach((type, spellings) -> {
            List<Map<String, Map<String, String[]>>> each = List.copyOf(spellings.values());
            List<Map<String, Map<String, String[]>>> pairable = new ArrayList<>();
            spellings.forEach((spelling, tags) -> {
                if (paired.matcher(spelling).matches()) {
                    pairable.add(tags);
                }
            });
            ReadTags toFirstGaps = new ReadTags();
            for (Map<String, Map<String, String[]>> one : each) {
                found.addAll(setsOf(type, numbered(List.of(one), null)));
                ReadTags toFirstGap = numbered(List.of(one), toFirstSpecificationGap);
                found.addAll(setsOf(type, toFirstGap));
                toFirstGap.forEach(toFirstGaps::put);
            }
            for (Map<String, Map<String, String[]>> one : pairable) {
                for (Map<String, Map<String, String[]>> other : pairable) {
                    if (other != one) {
                        found.addAll(setsOf(type, numbered(List.of(one, other), null)));
                        found.addAll(setsOf(type, numbered(List.of(one, other), toFirstSpecificationGap)));
                    }
                }
            }
            if (each.size() > 1) {
                found.addAll(setsOf(type, toFirstGaps));
            }
        });
        return found;
    }

    /**
     * The tags the spellings give number by number, each number taking the first spelling giving a tag there: at
     * every number in number order, or from 1 to the first number none of them gives a tag at, in each tag
     * specification {@code toFirstGap} holds (none outside one), null to read every specification in number order.
     * Only the specifications the spellings number are read, so a spelling costs what it sends.
     */
    private static ReadTags numbered(List<Map<String, Map<String, String[]>>> spellings, Set<String> toFirstGap) {
        ReadTags tags = new ReadTags();
        List<String> specifications = spellings.stream().flatMap(spelling -> spelling.keySet().stream()).distinct()
                .filter(specification -> toFirstGap == null || toFirstGap.contains(specification))
                .sorted(BY_NUMBER).toList();
        for (String specification : specifications) {
            List<String> numbers = toFirstGap != null ? null : spellings.stream()
                    .flatMap(spelling -> spelling.getOrDefault(specification, Map.of()).keySet().stream())
                    .distinct().sorted(BY_NUMBER).toList();
            for (int index = 1; ; index++) {
                if (numbers != null && index > numbers.size()) {
                    break;
                }
                String number = numbers == null ? String.valueOf(index) : numbers.get(index - 1);
                String[] pair = spellings.stream()
                        .map(spelling -> spelling.getOrDefault(specification, Map.of()).get(number))
                        .filter(Objects::nonNull).findFirst().orElse(null);
                if (pair == null || pair[0] == null) {
                    if (numbers == null) {
                        break;
                    }
                    continue;
                }
                tags.put(pair[0], pair[1] == null ? "" : pair[1]);
            }
        }
        return tags;
    }

    /** The words a handler might read between the member's list at {@code step} and its numbers ({@link #words}). */
    private static String words(TagOnCreateMembers.Member member, int step) {
        return words(member.modelSteps().get(step), member.steps().get(step), member.querySteps().get(step));
    }

    /**
     * The words between a list's name and its numbers the Query protocol and the table give, in any case: none, as a
     * flattened list is numbered, {@code member}, a map's {@code entry}, and the name the list's shape gives its
     * elements. They are few, so the spellings read in pairs are as few, however many words a request sends.
     */
    private static String words(PassedRoleMembers.Step... steps) {
        Set<String> words = new LinkedHashSet<>(List.of("member", "entry"));
        for (PassedRoleMembers.Step step : steps) {
            if (step.key() != null && !step.key().isEmpty()) {
                words.add(step.key());
            }
        }
        return "(?:\\.(?i:" + String.join("|", words.stream().map(Pattern::quote).toList()) + "))?";
    }

    /** A member's step under its names in the model, a request's body and the Query protocol ({@link #anyCase}). */
    private static String names(TagOnCreateMembers.Member member, int step) {
        return anyCase(member.modelSteps().get(step).name(), member.steps().get(step).name(),
                member.querySteps().get(step).name());
    }

    /**
     * Any of the names in any case, and without a trailing {@code s} too, as {@code Tag.N} stands for {@code Tags}:
     * a member's name in the model and in the Query protocol, which a handler might read either of.
     */
    private static String anyCase(String... names) {
        Set<String> spellings = new LinkedHashSet<>();
        for (String name : names) {
            spellings.add(Pattern.quote(name));
            if (name.endsWith("s")) {
                spellings.add(Pattern.quote(name.substring(0, name.length() - 1)));
            }
        }
        return "(?i:" + String.join("|", spellings) + ")";
    }

    /**
     * The tags a body carries at the member under any spelling a handler might read: its names, and a tag's
     * key and value, in any case, and a list or a map whichever the member is. One set for each top-level
     * spelling, and for a tag specification each resource type; an object gives two, its elements read as tags
     * and its members read as a map.
     */
    private static List<TagSet> anySpellingInBody(JsonNode body, TagOnCreateMembers.Member member) {
        List<TagSet> found = new ArrayList<>();
        body.properties().forEach(top -> {
            if (!top.getKey().equalsIgnoreCase(member.steps().getFirst().name())
                    && !top.getKey().equalsIgnoreCase(member.modelSteps().getFirst().name())) {
                return;
            }
            Map<String, Map<String, String>> asTags = new LinkedHashMap<>();
            Map<String, Map<String, String>> asMap = new LinkedHashMap<>();
            anySpelling(top.getValue(), member, 0, null, asTags, asMap);
            for (Map<String, Map<String, String>> byType : List.of(asTags, asMap)) {
                byType.forEach((type, tags) -> found.addAll(setsOf(type, tags)));
            }
        });
        return found;
    }

    private static void anySpelling(JsonNode value, TagOnCreateMembers.Member member, int index, String type,
                                    Map<String, Map<String, String>> asTags, Map<String, Map<String, String>> asMap) {
        List<PassedRoleMembers.Step> steps = member.steps();
        if (value == null) {
            return;
        }
        if (index == steps.size() - 1) {
            Map<String, String> tags = asTags.computeIfAbsent(type, ignored -> new ReadTags());
            // Every element is a tag, its key as text whatever it holds and a missing one empty, as a handler that
            // reads it with asText takes it; an object's values that are structures are elements too, as a handler
            // iterating it reads them.
            for (JsonNode tag : value) {
                if (value.isObject() && !tag.isObject()) {
                    continue;
                }
                JsonNode key = field(tag, member.key() == null ? "key" : member.key());
                tags.put(key == null || key.isNull() ? "" : JsonNodes.asText(key),
                        text(field(tag, member.value() == null ? "value" : member.value())));
            }
            // An object's members are a map's tags, a set of their own: in one with its elements, a member named as
            // a structure's key would replace the tag a handler iterating the object applies.
            if (value.isObject()) {
                Map<String, String> map = asMap.computeIfAbsent(type, ignored -> new ReadTags());
                value.properties().forEach(tag -> map.put(tag.getKey(), tag.getValue().isNull() ? ""
                        : JsonNodes.asText(tag.getValue())));
            }
            return;
        }
        Set<String> next = new LinkedHashSet<>(List.of(steps.get(index + 1).name().toLowerCase(Locale.ROOT),
                member.modelSteps().get(index + 1).name().toLowerCase(Locale.ROOT)));
        for (String name : next) {
            if (value.isArray()) {
                for (JsonNode element : value) {
                    JsonNode kind = member.resourceType() == null ? null : field(element, member.resourceType());
                    anySpelling(field(element, name), member, index + 1,
                            kind != null && kind.isString() ? JsonNodes.asText(kind) : type, asTags, asMap);
                }
            } else if (value.isObject()) {
                anySpelling(field(step(value, steps.get(index)), name), member, index + 1, type, asTags, asMap);
            }
        }
    }

    /** A structure under a step that names a map's key, or the structure itself. */
    private static JsonNode step(JsonNode value, PassedRoleMembers.Step step) {
        return step.into() == PassedRoleMembers.Into.KEY ? field(value, step.key()) : value;
    }

    /** A tag's value as text, empty when it has none. */
    private static String text(JsonNode value) {
        return value == null || value.isNull() ? "" : JsonNodes.asText(value);
    }

    /** The object's member {@code name} in any case; null for no such member, or no object. */
    private static JsonNode field(JsonNode node, String name) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode exact = node.get(name);
        return exact != null ? exact : node.propertyStream().filter(member -> member.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue).findFirst().orElse(null);
    }

    private static void add(Set<TagSet> sets, String type, Map<String, String> tags) {
        sets.addAll(setsOf(type, tags));
    }

    /** The sets {@code tags} gives the resources of {@code type}: its own, and each of the values it replaced. */
    private static List<TagSet> setsOf(String type, Map<String, String> tags) {
        List<TagSet> sets = new ArrayList<>();
        if (!tags.isEmpty()) {
            sets.add(new TagSet(type, Collections.unmodifiableMap(tags)));
        }
        if (tags instanceof ReadTags read) {
            read.replaced().forEach(replaced -> sets.add(new TagSet(type, Collections.unmodifiableMap(replaced))));
        }
        return sets;
    }

    /**
     * Tags as a reader takes them, in order, a key given again keeping its last value, as the services keep it. The
     * values it replaced are kept apart, in sets of their own: a list may give one key to several resources (Auto
     * Scaling's {@code CreateOrUpdateTags}, a tag for each group it names), so every value a request gives a key is
     * checked, and a deny on any of them holds.
     */
    private static final class ReadTags extends LinkedHashMap<String, String> {

        private final List<Map<String, String>> replaced = new ArrayList<>();
        // How many rounds hold each key: a key's values replaced fill the rounds from the first, so the next one goes
        // to the round at that count, with no scan of the rounds.
        private final Map<String, Integer> rounds = new HashMap<>();

        @Override
        public String put(String key, String value) {
            String previous = super.put(key, value);
            if (previous != null && !previous.equals(value)) {
                int round = rounds.getOrDefault(key, 0);
                if (round == replaced.size()) {
                    replaced.add(new LinkedHashMap<>());
                }
                replaced.get(round).put(key, previous);
                rounds.put(key, round + 1);
            }
            return previous;
        }

        List<Map<String, String>> replaced() {
            return replaced;
        }
    }

    /**
     * The sets of tags a form carries at the member as an SDK sends them ({@link #reading}): a tag list's tags, or each
     * tag specification's, from 1 to the first without a resource type, by its type. A handler reading the member
     * under another spelling is read apart ({@link #anySpellingInForm}).
     */
    private static List<TagSet> fromForm(Map<String, String> form, TagOnCreateMembers.Member member) {
        List<PassedRoleMembers.Step> steps = member.querySteps();
        Set<TagSet> sets = new LinkedHashSet<>();
        if (steps.size() == 1) {
            Map<String, String> tags = new ReadTags();
            read(form, reading(member, ""), tags);
            add(sets, null, tags);
            return List.copyOf(sets);
        }
        Map<String, Map<String, String>> byType = new LinkedHashMap<>();
        String specifications = sdkPrefix(steps.getFirst(), member.flattened());
        Set<String> numbered = numberedUnder(form, specifications);
        for (int i = 1; ; i++) {
            String specification = specifications + "." + i;
            String type = member.resourceType() == null ? null : form.get(specification + "." + member.resourceType());
            if (member.resourceType() != null ? type == null : !numbered.contains(String.valueOf(i))) {
                break;
            }
            read(form, reading(member, specification + "."), byType.computeIfAbsent(type, ignored -> new ReadTags()));
        }
        byType.forEach((type, tags) -> add(sets, type, tags));
        return List.copyOf(sets);
    }

    /**
     * The tags of a tag list or map as an SDK sends them in a Query request, under {@code within} (a tag
     * specification's own prefix, or none): under its last step's Query name, numbered as the table says the
     * serializer numbers it, with its key and value under their Query names.
     */
    private static Reading reading(TagOnCreateMembers.Member member, String within) {
        return new Reading(within + sdkPrefix(member.querySteps().getLast(), member.flattened()), member.queryKey(),
                member.queryValue());
    }

    /**
     * The prefix an SDK numbers a list or a map under: right under its name where it is {@code flattened}, as EC2
     * numbers every list and the Query protocol a flattened one, else a list under the name its shape gives elements,
     * or {@code member}, and a map's entries under {@code entry}.
     */
    private static String sdkPrefix(PassedRoleMembers.Step step, boolean flattened) {
        if (flattened) {
            return step.name();
        }
        if (step.into() == PassedRoleMembers.Into.MAP) {
            return step.name() + ".entry";
        }
        return step.name() + "." + (step.key().isEmpty() ? "member" : step.key());
    }

    /** The numbers some parameter of the form has right under {@code prefix}, its name read once. */
    private static Set<String> numberedUnder(Map<String, String> form, String prefix) {
        Set<String> numbers = new HashSet<>();
        for (String name : form.keySet()) {
            if (name.startsWith(prefix + ".")) {
                int end = name.indexOf('.', prefix.length() + 1);
                if (end > prefix.length() + 1) {
                    numbers.add(name.substring(prefix.length() + 1, end));
                }
            }
        }
        return numbers;
    }

    /**
     * The tags the form numbers under the reading's prefix, from 1 to the first number with no key, a tag with no
     * value taking an empty one.
     */
    private static void read(Map<String, String> form, Reading reading, Map<String, String> tags) {
        for (int i = 1; ; i++) {
            String key = form.get(reading.prefix() + "." + i + "." + reading.key());
            if (key == null) {
                return;
            }
            tags.put(key, form.getOrDefault(reading.prefix() + "." + i + "." + reading.value(), ""));
        }
    }

    /**
     * The tags a body carries at the member, by the resource type of the tag specification they are in, null
     * outside one: a type for each list or map the body sends there, holding no tags where it is empty.
     */
    private static void collect(JsonNode value, TagOnCreateMembers.Member member, int index,
                                String type, Map<String, Map<String, String>> byType) {
        List<PassedRoleMembers.Step> steps = member.steps();
        PassedRoleMembers.Step step = steps.get(index);
        if (index == steps.size() - 1) {
            if (step.into() == PassedRoleMembers.Into.LIST && value != null && value.isArray()) {
                Map<String, String> tags = byType.computeIfAbsent(type, ignored -> new ReadTags());
                for (JsonNode tag : value) {
                    JsonNode key = tag.get(member.key());
                    if (key != null && key.isValueNode() && !key.isNull()) {
                        tags.put(JsonNodes.asText(key), text(tag.get(member.value())));
                    }
                }
            } else if (step.into() == PassedRoleMembers.Into.MAP && value != null && value.isObject()) {
                Map<String, String> tags = byType.computeIfAbsent(type, ignored -> new ReadTags());
                value.properties().forEach(tag -> tags.put(tag.getKey(), tag.getValue().isNull() ? ""
                        : JsonNodes.asText(tag.getValue())));
            }
            return;
        }
        if (value == null || !value.isContainer()) {
            return;
        }
        String next = steps.get(index + 1).name();
        switch (step.into()) {
            case NONE -> collect(value.get(next), member, index + 1, type, byType);
            case KEY -> collect(value.path(step.key()).get(next), member, index + 1, type, byType);
            case LIST, MAP -> {
                if (step.into() == PassedRoleMembers.Into.LIST ? value.isArray() : value.isObject()) {
                    for (JsonNode element : value) {
                        JsonNode kind = member.resourceType() == null ? null : element.get(member.resourceType());
                        collect(element.get(next), member, index + 1,
                                kind != null && kind.isString() ? JsonNodes.asText(kind) : type, byType);
                    }
                }
            }
        }
    }

    /**
     * The condition keys a set of tags is checked with on one of the tagging actions, {@code action}: each tag as
     * {@code aws:RequestTag/<key>} and under each of {@link Tagging#requestTagKeys()} and of the keys of its
     * namespace the action takes a request's tags as ({@code rds:req-tag/} for {@code rds:AddTagsToResource}), their
     * keys as {@code aws:TagKeys}, and, when a tagging action takes it, the operation as the action's namespace's
     * {@code CreateAction} key.
     */
    static Map<String, List<String>> conditionContext(Tagging tagging, String action, TagSet set, String operation) {
        Map<String, List<String>> context = requestTagContext(tagging,
                TagOnCreateMembers.table().requestTagKeys(action), set);
        if (tagging.createAction()) {
            String namespace = action.substring(0, action.indexOf(':'));
            context.put(namespace + ":CreateAction", List.of(operation.substring(operation.indexOf(':') + 1)));
        }
        return context;
    }

    /**
     * The request's tags as condition keys, once for each reading of them: each tag as {@code aws:RequestTag/<key>}
     * and under each of {@link Tagging#requestTagKeys()} and {@link Tagging#ownTagKeys()}, and their keys as
     * {@code aws:TagKeys}. The operation's own action is checked with each when it takes them, as
     * {@link Tagging#requestTags()} says, and refused if any is denied: the sets an SDK sends, the sets under any other
     * spelling, and no tags where the request sends none as an SDK does. So a deny on a tag holds whichever reading a
     * handler applies, and a create that requires a tag gets it only where the request sends it as an SDK does. A
     * request removing tags is checked with the keys it lists as {@code aws:TagKeys}, once as an SDK sends them, once
     * under each other spelling and once all together.
     */
    static List<Map<String, List<String>>> requestTagContexts(Tagging tagging) {
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        if (tagging.sets().isEmpty() && !tagging.otherSpellings().isEmpty()) {
            // The request sends none of its tags as an SDK does, so a create that requires a tag does not get it.
            contexts.add(new HashMap<>());
        }
        for (TagSet set : tagging.checked()) {
            contexts.add(requestTagContext(tagging, tagging.ownTagKeys(), set));
        }
        for (List<String> keys : tagging.tagKeys()) {
            contexts.add(new HashMap<>(Map.of(tagging.names().keys(), keys)));
        }
        return contexts;
    }

    /**
     * {@code tags} as the keys a request passing them carries, {@code aws:RequestTag/<key>} and {@code aws:TagKeys}.
     */
    static Map<String, List<String>> requestTagContext(Map<String, String> tags) {
        return requestTagContext(List.of(), TagOnCreateMembers.RequestTagNames.AWS, new TagSet(null, tags));
    }

    /** The keys of the tags a request removes, as {@code aws:TagKeys}: the names most operations give them under. */
    static Map<String, List<String>> removedTagContext(Collection<String> keys) {
        return new HashMap<>(Map.of(TagOnCreateMembers.RequestTagNames.AWS.keys(), List.copyOf(keys)));
    }

    private static Map<String, List<String>> requestTagContext(Tagging tagging, List<String> actionKeys, TagSet set) {
        List<String> keys = new ArrayList<>(tagging.requestTagKeys());
        keys.addAll(actionKeys);
        return requestTagContext(keys, tagging.names(), set);
    }

    /**
     * {@code set}'s tags under {@code names}, each tag as {@code aws:RequestTag/<key>} and their keys as
     * {@code aws:TagKeys} for most operations ({@link TagOnCreateMembers.RequestTagNames}), and as each of
     * {@code typedKeys}, the keys naming a resource type's tags that act on the request's tags when it creates that
     * resource ({@code s3tables:TableBucketTag/<key>}) and those of the namespace for a request's tags
     * ({@code rds:req-tag/<key>}).
     */
    private static Map<String, List<String>> requestTagContext(List<String> typedKeys,
                                                               TagOnCreateMembers.RequestTagNames names, TagSet set) {
        Map<String, List<String>> context = new HashMap<>();
        set.tags().forEach((key, value) -> {
            context.put(names.tag() + key, List.of(value));
            typedKeys.forEach(prefix -> context.put(prefix + key, List.of(value)));
        });
        context.put(names.keys(), List.copyOf(set.tags().keySet()));
        return context;
    }

    /**
     * A check of the operation's own action: on {@code resources}, with each of {@code requestTags} (none at all
     * checks it with the request's other keys alone).
     */
    record OwnCheck(List<String> resources, List<Map<String, List<String>>> requestTags) {
    }

    /**
     * Where the operation's own action is checked with the request's tags: each tag specification's on the resources
     * of its type among {@code resources}, the ones the action is checked on, or on the ARN the table gives its type
     * where none is of it, in the request's partition, Region and account. So EC2's {@code RunInstances} is checked on
     * the instance with the instance's tags and on the volume with the volume's, as the EC2 User Guide's policies
     * require each of its own ("The tag must be applied to both instances and volumes"), and a volume's tags never
     * stand in for an instance's nor refuse it. A resource the create makes, among {@code created}, of a type no set
     * names is checked with none of them, as it is made with none: a fleet's instances, where the request tags only
     * the fleet. Every other resource is checked with each set, as are all of them for a request whose tags name no
     * resource type.
     */
    static List<OwnCheck> ownChecks(Tagging tagging, String operation, String partition, String region,
                                    String accountId, List<String> resources, List<String> created) {
        Map<String, String> arns = TagOnCreateMembers.table().resourceArns()
                .getOrDefault(operation.substring(0, operation.indexOf(':')), Map.of());
        Map<String, List<TagSet>> byType = new LinkedHashMap<>();
        for (TagSet set : tagging.checked()) {
            if (set.resourceType() != null && arns.containsKey(set.resourceType())) {
                byType.computeIfAbsent(set.resourceType(), ignored -> new ArrayList<>()).add(set);
            }
        }
        if (byType.isEmpty()) {
            return List.of(new OwnCheck(resources, requestTagContexts(tagging)));
        }
        List<OwnCheck> checks = new ArrayList<>();
        Set<String> typed = new LinkedHashSet<>();
        byType.forEach((type, sets) -> {
            String arn = arns.get(type).replace("${Partition}", partition).replace("${Region}", region)
                    .replace("${Account}", accountId);
            Pattern ofType = Pattern.compile(Pattern.quote(arn).replace("*", "\\E.*\\Q"));
            List<String> matching = resources.stream().filter(resource -> ofType.matcher(resource).matches()).toList();
            typed.addAll(matching);
            List<Map<String, List<String>>> contexts = new ArrayList<>();
            if (tagging.sets().stream().noneMatch(set -> type.equals(set.resourceType()))) {
                // The request sends none of this type's tags as an SDK does, so a create requiring a tag lacks it.
                contexts.add(new HashMap<>());
            }
            sets.forEach(set -> contexts.add(requestTagContext(tagging, tagging.ownTagKeys(), set)));
            checks.add(new OwnCheck(matching.isEmpty() ? List.of(arn) : matching, contexts));
        });
        List<String> untagged = resources.stream()
                .filter(resource -> !typed.contains(resource) && created.contains(resource)).toList();
        if (!untagged.isEmpty()) {
            checks.add(new OwnCheck(untagged, List.of()));
        }
        List<String> rest = resources.stream()
                .filter(resource -> !typed.contains(resource) && !untagged.contains(resource)).toList();
        if (!rest.isEmpty()) {
            checks.add(new OwnCheck(rest, requestTagContexts(tagging)));
            return checks;
        }
        // Every resource is of a type a set names, or made with none: a set naming none, and the keys a request
        // removes, go on each.
        List<Map<String, List<String>>> untyped = new ArrayList<>();
        tagging.checked().stream().filter(set -> !byType.containsKey(set.resourceType()))
                .forEach(set -> untyped.add(requestTagContext(tagging, tagging.ownTagKeys(), set)));
        tagging.tagKeys().forEach(keys -> untyped.add(new HashMap<>(Map.of(tagging.names().keys(), keys))));
        if (!untyped.isEmpty()) {
            checks.add(new OwnCheck(resources, untyped));
        }
        return checks;
    }

    /** A check of a tagging action for one set of tags: the resources it goes to and its condition keys. */
    record TagCheck(List<String> resources, Map<String, List<String>> context) {
    }

    /**
     * {@code tagAction} for each of {@code sets}, as the filter and a state machine's task check it: on the resources
     * each set goes to ({@link #resources}) and with its condition keys ({@link #conditionContext}). A create normally
     * checks tagging on the resources it makes. Use the operation's own resources when AWS checks tagging
     * there ({@link Tagging#onOperation}) or when the request names no created resources. Where
     * {@link Tagging#resourceTagsOnCreate} is set, a check of one of {@link Tagging#sets} also carries that set's tags
     * as the resource's tags, unless {@code stored} already has the first resource it goes to.
     */
    static List<TagCheck> checks(Tagging tagging, String operation, String tagAction, List<TagSet> sets,
                                 List<String> created, List<String> resources, String partition, String region,
                                 String accountId, StoredResourceArns stored) {
        List<String> targets = tagging.onOperation() || created.isEmpty() ? resources : created;
        List<TagCheck> checks = new ArrayList<>();
        for (TagSet set : sets) {
            List<String> taggedResources = resources(tagging, operation, set, partition, region, accountId, targets);
            Map<String, List<String>> context = conditionContext(tagging, tagAction, set, operation);
            // A set read under another spelling is one the handler may not store, so it names no tag of the new resource.
            if (tagging.resourceTagsOnCreate() && tagging.sets().contains(set)
                    && (stored == null || !stored.exists(taggedResources.getFirst()))) {
                // Tags the service already holds on the resource replace these where the check reads them.
                context = IamConditionContextResolver.withResourceTags(context,
                        IamConditionContextResolver.resourceTagKeys(taggedResources.getFirst(), set.tags()));
            }
            checks.add(new TagCheck(taggedResources, context));
        }
        return checks;
    }

    /**
     * The resources a set of tags goes to for {@code tagging}'s actions: {@code *} where AWS grants them on any
     * resource ({@link Tagging#anyResource}), as the Aurora User Guide grants the two a data group's create needs;
     * for a tag specification's, the ARN the table gives its type, in the request's partition, Region and account, as
     * AWS checks the tagging action on the resource being tagged; otherwise {@code resources}, the ones the operation
     * itself is checked on.
     */
    static List<String> resources(Tagging tagging, String operation, TagSet set, String partition, String region,
                                  String accountId, List<String> resources) {
        if (tagging.anyResource()) {
            return List.of("*");
        }
        if (set.resourceType() == null) {
            return resources;
        }
        String arn = TagOnCreateMembers.table().resourceArns()
                .getOrDefault(operation.substring(0, operation.indexOf(':')), Map.of()).get(set.resourceType());
        return arn == null ? resources : List.of(arn.replace("${Partition}", partition)
                .replace("${Region}", region).replace("${Account}", accountId));
    }
}
