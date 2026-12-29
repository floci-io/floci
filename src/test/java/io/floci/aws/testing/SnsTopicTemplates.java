package io.floci.aws.testing;

/** CloudFormation templates of one {@code AWS::SNS::Topic}, for tests of the properties it carries. */
public final class SnsTopicTemplates {

    private SnsTopicTemplates() {}

    /**
     * A topic with the given JSON {@code properties} and its ARN as output {@code Arn}. With
     * {@code fail}, a resource after the topic fails, so an update that changed the topic rolls back.
     */
    public static String topic(String properties, boolean fail) {
        return """
                {
                  "Resources": {
                    "Alerts": {"Type": "AWS::SNS::Topic", "Properties": {%s}}%s
                  },
                  "Outputs": {"Arn": {"Value": {"Ref": "Alerts"}}}
                }
                """.formatted(properties, fail ? CfnStackWaits.failingResourceAfter("Alerts") : "");
    }
}
