package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplify.DomainDns;
import io.floci.aws.services.amplifygen3.model.Gen3Domain;
import io.floci.aws.services.amplifygen3.model.Gen3Domain.Failure;
import io.floci.aws.services.amplifygen3.model.Gen3Domain.Zone;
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

/**
 * The custom domains of every app, with the records Amplify writes for them to a hosted zone of the account.
 *
 * <p>Nothing runs while a domain waits for its records: whoever reads it finds out how far it has come.
 */
@ApplicationScoped
public class Gen3DomainStore {

    /** Amplify User Guide, "Certificates". */
    private static final Duration TIMEOUT = Duration.ofHours(72);
    static final String OWNERSHIP_TIMEOUT = "OWNERSHIP_VALIDATION_TIMEOUT";
    private static final String ALIAS_GONE = "The alias the domain routes to was not found.";
    private static final String HAS_RECORD = "The hosted zone already has a record for the domain, which Amplify did "
            + "not create and does not replace. Delete the record, remove the domain and add it again.";

    private final AccountAwareStorageBackend<Gen3Domain> domains;
    private final Gen3DeploymentStore deployments;
    private final DomainDns dns;
    private final Clock clock;

    @Inject
    public Gen3DomainStore(StorageFactory storageFactory, Gen3DeploymentStore deployments, Route53Service route53,
                           EmulatorConfig config, Clock clock) {
        this(storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-domains.json",
                new TypeReference<Map<String, Gen3Domain>>() {}), deployments,
                new DomainDns(route53, config.services().acm().validationWaitSeconds(), clock), clock);
    }

    Gen3DomainStore(AccountAwareStorageBackend<Gen3Domain> domains, Gen3DeploymentStore deployments, DomainDns dns,
                    Clock clock) {
        this.domains = domains;
        this.deployments = deployments;
        this.dns = dns;
        this.clock = clock;
    }

    List<Gen3Domain> inRegion(String region) {
        return domains.scan(key -> key.startsWith(region + "/"));
    }

    List<Gen3Domain> ofApp(String region, String appName) {
        return domains.scan(key -> key.startsWith(region + "/" + appName + "/"));
    }

    Optional<Gen3Domain> find(String region, String appName, String domainName) {
        return domains.get(key(region, appName, domainName));
    }

    /** The domains of every account with the name {@code host}, the newest first. */
    List<Gen3Domain> ofHost(String host) {
        return domains.isEmptyInAllAccounts() ? List.of() : domains.scanAllAccounts().stream()
                .filter(domain -> domain.domainName().equalsIgnoreCase(host))
                .sorted(Comparator.comparingDouble(Gen3Domain::createdAt).reversed()).toList();
    }

    public boolean isTaken(String host) {
        return !ofHost(host).isEmpty();
    }

    synchronized void put(Gen3Domain domain) {
        domains.put(key(domain), domain);
    }

    /** Deletes the domain with its routing record. The other records stay, so adding it again is faster, as on AWS. */
    synchronized void delete(Gen3Domain domain) {
        domains.delete(key(domain));
        if (domain.zone() == null || !domain.zone().routed()) {
            return;
        }
        ResourceRecordSet routing = routingRecord(domain);
        dns.zone(domain.zone().id()).ifPresent(zone -> dns.change(zone, "DELETE", dns.recordsIn(zone).stream()
                .filter(held -> DomainDns.isSame(held, routing)).toList()));
    }

    void deleteOfApp(String region, String appName) {
        ofApp(region, appName).forEach(this::delete);
    }

    void clear() {
        domains.clear();
    }

    private static String key(Gen3Domain domain) {
        return key(domain.region(), domain.appName(), domain.domainName());
    }

    private static String key(String region, String appName, String domainName) {
        return region + "/" + appName + "/" + domainName;
    }

    double now() {
        return EpochSeconds.fromInstant(clock.instant());
    }

    DomainDns dns() {
        return dns;
    }

    // --------------------------------------------------------------- records

    /**
     * Writes the records of {@code domain} to its hosted zone, and returns it with what is Amplify's there. A record
     * the zone has for one of the names stays.
     */
    Gen3Domain publish(Gen3Domain domain) {
        Optional<HostedZone> zone = domain.zone() == null ? Optional.empty() : dns.zone(domain.zone().id());
        if (zone.isEmpty()) {
            return domain;
        }
        ResourceRecordSet routing = routingRecord(domain);
        List<ResourceRecordSet> held = dns.recordsIn(zone.get());
        List<ResourceRecordSet> wanted = new ArrayList<>(List.of(routing));
        validationRecord(domain).ifPresent(wanted::add);
        challengeRecord(domain).ifPresent(wanted::add);
        List<ResourceRecordSet> created = dns.createAbsent(zone.get(), held, wanted);
        boolean kept = domain.zone().routed() && held.stream().anyMatch(other -> DomainDns.isSame(other, routing));
        return domain.withZone(new Zone(domain.zone().id(), domain.zone().nameServers(),
                kept || created.contains(routing)));
    }

    static ResourceRecordSet routingRecord(Gen3Domain domain) {
        String name = DomainDns.absolute(domain.domainName());
        return domain.root() ? DomainDns.alias(name, domain.target(), AwsArnUtils.parse(domain.arn()).partition())
                : DomainDns.cname(name, DomainDns.absolute(domain.target()));
    }

    static Optional<ResourceRecordSet> validationRecord(Gen3Domain domain) {
        return Optional.ofNullable(domain.validation())
                .map(validation -> DomainDns.cname(validation.name(), validation.target()));
    }

    /** User Guide, "If you need to roll back", names the record. AWS does not document its value. */
    static Optional<ResourceRecordSet> challengeRecord(Gen3Domain domain) {
        return Optional.ofNullable(domain.challenge()).map(value ->
                DomainDns.txt(DomainDns.absolute("_amplify-challenge." + domain.domainName()), value));
    }

    // ---------------------------------------------------------------- status

    /** The domain a visitor of {@code host} reaches. Called for every request, so mostly of no domain. */
    Optional<Gen3Domain> serving(String host) {
        return ofHost(host).stream().filter(domain -> Gen3Domain.ACTIVE.equals(settled(domain).status())
                && dns.leads(routingRecord(domain), domain.since())).findFirst();
    }

    /** {@code domain} as far as it has come by now. That is stored, so an active one stays so without its records. */
    Gen3Domain settled(Gen3Domain domain) {
        if (domain.settled()) {
            return domain;
        }
        Gen3Domain settled = advanced(domain);
        if (settled.equals(domain)) {
            return domain;
        }
        // It was read and looked up with no lock held, so it may have changed, and is settled on the next read then.
        synchronized (this) {
            if (domains.getForAccount(domain.accountId(), key(domain)).filter(domain::equals).isPresent()) {
                domains.putForAccount(domain.accountId(), key(domain), settled);
            }
        }
        return settled;
    }

    private Gen3Domain advanced(Gen3Domain domain) {
        boolean issued = domain.issued();
        if (!issued && domain.validation() == null) {
            return failed(domain, "CERTIFICATE_ISSUANCE_FAILED", DomainDns.REVIEW_FAILURE);
        }
        if (Gen3Domain.NS_DELEGATION.equals(domain.management()) && !dns.isDelegated(domain.domainName(),
                domain.zone().nameServers(), domain.since(), TIMEOUT)) {
            return waiting(domain, Gen3Domain.PENDING_NS_DELEGATION, "NS_DELEGATION_TIMEOUT");
        }
        if (!issued) {
            if (!leads(domain, validationRecord(domain).orElseThrow())) {
                return waiting(domain, Gen3Domain.PENDING_CERTIFICATE_VALIDATION, "CERTIFICATE_VALIDATION_TIMEOUT");
            }
            if (dns.isAmazonShutOut(domain.domainName(), false)) {
                return failed(domain, "CAA_RECORD_BLOCKED", DomainDns.CAA_FAILURE);
            }
        }
        Gen3Domain certified = domain.withStatus(domain.status(), true, null);
        // The wait is no proof: without a public zone in Floci to look in, the host stays with whom it is.
        if (challengeRecord(domain).filter(record -> !dns.isPublic(record.getName()) || !leads(domain, record))
                .isPresent()) {
            return waiting(certified, Gen3Domain.PENDING_OWNERSHIP_VALIDATION, OWNERSHIP_TIMEOUT);
        }
        if (domain.zone() != null && !domain.zone().routed()) {
            return failed(certified, null, HAS_RECORD);
        }
        if (!leads(domain, routingRecord(domain))) {
            return waiting(certified, Gen3Domain.PENDING_DNS_VALIDATION, "DNS_VALIDATION_TIMEOUT");
        }
        String alias = domain.routing().aliasArn();
        return alias != null && deployments.aliasOfArn(alias).isEmpty()
                ? failed(certified, "ALIAS_NOT_FOUND", ALIAS_GONE)
                : certified.withStatus(Gen3Domain.ACTIVE, true, null);
    }

    private boolean leads(Gen3Domain domain, ResourceRecordSet record) {
        return dns.leads(record, domain.since(), TIMEOUT);
    }

    private Gen3Domain waiting(Gen3Domain domain, String status, String timeoutCode) {
        return now() < domain.since() + TIMEOUT.toSeconds() ? domain.withStatus(status, domain.issued(), null)
                : failed(domain, timeoutCode, "The DNS records of the domain were not found within 72 hours.");
    }

    private static Gen3Domain failed(Gen3Domain domain, String code, String message) {
        return domain.withStatus(Gen3Domain.CREATE_FAILED, domain.issued(), new Failure(code, message));
    }
}
