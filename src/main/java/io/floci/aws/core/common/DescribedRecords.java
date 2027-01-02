package io.floci.aws.core.common;

import io.floci.core.xml.XmlParser;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reads what a service holds of a resource as a listing operation of the request-resources table reports it: the record
 * of a resource of a type ({@code recordSources}), from the XML the service writes of it in that operation's response,
 * each member as botocore names it and laid out as the table gives the client's response; and the records a request
 * member names a resource through ({@code throughRecords}), with the member holding that resource's ARN. What the table
 * reads the condition keys of a resource from ({@link StoredResourceArns#heldRecord}), and where the records holding
 * what a request member finds a resource by give its id ({@code findRecords}).
 */
public final class DescribedRecords {

    private DescribedRecords() {
    }

    /**
     * How one member of a record is written: the element it is written in where it is not the member's own name, for
     * a list the element each entry is written in and whether the entries stand without a wrapper of their own,
     * whether it is a map, and the members of the structure it holds or lists, written so in turn; none for a scalar.
     */
    record Entry(String element, String item, boolean flattened, boolean map, Map<String, Entry> members) {

        String elementOf(String member) {
            return element == null ? member : element;
        }
    }

    /** How a client's response writes the records a listing operation lists: their list, and each record's members. */
    record Layout(Entry records, Map<String, Entry> members) {
    }

    /**
     * The records of a type ({@code recordSources}): the listing operation whose request names the type by
     * {@code member}, its ARN where {@code byArn}, the response member {@code records} listing them, how each client
     * writes them, and what AWS holds of one beyond what the listing reports ({@code held}), each field the members it
     * is, as AWS's emulator of the service stores it or AWS's documentation says it holds.
     */
    record Source(String operation, String member, boolean byArn, String records, Map<String, Layout> layouts,
                  List<List<String>> held) {
    }

    /**
     * The records a request member names a resource through ({@code throughRecords}): the listing operation taking the
     * member, the response member {@code records} listing them, the member {@code arn} of each holding the ARN of the
     * resource, and how each client writes them.
     */
    public record Through(String operation, String records, String arn, Map<String, Layout> layouts) {
    }

    /**
     * Records holding what a request member finds a resource of a type by ({@code findRecords}): the listing
     * operation, the wire name of its request's entry taking the member's value, or null for a listing of every
     * record, the response member {@code records} listing them, where they hold it, and how each client writes them.
     */
    public record Finding(String operation, String request, String records, List<Match> matches,
                          Map<String, Layout> layouts) {
    }

    /**
     * Where a record holds what a member names: the structure, {@code within} the record (each entry of a list on its
     * path), null for the record itself, and, in it, the member {@code value} holding it and the member {@code id}
     * holding the id of the resource it names.
     */
    public record Match(String within, String value, String id) {
    }

    /**
     * The record of the resource of {@code type} in {@code namespace} the service wrote as {@code xml}, the element of
     * one record in its response to the type's listing operation ({@code recordSources}), read as the client
     * {@code client} writes it: each member it writes, as botocore names it, a list as its entries in order, a map left
     * out; and each field AWS holds of it beyond that ({@code held}), as what {@code stored}, the service's own record
     * of it, holds under one of the field's members, case aside, under each of them. Empty for a type the table gives
     * no source, or a client it gives no layout of.
     */
    public static Optional<JsonNode> record(String namespace, String type, String client, String xml, Object stored) {
        Source source = RequestResourceMembers.table().recordSources().getOrDefault(namespace, Map.of()).get(type);
        Layout layout = source == null ? null : source.layouts().get(client);
        if (layout == null) {
            return Optional.empty();
        }
        ObjectNode record = read(parse(xml).getDocumentElement(), layout.members());
        JsonNode held = RecordMembers.tree(stored);
        for (List<String> field : source.held()) {
            JsonNode value = heldValue(held, field);
            if (value != null) {
                field.forEach(member -> record.set(member, value));
            }
        }
        return Optional.of(record);
    }

    /**
     * What {@code stored} holds under the members of one field, the one value of them all; null for none, and refused
     * where two of them hold different values, which no one field is.
     */
    private static JsonNode heldValue(JsonNode stored, List<String> field) {
        JsonNode found = null;
        for (String member : field) {
            JsonNode value = RecordMembers.member(stored, member);
            if (value == null || value.isNull()) {
                continue;
            }
            if (found != null && found != value) {
                throw new IllegalStateException("A record holds the one field " + field + " twice");
            }
            found = value;
        }
        return found;
    }

    /**
     * The records a request's {@code member} names a resource of {@code namespace} through ({@code throughRecords}).
     */
    public static Optional<Through> through(String namespace, String member) {
        return Optional.ofNullable(RequestResourceMembers.table().throughRecords()
                .getOrDefault(namespace, Map.of()).get(member));
    }

    /**
     * Each record {@code response}, the client {@code client}'s response to the listing operation of {@code through},
     * lists, in its order, read as {@link #record} reads one; none for a client the table gives no layout of, or a
     * response listing none. The list is a member of the response's result, the root's child in a Query response and
     * the root in an EC2 one.
     */
    public static List<JsonNode> listed(Through through, String client, String response) {
        Layout layout = through.layouts().get(client);
        return layout == null ? List.of() : listed(through.records(), layout, response);
    }

    /**
     * The findings of the records holding what a request's {@code member}, as the table writes its path, finds a
     * resource of {@code namespace}'s {@code type} by ({@code findRecords}); none for a member it gives none.
     */
    public static List<Finding> findings(String namespace, String type, String member) {
        return RequestResourceMembers.table().findRecords().getOrDefault(namespace, Map.of())
                .getOrDefault(type, Map.of()).getOrDefault(member, List.of());
    }

    /**
     * The ids of the resources the records {@code response}, the client {@code client}'s response to the listing
     * operation of {@code finding}, name where they hold {@code value} as {@code finding} gives ({@link Match}): for
     * each structure holding it, the id it holds; none for a client the table gives no layout of.
     */
    public static Set<String> found(Finding finding, String client, String response, String value) {
        Layout layout = finding.layouts().get(client);
        if (layout == null) {
            return Set.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode record : listed(finding.records(), layout, response)) {
            for (Match match : finding.matches()) {
                for (JsonNode structure : structures(record, match.within())) {
                    String id = holds(RecordMembers.member(structure, match.value()), value)
                            ? RecordMembers.scalar(structure, match.id()) : null;
                    if (id != null) {
                        ids.add(id);
                    }
                }
            }
        }
        return Set.copyOf(ids);
    }

    /** The structures {@code record} holds at {@code within}, each entry of a list on the way; itself for null. */
    private static List<JsonNode> structures(JsonNode record, String within) {
        JsonNode held = within == null ? record : RecordMembers.member(record, within);
        if (held == null) {
            return List.of();
        }
        List<JsonNode> found = new ArrayList<>();
        if (held.isArray()) {
            held.forEach(found::add);
        } else {
            found.add(held);
        }
        return found;
    }

    /** Whether {@code node}, a scalar or a list of them, holds {@code value}. */
    private static boolean holds(JsonNode node, String value) {
        if (node == null) {
            return false;
        }
        if (node.isArray()) {
            for (JsonNode element : node) {
                if (holds(element, value)) {
                    return true;
                }
            }
            return false;
        }
        return node.isValueNode() && value.equals(JsonNodes.asText(node));
    }

    /**
     * Each record {@code response} lists in its member {@code records}, laid out as {@code layout} gives, in its
     * order. The list is a member of the response's result, the root's child in a Query response and the root in an
     * EC2 one.
     */
    private static List<JsonNode> listed(String records, Layout layout, String response) {
        Element root = parse(response).getDocumentElement();
        List<Element> results = new ArrayList<>(List.of(root));
        results.addAll(children(root));
        List<Element> listed = new ArrayList<>();
        for (Element result : results) {
            listed.addAll(entries(result, records, layout.records()));
        }
        List<JsonNode> read = new ArrayList<>();
        listed.forEach(record -> read.add(read(record, layout.members())));
        return List.copyOf(read);
    }

    private static ObjectNode read(Element record, Map<String, Entry> members) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        members.forEach((member, entry) -> {
            if (entry.map()) {
                return;
            }
            if (entry.item() != null) {
                List<Element> entries = entries(record, member, entry);
                if (!entries.isEmpty() || !children(record, entry.elementOf(member)).isEmpty()) {
                    ArrayNode values = node.putArray(member);
                    for (Element item : entries) {
                        if (entry.members().isEmpty()) {
                            values.add(item.getTextContent());
                        } else {
                            values.add(read(item, entry.members()));
                        }
                    }
                }
                return;
            }
            Element held = only(children(record, entry.elementOf(member)));
            if (held == null) {
                return;
            }
            if (entry.members().isEmpty()) {
                node.put(member, held.getTextContent());
            } else {
                node.set(member, read(held, entry.members()));
            }
        });
        return node;
    }

    /**
     * The entries of the list {@code member} of {@code record}, as botocore's XML parser reads them: every element
     * within the list's one element, whatever each is named, and for a flattened list the elements of the record named
     * as its entries are.
     */
    private static List<Element> entries(Element record, String member, Entry entry) {
        if (entry.flattened()) {
            return children(record, entry.item());
        }
        Element list = only(children(record, entry.elementOf(member)));
        return list == null ? List.of() : children(list);
    }

    /** The one element of {@code elements}, null for none; refused for more, which no record writes. */
    private static Element only(List<Element> elements) {
        if (elements.size() > 1) {
            throw new IllegalStateException("A record writes the element " + elements.getFirst().getLocalName()
                    + " more than once");
        }
        return elements.isEmpty() ? null : elements.getFirst();
    }

    private static List<Element> children(Element parent, String name) {
        return children(parent).stream().filter(child -> name.equals(localName(child))).toList();
    }

    private static List<Element> children(Element parent) {
        List<Element> found = new ArrayList<>();
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element) {
                found.add(element);
            }
        }
        return found;
    }

    private static String localName(Element element) {
        return element.getLocalName() != null ? element.getLocalName() : element.getTagName();
    }

    private static Document parse(String xml) {
        try {
            return XmlParser.parseDocument(xml);
        } catch (Exception e) {
            throw new IllegalStateException("A service wrote a record that does not parse", e);
        }
    }

    /** The table's {@code recordSources}, refused where a source is not laid out as the generator writes one. */
    static Map<String, Map<String, Source>> sources(JsonNode section) {
        Map<String, Map<String, Source>> result = new LinkedHashMap<>();
        section.properties().forEach(namespace -> {
            Map<String, Source> types = new LinkedHashMap<>();
            namespace.getValue().properties().forEach(type -> {
                JsonNode spec = type.getValue();
                if (!spec.path("byArn").isBoolean()) {
                    throw malformed("record sources");
                }
                types.put(type.getKey(), new Source(text(spec, "operation", "record sources"),
                        text(spec, "member", "record sources"), spec.path("byArn").booleanValue(),
                        text(spec, "records", "record sources"), layouts(spec.path("layouts"), "record sources"),
                        held(spec)));
            });
            result.put(namespace.getKey(), Map.copyOf(types));
        });
        return Map.copyOf(result);
    }

    /** The table's {@code throughRecords}, refused where one is not laid out as the generator writes it. */
    static Map<String, Map<String, Through>> throughs(JsonNode section) {
        Map<String, Map<String, Through>> result = new LinkedHashMap<>();
        section.properties().forEach(namespace -> {
            Map<String, Through> members = new LinkedHashMap<>();
            namespace.getValue().properties().forEach(member -> {
                JsonNode spec = member.getValue();
                members.put(member.getKey(), new Through(text(spec, "operation", "through records"),
                        text(spec, "records", "through records"), text(spec, "arn", "through records"),
                        layouts(spec.path("layouts"), "through records")));
            });
            result.put(namespace.getKey(), Map.copyOf(members));
        });
        return Map.copyOf(result);
    }

    /** The table's {@code findRecords}, refused where one is not laid out as the generator writes it. */
    static Map<String, Map<String, Map<String, List<Finding>>>> findings(JsonNode section) {
        Map<String, Map<String, Map<String, List<Finding>>>> result = new LinkedHashMap<>();
        section.properties().forEach(namespace -> {
            Map<String, Map<String, List<Finding>>> types = new LinkedHashMap<>();
            namespace.getValue().properties().forEach(type -> {
                Map<String, List<Finding>> members = new LinkedHashMap<>();
                type.getValue().properties().forEach(member -> {
                    if (!member.getValue().isArray() || member.getValue().isEmpty()) {
                        throw malformed("find records");
                    }
                    List<Finding> findings = new ArrayList<>();
                    member.getValue().forEach(spec -> findings.add(new Finding(text(spec, "operation", "find records"),
                            spec.has("request") ? text(spec, "request", "find records") : null,
                            text(spec, "records", "find records"), matches(spec.path("matches")),
                            layouts(spec.path("layouts"), "find records"))));
                    members.put(member.getKey(), List.copyOf(findings));
                });
                types.put(type.getKey(), Map.copyOf(members));
            });
            result.put(namespace.getKey(), Map.copyOf(types));
        });
        return Map.copyOf(result);
    }

    private static List<Match> matches(JsonNode matches) {
        if (!matches.isArray() || matches.isEmpty()) {
            throw malformed("find records");
        }
        List<Match> result = new ArrayList<>();
        matches.forEach(match -> result.add(new Match(
                match.has("within") ? text(match, "within", "find records") : null,
                text(match, "value", "find records"), text(match, "id", "find records"))));
        return List.copyOf(result);
    }

    /** A source's {@code held} fields, none where it gives none; refused where one is not a list of members. */
    private static List<List<String>> held(JsonNode spec) {
        if (!spec.has("held")) {
            return List.of();
        }
        if (!spec.path("held").isArray() || spec.path("held").isEmpty()) {
            throw malformed("record sources");
        }
        List<List<String>> held = new ArrayList<>();
        for (JsonNode field : spec.path("held")) {
            if (!field.isArray() || field.isEmpty()) {
                throw malformed("record sources");
            }
            List<String> members = new ArrayList<>();
            field.forEach(member -> {
                String name = JsonNodes.asText(member, "");
                if (name.isEmpty()) {
                    throw malformed("record sources");
                }
                members.add(name);
            });
            held.add(List.copyOf(members));
        }
        return List.copyOf(held);
    }

    private static Map<String, Layout> layouts(JsonNode layouts, String section) {
        if (!layouts.isObject() || layouts.isEmpty()) {
            throw malformed(section);
        }
        Map<String, Layout> result = new LinkedHashMap<>();
        layouts.properties().forEach(client -> {
            Entry records = entry(client.getValue().path("records"), section);
            if (records.item() == null) {
                throw malformed(section);
            }
            result.put(client.getKey(), new Layout(records, members(client.getValue().path("members"), section)));
        });
        return Map.copyOf(result);
    }

    private static Map<String, Entry> members(JsonNode members, String section) {
        if (!members.isObject()) {
            throw malformed(section);
        }
        Map<String, Entry> result = new LinkedHashMap<>();
        members.properties().forEach(member -> result.put(member.getKey(), entry(member.getValue(), section)));
        return Map.copyOf(result);
    }

    private static Entry entry(JsonNode spec, String section) {
        if (!spec.isObject()) {
            throw malformed(section);
        }
        spec.propertyNames().forEach(key -> {
            if (!List.of("element", "item", "flattened", "map", "members").contains(key)) {
                throw malformed(section);
            }
        });
        return new Entry(spec.has("element") ? text(spec, "element", section) : null,
                spec.has("item") ? text(spec, "item", section) : null,
                flag(spec, "flattened", section), flag(spec, "map", section),
                spec.has("members") ? members(spec.path("members"), section) : Map.of());
    }

    /** A flag the generator writes only where it is set; refused where it is written as anything but true. */
    private static boolean flag(JsonNode spec, String field, String section) {
        if (!spec.has(field)) {
            return false;
        }
        if (!spec.path(field).isBoolean() || !spec.path(field).booleanValue()) {
            throw malformed(section);
        }
        return true;
    }

    private static String text(JsonNode spec, String field, String section) {
        String value = JsonNodes.asText(spec.path(field), "");
        if (value.isEmpty()) {
            throw malformed(section);
        }
        return value;
    }

    private static IllegalStateException malformed(String section) {
        return new IllegalStateException(RequestResourceMembers.RESOURCE_NAME + " has malformed " + section);
    }
}
