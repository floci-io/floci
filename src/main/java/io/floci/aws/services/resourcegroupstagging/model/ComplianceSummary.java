package io.floci.aws.services.resourcegroupstagging.model;

/** The noncompliant resources of a group; a member the request does not group by is null. */
public record ComplianceSummary(String targetId, String targetIdType, String region, String resourceType,
                                long nonCompliantResources, String lastUpdated) {
}
