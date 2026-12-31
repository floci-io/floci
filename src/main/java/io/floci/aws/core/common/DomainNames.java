package io.floci.aws.core.common;

/** Relations between domain names. */
public final class DomainNames {

    private DomainNames() {
    }

    /**
     * Whether {@code name} is {@code domain} itself or one of its subdomains. The names are compared
     * as given, so a caller that wants a case-insensitive match passes both in one case.
     */
    public static boolean isWithin(String name, String domain) {
        return name.equals(domain) || name.endsWith("." + domain);
    }

    /** {@code name} without the final dot of an absolute name. */
    public static String withoutTrailingDot(String name) {
        return name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
    }

    /**
     * Whether a certificate for {@code certified} covers {@code host}: a wildcard stands for one label. The names are
     * compared as given, as in {@link #isWithin}.
     */
    public static boolean isCertifiedBy(String host, String certified) {
        return host.equals(certified) || certified.startsWith("*.")
                && host.indexOf('.') > 0 && host.substring(host.indexOf('.')).equals(certified.substring(1));
    }

    /** Folds the ASCII letters defined by DNS case comparison, preserving every other character. */
    public static String asciiLowerCase(String name) {
        char[] folded = null;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                if (folded == null) {
                    folded = name.toCharArray();
                }
                folded[i] = (char) (c + ('a' - 'A'));
            }
        }
        return folded == null ? name : new String(folded);
    }

    /** Whether the name matches a configured suffix on a label boundary, ignoring ASCII case. */
    public static boolean isWithinAnyIgnoreCase(String name, Iterable<String> suffixes) {
        String lowerName = asciiLowerCase(name);
        for (String suffix : suffixes) {
            if (isWithin(lowerName, asciiLowerCase(suffix))) {
                return true;
            }
        }
        return false;
    }
}
