package io.floci.aws.services.amplify;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplify.model.DomainAssociation;
import io.floci.aws.services.amplify.model.DomainAssociation.SubDomain;
import io.floci.aws.services.amplifygen3.Gen3DomainStore;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.HostedZone;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * The custom domains of every app, with their DNS records: Amplify writes them to the public hosted zone the account
 * has for the domain, and looks them up in the public zones of Floci's Route 53.
 */
@ApplicationScoped
public class AmplifyDomainStore {

    static final String MANAGED = "AMPLIFY_MANAGED";

    /** As reported in github.com/aws-amplify/amplify-hosting/issues/3593, where Amplify's team gives the time too. */
    static final String TIMEOUT_FAILURE = "[AmplifyWaitTimeout] The domain association has failed because we did not "
            + "find the CNAME verification record on the DNS entries of your domain. Please check our troubleshooting "
            + "guide for help: https://docs.aws.amazon.com/amplify/latest/userguide/custom-domain-troubleshoot-guide"
            + ".html";
    private static final Duration VERIFICATION_TIMEOUT = Duration.ofHours(48);
    /** Amplify Hosting User Guide, "Amplify Hosting service quotas". */
    static final int MAX_SUBDOMAINS = 50;

    private final AccountAwareStorageBackend<DomainAssociation> domains;
    private final Predicate<String> takenByGen3;
    private final DomainDns dns;
    private final Clock clock;

    @Inject
    public AmplifyDomainStore(StorageFactory storageFactory, Gen3DomainStore gen3Domains, Route53Service route53,
                              EmulatorConfig config) {
        this(storageFactory.create(AmplifyService.SERVICE, "amplify-domains.json",
                new TypeReference<Map<String, DomainAssociation>>() {}), gen3Domains::isTaken, route53,
                config.services().acm().validationWaitSeconds(), Clock.systemUTC());
    }

    AmplifyDomainStore(AccountAwareStorageBackend<DomainAssociation> domains, Predicate<String> takenByGen3,
                       Route53Service route53, int validationWaitSeconds, Clock clock) {
        this.domains = domains;
        this.takenByGen3 = takenByGen3;
        this.dns = new DomainDns(route53, validationWaitSeconds, clock);
        this.clock = clock;
    }

    double now() {
        return clock.millis() / 1000.0;
    }

