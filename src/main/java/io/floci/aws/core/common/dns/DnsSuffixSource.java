package io.floci.aws.core.common.dns;

import java.util.List;

/**
 * Further domain suffixes {@link EmbeddedDnsServer} answers with Floci's own address, beyond its
 * built-in ones, {@code floci.hostname} and the configured extra suffixes. Each suffix covers the
 * name itself and every subdomain at any depth. Implemented by an emulator that intercepts a
 * provider's real endpoint names, so the DNS server stays independent of it: it discovers
 * implementations through CDI rather than importing one.
 *
 * <p>Read once when the DNS server starts and when the TLS proxy collects Floci's endpoint names.
 */
public interface DnsSuffixSource {

    /** The suffixes, in the order they should be listed; empty when this source contributes none. */
    List<String> suffixes();
}
