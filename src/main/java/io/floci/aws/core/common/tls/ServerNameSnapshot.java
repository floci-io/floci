package io.floci.aws.core.common.tls;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Immutable hostname claims published outside the TLS proxy's event loop. Exact names use a set
 * lookup; wildcard suffixes use the single-label wildcard rule shared by TLS and CloudFront.
 */
public final class ServerNameSnapshot {

    private volatile Set<String> exactHostnames = Set.of();
    private volatile Set<String> wildcardSuffixes = Set.of();

    public void replace(Collection<String> exact, Collection<String> wildcardSuffixes) {
        exactHostnames = lowerCopy(exact);
        this.wildcardSuffixes = lowerCopy(wildcardSuffixes);
    }

    public void clear() {
        exactHostnames = Set.of();
        wildcardSuffixes = Set.of();
    }

    public boolean claims(String hostname) {
        if (hostname == null) {
            return false;
        }
        String name = hostname.toLowerCase(Locale.ROOT);
        if (exactHostnames.contains(name)) {
            return true;
        }
        int firstDot = name.indexOf('.');
        return firstDot > 0 && wildcardSuffixes.contains(name.substring(firstDot));
    }

    private static Set<String> lowerCopy(Collection<String> hostnames) {
        return hostnames.stream()
                .filter(name -> name != null && !name.isBlank())
                .map(name -> name.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }


}
