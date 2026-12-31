package io.floci.aws.services.account.model;

/** A Region and its opt-in status for an account. */
public record RegionStatus(String regionName, String regionOptStatus) {
}
