package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * An AMP rules file, "the same format as a rules file in standalone Prometheus" (AMP user guide, Create a rules file),
 * as Cortex's ruler takes it: one rule group to a request. A file that is no mapping of {@code groups} to a list
 * answers the {@code ValidationException} AMP gives a file it cannot read ("Malformed rule group namespace.", as AMP
 * answered CreateRuleGroupsNamespace on AWS re:Post's "Creating prometheus rule group namespace results in
 * ValidationException in API but not console"); a group name given twice answers Prometheus's own message for it.
 * Everything within a group is left to Cortex, which checks each group as Prometheus does. A group's name, rules and
 * interval are read as Cortex reads them, merge keys applied ({@link CortexYaml#yamlV3Entries}).
 */
final class ApsRulesFile {

    static final String MALFORMED = "Malformed rule group namespace.";
    /** A file of no rule groups. */
    static final ApsRulesFile NONE = new ApsRulesFile(List.of());

    /**
     * A rule group: its name, the group as a YAML document of its own, its number of rules, and its evaluation
     * interval, or null when it sets none or one Prometheus would not read.
     */
    record Group(String name, String yaml, int rules, Duration interval) {
    }

    private final List<Group> groups;

    private ApsRulesFile(List<Group> groups) {
        this.groups = List.copyOf(groups);
    }

    static ApsRulesFile parse(byte[] file) {
        Node root;
        try {
            root = CortexYaml.compose(file);
        } catch (IllegalArgumentException e) {
            throw malformed();
        }
        if (root == null || root instanceof MappingNode empty && empty.getValue().isEmpty()) {
            return NONE;
        }
        if (!(root instanceof MappingNode mapping)) {
            throw malformed();
        }
        // Prometheus reads the file strictly: groups is its one member, given once.
        if (mapping.getValue().size() != 1 || !(mapping.getValue().get(0).getKeyNode() instanceof ScalarNode key)
                || !"groups".equals(key.getValue())) {
            throw malformed();
        }
        Node listed = mapping.getValue().get(0).getValueNode();
        if (CortexYaml.isNull(listed)) {
            return NONE;
        }
        if (!(listed instanceof SequenceNode sequence)) {
            throw malformed();
        }
        List<Group> groups = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Node group : sequence.getValue()) {
            if (!(group instanceof MappingNode members)) {
                throw malformed();
            }
            // The group as Cortex's ruler reads it, a setting a merge key gives included; one it refuses, a key set
            // twice among them, is read as written, and Cortex refuses it with its own reason.
            MappingNode read = CortexYaml.yamlV3Entries(members)
                    .map(entries -> new MappingNode(Tag.MAP, entries, DumperOptions.FlowStyle.BLOCK)).orElse(members);
            String name = CortexYaml.scalar(read, "name");
            if (name != null && !names.add(name)) {
                // Prometheus's rulefmt, which Cortex's ruler reads a file with, words it so.
                throw new AwsException("ValidationException", "groupname: \"" + name + "\" is repeated in the same file",
                        400);
            }
            Node rules = CortexYaml.member(read, "rules");
            groups.add(new Group(name, CortexYaml.serialize(group),
                    rules instanceof SequenceNode list ? list.getValue().size() : 0,
                    PrometheusUnits.duration(CortexYaml.scalar(read, "interval"))));
        }
        return new ApsRulesFile(groups);
    }

    /** The file's rule groups, in its order. */
    List<Group> groups() {
        return groups;
    }

    /** The rules of every group. */
    int rules() {
        return groups.stream().mapToInt(Group::rules).sum();
    }


    private static AwsException malformed() {
        return new AwsException("ValidationException", MALFORMED, 400);
    }
}
