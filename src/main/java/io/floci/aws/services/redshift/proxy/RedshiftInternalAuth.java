package io.floci.aws.services.redshift.proxy;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry for short-lived, single-use authentication tokens used to identify internal
 * connections originating from trusted Floci services (such as Redshift Data API) through the proxy.
 */
public final class RedshiftInternalAuth {

    private static final String DATA_API_PREFIX = "floci-redshift-data:";
    private static final long TICKET_EXPIRY_MILLIS = 30_000L;
    private static final Map<String, Ticket> ACTIVE_TICKETS = new ConcurrentHashMap<>();

    private record Ticket(long expiry, DataApiConnection connection) {
    }

    /**
     * An internal connection of the Data API.
     *
     * @param callerAccessKeyId the access key of the IAM identity the statement runs as; null when the request named
     *                          its database user or a secret, or an AWS service made it
     */
    public record DataApiConnection(String callerAccessKeyId) {
    }

    private RedshiftInternalAuth() {
    }

    /**
     * Issues a single-use token identifying an internal Data API connection.
     * The returned value is formatted as the PostgreSQL {@code application_name}.
     */
    public static String issueDataApiToken() {
        return issueDataApiToken(null);
    }

    /** @param callerAccessKeyId see {@link DataApiConnection#callerAccessKeyId()} */
    public static String issueDataApiToken(String callerAccessKeyId) {
        cleanExpiredTickets();
        String ticket = UUID.randomUUID().toString();
        ACTIVE_TICKETS.put(ticket, new Ticket(System.currentTimeMillis() + TICKET_EXPIRY_MILLIS,
                new DataApiConnection(callerAccessKeyId)));
        return DATA_API_PREFIX + ticket;
    }

    /**
     * Validates and consumes a single-use token from the connection's startup parameters.
     * Returns the connection only if the token matches a valid registered ticket that has not expired.
     */
    public static Optional<DataApiConnection> consumeDataApiToken(String applicationName) {
        if (applicationName == null || !applicationName.startsWith(DATA_API_PREFIX)) {
            return Optional.empty();
        }
        String ticket = applicationName.substring(DATA_API_PREFIX.length());
        return Optional.ofNullable(ACTIVE_TICKETS.remove(ticket))
                .filter(found -> found.expiry() >= System.currentTimeMillis())
                .map(Ticket::connection);
    }

    private static void cleanExpiredTickets() {
        long now = System.currentTimeMillis();
        ACTIVE_TICKETS.entrySet().removeIf(entry -> entry.getValue().expiry() < now);
    }
}
