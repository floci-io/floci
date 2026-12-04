package io.floci.aws.core.common.tls;

/**
 * A Floci data plane that owns hostnames outside the emulator's endpoint suffixes and routes them
 * by the HTTP Host header. The TLS proxy consults these before letting a load balancer's
 * sole-listener fallback claim an otherwise unknown SNI server name.
 *
 * <p>Implementations must answer quickly for a lower-cased hostname without a port. The answer is
 * read for every TLS connection that no endpoint or load balancer explicitly names.
 */
public interface ServerNameClaimSource {

    /** Whether this data plane has {@code hostname} registered for Host-header routing. */
    boolean claims(String hostname);
}
