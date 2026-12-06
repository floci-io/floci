package io.floci.aws.services.resourceexplorer2.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/** A view an AWS service creates in Resource Explorer to read the account's resources, which only it can change. */
@RegisterForReflection
public record ManagedView(
        String managedViewArn,
        String managedViewName,
        String trustedService,
        String owner,
        String scope,
        List<IncludedProperty> includedProperties,
        Instant lastUpdatedAt) {
}
