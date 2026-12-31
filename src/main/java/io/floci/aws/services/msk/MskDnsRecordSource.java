package io.floci.aws.services.msk;

import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsRecordSource;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Answers the DNS names of MSK brokers served in their VPC ({@link MskBrokerAddresses}): a broker's
 * {@code b-<n>.<clusterName>.<id>.c1.kafka.<region>.<dnsSuffix>} resolves to its address in its subnet, and the
 * cluster's name, the same without {@code b-<n>.}, to the address of each of its brokers served. MSK owns these
 * names, so the answer comes before Floci's own AWS names, which would otherwise resolve them to Floci. MSK documents
 * no time to live for them, so the answer lives Floci's default, {@link DnsAnswer#DEFAULT_TTL_SECONDS}.
 */
@ApplicationScoped
public class MskDnsRecordSource implements DnsRecordSource {

    private final MskBrokerAddresses brokerAddresses;

    public MskDnsRecordSource(MskBrokerAddresses brokerAddresses) {
        this.brokerAddresses = brokerAddresses;
    }

    @Override
    public Optional<DnsAnswer> resolveAuthoritative(String name, int type) {
        if (name == null || !name.toLowerCase(Locale.ROOT).contains(".kafka.")) {
            return Optional.empty();
        }
        String host = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        Optional<List<String>> addresses = brokerAddresses.addresses(host);
        if (addresses.isEmpty()) {
            return Optional.empty();
        }
        if (type != 1 || addresses.get().isEmpty()) {
            return Optional.of(DnsAnswer.noData());
        }
        return Optional.of(DnsAnswer.records(addresses.get(), DnsAnswer.DEFAULT_TTL_SECONDS));
    }

    @Override
    public Optional<DnsAnswer> resolveIpv4(String name) {
        return Optional.empty();
    }
}
