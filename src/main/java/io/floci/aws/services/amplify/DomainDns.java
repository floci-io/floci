package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.HostedZone;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;

import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The DNS records of custom domains in Floci's Route 53: what the public DNS answers, and what an account's zones hold.
 */
public final class DomainDns {

    /**
     * Held while a host name is checked to be free and then taken, since the domains of Hosting and of Gen 3 share
     * the names. Take it after a service's own lock.
     */
    public static final Object HOST_NAMES = new Object();

    private static final long RECORD_TTL_SECONDS = 300;
    private static final String CNAME = "CNAME";
    /** ACM's fixed text, which AWS answered for a name under {@link #UNDER_REVIEW}. */
    public static final String REVIEW_FAILURE = "We require additional verification to request a certificate for "
            + "one or more domain names in this request. The following page describes this in more detail: "
            + "https://docs.aws.amazon.com/acm/latest/userguide/troubleshooting-failed.html"
            + "#failed-additional-verification-required";
    /** As reported in github.com/aws-amplify/amplify-hosting/issues/3657. */
    public static final String CAA_FAILURE = "At least one of your domains has a CAA record that does not include "
            + "Amazon as an approved Certificate Authority. Please add an entry to your CAA DNS record like the "
            + "following: [0 issue \"amazontrust.com\"], so that we can provision an SSL certificate for your "
            + "domain. To learn more, visit https://docs.aws.amazon.com/acm/latest/userguide/troubleshooting-caa.html";
    /** The one domain AWS is recorded to hold back for a review by ACM. */
    private static final String UNDER_REVIEW = "example.com";
    private static final Set<String> AMAZON_AUTHORITIES = Set.of("amazon.com", "amazontrust.com", "awstrust.com",
            "amazonaws.com"); // partition-literal: a CA name ACM's guide lists for CAA records
    /** The properties RFC 8659 defines. A CA has to refuse when it does not know one that is marked as critical. */
    private static final Set<String> CAA_PROPERTIES = Set.of("issue", "issuewild", "iodef");
    private static final int CAA_CRITICAL = 128;
    /** The flags, the tag and the quoted value of a CAA record, without the parameters of its authority. */
    private static final Pattern CAA = Pattern.compile("(\\d{1,3})\\s+(\\w+)\\s+\"?\\s*([^\";\\s]*)[^\"]*\"?");

    private final Route53Service route53;
    private final int validationWaitSeconds;
    private final Clock clock;

    /** @param validationWaitSeconds how long the wait for a DNS provider Floci cannot see is, endless when negative */
    public DomainDns(Route53Service route53, int validationWaitSeconds, Clock clock) {
        this.route53 = route53;
        this.validationWaitSeconds = validationWaitSeconds;
        this.clock = clock;
    }

    /** Whether ACM refuses a certificate for {@code domainName} until AWS Support has reviewed the request. */
    public static boolean needsReview(String domainName) {
        return DomainNames.isWithin(DomainNames.asciiLowerCase(DomainNames.withoutTrailingDot(domainName)),
                UNDER_REVIEW);
    }

    /** Whether a public zone in Floci's Route 53 is authoritative for {@code name}. */
    public boolean isPublic(String name) {
        return route53.hasAuthoritativePublicZone(name);
    }

    /**
     * Whether the CAA records closest to {@code domainName} keep Amazon from a certificate for it, or with
     * {@code wildcard} for one that covers its subdomains too (ACM User Guide, "Configure a CAA record";
     * github.com/aws-amplify/amplify-hosting/issues/200).
     */
    public boolean isAmazonShutOut(String domainName, boolean wildcard) {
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
        return unknownCritical || (wildcard ? Stream.of("issue", "issuewild") : Stream.of("issue")).anyMatch(tag -> {
            List<String> authorities = rules.stream().filter(rule -> rule.group(2).equalsIgnoreCase(tag))
                    .map(rule -> DomainNames.asciiLowerCase(rule.group(3))).toList();
            return !authorities.isEmpty() && authorities.stream().noneMatch(AMAZON_AUTHORITIES::contains);
        });
    }

    /**
     * Whether the public DNS has {@code wanted}. A public zone in Floci's Route 53 that is authoritative for its name
     * answers that, and the wait from {@code since} on does only when there is none.
     */
    public boolean leads(ResourceRecordSet wanted, double since) {
        if (!isPublic(wanted.getName())) {
            return waited(since);
        }
        return route53.publicRecordSets(wanted.getName(), wanted.getType()).stream()
                .anyMatch(found -> targetOf(wanted).equals(targetOf(found)));
    }

    /** Whether {@link #leads} comes to be so in {@code limit}: a longer wait fails it, however late that is read. */
    public boolean leads(ResourceRecordSet wanted, double since, Duration limit) {
        return (validationWaitSeconds <= limit.toSeconds() || isPublic(wanted.getName())) && leads(wanted, since);
    }

