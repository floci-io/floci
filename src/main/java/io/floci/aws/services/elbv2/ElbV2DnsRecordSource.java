package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsRecordSource;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Resolves a load balancer's DNS name. With addresses in the VPC on, an Application or Network Load Balancer's name
 * resolves to the addresses of its nodes, as "the DNS name of the Network Load Balancer resolves to these addresses",
 * and a node's own name, {@code <zone>.<name>}, to that node's, as the user guides' {@code az.name-id.elb...} names
 * do; a public hosted zone's alias record pointing at the load balancer resolves to its nodes too, unless its name is
 * under an emulator suffix, where the alias gets the emulator's answer. Otherwise an ALB alias resolves to the emulator
 * address serving its listeners.
 */
@ApplicationScoped
public class ElbV2DnsRecordSource implements DnsRecordSource {
    private final ElbV2Service service;
    private final ElbV2LoadBalancerAddresses addresses;

    public ElbV2DnsRecordSource(ElbV2Service service, ElbV2LoadBalancerAddresses addresses) {
        this.service = service;
        this.addresses = addresses;
    }

    @Override
    public Optional<DnsAnswer> resolveIpv4(String name) {
        return Optional.empty();
    }

    @Override
    public Optional<DnsAnswer> resolveAuthoritative(String name, int type) {
        if (name == null || !name.toLowerCase(Locale.ROOT).contains(".elb.") || !addresses.enabled()) {
            return Optional.empty();
        }
        String host = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        String zoneName = null;
        List<LoadBalancer> matches = service.findByDnsName(host);
        int dot = host.indexOf('.');
        if (matches.isEmpty() && dot > 0) {
            String zone = host.substring(0, dot);
            zoneName = zone;
            matches = service.findByDnsName(host.substring(dot + 1)).stream()
                    .filter(lb -> lb.getAvailabilityZones().stream()
                            .anyMatch(candidate -> zone.equalsIgnoreCase(candidate.getZoneName())))
                    .toList();
        }
        if (matches.size() != 1 || !addresses.inVpc(matches.getFirst())) {
            return Optional.empty();
        }
        return Optional.of(nodeAnswer(addresses.addresses(matches.getFirst(), zoneName), type));
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type, String listenerAddress) {
        List<LoadBalancer> matches = service.findByDnsName(name);
        if (matches.isEmpty()) {
            return Optional.empty();
        }
        if (matches.size() != 1) {
            return Optional.of(DnsAnswer.refused());
        }
        LoadBalancer target = matches.getFirst();
        boolean inVpc = addresses.inVpc(target);
        if ((!inVpc && !"application".equals(target.getType())) || hostedZoneId == null
                || !hostedZoneId.equals(target.getCanonicalHostedZoneId()) || (type != 1 && type != 28)) {
            return Optional.of(DnsAnswer.refused());
        }
        if (inVpc) {
            return Optional.of(nodeAnswer(addresses.addresses(target, null), type));
        }
        if (type == 28 || listenerAddress == null || listenerAddress.isBlank()) {
            return Optional.of(DnsAnswer.noData());
        }
        return Optional.of(DnsAnswer.records(List.of(listenerAddress), 60));
    }

    // The nodes' addresses are IPv4 only, and a name whose nodes are not served has none.
    private static DnsAnswer nodeAnswer(List<String> nodeAddresses, int type) {
        return type != 1 || nodeAddresses.isEmpty() ? DnsAnswer.noData()
                : DnsAnswer.records(nodeAddresses, ElbV2LoadBalancerAddresses.TTL_SECONDS);
    }
}
