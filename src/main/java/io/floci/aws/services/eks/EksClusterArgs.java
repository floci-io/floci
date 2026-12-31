package io.floci.aws.services.eks;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ReservedTags;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Handles caller-supplied k3s arguments configured via reserved tags on cluster creation.
 * Supported components include kubelet, kube-apiserver, kube-controller-manager, and kube-scheduler.
 */
public final class EksClusterArgs {

    private static final Logger LOG = Logger.getLogger(EksClusterArgs.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    public enum Component {
        KUBELET("--kubelet-arg="),
        KUBE_APISERVER("--kube-apiserver-arg="),
        KUBE_CONTROLLER_MANAGER("--kube-controller-manager-arg="),
        KUBE_SCHEDULER("--kube-scheduler-arg="),
        KUBE_CLOUD_CONTROLLER_MANAGER("--kube-cloud-controller-manager-arg=");

        private final String flagPrefix;

        Component(String flagPrefix) {
            this.flagPrefix = flagPrefix;
        }

        public String flagPrefix() {
            return flagPrefix;
        }

        /** The component's name as k3s spells it, such as {@code kube-apiserver}. */
        public String componentName() {
            return flagPrefix.substring("--".length(), flagPrefix.length() - "-arg=".length());
        }
    }

    private record ComponentTagMapping(Component component, String name) {}

    private static final List<ComponentTagMapping> MAPPINGS = List.of(
            new ComponentTagMapping(Component.KUBELET, "kubelet"),
            new ComponentTagMapping(Component.KUBE_APISERVER, "kube-apiserver"),
            new ComponentTagMapping(Component.KUBE_APISERVER, "apiserver"),
            new ComponentTagMapping(Component.KUBE_CONTROLLER_MANAGER, "kube-controller-manager"),
            new ComponentTagMapping(Component.KUBE_CONTROLLER_MANAGER, "controller-manager"),
            new ComponentTagMapping(Component.KUBE_SCHEDULER, "kube-scheduler"),
            new ComponentTagMapping(Component.KUBE_SCHEDULER, "scheduler"),
            new ComponentTagMapping(Component.KUBE_CLOUD_CONTROLLER_MANAGER, "kube-cloud-controller-manager")
    );

    /**
     * Arguments Floci sets for kubelet to manage node identity, topology and node capacity budget.
     * Normalized without hyphens for case/hyphen-insensitive collision matching.
     */
    static final Set<String> FLOCI_MANAGED_KUBELET_FLAGS = Set.of(
            "providerid",
            "nodelabels",
            "systemreserved",
            "kubereserved",
            "evictionhard",
            "registerwithtaints"
    );

    /**
     * Arguments Floci sets for kube-apiserver for IAM token webhook authentication, access policy
     * authorization, IRSA signing, and audit logging. Normalized without hyphens.
     */
    static final Set<String> FLOCI_MANAGED_APISERVER_FLAGS = Set.of(
            "authenticationtokenwebhookconfigfile",
            "authenticationtokenwebhookversion",
            "authenticationtokenwebhookcachettl",
            "authorizationwebhookconfigfile",
            "authorizationwebhookversion",
            "serviceaccountissuer",
            "serviceaccountkeyfile",
            "serviceaccountsigningkeyfile",
            "auditpolicyfile",
            "auditlogpath",
            "auditlogmaxage",
            "auditlogmaxbackup",
            "auditlogmaxsize"
    );

    /**
     * Arguments Floci sets for kube-controller-manager: the key it signs Secret-backed service account tokens with,
     * which must be the one the API server checks them against. Normalized without hyphens.
     */
    static final Set<String> FLOCI_MANAGED_CONTROLLER_MANAGER_FLAGS = Set.of(
            "serviceaccountprivatekeyfile"
    );

    /** The arguments Floci manages for each component, which a cluster argument may not override. */
    private static final Map<Component, Set<String>> FLOCI_MANAGED_FLAGS = Map.of(
            Component.KUBELET, FLOCI_MANAGED_KUBELET_FLAGS,
            Component.KUBE_APISERVER, FLOCI_MANAGED_APISERVER_FLAGS,
            Component.KUBE_CONTROLLER_MANAGER, FLOCI_MANAGED_CONTROLLER_MANAGER_FLAGS
    );

    /**
     * Flags refused outright because they conflict with the k3s embedded SQLite (kine) engine
     * or bypass API server RBAC authorization: the authorizers, by mode or by a configuration
     * file, which would replace Floci's.
     */
    static final Set<String> REFUSED_APISERVER_FLAGS = Set.of(
            "storagebackend",
            "etcdservers",
            "authorizationmode",
            "authorizationconfig"
    );

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private EksClusterArgs() {
    }

    public static class CollisionException extends IllegalArgumentException {
        public CollisionException(String message) {
            super(message);
        }
    }

    /**
     * Parses and validates cluster arguments supplied in tags, returning a list of k3s argument flags.
     * Malformed entries log a warning and are skipped so the cluster still starts.
     * Collisions with Floci-managed arguments throw {@link CollisionException}.
     */
    public static List<String> parseAndValidateClusterArgs(Map<String, String> tags, String clusterName) {
        if (tags == null || tags.isEmpty()) {
            return Collections.emptyList();
        }

        List<String> result = new ArrayList<>();

        for (Map.Entry<String, String> entry : tags.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();

            if (key == null || !key.startsWith(ReservedTags.RESERVED_PREFIX)) {
                continue;
            }

            ParsedTag parsedTag = matchComponent(key);
            if (parsedTag == null) {
                continue;
            }

            try {
                List<String> rawFlags = extractRawFlags(parsedTag, key, value);
                for (String rawFlag : rawFlags) {
                    if (rawFlag == null || rawFlag.isBlank()) {
                        LOG.warnv("Malformed EKS cluster argument {0}={1} for cluster {2}: empty argument flag",
                                key, value, clusterName);
                        continue;
                    }
                    if (hasControlCharacters(rawFlag)) {
                        LOG.warnv("Malformed EKS cluster argument {0}={1} for cluster {2}: argument contains control characters",
                                key, value, clusterName);
                        continue;
                    }

                    String normalized = normalizeFlag(parsedTag.component(), rawFlag);
                    validateCollision(parsedTag.component(), normalized);
                    result.add(parsedTag.component().flagPrefix() + normalized);
                }
            } catch (CollisionException e) {
                // Collisions and refused arguments must be propagated to reject the request
                throw e;
            } catch (Exception e) {
                LOG.warnv("Malformed EKS cluster argument {0}={1} for cluster {2}: {3}",
                        key, value, clusterName, e.getMessage());
            }
        }

        return result;
    }

    /**
     * Validates a list of already-assembled server arguments to guarantee no Floci-managed or
     * refused argument collides.
     */
    public static void validateClusterArgs(List<String> serverArgs) {
        if (serverArgs == null || serverArgs.isEmpty()) {
            return;
        }
        for (String arg : serverArgs) {
            if (arg == null || arg.isBlank()) {
                continue;
            }
            for (Component component : Component.values()) {
                if (arg.startsWith(component.flagPrefix())) {
                    String flag = arg.substring(component.flagPrefix().length());
                    validateCollision(component, flag);
                    break;
                }
            }
        }
    }

    /** Whether {@code clusterArgs} set the kubelet's resolv-conf, the resolver file its pods get. */
    public static boolean setsKubeletResolvConf(List<String> clusterArgs) {
        if (clusterArgs == null) {
            return false;
        }
        String prefix = Component.KUBELET.flagPrefix();
        for (String arg : clusterArgs) {
            if (arg != null && arg.startsWith(prefix)
                    && "resolvconf".equals(normalizedFlagName(extractFlagName(arg.substring(prefix.length()))))) {
                return true;
            }
        }
        return false;
    }

    private record ParsedTag(Component component, TagKind kind, String prefixMatched) {}

    private enum TagKind {
        PREFIXED,
        SINGLE,
        PLURAL
    }

    static ParsedTag matchComponent(String key) {
        for (ComponentTagMapping m : MAPPINGS) {
            String prefix = ReservedTags.RESERVED_PREFIX + m.name() + "-arg:";
            if (key.startsWith(prefix)) {
                return new ParsedTag(m.component(), TagKind.PREFIXED, prefix);
            }
            String single = ReservedTags.RESERVED_PREFIX + m.name() + "-arg";
            if (key.equals(single)) {
                return new ParsedTag(m.component(), TagKind.SINGLE, single);
            }
            String plural = ReservedTags.RESERVED_PREFIX + m.name() + "-args";
            if (key.equals(plural)) {
                return new ParsedTag(m.component(), TagKind.PLURAL, plural);
            }
        }
        return null;
    }

    private static List<String> extractRawFlags(ParsedTag parsedTag, String key, String value) throws Exception {
        List<String> flags = new ArrayList<>();
        switch (parsedTag.kind()) {
            case PREFIXED -> {
                String flagSuffix = key.substring(parsedTag.prefixMatched().length()).trim();
                if (flagSuffix.isBlank()) {
                    if (value == null || value.isBlank()) {
                        throw new IllegalArgumentException("flag name is blank");
                    }
                    flags.add(value.trim());
                } else if (flagSuffix.contains("=")) {
                    flags.add(flagSuffix);
                } else if (value != null && !value.isBlank() && !"true".equalsIgnoreCase(value.trim())) {
                    flags.add(flagSuffix + "=" + value.trim());
                } else {
                    flags.add(flagSuffix);
                }
            }
            case SINGLE -> {
                if (value == null || value.isBlank()) {
                    throw new IllegalArgumentException("tag value is blank");
                }
                flags.add(value.trim());
            }
            case PLURAL -> {
                if (value == null || value.isBlank()) {
                    throw new IllegalArgumentException("tag value is blank");
                }
                String trimmedValue = value.trim();
                if (trimmedValue.startsWith("[")) {
                    List<String> list = MAPPER.readValue(trimmedValue, STRING_LIST_TYPE);
                    if (list != null) {
                        for (String item : list) {
                            if (item != null && !item.isBlank()) {
                                flags.add(item.trim());
                            }
                        }
                    }
                } else if (trimmedValue.contains("\n")) {
                    for (String line : trimmedValue.split("\n")) {
                        String lineTrimmed = line.trim();
                        if (!lineTrimmed.isBlank()) {
                            flags.add(lineTrimmed);
                        }
                    }
                } else if (trimmedValue.contains(",") && !trimmedValue.contains("=")) {
                    for (String item : trimmedValue.split(",")) {
                        String itemTrimmed = item.trim();
                        if (!itemTrimmed.isBlank()) {
                            flags.add(itemTrimmed);
                        }
                    }
                } else {
                    flags.add(trimmedValue);
                }
            }
        }
        return flags;
    }

    private static String normalizeFlag(Component component, String rawFlag) {
        String flag = rawFlag.trim();
        if (flag.startsWith(component.flagPrefix())) {
            flag = flag.substring(component.flagPrefix().length()).trim();
        }
        while (flag.startsWith("-")) {
            flag = flag.substring(1).trim();
        }
        return flag;
    }

    private static void validateCollision(Component component, String flag) {
        String rawName = extractFlagName(flag);
        String flagName = normalizedFlagName(rawName);

        if (FLOCI_MANAGED_FLAGS.getOrDefault(component, Set.of()).contains(flagName)) {
            throw new CollisionException("Cluster argument '" + rawName
                    + "' collides with Floci-managed " + component.componentName() + " argument. "
                    + "Floci manages this argument for cluster operation and it cannot be overridden.");
        }
        if (component == Component.KUBE_APISERVER && REFUSED_APISERVER_FLAGS.contains(flagName)) {
            throw new CollisionException("Cluster argument '" + rawName
                    + "' is refused outright and cannot be configured.");
        }
    }

    /** A flag name without its hyphens, lower-cased, so spellings that differ only in those match. */
    private static String normalizedFlagName(String flagName) {
        return flagName.replace("-", "").toLowerCase(Locale.ROOT);
    }

    private static String extractFlagName(String flag) {
        int eqIndex = flag.indexOf('=');
        String name = (eqIndex >= 0) ? flag.substring(0, eqIndex).trim() : flag.trim();
        while (name.startsWith("-")) {
            name = name.substring(1).trim();
        }
        while (name.endsWith("+") || name.endsWith("-")) {
            name = name.substring(0, name.length() - 1).trim();
        }
        return name;
    }

    private static boolean hasControlCharacters(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isISOControl(c) && c != '\t' && c != '\n' && c != '\r') {
                return true;
            }
        }
        return false;
    }
}
