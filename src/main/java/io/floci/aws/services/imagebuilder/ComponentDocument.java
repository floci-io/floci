package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.imagebuilder.model.ComponentParameter;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A component's YAML or JSON document, checked as Image Builder checks it when a component is created: its schema
 * version, its phases, the uniqueness of phase and step names, each step's action on the component's platform, and
 * the parameters its inputs refer to. Nothing in it is run.
 *
 * @param type {@code TEST} when the document's only phase is {@code test}, {@code BUILD} otherwise
 */
record ComponentDocument(String type, List<ComponentParameter> parameters) {

    private static final Set<String> FIELDS = Set.of("name", "description", "schemaVersion", "parameters", "constants",
            "phases", "disableLogging");
    private static final Set<String> IMAGE_BUILDER_PHASES = Set.of("build", "validate", "test");

    private static final Set<String> EVERY_PLATFORM = Set.of("Assert", "ExecuteBinary", "ExecuteDocument", "S3Download",
            "S3Upload", "WebDownload", "AppendFile", "CopyFile", "CopyFolder", "CreateFile", "CreateFolder",
            "DeleteFile", "DeleteFolder", "ListFiles", "MoveFile", "MoveFolder", "ReadFile", "SetFileEncoding");
    private static final Set<String> UNIX = Set.of("ExecuteBash", "CreateSymlink", "SetFileOwner", "SetFolderOwner",
            "SetFilePermissions", "SetFolderPermissions");
    private static final Map<String, Set<String>> PLATFORM_ACTIONS = Map.of(
            "Linux", union(EVERY_PLATFORM, UNIX, Set.of("Reboot", "UpdateOS")),
            "macOS", union(EVERY_PLATFORM, UNIX),
            "Windows", union(EVERY_PLATFORM, Set.of("ExecutePowerShell", "InstallMSI", "UninstallMSI", "Reboot",
                    "SetRegistry", "UpdateOS")));

