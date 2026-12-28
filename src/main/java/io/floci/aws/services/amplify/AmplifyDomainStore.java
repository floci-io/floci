package io.floci.aws.services.amplify;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplify.model.DomainAssociation;
import io.floci.aws.services.amplify.model.DomainAssociation.SubDomain;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.HostedZone;
import io.floci.aws.services.route53.model.ResourceRecord;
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
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The custom domains of every app, with their DNS records: Amplify writes them to the public hosted zone the account
 * has for the domain, and looks them up in the public zones of Floci's Route 53.
 */
@ApplicationScoped
public class AmplifyDomainStore {

    static final String MANAGED = "AMPLIFY_MANAGED";

    private static final long RECORD_TTL_SECONDS = 300;
    private static final String CNAME = "CNAME";
    /** ACM's fixed text, which AWS answered for a name under {@link #UNDER_REVIEW}. */
    static final String REVIEW_FAILURE = "We require additional verification to request a certificate for one or more "
            + "domain names in this request. The following page describes this in more detail: https://docs.aws.amazon"
            + ".com/acm/latest/userguide/troubleshooting-failed.html#failed-additional-verification-required";
    /** As reported in github.com/aws-amplify/amplify-hosting/issues/3657. */
    static final String CAA_FAILURE = "At least one of your domains has a CAA record that does not include Amazon as "
            + "an approved Certificate Authority. Please add an entry to your CAA DNS record like the following: "
            + "[0 issue \"amazontrust.com\"], so that we can provision an SSL certificate for your domain. To learn "
            + "more, visit https://docs.aws.amazon.com/acm/latest/userguide/troubleshooting-caa.html";
    /** As reported in github.com/aws-amplify/amplify-hosting/issues/3593, where Amplify's team gives the time too. */
    static final String TIMEOUT_FAILURE = "[AmplifyWaitTimeout] The domain association has failed because we did not "
            + "find the CNAME verification record on the DNS entries of your domain. Please check our troubleshooting "
            + "guide for help: https://docs.aws.amazon.com/amplify/latest/userguide/custom-domain-troubleshoot-guide"
            + ".html";
    private static final Duration VERIFICATION_TIMEOUT = Duration.ofHours(48);
    /** The one domain AWS is recorded to hold back for a review by ACM. */
    private static final String UNDER_REVIEW = "example.com";
    private static final Set<String> AMAZON_AUTHORITIES = Set.of("amazon.com", "amazontrust.com", "awstrust.com",
            "amazonaws.com"); // partition-literal: a CA name ACM's guide lists for CAA records
    /** The properties RFC 8659 defines. A CA has to refuse when it does not know one that is marked as critical. */
    private static final Set<String> CAA_PROPERTIES = Set.of("issue", "issuewild", "iodef");
    private static final int CAA_CRITICAL = 128;
    /** The flags, the tag and the quoted value of a CAA record, without the parameters of its authority. */
    private static final Pattern CAA = Pattern.compile("(\\d{1,3})\\s+(\\w+)\\s+\"?\\s*([^\";\\s]*)[^\"]*\"?");
    /** Amplify Hosting User Guide, "Amplify Hosting service quotas". */
    static final int MAX_SUBDOMAINS = 50;

    private final AccountAwareStorageBackend<DomainAssociation> domains;
    private final Route53Service route53;
    private final int validationWaitSeconds;
    private final Clock clock;

    @Inject
    public AmplifyDomainStore(StorageFactory storageFactory, Route53Service route53, EmulatorConfig config) {
        this(storageFactory.create(AmplifyService.SERVICE, "amplify-domains.json",
                new TypeReference<Map<String, DomainAssociation>>() {}), route53,
                config.services().acm().validationWaitSeconds(), Clock.systemUTC());
    }

