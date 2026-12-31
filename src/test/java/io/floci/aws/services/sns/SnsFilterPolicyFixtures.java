package io.floci.aws.services.sns;

final class SnsFilterPolicyFixtures {
    static final String ENDPOINT = "arn:aws:sqs:us-east-1:000000000000:filter-queue";
    static final String DOTTED_OR = "{\"a.$or\":[{\"b\":[\"x\"]},{\"c\":[\"y\"]}]}";

    static final String NESTED_OR = """
            {"source":["cloud"],"$or":[{"metric":["cpu"]},{"kind":["metric"],
            "$or":[{"id":["one"]},{"space":["two"]}]}]}
            """;

    private SnsFilterPolicyFixtures() {
    }
}
