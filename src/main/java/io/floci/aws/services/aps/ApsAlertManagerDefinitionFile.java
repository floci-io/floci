package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ServicePrincipalKeys;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;

/**
 * An AMP alert manager definition, its {@code alertmanager_config} and {@code template_files} as Cortex's
 * {@code POST /api/v1/alerts} takes them (AMP user guide, Create an alert manager configuration), made into the one
 * Floci hands Cortex.
 *
 * <p>AMP's own rules for the file are checked here: "The only receiver currently supported is Amazon Simple
 * Notification Service (Amazon SNS). If you have other types of receivers listed in the configuration, it will be
 * rejected"; an SNS receiver may not set {@code api_url} ("Amazon Managed Service for Prometheus sets the api_url for
 * you, so this property is not allowed") nor {@code http_config}; and "SigV4 settings are required to have a Region
 * property" (AMP user guide, Configure alert manager to send messages to your Amazon SNS topic). Anything else is left
 * to Cortex, which checks the file as Alertmanager does, so a file Floci cannot read goes to Cortex unchanged and is
 * refused with Cortex's reason.
 *
 * <p>As AMP sets {@code api_url}, Floci sets it to its own endpoint, so notifications are published to Floci's SNS.
 * AMP publishes as its service principal, which the topic's access policy has to allow for the workspace ("Giving
 * Amazon Managed Service for Prometheus permission to send alert messages to your Amazon SNS topic"), so every receiver
 * signs with the workspace's service key ({@link ServicePrincipalKeys}), which IAM decides as {@code aps.amazonaws.com}
 * acting for the workspace, by the topic's policy alone.
 */
final class ApsAlertManagerDefinitionFile {

    /** The receiver members AMP accepts: a name and SNS topics. */
    private static final Set<String> RECEIVER_MEMBERS = Set.of("name", "sns_configs");
    /** The SigV4 members that would have Alertmanager find credentials of its own. */
    private static final Set<String> CREDENTIAL_SOURCES = Set.of("access_key", "secret_key", "profile", "role_arn");

    private ApsAlertManagerDefinitionFile() {
    }

    /**
     * What AMP's quotas count in a definition: its inhibition rules and the nodes of its routing tree, the top
     * {@code route} and every route under it. Counting stops past {@code most} nodes, so a tree that aliases a route
     * into itself is counted as past the quota rather than without end.
     */
    record Size(long inhibitionRules, long routeNodes) {
    }

    /**
     * The definition's {@link Size}; none for one Floci cannot read, which Cortex refuses with its own reason. The
     * configuration and each route are read as Alertmanager reads them (gopkg.in/yaml.v2, as Prometheus's own
     * configuration), merge keys applied ({@link CortexYaml#applyMerges}) to this copy, not to the definition sent on.
     *
     * @param most the most route nodes worth counting
     */
    static Size size(byte[] file, long most) {
        MappingNode alertmanager = alertmanagerConfig(file);
        if (alertmanager == null) {
            return new Size(0, 0);
        }
        CortexYaml.applyMerges(alertmanager);
        long inhibitionRules = CortexYaml.member(alertmanager, "inhibit_rules") instanceof SequenceNode rules
                ? rules.getValue().size() : 0;
        long routeNodes = 0;
        Deque<Node> routes = new ArrayDeque<>();
        if (CortexYaml.member(alertmanager, "route") instanceof Node route) {
            routes.push(route);
        }
        while (!routes.isEmpty() && routeNodes <= most) {
            if (routes.pop() instanceof MappingNode route) {
                routeNodes++;
                CortexYaml.applyMerges(route);
                if (CortexYaml.member(route, "routes") instanceof SequenceNode children) {
                    children.getValue().forEach(routes::push);
                }
            }
        }
        return new Size(inhibitionRules, routeNodes);
    }

    /** The Alertmanager configuration a definition holds as its {@code alertmanager_config} text, or null. */
    private static MappingNode alertmanagerConfig(byte[] file) {
        try {
            return CortexYaml.compose(file) instanceof MappingNode definition
                    && CortexYaml.member(definition, "alertmanager_config") instanceof ScalarNode text
                    && CortexYaml.compose(text.getValue()) instanceof MappingNode alertmanager ? alertmanager : null;
        } catch (IllegalArgumentException ignored) {
            // Not YAML, which Cortex refuses with its own reason.
            return null;
        }
    }

    /**
     * The definition as Cortex is to have it, every SNS receiver publishing to {@code snsEndpoint}.
     *
     * @param file          the definition as the client sent it
     * @param snsEndpoint   Floci's endpoint as Cortex reaches it
     * @param workspaceKey  the key standing for AMP acting for the workspace, which every receiver signs with
     * @throws AwsException {@code ValidationException} for a receiver AMP does not accept
     */
    static String forCortex(byte[] file, String snsEndpoint, ServicePrincipalKeys.Key workspaceKey) {
        Node root;
        try {
            root = CortexYaml.compose(file);
        } catch (IllegalArgumentException ignored) {
            // Not YAML, which Cortex refuses with its own reason.
            return new String(file, StandardCharsets.UTF_8);
        }
        if (!(root instanceof MappingNode definition)) {
            return new String(file, StandardCharsets.UTF_8);
        }
        NodeTuple config = CortexYaml.tuple(definition, "alertmanager_config");
        if (config == null || !(config.getValueNode() instanceof ScalarNode text)) {
            return CortexYaml.serialize(definition);
        }
        Node parsed;
        try {
            parsed = CortexYaml.compose(text.getValue());
        } catch (IllegalArgumentException ignored) {
            // An Alertmanager configuration that is not YAML, which Cortex refuses with its own reason.
            return CortexYaml.serialize(definition);
        }
        if (parsed instanceof MappingNode alertmanager
                && CortexYaml.tuple(alertmanager, "receivers") instanceof NodeTuple receiversEntry
                && receiversEntry.getValueNode() instanceof SequenceNode receivers) {
            List<Node> published = new ArrayList<>();
            for (Node receiver : receivers.getValue()) {
                published.add(receiver instanceof MappingNode members
                        ? publishToFloci(members, snsEndpoint, workspaceKey) : receiver);
            }
            MappingNode forCortex = copy(alertmanager, receiversEntry, copy(receivers, published));
            replace(definition, config, new ScalarNode(Tag.STR, CortexYaml.serialize(forCortex), null, null,
                    DumperOptions.ScalarStyle.LITERAL));
        }
        return CortexYaml.serialize(definition);
    }