    /** The app's domains, by name. */
    List<DomainAssociation> ofApp(String region, String appId) {
        String prefix = region + "/" + appId + "/";
        return domains.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(DomainAssociation::domainName)).toList();
    }

    Optional<DomainAssociation> find(String region, String appId, String domainName) {
        return domains.get(key(region, appId, domainName));
    }

    List<DomainAssociation> inEveryAccount() {
        return domains.isEmptyInAllAccounts() ? List.of() : domains.scanAllAccounts();
    }

    /** The account's domains that are served with a certificate of its own. */
    List<DomainAssociation> withCustomCertificate() {
        return domains.scan(key -> true).stream().filter(domain -> domain.customCertificateArn() != null).toList();
    }

    /**
     * Whether another domain, or one of Gen 3, leads {@code host} to its app already, as a host is of one distribution
     * at a time.
     */
    boolean isTaken(DomainAssociation domain, String host) {
        return takenByGen3.test(host)
                || ofHost(host).stream().anyMatch(other -> !other.arn().equals(domain.arn()));
    }

    /** The domains of every account with a subdomain of the name {@code host}. */
    public List<DomainAssociation> ofHost(String host) {
        return inEveryAccount().stream().filter(domain -> domain.subDomains().stream()
                .anyMatch(used -> domain.hostOf(used).equalsIgnoreCase(host))).toList();
    }

    /**
     * Stores {@code domain} and brings its records in Route 53 in line with it. One change at a time, as
     * associations of other Regions can share a record of the account.
     */
    synchronized void put(DomainAssociation domain) {
        Optional<DomainAssociation> before = find(domain.region(), domain.appId(), domain.domainName());
        List<ResourceRecordSet> wanted = recordsOf(domain);
        before.ifPresent(current -> withdraw(current, written(current).stream()
                .filter(record -> wanted.stream().noneMatch(other -> DomainDns.isSame(other, record))).toList()));
        List<ResourceRecordSet> kept = before.map(this::written).orElse(List.of()).stream()
                .filter(record -> wanted.stream().anyMatch(other -> DomainDns.isSame(other, record))).toList();
        domains.put(key(domain.region(), domain.appId(), domain.domainName()),
                domain.withRecords(publish(domain, wanted, kept)));
    }

    synchronized void delete(DomainAssociation domain) {
        domains.delete(key(domain.region(), domain.appId(), domain.domainName()));
        withdraw(domain, written(domain));
    }

    void deleteOfApp(String region, String appId) {
        ofApp(region, appId).forEach(this::delete);
    }

    void clear() {
        domains.clear();
    }

    private static String key(String region, String appId, String domainName) {
        return region + "/" + appId + "/" + DomainDns.absolute(domainName);
    }

    // --------------------------------------------------------------- status

    /**
     * Whether the certificate of {@code domain} is there: the caller's own, or one that is validated by its record or
     * by the wait that stands in for a DNS provider Floci cannot see, as ACM's certificates are.
     */
    boolean hasCertificate(DomainAssociation domain) {
        DomainAssociation settled = settled(domain);
        return settled.failure() == null
                && (settled.verification() == null || DomainAssociation.ISSUED.equals(settled.issuance()));
    }

    /**
     * {@code domain} with what has become of the certificate Amplify manages. That is stored, as an issued one stays
     * when its record is removed, and a failed one does when its cause is.
     */
    DomainAssociation settled(DomainAssociation domain) {
        if (domain.verification() == null || domain.issuance() != null) {
            return domain;
        }
        ResourceRecordSet record = DomainDns.cname(domain.verification().name(), domain.verification().target());
        String issuance = null;
        if (dns.leads(record, domain.since(), VERIFICATION_TIMEOUT)) {
            issuance = dns.isAmazonShutOut(domain.domainName(), true) ? DomainDns.CAA_FAILURE
                    : DomainAssociation.ISSUED;
        } else if (now() >= domain.since() + VERIFICATION_TIMEOUT.toSeconds()) {
            issuance = TIMEOUT_FAILURE;
        }
        if (issuance == null) {
            return domain;
        }
        DomainAssociation settled = domain.withIssuance(issuance);
        String key = key(domain.region(), domain.appId(), domain.domainName());
        // It was read and looked up with no lock held, so it may have changed, and is settled on the next read then.
        synchronized (this) {
            if (domains.getForAccount(domain.accountId(), key).filter(domain::equals).isPresent()) {
                domains.putForAccount(domain.accountId(), key, settled);
            }
        }
        return settled;
    }

    /** Whether visitors of {@code subDomain} reach the app. */
    boolean isVerified(DomainAssociation domain, SubDomain subDomain) {
        return hasCertificate(domain) && dns.leads(recordOf(domain, subDomain), domain.since());
    }

    // --------------------------------------------------------------- records

    /**
     * Writes the {@code wanted} records the zone has no other record for, and returns the ones that are Amplify's:
     * those, the ones {@code kept} from before, and one another app's association of the domain wrote.
     */
    private List<String> publish(DomainAssociation domain, List<ResourceRecordSet> wanted,
                                 List<ResourceRecordSet> kept) {
        Optional<HostedZone> zone = dns.zoneOf(domain.domainName());
        if (zone.isEmpty()) {
            return kept.stream().map(DomainDns::nameOf).toList();
        }
        // A record the caller has for one of the names stays, so the subdomain waits until it is changed.
        List<ResourceRecordSet> created = dns.createAbsent(zone.get(), dns.recordsIn(zone.get()), wanted);
        return wanted.stream()
                .filter(record -> Stream.concat(created.stream(), kept.stream())
                        .anyMatch(own -> DomainDns.isSame(own, record))
                        || isWrittenForAnother(domain, record))
                .map(DomainDns::nameOf).toList();
    }

    /** The records of {@code domain} that Amplify wrote, and not its caller. */
    private List<ResourceRecordSet> written(DomainAssociation domain) {
        return recordsOf(domain).stream()
                .filter(record -> domain.records().contains(DomainDns.nameOf(record))).toList();
    }

    /** Whether another association of the account has {@code record} as well: apps share a domain's certificate one. */
    private boolean isWrittenForAnother(DomainAssociation domain, ResourceRecordSet record) {
        return domains.scan(key -> true).stream().filter(other -> !other.arn().equals(domain.arn()))
                .anyMatch(other -> written(other).stream().anyMatch(own -> DomainDns.isSame(own, record)));
    }

    private void withdraw(DomainAssociation domain, List<ResourceRecordSet> records) {
        dns.zoneOf(domain.domainName()).ifPresent(zone -> dns.change(zone, "DELETE", dns.recordsIn(zone).stream()
                .filter(held -> records.stream().anyMatch(record -> DomainDns.isSame(held, record)
                        && !isWrittenForAnother(domain, record))).toList()));
    }

    private static List<ResourceRecordSet> recordsOf(DomainAssociation domain) {
        List<ResourceRecordSet> records = new ArrayList<>();
        if (domain.verification() != null) {
            records.add(DomainDns.cname(domain.verification().name(), domain.verification().target()));
        }
        domain.subDomains().forEach(subDomain -> records.add(recordOf(domain, subDomain)));
        return records;
    }

    private static ResourceRecordSet recordOf(DomainAssociation domain, SubDomain subDomain) {
        String host = DomainDns.absolute(domain.hostOf(subDomain));
        if (!subDomain.prefix().isEmpty()) {
            return DomainDns.cname(host, domain.target());
        }
        // A domain itself can have no CNAME next to its other records, so Route 53 has the alias for it.
        return DomainDns.alias(host, domain.target(), AwsArnUtils.parse(domain.arn()).partition());
    }
}
