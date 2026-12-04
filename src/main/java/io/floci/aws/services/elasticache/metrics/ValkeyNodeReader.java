package io.floci.aws.services.elasticache.metrics;

import io.floci.aws.services.elasticache.container.ValkeyClusterFormation.RespClient;
import io.floci.aws.services.elasticache.container.ValkeyClusterFormation.RespError;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetrics.CommandClass;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads a Valkey server's {@code INFO everything} over a connection of its own, and classifies each command its
 * {@code cmdstat_} properties name, as the metrics reference's {@code valkey.command.type} and
 * {@code valkey.command.category} do.
 *
 * <p>The type is "Whether the command reads or writes data": {@code write} for a command {@code COMMAND INFO} flags
 * {@code write}, {@code read} for one it flags {@code readonly}, and none for the rest, as "commands such as PING,
 * SUBSCRIBE, and MULTI are emitted without it". The category is "The data type or the functional area that the command
 * belongs to", the group {@code COMMAND DOCS} gives it, written without its hyphen as the page writes the values
 * ({@code sorted-set} is {@code sortedset}). A server version classifies a command the same way every time, so each
 * class is asked once per version.
 */
class ValkeyNodeReader {

    private static final int TIMEOUT_MILLIS = 5_000;
    private static final String COMMAND_STATS = "cmdstat_";

    /** A reading: the server's INFO, and the class of each command it reports, by its {@code cmdstat_} name. */
    record Reading(ValkeyInfo info, Map<String, CommandClass> commands) {
    }

    private final Map<String, CommandClass> classes = new ConcurrentHashMap<>();

    /** Reads the server at {@code host}:{@code port}, signed in with {@code credentials} unless they are empty. */
    Reading read(String host, int port, List<String> credentials) throws IOException {
        try (RespClient client = new RespClient(host, port, TIMEOUT_MILLIS)) {
            if (!credentials.isEmpty()) {
                client.call("AUTH", credentials.get(0), credentials.get(1));
            }
            ValkeyInfo info = ValkeyInfo.parse(String.valueOf(client.call("INFO", "everything")));
            String version = info.field("valkey_version") != null ? info.field("valkey_version")
                    : info.field("redis_version");
            Map<String, CommandClass> commands = new HashMap<>();
            for (String field : info.fields().keySet()) {
                if (field.startsWith(COMMAND_STATS) && field.length() > COMMAND_STATS.length()) {
                    String command = field.substring(COMMAND_STATS.length());
                    String key = version + " " + command;
                    CommandClass known = classes.get(key);
                    if (known == null) {
                        known = classify(client, command);
                        classes.put(key, known);
                    }
                    commands.put(command, known);
                }
            }
            return new Reading(info, commands);
        }
    }

    private static CommandClass classify(RespClient client, String command) throws IOException {
        String type = null;
        String category = null;
        try {
            if (client.call("COMMAND", "INFO", command) instanceof List<?> entries && !entries.isEmpty()
                    && entries.getFirst() instanceof List<?> entry && entry.size() > 2
                    && entry.get(2) instanceof List<?> flags) {
                type = flags.contains("write") ? "write" : flags.contains("readonly") ? "read" : null;
            }
            // RESP2 gives the docs as [name, [field, value, ...]].
            if (client.call("COMMAND", "DOCS", command) instanceof List<?> docs && docs.size() > 1
                    && docs.get(1) instanceof List<?> fields) {
                for (int i = 0; i + 1 < fields.size(); i += 2) {
                    if ("group".equals(fields.get(i)) && fields.get(i + 1) instanceof String group) {
                        category = group.replace("-", "");
                    }
                }
            }
        } catch (RespError ignored) {
            // Safe to drop: a server that cannot describe the command leaves it unclassified, as the reference emits
            // a command whose type or category it cannot give without that attribute.
        }
        return new CommandClass(type, category);
    }
}
