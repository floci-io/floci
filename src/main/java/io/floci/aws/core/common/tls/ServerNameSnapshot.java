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

    private record State(Set<String> exactHostnames, Set<String> wildcardSuffixes) { }

    private volatile State state = new State(Set.of(), Set.of());

    public void replace(Collection<String> exact, Collection<String> wildcardSuffixes) {
        state = new State(lowerCopy(exact), lowerCopy(wildcardSuffixes));
    }

    public void clear() {
        state = new State(Set.of(), Set.of());
    }

    public boolean claims(String hostname) {
        if (hostname == null) {
            return false;
        }
        State snapshot = state;
        String name = hostname.toLowerCase(Locale.ROOT);
        if (snapshot.exactHostnames().contains(name)) {
            return true;
        }
        int firstDot = name.indexOf('.');
        return firstDot > 0 && snapshot.wildcardSuffixes().contains(name.substring(firstDot));
    }

    private static Set<String> lowerCopy(Collection<String> hostnames) {
        return hostnames.stream()
                .filter(name -> name != null && !name.isBlank())
                .map(name -> name.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }


}
