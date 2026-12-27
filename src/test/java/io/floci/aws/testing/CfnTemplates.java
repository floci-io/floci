package io.floci.aws.testing;

/** Fragments of the JSON templates the CloudFormation tests deploy. */
public final class CfnTemplates {

    private CfnTemplates() {
    }

    /** A {@code Tags} property with two tags, without a comma on either side. */
    public static String tags(String firstKey, String firstValue, String secondKey, String secondValue) {
        return """
                "Tags": [{"Key": "%s", "Value": "%s"}, {"Key": "%s", "Value": "%s"}]"""
                .formatted(firstKey, firstValue, secondKey, secondValue);
    }
}