    /**
     * The receiver with its SNS configurations pointed at Floci. Every node on the way to a configuration's signing
     * settings is a copy, and the definition's own nodes are left as they are: a YAML alias is the very node its anchor
     * names, so writing the workspace's key into a node the definition also aliases elsewhere, as a route's
     * {@code match} can alias a receiver's {@code sigv4}, would put the key there too, where Alertmanager does not mask
     * it.
     */
    private static Node publishToFloci(MappingNode receiver, String snsEndpoint,
                                       ServicePrincipalKeys.Key workspaceKey) {
        String name = CortexYaml.member(receiver, "name") instanceof ScalarNode scalar ? scalar.getValue() : "";
        for (NodeTuple entry : receiver.getValue()) {
            String key = entry.getKeyNode() instanceof ScalarNode scalar ? scalar.getValue() : "";
            if (!RECEIVER_MEMBERS.contains(key)) {
                throw invalid("Receiver " + name + " sets " + key + "; the only receiver supported is Amazon SNS,"
                        + " in sns_configs.");
            }
        }
        NodeTuple topicsEntry = CortexYaml.tuple(receiver, "sns_configs");
        if (topicsEntry == null || !(topicsEntry.getValueNode() instanceof SequenceNode topics)) {
            return receiver;
        }
        List<Node> published = new ArrayList<>();
        for (Node topic : topics.getValue()) {
            published.add(topic instanceof MappingNode sns ? publishToFloci(name, sns, snsEndpoint, workspaceKey)
                    : topic);
        }
        return copy(receiver, topicsEntry, copy(topics, published));
    }

    /** A copy of the SNS configuration {@code sns}, publishing to {@code snsEndpoint} signed with the workspace's key. */
    private static MappingNode publishToFloci(String name, MappingNode sns, String snsEndpoint,
                                              ServicePrincipalKeys.Key workspaceKey) {
        if (CortexYaml.member(sns, "api_url") != null) {
            throw invalid("Receiver " + name + " sets api_url in sns_configs, which Amazon Managed Service for"
                    + " Prometheus sets.");
        }
        if (CortexYaml.member(sns, "http_config") != null) {
            throw invalid("Receiver " + name + " sets http_config in sns_configs, which is not supported.");
        }
        NodeTuple signing = CortexYaml.tuple(sns, "sigv4");
        if (signing == null || !(signing.getValueNode() instanceof MappingNode sigv4)
                || CortexYaml.isNull(CortexYaml.member(sigv4, "region"))) {
            throw invalid("Receiver " + name + " sets no sigv4 region in sns_configs; SigV4 settings are"
                    + " required to have a Region property.");
        }
        List<NodeTuple> credentials = new ArrayList<>(sigv4.getValue());
        credentials.removeIf(entry -> entry.getKeyNode() instanceof ScalarNode key
                && CREDENTIAL_SOURCES.contains(key.getValue()));
        credentials.add(entry("access_key", workspaceKey.accessKeyId()));
        credentials.add(entry("secret_key", workspaceKey.secretAccessKey()));
        MappingNode published = copy(sns, signing, new MappingNode(sigv4.getTag(), credentials,
                sigv4.getFlowStyle()));
        published.getValue().add(entry("api_url", snsEndpoint));
        return published;
    }

    /** A copy of {@code mapping} whose {@code entry} holds {@code value}; {@code mapping} is left as it is. */
    private static MappingNode copy(MappingNode mapping, NodeTuple entry, Node value) {
        List<NodeTuple> entries = new ArrayList<>(mapping.getValue());
        entries.set(entries.indexOf(entry), new NodeTuple(entry.getKeyNode(), value));
        return new MappingNode(mapping.getTag(), entries, mapping.getFlowStyle());
    }

    private static SequenceNode copy(SequenceNode sequence, List<Node> items) {
        return new SequenceNode(sequence.getTag(), items, sequence.getFlowStyle());
    }

    private static void replace(MappingNode mapping, NodeTuple entry, Node value) {
        List<NodeTuple> entries = mapping.getValue();
        entries.set(entries.indexOf(entry), new NodeTuple(entry.getKeyNode(), value));
    }

    private static NodeTuple entry(String key, String value) {
        return new NodeTuple(scalar(key), scalar(value));
    }

    private static ScalarNode scalar(String value) {
        return new ScalarNode(Tag.STR, value, null, null, DumperOptions.ScalarStyle.PLAIN);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
