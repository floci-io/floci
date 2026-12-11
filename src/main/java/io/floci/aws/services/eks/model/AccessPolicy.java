package io.floci.aws.services.eks.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** An access policy EKS offers, as {@code ListAccessPolicies} returns it. */
@RegisterForReflection
public record AccessPolicy(String name, String arn) {}
