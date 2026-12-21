package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.IdentityHashMap;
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
 * <p>As AMP sets {@code api_url}, Floci sets it to its own endpoint, so notifications are published to Floci's SNS,
 * signed with the access key Floci reads as the workspace's account, whatever topic a receiver names: a topic in
 * another account is published to as that account's SNS lets the workspace's account. AMP publishes as its service
 * principal, which the topic's policy allows; Floci has no such caller yet.
 */
final class ApsAlertManagerDefinitionFile {

    private static final String SECRET_KEY = "test";
    /** The receiver members AMP accepts: a name and SNS topics. */
    private static final Set<String> RECEIVER_MEMBERS = Set.of("name", "sns_configs");
    /** The SigV4 members that would have Alertmanager find credentials of its own. */
    private static final Set<String> CREDENTIAL_SOURCES = Set.of("access_key", "secret_key", "profile", "role_arn");

    private ApsAlertManagerDefinitionFile() {
    }

    /**
     * The definition as Cortex is to have it, every SNS receiver publishing to {@code snsEndpoint}.
     *
     * @param file          the definition as the client sent it
     * @param snsEndpoint   Floci's endpoint as Cortex reaches it
     * @param accountId     the workspace's account, which every receiver publishes as
     * @throws AwsException {@code ValidationException} for a receiver AMP does not accept
     */
    static String forCortex(byte[] file, String snsEndpoint, String accountId) {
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
                && CortexYaml.member(alertmanager, "receivers") instanceof SequenceNode receivers) {
            Set<Node> rewritten = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Node receiver : receivers.getValue()) {
                if (receiver instanceof MappingNode members) {
                    publishToFloci(members, snsEndpoint, accountId, rewritten);
                }
            }
            replace(definition, config, new ScalarNode(Tag.STR, CortexYaml.serialize(alertmanager), null, null,
                    DumperOptions.ScalarStyle.LITERAL));
        }
        return CortexYaml.serialize(definition);
    }

    /**
     * Points the receiver's SNS configurations at Floci. A YAML alias is the very node its anchor names, so a
     * configuration receivers share is checked and rewritten once, in {@code rewritten}.
     */
    private static void publishToFloci(MappingNode receiver, String snsEndpoint, String accountId,
                                       Set<Node> rewritten) {
        String name = CortexYaml.member(receiver, "name") instanceof ScalarNode scalar ? scalar.getValue() : "";
        for (NodeTuple entry : receiver.getValue()) {
            String key = entry.getKeyNode() instanceof ScalarNode scalar ? scalar.getValue() : "";
            if (!RECEIVER_MEMBERS.contains(key)) {
                throw invalid("Receiver " + name + " sets " + key + "; the only receiver supported is Amazon SNS,"
                        + " in sns_configs.");
            }
        }
        if (!(CortexYaml.member(receiver, "sns_configs") instanceof SequenceNode topics)) {
            return;
        }
        for (Node topic : topics.getValue()) {
            if (!(topic instanceof MappingNode sns) || !rewritten.add(sns)) {
                continue;
            }
            if (CortexYaml.member(sns, "api_url") != null) {
                throw invalid("Receiver " + name + " sets api_url in sns_configs, which Amazon Managed Service for"
                        + " Prometheus sets.");
            }
            if (CortexYaml.member(sns, "http_config") != null) {
                throw invalid("Receiver " + name + " sets http_config in sns_configs, which is not supported.");
            }
            if (!(CortexYaml.member(sns, "sigv4") instanceof MappingNode sigv4)
                    || CortexYaml.isNull(CortexYaml.member(sigv4, "region"))) {
                throw invalid("Receiver " + name + " sets no sigv4 region in sns_configs; SigV4 settings are"
                        + " required to have a Region property.");
            }
            sigv4.getValue().removeIf(entry -> entry.getKeyNode() instanceof ScalarNode key
                    && CREDENTIAL_SOURCES.contains(key.getValue()));
            sigv4.getValue().add(entry("access_key", accountId));
            sigv4.getValue().add(entry("secret_key", SECRET_KEY));
            sns.getValue().add(entry("api_url", snsEndpoint));
        }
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
