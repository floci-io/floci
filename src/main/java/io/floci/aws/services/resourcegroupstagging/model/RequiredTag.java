package io.floci.aws.services.resourcegroupstagging.model;

import java.util.List;

/** The tag keys an account's effective tag policy requires on a type of resource. */
public record RequiredTag(String resourceType, List<String> cloudFormationResourceTypes,
                          List<String> reportingTagKeys) {
}
