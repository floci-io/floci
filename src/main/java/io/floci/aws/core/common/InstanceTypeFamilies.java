package io.floci.aws.core.common;

import java.util.regex.Pattern;

/**
 * The family of an instance type, the part before its size ({@code g5} for {@code g5.xlarge}), and
 * which families carry an accelerator on AWS: g (g4dn, g5, g5g, g6e...), gr (gr6), p (p3, p4d, p5,
 * p6-b200...), inf (Inferentia) and trn (Trainium). EC2 and SageMaker name the same families,
 * SageMaker behind its {@code ml.} prefix, so both ask this class.
 *
 * <p>The accelerated families are used only to decide whether a type missing from a service's
 * GPU table must be refused rather than run on CPU: a caller naming an unlisted {@code g5} size
 * clearly wanted a GPU, and silently running without it would produce a result that looks
 * legitimate (a SageMaker job reporting Completed with its artifact). Never used to infer a
 * count; counts vary within a family, which is why each service keeps a table.
 */
public final class InstanceTypeFamilies {

    private static final Pattern ACCELERATED = Pattern.compile("(g|gr|p|inf|trn)[0-9].*");

    private InstanceTypeFamilies() {
    }

    /**
     * The family of an EC2-style instance type: everything before the first dot, the whole name
     * when it has none, and empty for null.
     */
    public static String of(String instanceType) {
        if (instanceType == null) {
            return "";
        }
        int separator = instanceType.indexOf('.');
        return separator < 0 ? instanceType : instanceType.substring(0, separator);
    }

    /**
     * Whether {@code family}, the part of an instance type before its size ({@code g5} for
     * {@code g5.xlarge} and {@code ml.g5.xlarge}), is accelerated. The family's letters must be
     * followed by its generation digit, so {@code gp3} or {@code geospatial} is not. Case
     * sensitive: AWS instance types are exact tokens.
     */
    public static boolean isAccelerated(String family) {
        return family != null && ACCELERATED.matcher(family).matches();
    }
}
