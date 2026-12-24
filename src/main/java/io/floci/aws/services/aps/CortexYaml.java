package io.floci.aws.services.aps;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;

import java.io.StringReader;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reads and writes the YAML Floci hands to Cortex as a tree of nodes whose scalars stay the text the client wrote:
 * nothing is typed, so a label value such as {@code yes} or {@code 1.50} reaches Cortex as it was written and Cortex's
 * own parser decides what it means. Only a numeral with a leading zero, which YAML 1.1 reads as octal, is written back
 * quoted, which a string field reads as the same text.
 */
final class CortexYaml {

    /** The plain scalars YAML reads as null. */
    private static final Set<String> NULLS = Set.of("", "~", "null", "Null", "NULL");

    private CortexYaml() {
    }

    /**
     * The document's node tree, or null for an empty document.
     *
     * @throws IllegalArgumentException when the bytes are no UTF-8 or no single YAML document
     */
    static Node compose(byte[] document) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(document))
                    .toString();
            return compose(text);
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("not UTF-8", e);
        }
    }

    /**
     * The document's node tree, or null for an empty document.
     *
     * @throws IllegalArgumentException when the text is no single YAML document
     */
    static Node compose(String document) {
        return compose(document, new LoaderOptions().getCodePointLimit());
    }

    /**
     * {@link #compose(String)} for a document already read whole, such as Cortex's answer, whatever its length: the
     * loader's limit on one guards reading a stream, and this one is read.
     *
     * @throws IllegalArgumentException when the text is no single YAML document
     */
    static Node composeWhole(String document) {
        return compose(document, Math.max(document.length(), new LoaderOptions().getCodePointLimit()));
    }

    private static Node compose(String document, int codePointLimit) {
        try {
            return yaml(codePointLimit).compose(new StringReader(document));
        } catch (YAMLException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /** The node as a YAML document of its own, in block style. */
    static String serialize(Node node) {
        StringWriter out = new StringWriter();
        yaml(new LoaderOptions().getCodePointLimit()).serialize(node, out);
        return out.toString();
    }

    /** The text of a scalar node, such as a mapping's key; null for any other node. */
    static String text(Node node) {
        return node instanceof ScalarNode scalar ? scalar.getValue() : null;
    }

    /** The mapping's entry whose key is the scalar {@code name}, or null. */
    static NodeTuple tuple(MappingNode mapping, String name) {
        for (NodeTuple entry : mapping.getValue()) {
            if (name.equals(text(entry.getKeyNode()))) {
                return entry;
            }
        }
        return null;
    }

    /** The value of the mapping's entry {@code name}, or null. */
    static Node member(MappingNode mapping, String name) {
        NodeTuple entry = tuple(mapping, name);
        return entry == null ? null : entry.getValueNode();
    }

    /** The text of the mapping's entry {@code name} when it is a scalar, or null. */
    static String scalar(MappingNode mapping, String name) {
        return text(member(mapping, name));
    }

    /** Whether the node is YAML's null: absent, or a plain scalar YAML reads as null. */
    static boolean isNull(Node node) {
        return node == null || node instanceof ScalarNode scalar
                && scalar.getScalarStyle() == DumperOptions.ScalarStyle.PLAIN && NULLS.contains(scalar.getValue());
    }

    /**
     * Gives {@code mapping} the entries Prometheus reads from it into one of its configuration's structs, merge keys
     * applied as its YAML decoder (go.yaml.in/yaml/v2) applies them: entry by entry, a merge key ({@code <<}, plain or
     * tagged {@code !!merge}) sets the keys of its mapping, or of each mapping of its sequence from the last to the
     * first so the earlier ones win, over those set before it, and a later entry sets its key over a merged one. A
     * mapping without a merge key is left as it is, and so is one Prometheus refuses: one whose merge key has a value
     * other than a mapping or a sequence of mappings, or that sets a key twice other than by a merge key, itself or in
     * a mapping it merges ("field ... already set"). Prometheus reads a map, such as a target group's labels, under
     * another rule, so only a struct's mapping is given to this.
     */
    static void applyMerges(MappingNode mapping) {
        merged(mapping, new IdentityHashMap<>(), Collections.newSetFromMap(new IdentityHashMap<>()))
                .ifPresent(mapping::setValue);
    }

    /**
     * The mapping's entries once its merge keys are applied; empty when one cannot be, it merges into itself or it sets
     * a key twice. A mapping merged in several places, an anchor's, is worked out once and kept in {@code done}, so a
     * short configuration of anchors merging anchors takes as long as its mappings, not as its paths through them.
     */
    private static Optional<List<NodeTuple>> merged(MappingNode mapping, Map<Node, List<NodeTuple>> done,
            Set<Node> merging) {
        if (done.containsKey(mapping)) {
            return Optional.of(done.get(mapping));
        }
        if (setsAKeyTwice(mapping)) {
            return Optional.empty();
        }
        if (mapping.getValue().stream().noneMatch(entry -> isMergeKey(entry.getKeyNode()))) {
            return Optional.of(mapping.getValue());
        }
        if (!merging.add(mapping)) {
            return Optional.empty();
        }
        try {
            Map<Object, NodeTuple> entries = new LinkedHashMap<>();
            for (NodeTuple entry : mapping.getValue()) {
                if (!isMergeKey(entry.getKeyNode())) {
                    set(entries, entry);
                    continue;
                }
                List<Node> sources = entry.getValueNode() instanceof SequenceNode sequence
                        ? sequence.getValue().reversed() : List.of(entry.getValueNode());
                for (Node source : sources) {
                    Optional<List<NodeTuple>> sourceEntries = source instanceof MappingNode sourceMapping
                            ? merged(sourceMapping, done, merging) : Optional.empty();
                    if (sourceEntries.isEmpty()) {
                        return Optional.empty();
                    }
                    sourceEntries.get().forEach(sourceEntry -> set(entries, sourceEntry));
                }
            }
            List<NodeTuple> result = new ArrayList<>(entries.values());
            done.put(mapping, result);
            return Optional.of(result);
        } finally {
            merging.remove(mapping);
        }
    }

    /** Puts {@code entry} in place of the one with its key, or after the others when there is none. */
    private static void set(Map<Object, NodeTuple> entries, NodeTuple entry) {
        String key = text(entry.getKeyNode());
        entries.put(key == null ? entry : key, entry);
    }

    /** Whether the mapping sets a key twice other than by a merge key, as yaml.v2 refuses for a struct. */
    private static boolean setsAKeyTwice(MappingNode mapping) {
        Set<String> keys = new HashSet<>();
        return mapping.getValue().stream()
                .filter(entry -> !isMergeKey(entry.getKeyNode()))
                .map(entry -> text(entry.getKeyNode()))
                .anyMatch(key -> key != null && !keys.add(key));
    }

    /**
     * The entries Cortex's ruler, and Prometheus's rulefmt, read from {@code mapping} into one of their structs, merge
     * keys applied as their YAML decoder (gopkg.in/yaml.v3) applies them, which is not as the decoder of Prometheus's
     * configuration does ({@link #applyMerges}): the mapping's own keys first, wherever they are written, then each key
     * it has not had yet from the mapping its merge key ({@code <<}, plain or tagged {@code !!merge}) gives, or from
     * each mapping of its sequence from the first to the last. Empty where that decoder refuses the mapping: a key set
     * twice, a merge key among them, or a merge key whose value is no mapping or sequence of mappings. The mapping is
     * left as it is, so the YAML Floci sends on stays as the client wrote it.
     */
    static Optional<List<NodeTuple>> yamlV3Entries(MappingNode mapping) {
        return yamlV3Entries(mapping, new IdentityHashMap<>(), Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    /** {@link #yamlV3Entries(MappingNode)}, each mapping merged in several places worked out once and kept in done. */
    private static Optional<List<NodeTuple>> yamlV3Entries(MappingNode mapping, Map<Node, List<NodeTuple>> done,
            Set<Node> merging) {
        if (done.containsKey(mapping)) {
            return Optional.of(done.get(mapping));
        }
        if (repeatsAKey(mapping) || !merging.add(mapping)) {
            return Optional.empty();
        }
        try {
            Map<Object, NodeTuple> entries = new LinkedHashMap<>();
            Node merge = null;
            for (NodeTuple entry : mapping.getValue()) {
                if (isMergeKey(entry.getKeyNode())) {
                    merge = entry.getValueNode();
                } else {
                    set(entries, entry);
                }
            }
            if (merge != null) {
                List<Node> sources = merge instanceof SequenceNode sequence ? sequence.getValue() : List.of(merge);
                for (Node source : sources) {
                    Optional<List<NodeTuple>> sourceEntries = source instanceof MappingNode sourceMapping
                            ? yamlV3Entries(sourceMapping, done, merging) : Optional.empty();
                    if (sourceEntries.isEmpty()) {
                        return Optional.empty();
                    }
                    sourceEntries.get().forEach(sourceEntry -> {
                        String key = text(sourceEntry.getKeyNode());
                        entries.putIfAbsent(key == null ? sourceEntry : key, sourceEntry);
                    });
                }
            }
            List<NodeTuple> result = new ArrayList<>(entries.values());
            done.put(mapping, result);
            return Optional.of(result);
        } finally {
            merging.remove(mapping);
        }
    }

    /** Whether the mapping sets a key twice, a merge key among them, as gopkg.in/yaml.v3 refuses for any mapping. */
    private static boolean repeatsAKey(MappingNode mapping) {
        Set<String> keys = new HashSet<>();
        return mapping.getValue().stream()
                .map(entry -> text(entry.getKeyNode()))
                .anyMatch(key -> key != null && !keys.add(key));
    }

    private static boolean isMergeKey(Node key) {
        return key instanceof ScalarNode scalar && "<<".equals(scalar.getValue())
                && (scalar.getScalarStyle() == DumperOptions.ScalarStyle.PLAIN || Tag.MERGE.equals(scalar.getTag()));
    }

    private static Yaml yaml(int codePointLimit) {
        LoaderOptions loading = new LoaderOptions();
        loading.setAllowRecursiveKeys(false);
        loading.setCodePointLimit(codePointLimit);
        DumperOptions dumping = new DumperOptions();
        dumping.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dumping.setWidth(Integer.MAX_VALUE);
        return new Yaml(new SafeConstructor(loading), new Representer(dumping), dumping, loading, new UntypedResolver());
    }

    /** Resolves no scalar to a type, so every scalar keeps its text and its tag stays the one written. */
    private static final class UntypedResolver extends Resolver {

        @Override
        protected void addImplicitResolvers() {
        }
    }
}
