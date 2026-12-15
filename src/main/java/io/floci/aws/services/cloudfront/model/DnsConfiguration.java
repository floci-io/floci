package io.floci.aws.services.cloudfront.model;

/**
 * One entry of VerifyDnsConfiguration's {@code DnsConfigurationList}.
 *
 * @param domain the tenant's domain
 * @param status {@code valid-configuration}, {@code invalid-configuration} or {@code unknown-configuration}
 * @param reason why the domain has that status; null when it is valid
 */
public record DnsConfiguration(String domain, String status, String reason) {
}