    /** A reference to a parameter or constant. One to a step, a loop or an SSM parameter has a dot or a colon. */
    private static final Pattern REFERENCE = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_-]+)\\s*}}");

    static ComponentDocument parse(String document, String platform) {
        Node root = compose(document);
        if (root != null && !(root instanceof MappingNode) && !isNull(root)) {
            throw unparsed(line(root), root instanceof ScalarNode scalar
                    ? "cannot unmarshal string `" + scalar.getValue() + "` into Document."
                    : "cannot unmarshal !!seq into Document.");
        }
        MappingNode fields = root instanceof MappingNode mapping ? mapping : null;
        if (fields != null) {
            for (NodeTuple field : fields.getValue()) {
                String name = text(field.getKeyNode());
                if (!FIELDS.contains(name)) {
                    throw unparsed(line(field.getKeyNode()), "field " + name + " not found in type Document.");
                }
            }
        }
        checkSchemaVersion(member(fields, "schemaVersion"));

        List<ComponentParameter> parameters = parameters(member(fields, "parameters"));
        Set<String> declared = new HashSet<>();
        parameters.forEach(parameter -> declared.add(parameter.name()));
        namedEntries(member(fields, "constants")).keySet().forEach(declared::add);

        List<MappingNode> phases = mappings(member(fields, "phases"));
        if (phases.isEmpty()) {
            throw invalid("Missing phases.");
        }
        Set<String> phaseNames = new HashSet<>();
        for (MappingNode phase : phases) {
            String name = text(member(phase, "name"));
            if (!phaseNames.add(name)) {
                throw invalid("Phase name " + name + " is duplicated.");
            }
        }
        if (Collections.disjoint(phaseNames, IMAGE_BUILDER_PHASES)) {
            throw invalid("At least one phase(s) must have a name that matches either of the following values: "
                    + "'build', 'validate', 'test'.");
        }
        for (MappingNode phase : phases) {
            checkSteps(text(member(phase, "name")), mappings(member(phase, "steps")), platform, declared);
        }
        return new ComponentDocument(phaseNames.equals(Set.of("test")) ? "TEST" : "BUILD", parameters);
    }

    private static void checkSchemaVersion(Node version) {
        if (isNull(version)) {
            throw invalid("Invalid schema version. Supported versions include: 1.0.");
        }
        if (!Set.of("1.0", "1").contains(String.valueOf(text(version)))) {
            throw invalid("Failed to parse document. Error: Invalid 'schemaVersion'. "
                    + "The only supported value is: 1.0.");
        }
    }

    private static void checkSteps(String phase, List<MappingNode> steps, String platform, Set<String> declared) {
        Set<String> names = new HashSet<>();
        for (MappingNode step : steps) {
            String name = text(member(step, "name"));
            if (!names.add(name)) {
                throw invalid("Step name '" + name + "' is duplicated in phase '" + phase + "'.");
            }
            String action = text(member(step, "action"));
            if (action != null && !PLATFORM_ACTIONS.get(platform).contains(action)) {
                throw invalid("Parsing step '" + name + "' in phase '" + phase + "' failed. Error: Unsupported action "
                        + action + " for os platform " + platform.toLowerCase(Locale.ROOT) + ".");
            }
            String missing = undeclared(member(step, "inputs"), declared,
                    Collections.newSetFromMap(new IdentityHashMap<>()));
            if (missing != null) {
                throw invalid("Parameter validation failed for document index '0' phase '" + phase + "' step '" + name
                        + "'. Error: Parameter '" + missing + "' not declared but referenced.");
            }
        }
    }

    /** The first parameter referred to under {@code node} that is not declared, or null. An alias is read once. */
    private static String undeclared(Node node, Set<String> declared, Set<Node> read) {
        if (node == null || !read.add(node)) {
            return null;
        }
        if (node instanceof ScalarNode scalar) {
            Matcher reference = REFERENCE.matcher(scalar.getValue());
            while (reference.find()) {
                if (!declared.contains(reference.group(1))) {
                    return reference.group(1);
                }
            }
            return null;
        }
        List<Node> children = new ArrayList<>();
        if (node instanceof SequenceNode sequence) {
            children.addAll(sequence.getValue());
        } else if (node instanceof MappingNode mapping) {
            mapping.getValue().forEach(entry -> children.add(entry.getValueNode()));
        }
        for (Node child : children) {
            String missing = undeclared(child, declared, read);
            if (missing != null) {
                return missing;
            }
        }
        return null;
    }

    private static List<ComponentParameter> parameters(Node node) {
        List<ComponentParameter> parameters = new ArrayList<>();
        namedEntries(node).forEach((name, definition) -> {
            MappingNode fields = definition instanceof MappingNode mapping ? mapping : null;
            Node value = member(fields, "default");
            List<String> defaults = null;
            if (value instanceof SequenceNode sequence) {
                defaults = sequence.getValue().stream().map(ComponentDocument::text).toList();
            } else if (value instanceof ScalarNode scalar) {
                defaults = List.of(scalar.getValue());
            }
            parameters.add(new ComponentParameter(name, text(member(fields, "type")), defaults,
                    text(member(fields, "description"))));
        });
        return parameters;
    }

    /** The entries of a list of one-key mappings, which is how a document declares its parameters and constants. */
    private static Map<String, Node> namedEntries(Node node) {
        Map<String, Node> entries = new LinkedHashMap<>();
        for (MappingNode entry : mappings(node)) {
            for (NodeTuple tuple : entry.getValue()) {
                if (tuple.getKeyNode() instanceof ScalarNode name) {
                    entries.put(name.getValue(), tuple.getValueNode());
                }
            }
        }
        return entries;
    }

    private static List<MappingNode> mappings(Node node) {
        List<MappingNode> mappings = new ArrayList<>();
        if (node instanceof SequenceNode sequence) {
            for (Node item : sequence.getValue()) {
                if (item instanceof MappingNode mapping) {
                    mappings.add(mapping);
                }
            }
        }
        return mappings;
    }

    private static Node compose(String document) {
        try {
            return new Yaml(new SafeConstructor(new LoaderOptions())).compose(new StringReader(document));
        } catch (MarkedYAMLException e) {
            int line = e.getProblemMark() == null ? 1 : e.getProblemMark().getLine() + 1;
            throw unparsed(line, e.getProblem() + ".");
        } catch (YAMLException e) {
            throw invalid("Failed to parse document. Error: " + e.getMessage());
        }
    }

    private static Node member(MappingNode mapping, String name) {
        if (mapping != null) {
            for (NodeTuple entry : mapping.getValue()) {
                if (name.equals(text(entry.getKeyNode()))) {
                    return entry.getValueNode();
                }
            }
        }
        return null;
    }

    private static String text(Node node) {
        return node instanceof ScalarNode scalar ? scalar.getValue() : null;
    }

    private static boolean isNull(Node node) {
        return node == null || Tag.NULL.equals(node.getTag());
    }

    private static int line(Node node) {
        return node.getStartMark().getLine() + 1;
    }

    private static AwsException unparsed(int line, String problem) {
        return invalid("Failed to parse document. Error: line " + line + ": " + problem);
    }

    private static AwsException invalid(String reason) {
        return ImageBuilderErrors.invalid("data", reason);
    }

    @SafeVarargs
    private static Set<String> union(Set<String>... sets) {
        Set<String> all = new HashSet<>();
        for (Set<String> set : sets) {
            all.addAll(set);
        }
        return Set.copyOf(all);
    }
}
