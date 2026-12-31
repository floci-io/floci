package io.floci.aws.services.cloudwatch.metrics.model;

import java.util.Map;

/**
 * The resource a service's vended metrics measure, as CloudWatch's OTel enrichment republishes them: its type, as the
 * user guide's "Supported resources and metrics" page names it ({@code AWS::SQS::Queue}), its ARN and its tags.
 *
 * <p>The tags are the resource's own map, not a copy: enrichment reads them only when it adds them, where a failure
 * cannot reach the classic publication, and a service's tags may have a key without a value, which a copy would
 * refuse.
 */
public record VendedResource(String type, String arn, Map<String, String> tags) {

    public VendedResource {
        tags = tags == null ? Map.of() : tags;
    }
}