    AmplifyDomainStore(AccountAwareStorageBackend<DomainAssociation> domains, Route53Service route53,
                       int validationWaitSeconds, Clock clock) {
        this.domains = domains;
        this.route53 = route53;
        this.validationWaitSeconds = validationWaitSeconds;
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

    /** Whether another domain leads {@code host} to its app already, as a host is of one distribution at a time. */
    boolean isTaken(DomainAssociation domain, String host) {
        return inEveryAccount().stream().anyMatch(other -> !other.arn().equals(domain.arn())
                && other.subDomains().stream().anyMatch(used -> other.hostOf(used).equalsIgnoreCase(host)));
    }

    /**
     * Stores {@code domain} and brings its records in Route 53 in line with it. One change at a time, as
     * associations of other Regions can share a record of the account.
     */
    synchronized void put(DomainAssociation domain) {
        Optional<DomainAssociation> before = find(domain.region(), domain.appId(), domain.domainName());
        List<ResourceRecordSet> wanted = recordsOf(domain);
        before.ifPresent(current -> withdraw(current, written(current).stream()
                .filter(record -> wanted.stream().noneMatch(other -> isSame(other, record))).toList()));
        List<ResourceRecordSet> kept = before.map(this::written).orElse(List.of()).stream()
                .filter(record -> wanted.stream().anyMatch(other -> isSame(other, record))).toList();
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
        return region + "/" + appId + "/" + absolute(domainName);
    }

    // --------------------------------------------------------------- status

    /** Whether ACM refuses a certificate for {@code domainName} until AWS Support has reviewed the request. */
    static boolean needsReview(String domainName) {
        return DomainNames.isWithin(DomainNames.asciiLowerCase(DomainNames.withoutTrailingDot(domainName)),
                UNDER_REVIEW);
    }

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
        ResourceRecordSet record = cname(domain.verification().name(), domain.verification().target());
        // A wait that ends after the time a certificate has fails it, however late that is read.
        boolean waitsTooLong = validationWaitSeconds > VERIFICATION_TIMEOUT.toSeconds()
                && !route53.hasAuthoritativePublicZone(record.getName());
        String issuance = null;
        if (!waitsTooLong && leads(domain, record)) {
            issuance = isAmazonShutOut(domain.domainName()) ? CAA_FAILURE : DomainAssociation.ISSUED;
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

    /**
     * Whether the CAA records closest to {@code domainName} keep Amazon from a certificate for it or for its wildcard,
     * as Amplify asks for both (ACM User Guide, "Configure a CAA record"; github.com/aws-amplify/amplify-hosting/
     * issues/200).
     */
    private boolean isAmazonShutOut(String domainName) {
        String name = DomainNames.withoutTrailingDot(domainName);
        List<ResourceRecord> records = List.of();
        while (records.isEmpty() && !name.isEmpty()) {
            records = route53.publicRecordSets(name, "CAA").stream()
                    .flatMap(set -> Stream.ofNullable(set.getRecords()).flatMap(List::stream)).toList();
            name = name.contains(".") ? name.substring(name.indexOf('.') + 1) : "";
        }
        List<Matcher> rules = records.stream().map(record -> CAA.matcher(record.getValue().strip()))
                .filter(Matcher::matches).toList();
        boolean unknownCritical = rules.stream().anyMatch(rule -> (Integer.parseInt(rule.group(1)) & CAA_CRITICAL) != 0
                && !CAA_PROPERTIES.contains(DomainNames.asciiLowerCase(rule.group(2))));
        return unknownCritical || Stream.of("issue", "issuewild").anyMatch(tag -> {
            List<String> authorities = rules.stream().filter(rule -> rule.group(2).equalsIgnoreCase(tag))
                    .map(rule -> DomainNames.asciiLowerCase(rule.group(3))).toList();
            return !authorities.isEmpty() && authorities.stream().noneMatch(AMAZON_AUTHORITIES::contains);
        });
    }

    /** Whether visitors of {@code subDomain} reach the app. */
    boolean isVerified(DomainAssociation domain, SubDomain subDomain) {
        return hasCertificate(domain) && leads(domain, recordOf(domain, subDomain));
    }

    /**
     * Whether the public DNS has {@code wanted}. A public zone in Floci's Route 53 that is authoritative for its name
     * answers that, and the wait does only when there is none.
     */
    private boolean leads(DomainAssociation domain, ResourceRecordSet wanted) {
        if (!route53.hasAuthoritativePublicZone(wanted.getName())) {
            return validationWaitSeconds >= 0 && now() >= domain.since() + validationWaitSeconds;
        }
        return route53.publicRecordSets(wanted.getName(), wanted.getType()).stream()
                .anyMatch(found -> targetOf(wanted).equals(targetOf(found)));
    }

    // --------------------------------------------------------------- records

    /**
     * Writes the {@code wanted} records the zone has no other record for, and returns the ones that are Amplify's:
     * those, the ones {@code kept} from before, and one another app's association of the domain wrote.
     */
    private List<String> publish(DomainAssociation domain, List<ResourceRecordSet> wanted,
                                 List<ResourceRecordSet> kept) {
        Optional<HostedZone> zone = zoneOf(domain);
        if (zone.isEmpty()) {
            return kept.stream().map(AmplifyDomainStore::nameOf).toList();
        }
        List<ResourceRecordSet> held = recordsIn(zone.get());
        // A record the caller has for one of the names stays, so the subdomain waits until it is changed.
        List<ResourceRecordSet> created = wanted.stream()
                .filter(record -> held.stream().noneMatch(other -> excludes(other, record))).toList();
        change(zone.get(), "CREATE", created);
        return wanted.stream()
                .filter(record -> Stream.concat(created.stream(), kept.stream()).anyMatch(own -> isSame(own, record))
                        || isWrittenForAnother(domain, record))
                .map(AmplifyDomainStore::nameOf).toList();
    }

    /** The records of {@code domain} that Amplify wrote, and not its caller. */
    private List<ResourceRecordSet> written(DomainAssociation domain) {
        return recordsOf(domain).stream().filter(record -> domain.records().contains(nameOf(record))).toList();
    }

    /** Whether another association of the account has {@code record} as well: apps share a domain's certificate one. */
    private boolean isWrittenForAnother(DomainAssociation domain, ResourceRecordSet record) {
        return domains.scan(key -> true).stream().filter(other -> !other.arn().equals(domain.arn()))
                .anyMatch(other -> written(other).stream().anyMatch(own -> isSame(own, record)));
    }

    private static String nameOf(ResourceRecordSet record) {
        return record.getType() + " " + absolute(record.getName());
    }

    /** Whether {@code record} cannot be added next to {@code held}: a CNAME is the only record of its name. */
    private static boolean excludes(ResourceRecordSet held, ResourceRecordSet record) {
        return Route53Service.normalizeRecordName(held.getName())
                .equals(Route53Service.normalizeRecordName(record.getName()))
                && (CNAME.equals(held.getType()) || CNAME.equals(record.getType())
                || held.getType().equals(record.getType()));
    }

    private void withdraw(DomainAssociation domain, List<ResourceRecordSet> records) {
        zoneOf(domain).ifPresent(zone -> change(zone, "DELETE", recordsIn(zone).stream()
                .filter(held -> records.stream().anyMatch(record -> isSame(held, record)
                        && !isWrittenForAnother(domain, record))).toList()));
    }

    private void change(HostedZone zone, String action, List<ResourceRecordSet> records) {
        if (!records.isEmpty()) {
            route53.changeResourceRecordSets(zone.getId(), records.stream()
                    .map(record -> Map.<String, Object>of("action", action, "rrs", record)).toList(), null);
        }
    }

    private List<ResourceRecordSet> recordsIn(HostedZone zone) {
        return route53.listResourceRecordSets(zone.getId(), null, null, Integer.MAX_VALUE);
    }

    /** The account's public hosted zone that is closest to {@code domain}. */
    private Optional<HostedZone> zoneOf(DomainAssociation domain) {
        String name = absolute(domain.domainName());
        return route53.listHostedZones(null, Integer.MAX_VALUE).stream()
                .filter(zone -> !zone.isPrivateZone() && DomainNames.isWithin(name, absolute(zone.getName())))
                .max(Comparator.comparingInt(zone -> zone.getName().length()));
    }

    private static List<ResourceRecordSet> recordsOf(DomainAssociation domain) {
        List<ResourceRecordSet> records = new ArrayList<>();
        if (domain.verification() != null) {
            records.add(cname(domain.verification().name(), domain.verification().target()));
        }
        domain.subDomains().forEach(subDomain -> records.add(recordOf(domain, subDomain)));
        return records;
    }

    private static ResourceRecordSet recordOf(DomainAssociation domain, SubDomain subDomain) {
        String host = absolute(domain.hostOf(subDomain));
        if (!subDomain.prefix().isEmpty()) {
            return cname(host, domain.target());
        }
        // A domain itself can have no CNAME next to its other records, so Route 53 has the alias for it.
        AliasTarget alias = new AliasTarget();
        alias.setHostedZoneId(AwsRegionFacts.cloudFrontHostedZoneId(AwsArnUtils.parse(domain.arn()).partition())
                .orElse(null));
        alias.setDnsName(absolute(domain.target()));
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(host);
        record.setType("A");
        record.setAliasTarget(alias);
        return record;
    }

    private static ResourceRecordSet cname(String name, String target) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(CNAME);
        record.setTtl(RECORD_TTL_SECONDS);
        record.setRecords(List.of(new ResourceRecord(target)));
        return record;
    }

    private static boolean isSame(ResourceRecordSet held, ResourceRecordSet record) {
        return Route53Service.sameRecord(held, record) && targetOf(record).equals(targetOf(held));
    }

    /** What an alias or a record of one value leads to, or an empty text. */
    private static String targetOf(ResourceRecordSet record) {
        if (record.getAliasTarget() != null) {
            return absolute(record.getAliasTarget().getDnsName());
        }
        List<ResourceRecord> values = record.getRecords();
        return values == null || values.size() != 1 ? "" : absolute(values.getFirst().getValue());
    }

    private static String absolute(String name) {
        return DomainNames.asciiLowerCase(Route53Service.normalizeName(name));
    }
}
