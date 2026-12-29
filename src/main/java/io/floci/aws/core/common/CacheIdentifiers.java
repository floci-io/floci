package io.floci.aws.core.common;

import java.util.regex.Pattern;

/** The rule ElastiCache and MemoryDB have for the names of their groups, and how they refuse a name that breaks it. */
public final class CacheIdentifiers {

    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z][a-zA-Z0-9]*(-[a-zA-Z0-9]+)*");

    private CacheIdentifiers() {
    }

    public static boolean isValid(String name) {
        return IDENTIFIER.matcher(name).matches();
    }

    public static String refusal(String parameter) {
        return "The parameter " + parameter + " is not a valid identifier. Identifiers must begin with a letter; must "
                + "contain only ASCII letters, digits, and hyphens; and must not end with a hyphen or contain two "
                + "consecutive hyphens.";
    }
}
