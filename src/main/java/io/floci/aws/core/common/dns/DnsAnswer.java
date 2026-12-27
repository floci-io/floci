package io.floci.aws.core.common.dns;

import io.floci.core.dns.DnsRecord;

import java.util.List;

/**
 * What a {@link DnsRecordSource} answers for a name inside a zone it owns: typed records with the
 * TTL the zone publishes for them, an existing name without those records, or an absent name. A name
 * the source does not own is an empty optional, not an answer.
 *
 * <p>The TTL is per answer rather than per record: every address behind one Cloud Map service
 * shares that service's TTL, which is how Route 53 publishes a record set.
 */
public record DnsAnswer(List<DnsRecord> records, int ttlSeconds, boolean nameExists,
                        Authority authority, int responseCode) {

    /** The zone's SOA supplies the authority section and cache lifetime of negative answers. */
    public record Authority(String name, DnsRecord.Soa soa, int ttlSeconds) {}

    public DnsAnswer(List<DnsRecord> records, int ttlSeconds, boolean nameExists) {
        this(records, ttlSeconds, nameExists, null, nameExists ? 0 : 3);
    }

    /** What the DNS server publishes for a name whose zone declares no TTL of its own. */
    public static final int DEFAULT_TTL_SECONDS = 60;

    private static final DnsAnswer NX_DOMAIN = new DnsAnswer(List.of(), DEFAULT_TTL_SECONDS, false);
    private static final DnsAnswer NO_DATA = new DnsAnswer(List.of(), DEFAULT_TTL_SECONDS, true);

    public DnsAnswer {
        // A TTL is an unsigned 31-bit field; RFC 2181 has a resolver read anything with the top
        // bit set as zero. A source picks its own fallback rather than putting one on the wire.
        if (ttlSeconds < 0) {
            throw new IllegalArgumentException("DNS TTL must not be negative: " + ttlSeconds);
        }
        records = List.copyOf(records);
    }

    /** A records for an existing name, all published with the same TTL. */
    public static DnsAnswer records(List<String> addresses, int ttlSeconds) {
        return typedRecords(addresses.stream().map(address -> (DnsRecord) new DnsRecord.Address(1, address)).toList(),
                ttlSeconds);
    }

    public static DnsAnswer typedRecords(List<DnsRecord> records, int ttlSeconds) {
        return new DnsAnswer(records, ttlSeconds, true);
    }

    public DnsAnswer withAuthority(String zoneName, DnsRecord.Soa soa, int soaTtl) {
        int negativeTtl = (int) Math.min(soaTtl, soa.minimum());
        return new DnsAnswer(records, ttlSeconds, nameExists,
                new Authority(zoneName, soa, negativeTtl), responseCode);
    }

    /** An owned public query whose type, routing policy, or zone identity cannot be served. */
    public static DnsAnswer refused() {
        return new DnsAnswer(List.of(), DEFAULT_TTL_SECONDS, true, null, 5);
    }

    public boolean isPublicAuthorityAnswer() {
        return authority != null || responseCode == 5;
    }

    /** IPv4 projection retained for callers that explicitly resolve A records. */
    public List<String> addresses() {
        return records.stream().filter(record -> record instanceof DnsRecord.Address && record.type() == 1)
                .map(record -> ((DnsRecord.Address) record).value()).toList();
    }

    /** An existing name without records of the requested type: NOERROR with no answers. */
    public static DnsAnswer noData() {
        return NO_DATA;
    }

    /** An absent name inside an owned zone: NXDOMAIN. */
    public static DnsAnswer nxDomain() {
        return NX_DOMAIN;
    }

    public boolean isEmpty() {
        return records.isEmpty();
    }
}
