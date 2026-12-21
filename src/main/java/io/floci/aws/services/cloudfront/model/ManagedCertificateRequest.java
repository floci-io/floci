package io.floci.aws.services.cloudfront.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A {@code ManagedCertificateRequest} on CreateDistributionTenant or UpdateDistributionTenant: CloudFront requests an
 * HTTP-validated ACM certificate for the tenant's domains.
 *
 * @param validationTokenHost {@code cloudfront} or {@code self-hosted}, who serves the HTTP validation token
 * @param primaryDomainName the certificate's domain name, one of the tenant's domains; null for the first
 * @param certificateTransparencyLoggingPreference {@code enabled} or {@code disabled}; null for {@code enabled}
 */
@RegisterForReflection
public record ManagedCertificateRequest(String validationTokenHost, String primaryDomainName,
                                        String certificateTransparencyLoggingPreference) {
}
