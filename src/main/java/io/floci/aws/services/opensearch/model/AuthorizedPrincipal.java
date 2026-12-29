package io.floci.aws.services.opensearch.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * An account or an AWS service that can create VPC endpoints for a domain.
 *
 * @param supportedRegions the Regions a service was authorized for, null when the request named none
 */
@RegisterForReflection
public record AuthorizedPrincipal(String type, String principal, List<String> supportedRegions) {

    // AWS answers these and not the AWS_ACCOUNT and AWS_SERVICE of its model.
    public static final String ACCOUNT = "AWS Account";
    public static final String SERVICE = "AWS Service";

    public boolean names(AuthorizedPrincipal other) {
        return type.equals(other.type) && principal.equals(other.principal);
    }
}
