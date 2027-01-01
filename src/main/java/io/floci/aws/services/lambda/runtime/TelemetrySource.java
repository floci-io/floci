package io.floci.aws.services.lambda.runtime;

import java.util.Set;
import java.util.function.Supplier;

/**
 * What the Telemetry API reports about an execution environment, and where the environment can be reached.
 *
 * @param containerAddresses the addresses of the function's own container, asked for at most once and off the event
 *                           loop. Telemetry goes to one of these and nowhere else, whatever a subscription says
 */
public record TelemetrySource(String functionName, String functionVersion, int memorySizeMb, boolean provisioned,
                              boolean jsonLogs, Supplier<Set<String>> containerAddresses) {

    /** The names an extension uses for its own environment, both in a subscription and to bind its listener. */
    public static final String SANDBOX_DOMAIN = "sandbox.localdomain";
    public static final String SANDBOX_HOST = "sandbox";

    public TelemetrySource {
        functionVersion = functionVersion != null ? functionVersion : "$LATEST";
    }

    String initializationType() {
        return provisioned ? "provisioned-concurrency" : "on-demand";
    }
}
