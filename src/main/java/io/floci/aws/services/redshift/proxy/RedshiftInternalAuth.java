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
     * An internal connection of the Data API. A retained session keeps one connection for requests the same identity
     * may sign with different credentials, such as a renewed role session, so the access key follows the request.
     */
    public static final class DataApiConnection {

        private volatile String callerAccessKeyId;

        /**
         * @param callerAccessKeyId the access key of the IAM identity the connection runs as; null when the request
         *                          named its database user or a secret, or an AWS service made it
         */
        public DataApiConnection(String callerAccessKeyId) {
            this.callerAccessKeyId = callerAccessKeyId;
        }

        public String callerAccessKeyId() {
            return callerAccessKeyId;
        }

        /**
         * Takes the access key that signed the next request on this connection, which its owner made. A connection
         * that runs as no IAM identity stays so, whoever signs.
         */
        public void signedWith(String accessKeyId) {
            if (callerAccessKeyId != null && accessKeyId != null) {
                callerAccessKeyId = accessKeyId;
            }
        }
    }

    private RedshiftInternalAuth() {
    }

    /**
     * Issues a single-use token identifying an internal Data API connection.
     * The returned value is formatted as the PostgreSQL {@code application_name}.
     */
    public static String issueDataApiToken() {
        return issueDataApiToken(new DataApiConnection(null));
    }

    /** @param connection what the proxy reads the identity of the connection from, for as long as it is open */
    public static String issueDataApiToken(DataApiConnection connection) {
        cleanExpiredTickets();
        String ticket = UUID.randomUUID().toString();
        ACTIVE_TICKETS.put(ticket, new Ticket(System.currentTimeMillis() + TICKET_EXPIRY_MILLIS, connection));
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
