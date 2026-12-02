package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsRecordSource;
import io.floci.aws.services.apigateway.model.CustomDomain;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.Optional;

/**
 * Resolves a Route 53 alias record that targets a regional custom domain name, the record AWS
 * documents for routing a domain to API Gateway, to the address of the listener that received the
 * query. {@link ApiGatewayCustomDomainFilter} then routes the request by its Host header.
 */
@ApplicationScoped
public class ApiGatewayDnsRecordSource implements DnsRecordSource {
    private static final int TTL_SECONDS = 60;

    private final ApiGatewayService service;

    public ApiGatewayDnsRecordSource(ApiGatewayService service) {
        this.service = service;
    }

    @Override
    public Optional<DnsAnswer> resolveIpv4(String name) {
        return Optional.empty();
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type, String listenerAddress) {
        if (name == null) {
            return Optional.empty();
        }
        String host = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        List<CustomDomain> matches = service.findDomainsByRegionalDomainName(host);
        if (matches.isEmpty()) {
            return Optional.empty();
        }
        if (matches.size() != 1 || hostedZoneId == null
                || !hostedZoneId.equals(matches.getFirst().getRegionalHostedZoneId()) || (type != 1 && type != 28)) {
            return Optional.of(DnsAnswer.refused());
        }
        if (type == 28 || listenerAddress == null || listenerAddress.isBlank()) {
            return Optional.of(DnsAnswer.noData());
        }
        return Optional.of(DnsAnswer.records(List.of(listenerAddress), TTL_SECONDS));
    }
}
