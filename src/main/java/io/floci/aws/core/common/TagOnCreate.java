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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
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
 * <p>The tags are read as the Floci handler that applies them reads them, so the check sees the tags the
 * resource gets: a form's tag list from 1 to the first number with no key, under the spellings the
 * handler reads, and a body's member under its own name. Each resource's tags are a set of their own,
 * checked apart: a member's, or a tag specification's for each type of resource it names.
 *
 * <p>A request that removes tags carries their keys alone, as SQS's UntagQueue does, and its own action is checked with
 * them as {@code aws:TagKeys}: the list the table names, in a form, a body or the query string, under its name in any
 * case, each spelling a list of its own, so a deny on a key holds whichever one a handler reads.
 */
final class TagOnCreate {

    /**
     * CloudWatch's handler reads an alarm's tags, and those TagResource adds, from {@code tags} when the body has no
     * {@code Tags}.
     */
    private static final Set<String> LOWER_CASE_TAGS = Set.of("cloudwatch:PutMetricAlarm", "cloudwatch:PutCompositeAlarm",
            "cloudwatch:TagResource");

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
     * The tagging actions a request needs, every one of them, each set of tags it attaches as its handler reads
     * them, the further sets it carries under spellings another handler might read, whether a tagging action takes
     * the CreateAction key, whether the operation's own action takes the tags as well, the keys naming a resource
     * type's tags that take them too ({@code s3tables:TableBucketTag/} for a table bucket's create), whether AWS
     * grants the tagging actions on any resource ({@code *}), whether any one of the actions allowing every set
     * will do ({@code anyTagging}) rather than every one of them, the keys of the tags a request removing them
     * lists, once as each handler serving it reads them and once under each other spelling, and the sets of a member
     * AWS checks a tagging action of its own for ({@code scoped}), one holding no tags where the request sends the
     * member empty, which none of the others is checked for nor the operation's own action takes. {@code names} are
     * the keys the tags are checked under ({@link TagOnCreateMembers.RequestTagNames}).
     */
    record Tagging(List<String> actions, List<TagSet> sets, List<TagSet> otherSpellings, boolean createAction,
                   boolean requestTags, List<String> requestTagKeys, boolean anyResource, boolean anyTagging,
                   List<List<String>> tagKeys, List<Scoped> scoped, TagOnCreateMembers.RequestTagNames names,
                   boolean onOperation) {

        Tagging(List<String> actions, List<TagSet> sets, List<TagSet> otherSpellings, boolean createAction,
                boolean requestTags, List<String> requestTagKeys, boolean anyResource, boolean anyTagging,
                List<List<String>> tagKeys, List<Scoped> scoped) {
            this(actions, sets, otherSpellings, createAction, requestTags, requestTagKeys, anyResource, anyTagging,
                    tagKeys, scoped, TagOnCreateMembers.RequestTagNames.AWS, false);
        }

        /** Every set each tagging action is checked for, so no tag a handler might apply goes unchecked. */
        List<TagSet> checked() {
            List<TagSet> checked = new ArrayList<>(sets);
            checked.addAll(otherSpellings);
            return checked;
        }
    }

    /**
     * A tagging action AWS checks only for one member's tags, and each set of them, as its handler reads them and
     * under any other spelling: {@code batch:SetCapacityTags}, which "AWS Batch evaluates [...] as an additional
     * authorization check whenever a CreateComputeEnvironment or UpdateComputeEnvironment request includes
     * capacityTags", for the {@code computeResources.capacityTags} a compute environment's instances get.
     */
    record Scoped(String action, List<TagSet> sets) {
    }

    /**
     * How a Floci Query handler numbers a tag list: from 1 to the first number with no key, every number there
     * is, by {@link AwsQueryLists}'s own rule for a handler that reads one through it, or from 1 to the first
     * number at which none of the prefixes has a key or a value.
     */
    private enum Numbering { TO_FIRST_GAP, EVERY, AS_THE_SHARED_READER, EITHER_AT_EACH }

    /** The prefixes a handler numbers a tag list under, in the order it reads them, and its tags' key and value. */
    private record Reading(List<String> prefixes, Numbering numbering, String key, String value) {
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
                    ctx::getHeaderString);
        }
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        return of(operation, entry, form, form.isEmpty() ? PassedRoles.jsonBody(ctx) : null, query, null,
                ctx::getHeaderString);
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
        return of(operation, entry, Map.of(), null, query, body == null || body.isBlank() ? null : body, header);
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, for a JSON request that is not an HTTP request of its own (a
     * state machine's task to its integrated service).
     */
    static Optional<Tagging> ofBody(String operation, JsonNode body) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        return entry == null ? Optional.empty() : of(operation, entry, Map.of(), body, null, null, null);
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, for a Query request an operation reads itself from its form (an
     * AssumeRole whose role's trust policy STS evaluates).
     */
    static Optional<Tagging> ofForm(String operation, Map<String, String> form) {
        TagOnCreateMembers.Entry entry = TagOnCreateMembers.of(operation);
        return entry == null ? Optional.empty() : of(operation, entry, form, null, null, null, null);
    }

    /**
     * As {@link #of(String, ContainerRequestContext)}, from the request's form, its body where the form is empty, and
     * its query string, null where it has none of its own (a state machine's task, whose body holds every member);
     * {@code xml} the text of a REST-XML request's body, or null for any other; {@code header} reads a request header,
     * null where the request has none of its own.
     */
    private static Optional<Tagging> of(String operation, TagOnCreateMembers.Entry entry, Map<String, String> form,
                                        JsonNode body, Map<String, List<String>> query, String xml,
                                        Function<String, String> header) {
        Set<TagSet> sets = new LinkedHashSet<>();
        Set<TagSet> otherSpellings = new LinkedHashSet<>();
        Map<String, Set<TagSet>> scoped = new LinkedHashMap<>();
        for (TagOnCreateMembers.Member member : entry.members()) {
            if (member.header() != null) {
                sets.addAll(inHeader(member, header, query));
                continue;
            }
            boolean own = !member.tagging().isEmpty();
            Set<TagSet> read = own ? new LinkedHashSet<>() : sets;
            Set<TagSet> spelled = own ? new LinkedHashSet<>() : otherSpellings;
            if (!form.isEmpty()) {
                if (member.inForm()) {
                    read.addAll(fromForm(form, operation, member));
                }
                spelled.addAll(anySpellingInForm(form, member));
            } else if (xml != null) {
                read.addAll(anyElement(xml, member));
            } else if (body != null && body.isObject()) {
                Map<String, Map<String, String>> byType = new LinkedHashMap<>();
                collect(topLevel(body, operation, member.steps().getFirst().name()), member, 0, null, byType);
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
            if (own) {
                withoutRepeats(spelled, read);
                read.addAll(spelled);
                member.tagging().forEach(action -> scoped.computeIfAbsent(action, ignored -> new LinkedHashSet<>())
                        .addAll(read));
            }
        }
        withoutRepeats(otherSpellings, sets);
        // Two lists the table names, read where a request holds both under one name, are one list.
        Set<List<String>> tagKeys = new LinkedHashSet<>();
        for (TagOnCreateMembers.KeyList list : entry.tagKeys()) {
            if (!form.isEmpty()) {
                tagKeys.addAll(keysInForm(form, operation, list));
                continue;
            }
            if (list.inQueryString() && query != null) {
                tagKeys.addAll(keysInQuery(query, list.step()));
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
        List<Scoped> scopedSets = new ArrayList<>();
        scoped.forEach((action, read) -> {
            if (!read.isEmpty()) {
                scopedSets.add(new Scoped(action, List.copyOf(read)));
            }
        });
        return sets.isEmpty() && otherSpellings.isEmpty() && tagKeys.isEmpty() && scopedSets.isEmpty()
                ? Optional.empty()
                : Optional.of(new Tagging(entry.tagging(), List.copyOf(sets), List.copyOf(otherSpellings),
                        entry.createAction(), entry.requestTags(), entry.requestTagKeys(), entry.anyResource(),
                        entry.anyTagging(), List.copyOf(tagKeys), List.copyOf(scopedSets), entry.requestTagNames(),
                        entry.onOperation()));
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

    /** Drops each of {@code spelled} a set of {@code read} of the same resource type holds: it adds nothing to check. */
    private static void withoutRepeats(Set<TagSet> spelled, Set<TagSet> read) {
        spelled.removeIf(other -> read.stream().anyMatch(set -> Objects.equals(set.resourceType(),
                other.resourceType()) && set.tags().entrySet().containsAll(other.tags().entrySet())));
    }

    /**
     * The tag keys a form lists: the list each Floci Query handler serving the operation removes, read as it reads it
     * ({@link #keyReadings}), and, apart, the list under each other spelling a handler might read, the list's name in
     * any case and with a trailing {@code s} dropped, bare or under any one word, every number under it in number
     * order. Each is a list of its own, so keys a handler ignores are never checked in one list with the keys it
     * removes, and a spelling's list holding only keys a handler's list holds adds nothing to check.
     */
    private static List<List<String>> keysInForm(Map<String, String> form, String operation,
                                                 TagOnCreateMembers.KeyList list) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>(form);
        List<List<String>> read = new ArrayList<>();
        for (Function<MultivaluedMap<String, String>, List<String>> reading : keyReadings(operation, list)) {
            List<String> keys = reading.apply(params);
            if (!keys.isEmpty()) {
                read.add(distinct(keys));
            }
        }
        Pattern name = Pattern.compile("(?<spelling>" + anyCase(list.queryStep().name())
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
            if (read.stream().noneMatch(handler -> handler.containsAll(listed))) {
                found.add(listed);
            }
        }
        return found;
    }

    /**
     * How each Floci Query handler serving the operation reads the list of the keys of the tags it removes. Most read
     * the SDK's own spelling from 1 to the first number with no key; these read otherwise, each as its handler does.
     * Several handlers serve the {@code rds} namespace and read the list differently, so each reading is checked.
     */
    private static List<Function<MultivaluedMap<String, String>, List<String>>> keyReadings(
            String operation, TagOnCreateMembers.KeyList list) {
        PassedRoleMembers.Step step = list.queryStep();
        String name = step.name();
        // IamQueryHandler and CloudWatchMetricsQueryHandler read the list through AwsQueryLists, bare or generic.
        if (operation.startsWith("iam:") || "cloudwatch:UntagResource".equals(operation)) {
            return List.of(params -> AwsQueryLists.members(params, name, null).stream()
                    .map(member -> params.getFirst(member.prefix())).filter(Objects::nonNull).toList());
        }
        return switch (operation) {
            // SqsQueryHandler numbers the flattened list under its own name.
            case "sqs:UntagQueue" -> List.of(params -> toFirstGap(params, name));
            // RdsQueryHandler through AwsQueryLists; DocDbQueryHandler and NeptuneQueryHandler each spelling in turn.
            case "rds:RemoveTagsFromResource" -> List.of(params -> AwsQueryLists.values(params, name, null),
                    params -> toFirstGap(params, name + ".member", name + ".TagKey", name));
            // RedshiftQueryHandler through AwsQueryLists, under the name the list's shape gives its members too.
            case "redshift:DeleteTags" -> List.of(params -> AwsQueryLists.values(params, name,
                    step.key().isEmpty() ? null : step.key()));
            default -> List.of(params -> numberedToFirstGap(params, sdkPrefix(step, false),
                    list.key() == null ? "" : "." + list.key()));
        };
    }

    /** The values numbered under each of the prefixes in turn, each from 1 to the first number with none. */
    private static List<String> toFirstGap(MultivaluedMap<String, String> params, String... prefixes) {
        List<String> values = new ArrayList<>();
        for (String prefix : prefixes) {
            values.addAll(numberedToFirstGap(params, prefix, ""));
        }
        return values;
    }

    /**
     * The values of {@code prefix.N} followed by {@code suffix}, from 1 to the first number with none: with a suffix
     * naming a field, that field of each numbered structure, as ElbClassicQueryHandler reads RemoveTags'
     * {@code Tags.member.N.Key}.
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

    /** The tag keys a query string lists under the list's name in any case: one list for each spelling. */
    private static List<List<String>> keysInQuery(Map<String, List<String>> query, PassedRoleMembers.Step list) {
        List<List<String>> found = new ArrayList<>();
        query.forEach((parameter, values) -> {
            if (parameter.equalsIgnoreCase(list.name()) && values != null && !values.isEmpty()) {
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
            if (member.getKey().equalsIgnoreCase(list.step().name()) && member.getValue().isContainer()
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
     * The tags a form carries at the member under any spelling a handler might read: its names in any case and
     * a trailing {@code s} dropped, any one word between a list's name and its numbers, every number, and the
     * tag's key and value in any case. One set for each spelling, and for a tag specification each resource type.
     */
    private static List<TagSet> anySpellingInForm(Map<String, String> form, TagOnCreateMembers.Member member) {
        List<PassedRoleMembers.Step> steps = member.querySteps();
        if (!member.inForm()) {
            return List.of();
        }
        String key = member.key() == null ? "key" : member.key();
        String value = member.value() == null ? "value" : member.value();
        String list = "(?:\\.[A-Za-z]+)?\\.\\d+";
        Pattern name = Pattern.compile(steps.size() == 1
                ? "(?<tag>(?<spelling>" + anyCase(steps.getFirst().name()) + "(?:\\.[A-Za-z]+)?)\\.\\d+)\\.(?<field>(?i:"
                        + Pattern.quote(key) + "|" + Pattern.quote(value) + "))"
                : "(?<tag>(?<specification>" + anyCase(steps.getFirst().name()) + list + ")\\.(?<spelling>"
                        + anyCase(steps.get(1).name()) + "(?:\\.[A-Za-z]+)?)\\.\\d+)\\.(?<field>(?i:"
                        + Pattern.quote(key) + "|" + Pattern.quote(value) + "))");
        Map<String, Map<String, String>> sets = new LinkedHashMap<>();
        Map<String, String[]> tags = new LinkedHashMap<>();
        Map<String, String> setOfTag = new HashMap<>();
        form.forEach((parameter, given) -> {
            Matcher matcher = name.matcher(parameter);
            if (!matcher.matches()) {
                return;
            }
            String set = matcher.group("spelling").toLowerCase(Locale.ROOT);
            if (steps.size() == 2) {
                String specification = matcher.group("specification");
                String type = member.resourceType() == null ? null : form.entrySet().stream()
                        .filter(e -> e.getKey().equalsIgnoreCase(specification + "." + member.resourceType()))
                        .map(Map.Entry::getValue).findFirst().orElse(null);
                set = specification.replaceAll("\\.\\d+$", "").toLowerCase(Locale.ROOT) + "|" + set + "|" + type;
            }
            String tag = matcher.group("tag").toLowerCase(Locale.ROOT);
            setOfTag.put(tag, set);
            tags.computeIfAbsent(tag, ignored -> new String[2])[matcher.group("field").equalsIgnoreCase(key) ? 0 : 1] = given;
        });
        tags.forEach((tag, pair) -> {
            if (pair[0] != null) {
                sets.computeIfAbsent(setOfTag.get(tag), ignored -> new ReadTags())
                        .put(pair[0], pair[1] == null ? "" : pair[1]);
            }
        });
        List<TagSet> found = new ArrayList<>();
        sets.forEach((set, read) -> {
            String type = steps.size() == 2 ? set.substring(set.lastIndexOf('|') + 1) : null;
            found.addAll(setsOf("null".equals(type) ? null : type, read));
        });
        return found;
    }

    /** The name in any case, and without a trailing {@code s} too, as {@code Tag.N} stands for {@code Tags}. */
    private static String anyCase(String name) {
        String stem = name.endsWith("s") ? name.substring(0, name.length() - 1) : name;
        return "(?i:" + Pattern.quote(name) + (stem.equals(name) ? "" : "|" + Pattern.quote(stem)) + ")";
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
            if (!top.getKey().equalsIgnoreCase(member.steps().getFirst().name())) {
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
        String next = steps.get(index + 1).name();
        if (value.isArray()) {
            for (JsonNode element : value) {
                JsonNode kind = member.resourceType() == null ? null : field(element, member.resourceType());
                anySpelling(field(element, next), member, index + 1,
                        kind != null && kind.isString() ? JsonNodes.asText(kind) : type, asTags, asMap);
            }
        } else if (value.isObject()) {
            anySpelling(field(step(value, steps.get(index)), next), member, index + 1, type, asTags, asMap);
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

        @Override
        public String put(String key, String value) {
            String previous = super.put(key, value);
            if (previous != null && !previous.equals(value)) {
                Map<String, String> round = replaced.stream().filter(set -> !set.containsKey(key)).findFirst()
                        .orElse(null);
                if (round == null) {
                    round = new LinkedHashMap<>();
                    replaced.add(round);
                }
                round.put(key, previous);
            }
            return previous;
        }

        List<Map<String, String>> replaced() {
            return replaced;
        }
    }

    /**
     * The sets of tags a form carries at the member, as each handler that may serve the operation reads it: a
     * tag list's tags, or each tag specification's, from 1 to the first without a resource type, by its type.
     */
    private static List<TagSet> fromForm(Map<String, String> form, String operation, TagOnCreateMembers.Member member) {
        boolean ec2 = operation.startsWith("ec2:");
        List<PassedRoleMembers.Step> steps = member.querySteps();
        Set<TagSet> sets = new LinkedHashSet<>();
        for (Reading reading : readings(operation, member, ec2)) {
            if (steps.size() == 1) {
                Map<String, String> tags = new ReadTags();
                read(form, reading, tags);
                add(sets, null, tags);
                continue;
            }
            Map<String, Map<String, String>> byType = new LinkedHashMap<>();
            for (String specifications : reading.prefixes()) {
                for (int i = 1; ; i++) {
                    String specification = specifications + "." + i;
                    String type = member.resourceType() == null ? null
                            : form.get(specification + "." + member.resourceType());
                    if (member.resourceType() != null ? type == null : noneUnder(form, specification)) {
                        break;
                    }
                    read(form, gap(member, specification + "." + sdkPrefix(steps.get(1), ec2)),
                            byType.computeIfAbsent(type, ignored -> new ReadTags()));
                }
            }
            byType.forEach((type, tags) -> add(sets, type, tags));
        }
        return List.copyOf(sets);
    }

    /**
     * How the Floci Query handler that serves the operation reads the member's tags. Most read the SDK's own
     * spelling, from 1 to the first number with no key; these read more, each as its handler does. Several
     * handlers serve the {@code rds} namespace and read its spellings in different orders, so each order is
     * read, and each set it gives is checked.
     */
    private static List<Reading> readings(String operation, TagOnCreateMembers.Member member, boolean ec2) {
        PassedRoleMembers.Step first = member.querySteps().getFirst();
        // IamQueryHandler reads every list it serves through AwsQueryLists, and StsQueryHandler its tags, so this
        // reads the member the table names by that same rule rather than restating it: nothing here to keep in step
        // with either handler.
        if (operation.startsWith("iam:") || operation.startsWith("sts:")) {
            return List.of(sharedReader(member, first.name()));
        }
        return switch (operation.substring(0, operation.indexOf(':') + 1) + first.name()) {
            // Ec2QueryHandler.parseTagsForResource
            case "ec2:TagSpecification", "ec2:TagSpecifications" ->
                    List.of(gap(member, "TagSpecification", "TagSpecifications"));
            // SqsQueryHandler
            case "sqs:Tag" -> List.of(new Reading(List.of("Tag"), Numbering.TO_FIRST_GAP, "Key", "Value"));
            // RdsQueryHandler and DocDbQueryHandler, then NeptuneQueryHandler
            case "rds:Tags" -> List.of(gap(member, "Tags.member", "Tags.Tag", "Tag"),
                    gap(member, "Tags.Tag", "Tags.member", "Tag"));
            // ElastiCacheServerlessQueryHandler, else ElastiCacheQueryHandler
            case "elasticache:Tags" -> "elasticache:CreateServerlessCache".equals(operation)
                    ? List.of(new Reading(List.of("Tags.Tag", "Tags.member"), Numbering.EITHER_AT_EACH,
                            member.key(), member.value()))
                    : List.of(gap(member, "Tags.Tag", "Tags.member", "Tag"));
            // RedshiftQueryHandler
            case "redshift:Tags" -> List.of(gap(member, "Tags.member", "Tags.Tag"));
            case "redshift:TagList" -> List.of(new Reading(List.of("TagList.Tag"), Numbering.EVERY,
                    member.key(), member.value()));
            // CloudWatchMetricsQueryHandler.parseTags and AutoScalingQueryHandler.parseTagRequests, through
            // AwsQueryLists
            case "cloudwatch:Tags", "autoscaling:Tags" -> List.of(sharedReader(member, first.name()));
            default -> List.of(gap(member, sdkPrefix(first, ec2)));
        };
    }

    private static Reading gap(TagOnCreateMembers.Member member, String... prefixes) {
        return new Reading(List.of(prefixes), Numbering.TO_FIRST_GAP,
                member.key() == null ? "key" : member.key(), member.value() == null ? "value" : member.value());
    }

    /** As {@link #gap} but by {@link AwsQueryLists}'s rule, for a handler that reads its lists through it. */
    private static Reading sharedReader(TagOnCreateMembers.Member member, String... prefixes) {
        return new Reading(List.of(prefixes), Numbering.AS_THE_SHARED_READER,
                member.key() == null ? "key" : member.key(), member.value() == null ? "value" : member.value());
    }

    /**
     * The prefix an SDK numbers a list or a map under: EC2 numbers a list under its name, the Query protocol
     * under the name its shape gives elements, or {@code member}, and a map's entries under {@code entry}.
     */
    private static String sdkPrefix(PassedRoleMembers.Step step, boolean ec2) {
        if (step.into() == PassedRoleMembers.Into.MAP) {
            return step.name() + ".entry";
        }
        return ec2 ? step.name() : step.name() + "." + (step.key().isEmpty() ? "member" : step.key());
    }

    private static boolean noneUnder(Map<String, String> form, String prefix) {
        return form.keySet().stream().noneMatch(name -> name.startsWith(prefix + "."));
    }

    /** The tags the form numbers under the reading's prefixes, a tag with no value taking an empty one. */
    private static void read(Map<String, String> form, Reading reading, Map<String, String> tags) {
        switch (reading.numbering()) {
            case TO_FIRST_GAP -> {
                for (String prefix : reading.prefixes()) {
                    for (int i = 1; ; i++) {
                        String key = form.get(prefix + "." + i + "." + reading.key());
                        if (key == null) {
                            break;
                        }
                        tags.put(key, form.getOrDefault(prefix + "." + i + "." + reading.value(), ""));
                    }
                }
            }
            case EVERY -> {
                for (String prefix : reading.prefixes()) {
                    Pattern name = Pattern.compile(Pattern.quote(prefix) + "\\.\\d+\\." + Pattern.quote(reading.key()));
                    form.forEach((parameter, key) -> {
                        if (name.matcher(parameter).matches() && key != null && !key.isBlank()) {
                            String stem = parameter.substring(0, parameter.length() - reading.key().length());
                            tags.put(key, form.getOrDefault(stem + reading.value(), ""));
                        }
                    });
                }
            }
            // The members AwsQueryLists reads, so a handler that reads a list through it needs nothing modelled
            // here: the spellings it accepts and the indices it takes are read from the one rule both follow, in the
            // order of their indices as it gives them, so a key sent twice keeps the value the handler keeps.
            case AS_THE_SHARED_READER -> {
                for (String prefix : reading.prefixes()) {
                    Pattern members = AwsQueryLists.memberKeys(prefix, null);
                    String suffix = "." + reading.key();
                    form.keySet().stream()
                            .filter(parameter -> parameter.endsWith(suffix) && form.get(parameter) != null)
                            .map(parameter -> parameter.substring(0, parameter.length() - suffix.length()))
                            .filter(numbered -> members.matcher(numbered).matches())
                            .sorted(Comparator.comparingInt(AwsQueryLists::memberIndex))
                            .forEach(numbered -> tags.put(form.get(numbered + suffix),
                                    form.getOrDefault(numbered + "." + reading.value(), "")));
                }
            }
            case EITHER_AT_EACH -> {
                for (int i = 1; ; i++) {
                    String key = null;
                    String value = null;
                    for (String prefix : reading.prefixes()) {
                        key = form.get(prefix + "." + i + "." + reading.key());
                        value = form.get(prefix + "." + i + "." + reading.value());
                        if (key != null || value != null) {
                            break;
                        }
                    }
                    if (key == null || key.isBlank()) {
                        break;
                    }
                    tags.put(key, value == null ? "" : value);
                }
            }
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

    /** The body's member {@code name}, or CloudWatch's {@code tags} where its handler reads an alarm's tags from it. */
    private static JsonNode topLevel(JsonNode body, String operation, String name) {
        if (!body.has(name) && "Tags".equals(name) && LOWER_CASE_TAGS.contains(operation)) {
            return body.get("tags");
        }
        return body.get(name);
    }

    /**
     * The condition keys a set of tags is checked with on one of the tagging actions, {@code action}: each tag as
     * {@code aws:RequestTag/<key>} and under each of {@link Tagging#requestTagKeys()}, their keys as
     * {@code aws:TagKeys}, and, when a tagging action takes it, the operation as the action's namespace's
     * {@code CreateAction} key.
     */
    static Map<String, List<String>> conditionContext(Tagging tagging, String action, TagSet set, String operation) {
        Map<String, List<String>> context = requestTagContext(tagging, set);
        if (tagging.createAction()) {
            String namespace = action.substring(0, action.indexOf(':'));
            context.put(namespace + ":CreateAction", List.of(operation.substring(operation.indexOf(':') + 1)));
        }
        return context;
    }

    /**
     * The request's tags as condition keys, once for each reading of them: each tag as {@code aws:RequestTag/<key>}
     * and under each of {@link Tagging#requestTagKeys()}, and their keys as {@code aws:TagKeys}. The operation's own
     * action is checked with each when it takes them, as {@link Tagging#requestTags()} says, and refused if any is
     * denied: the sets its handler reads, the sets under any other spelling, and no tags where its handler reads none.
     * So a deny on a tag holds whichever reading a handler applies, and a create that requires a tag gets it only
     * where the handler applies it. A request removing tags is checked with the keys it lists as {@code aws:TagKeys},
     * once as each handler serving it reads them and once under each other spelling.
     */
    static List<Map<String, List<String>>> requestTagContexts(Tagging tagging) {
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        if (tagging.sets().isEmpty() && !tagging.otherSpellings().isEmpty()) {
            // The handler applies none of the tags it reads, so a create that requires a tag does not get it.
            contexts.add(new HashMap<>());
        }
        for (TagSet set : tagging.checked()) {
            contexts.add(requestTagContext(tagging, set));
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

    private static Map<String, List<String>> requestTagContext(Tagging tagging, TagSet set) {
        return requestTagContext(tagging.requestTagKeys(), tagging.names(), set);
    }

    /**
     * {@code set}'s tags under {@code names}, each tag as {@code aws:RequestTag/<key>} and their keys as
     * {@code aws:TagKeys} for most operations ({@link TagOnCreateMembers.RequestTagNames}), and as each of
     * {@code typedKeys}, the keys naming a resource type's tags that act on the request's tags when it creates that
     * resource ({@code s3tables:TableBucketTag/<key>}).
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
                // The handler applies none of this type's tags, so a create that requires a tag does not get it.
                contexts.add(new HashMap<>());
            }
            sets.forEach(set -> contexts.add(requestTagContext(tagging, set)));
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
                .forEach(set -> untyped.add(requestTagContext(tagging, set)));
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
     * there ({@link Tagging#onOperation}) or when the request names no created resources.
     */
    static List<TagCheck> checks(Tagging tagging, String operation, String tagAction, List<TagSet> sets,
                                 List<String> created, List<String> resources, String partition, String region,
                                 String accountId) {
        List<String> targets = tagging.onOperation() || created.isEmpty() ? resources : created;
        List<TagCheck> checks = new ArrayList<>();
        for (TagSet set : sets) {
            checks.add(new TagCheck(resources(tagging, operation, set, partition, region, accountId, targets),
                    conditionContext(tagging, tagAction, set, operation)));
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
