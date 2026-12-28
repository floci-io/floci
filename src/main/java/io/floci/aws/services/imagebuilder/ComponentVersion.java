package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.AwsException;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code major.minor.patch} version in a component's ARN. A node may be {@code x} in an ARN that names the latest
 * version, provided every node after it is one too.
 *
 * @param text the version as written, which an ARN keeps: {@code 01.02.003} stays so
 */
record ComponentVersion(String text, Integer major, Integer minor, Integer patch) {

    private static final Pattern NODES = Pattern.compile("([0-9]+|x)\\.([0-9]+|x)\\.([0-9]+|x)");
    private static final int MAX_NODE = 1073741823;

    /** The version of a new component, which names every node. */
    static ComponentVersion semantic(String value) {
        if (!value.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) {
            throw ImageBuilderErrors.invalid("semanticVersion",
                    "semanticVersion must match pattern ^[0-9]+\\.[0-9]+\\.[0-9]+$");
        }
        return read(value, ImageBuilderErrors.invalid("semanticVersion",
                "The supplied semantic version does not follow the required format."));
    }

    /** The version in an ARN given as {@code parameter}, wildcards allowed at its end. */
    static ComponentVersion inArn(String value, String parameter) {
        AwsException invalid = ImageBuilderErrors.invalid(parameter,
                "The supplied Arn does not contain a valid version.");
        ComponentVersion version = read(value, invalid);
        if (version.major == null && version.minor != null || version.minor == null && version.patch != null) {
            throw invalid;
        }
        return version;
    }

    private static ComponentVersion read(String value, AwsException invalid) {
        Matcher nodes = NODES.matcher(value);
        if (!nodes.matches()) {
            throw invalid;
        }
        return new ComponentVersion(value, node(nodes.group(1), invalid), node(nodes.group(2), invalid),
                node(nodes.group(3), invalid));
    }

    private static Integer node(String text, AwsException invalid) {
        if ("x".equals(text)) {
            return null;
        }
        String digits = text.replaceFirst("^0+(?=.)", "");
        if (digits.length() > 10 || Long.parseLong(digits) > MAX_NODE) {
            throw invalid;
        }
        return Integer.valueOf(digits);
    }

    boolean isWildcard() {
        return patch == null;
    }

    /** Whether {@code other} is this version, however its zeros are written. Such versions share build numbers. */
    boolean sameNumbers(ComponentVersion other) {
        return major.equals(other.major) && minor.equals(other.minor) && patch.equals(other.patch);
    }

    /** Whether this version, taken from a request's ARN, names {@code stored}. */
    boolean names(ComponentVersion stored) {
        if (!isWildcard()) {
            return text.equals(stored.text);
        }
        return (major == null || major.equals(stored.major)) && (minor == null || minor.equals(stored.minor));
    }
}