    /**
     * Whether the zone above {@code name} hands it to {@code nameServers}. A public zone in Floci's Route 53 answers
     * that, and the wait does when there is none, as for {@link #leads}.
     */
    public boolean isDelegated(String name, List<String> nameServers, double since, Duration limit) {
        Set<String> own = nameServers.stream().map(DomainDns::absolute).collect(Collectors.toSet());
        return route53.delegatedNameServers(name)
                .map(found -> !found.isEmpty() && found.stream().map(DomainDns::absolute).allMatch(own::contains))
                .orElseGet(() -> validationWaitSeconds <= limit.toSeconds() && waited(since));
    }

    private boolean waited(double since) {
        return validationWaitSeconds >= 0 && clock.millis() / 1000.0 >= since + validationWaitSeconds;
    }

    /** The account's public hosted zone that is closest to {@code domainName}. */
    public Optional<HostedZone> zoneOf(String domainName) {
        String name = absolute(domainName);
        return route53.listHostedZones(null, Integer.MAX_VALUE).stream()
                .filter(zone -> !zone.isPrivateZone() && DomainNames.isWithin(name, absolute(zone.getName())))
                .max(Comparator.comparingInt(zone -> zone.getName().length()));
    }

    /** The account's hosted zone of an ID, unless it was deleted. */
    public Optional<HostedZone> zone(String id) {
        return route53.listHostedZones(null, Integer.MAX_VALUE).stream().filter(zone -> zone.getId().equals(id))
                .findFirst();
    }

    /** The account's public hosted zone of {@code name} itself, which is created when it has none. */
    public HostedZone ownZone(String name, String reference) {
        return zoneOf(name).filter(zone -> absolute(zone.getName()).equals(absolute(name))).orElseGet(() ->
                route53.createHostedZone(name, reference + "/" + UUID.randomUUID(), "Created by AWS Amplify", null)
                        .zone());
    }

    public List<String> nameServers(HostedZone zone) {
        return route53.getDelegationSet(zone).nameServers();
    }

    /** Whether {@code name} is a zone's own, which can have no CNAME: that of a public zone, or one under a TLD. */
    public boolean isRoot(String name) {
        return name.indexOf('.') == name.lastIndexOf('.') || route53.isPublicZoneApex(name);
    }

    public void change(HostedZone zone, String action, List<ResourceRecordSet> records) {
        if (!records.isEmpty()) {
            route53.changeResourceRecordSets(zone.getId(), records.stream()
                    .map(record -> Map.<String, Object>of("action", action, "rrs", record)).toList(), null);
        }
    }

    /**
     * Creates those of {@code wanted} that can be added next to the records {@code held} by the zone, and returns them.
     * A record that is there stays.
     */
    public List<ResourceRecordSet> createAbsent(HostedZone zone, List<ResourceRecordSet> held,
                                                List<ResourceRecordSet> wanted) {
        List<ResourceRecordSet> created = wanted.stream()
                .filter(record -> held.stream().noneMatch(other -> excludes(other, record))).toList();
        change(zone, "CREATE", created);
        return created;
    }

    public List<ResourceRecordSet> recordsIn(HostedZone zone) {
        return route53.listResourceRecordSets(zone.getId(), null, null, Integer.MAX_VALUE);
    }

    public static String nameOf(ResourceRecordSet record) {
        return record.getType() + " " + absolute(record.getName());
    }

    /** Whether {@code record} cannot be added next to {@code held}: a CNAME is the only record of its name. */
    private static boolean excludes(ResourceRecordSet held, ResourceRecordSet record) {
        return Route53Service.normalizeRecordName(held.getName())
                .equals(Route53Service.normalizeRecordName(record.getName()))
                && (CNAME.equals(held.getType()) || CNAME.equals(record.getType())
                || held.getType().equals(record.getType()));
    }

    public static ResourceRecordSet cname(String name, String target) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(CNAME);
        record.setTtl(RECORD_TTL_SECONDS);
        record.setRecords(List.of(new ResourceRecord(target)));
        return record;
    }

    public static ResourceRecordSet txt(String name, String value) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType("TXT");
        record.setTtl(RECORD_TTL_SECONDS);
        record.setRecords(List.of(new ResourceRecord('"' + value + '"')));
        return record;
    }

    /** The alias a hosted zone's own name has to a CloudFront host, as it can have no CNAME. */
    public static ResourceRecordSet alias(String name, String target, String partition) {
        AliasTarget alias = new AliasTarget();
        alias.setHostedZoneId(AwsRegionFacts.cloudFrontHostedZoneId(partition).orElse(null));
        alias.setDnsName(absolute(target));
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType("A");
        record.setAliasTarget(alias);
        return record;
    }

    public static boolean isSame(ResourceRecordSet held, ResourceRecordSet record) {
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

    public static String absolute(String name) {
        return DomainNames.asciiLowerCase(Route53Service.normalizeName(name));
    }
}
