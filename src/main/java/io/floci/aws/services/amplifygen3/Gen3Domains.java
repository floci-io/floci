package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.model.ResourceRecord;
import io.floci.aws.services.amplify.AmplifyDomainStore;
import io.floci.aws.services.amplify.DomainDns;
import io.floci.aws.services.amplify.model.DomainAssociation;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3App;
import io.floci.aws.services.amplifygen3.model.Gen3Domain;
import io.floci.aws.services.amplifygen3.model.Gen3Domain.Routing;
import io.floci.aws.services.amplifygen3.model.Gen3Domain.Validation;
import io.floci.aws.services.amplifygen3.model.Gen3Domain.Zone;
import io.floci.aws.services.route53.model.HostedZone;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The custom domains of Gen 3 apps. Each is of one host name, and serves an environment or redirects. */
@ApplicationScoped
public class Gen3Domains {

    /** Amplify User Guide, "Quotas". */
    private static final int MAX_PER_APP = 100;
    private static final Pattern TARGET = Pattern.compile("https://([^/?#:@\\s]+)(?::\\d+)?(?:[/?#].*)?");

    private final AmplifyGen3Service gen3;
    private final Gen3DeploymentStore deployments;
    private final Gen3DomainStore store;
    private final AmplifyDomainStore hosting;
    private final AcmService acm;
    private final TlsCertificateManager certificates;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public Gen3Domains(AmplifyGen3Service gen3, Gen3DeploymentStore deployments, Gen3DomainStore store,
                       AmplifyDomainStore hosting, AcmService acm, TlsCertificateManager certificates,
                       RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.gen3 = gen3;
        this.deployments = deployments;
        this.store = store;
        this.hosting = hosting;
        this.acm = acm;
        this.certificates = certificates;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    public Gen3Domain create(String appName, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("CreateDomainAssociation",
                AmplifyGen3Service.with(request, "AppName", appName));
        String name = request.get("DomainName").stringValue();
        Map<String, String> tags = AmplifyGen3Service.tags(request);
        Gen3Domain created;
        synchronized (gen3.lock()) {
            Gen3App app = gen3.requireApp(appName, region);
            Routing routing = routing(app, name, request.get("Routing"), region);
            synchronized (DomainDns.HOST_NAMES) {
                boolean elsewhere = isUsedElsewhere(name, region);
                if (store.ofApp(region, appName).size() >= MAX_PER_APP) {
                    throw new AwsException("ServiceQuotaExceededException",
                            "An app can have up to " + MAX_PER_APP + " domains.", 402,
                            Map.of("serviceCode", AmplifyGen3Service.SERVICE));
                }
                String arn = app.arn() + "/domain/" + name;
                String management = request.get("DnsManagementType").stringValue();
                // Before the zone, which would be left behind when ACM refuses.
                Validation validation = validation(name);
                Zone zone = zone(management, name, arn);
                double now = store.now();
                created = store.publish(new Gen3Domain(regionResolver.getAccountId(), region, appName, name, arn,
                        management, routing, Gen3Aliases.hostOf(appName), store.dns().isRoot(name), validation,
                        elsewhere ? Digests.sha256Hex(arn) : null, zone, Gen3Domain.CREATING, false, null, now, now,
                        now, tags));
                store.put(created);
            }
        }
        // It waits for the HTTPS listener to switch certificates, so with no lock held.
        certificates.ensureHosts(List.of(name));
        return created;
    }

    public Gen3Domain get(String appName, String name, String region) {
        AmplifyGen3RequestShapes.check("GetDomainAssociation", identified(appName, name));
        return store.settled(require(appName, name, region));
    }

    public PaginatedResult<Gen3Domain> list(String appName, Integer maxResults, String nextToken, String region) {
        AmplifyGen3RequestShapes.check("ListDomainAssociationsForApp", AmplifyGen3Service.paged(
                AmplifyGen3Service.named(appName), maxResults, nextToken));
        gen3.requireApp(appName, region);
        return page(store.ofApp(region, appName), maxResults, nextToken);
    }

    public PaginatedResult<Gen3Domain> list(Integer maxResults, String nextToken, String region) {
        AmplifyGen3RequestShapes.check("ListDomainAssociationsForAccount",
                AmplifyGen3Service.paged(objectMapper.createObjectNode(), maxResults, nextToken));
        return page(store.inRegion(region), maxResults, nextToken);
    }

    private PaginatedResult<Gen3Domain> page(List<Gen3Domain> all, Integer maxResults, String nextToken) {
        PaginatedResult<Gen3Domain> page = AmplifyGen3Service.page(all, Gen3Domain::domainName, maxResults, nextToken);
        return new PaginatedResult<>(page.items().stream().map(store::settled).toList(), page.nextToken());
    }

    /** Changes where the domain leads. For one that failed, Amplify writes and looks for its records again. */
    public Gen3Domain update(String appName, String name, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("UpdateDomainAssociation",
                AmplifyGen3Service.with(AmplifyGen3Service.with(request, "AppName", appName), "DomainName", name));
        synchronized (gen3.lock()) {
            Gen3Domain domain = store.settled(require(appName, name, region));
            if (request.hasNonNull("Routing")) {
                domain = domain.withRouting(routing(gen3.requireApp(appName, region), name, request.get("Routing"),
                        region), store.now());
            }
            if (Gen3Domain.CREATE_FAILED.equals(domain.status())) {
                domain = store.publish(retried(domain));
            }
            store.put(domain);
            return domain;
        }
    }

    public void delete(String appName, String name, String region) {
        AmplifyGen3RequestShapes.check("DeleteDomainAssociation", identified(appName, name));
        synchronized (gen3.lock()) {
            store.delete(require(appName, name, region));
        }
    }

    /** Puts a domain back as {@code before} has it. */
    public void restore(Gen3Domain before) {
        synchronized (gen3.lock()) {
            require(before.appName(), before.domainName(), before.region());
            store.put(before);
        }
    }

    /** Floci knows no registrar, so it has no URL to sign. */
    public void checkDomainConnect(String appName, String name, String callbackUrl, String region) {
        ObjectNode request = identified(appName, name);
        if (callbackUrl != null) {
            request.put("CallbackUrl", callbackUrl);
        }
        AmplifyGen3RequestShapes.check("GetDomainConnectUrl", request);
        require(appName, name, region);
    }

    // --------------------------------------------------------------- helpers

    private Routing routing(Gen3App app, String name, JsonNode routing, String region) {
        JsonNode redirect = routing.path("redirect");
        if (redirect.isObject()) {
            String url = redirect.get("TargetUrl").stringValue();
            Matcher target = TARGET.matcher(url);
            if (!target.matches()) {
                throw Gen3Settings.invalid("The redirect target '" + url + "' is not a valid HTTPS URL.");
            }
            if (target.group(1).equalsIgnoreCase(name)) {
                throw Gen3Settings.invalid("Domain '" + name + "' cannot be the target of its own redirect.");
            }
            return new Routing(null, url,
                    Integer.valueOf(redirect.get("StatusCode").stringValue().substring("HTTP_".length())));
        }
        String arn = routing.get("alias").get("AliasArn").stringValue();
        Gen3Alias alias = deployments.aliasOfArn(arn)
                .filter(found -> found.accountId().equals(regionResolver.getAccountId())
                        && found.region().equals(region) && found.appName().equals(app.name()))
                .orElseThrow(() -> AmplifyGen3Service.notFound(
                        "Alias with ARN '" + arn + "' not found in app '" + app.name() + "'"));
        return new Routing(alias.arn(), null, null);
    }

    /**
     * Whether another account or Region has the domain, so its owner has to prove it. The account's own has to be
     * removed first, also from Hosting (User Guide, "Transfer your custom domain").
     */
    private boolean isUsedElsewhere(String name, String region) {
        String account = regionResolver.getAccountId();
        List<Gen3Domain> domains = store.ofHost(name);
        List<DomainAssociation> hosted = hosting.ofHost(name);
        if (domains.stream().anyMatch(own -> own.accountId().equals(account) && own.region().equals(region))
                || hosted.stream().anyMatch(own -> own.accountId().equals(account))) {
            throw new AwsException("ConflictException", "Domain '" + name + "' is already connected to an app", 409);
        }
        return !domains.isEmpty() || !hosted.isEmpty();
    }

    /** The hosted zone is looked up again, since the one before may be gone. */
    private Gen3Domain retried(Gen3Domain domain) {
        Zone zone = zone(domain.management(), domain.domainName(), domain.arn());
        boolean routed = zone != null && zone.id().equals(domain.zone().id()) && domain.zone().routed();
        return domain.retried(store.now())
                .withZone(zone == null ? null : new Zone(zone.id(), zone.nameServers(), routed));
    }

    private Zone zone(String management, String name, String arn) {
        HostedZone zone = switch (management) {
            case Gen3Domain.ROUTE_53 -> store.dns().zoneOf(name).orElseThrow(() -> Gen3Settings.invalid(
                    "The account has no public hosted zone for domain '" + name + "'."));
            case Gen3Domain.NS_DELEGATION -> store.dns().ownZone(name, arn);
            default -> null;
        };
        return zone == null ? null : new Zone(zone.getId(), store.dns().nameServers(zone), false);
    }

    private Validation validation(String name) {
        if (DomainDns.needsReview(name)) {
            return null;
        }
        ResourceRecord record = acm.dnsValidationRecord(name);
        return new Validation(record.name(), record.value());
    }

    private Gen3Domain require(String appName, String name, String region) {
        gen3.requireApp(appName, region);
        return store.find(region, appName, name).orElseThrow(() -> AmplifyGen3Service.notFound(
                "Domain '" + name + "' not found in app '" + appName + "'"));
    }

    private static ObjectNode identified(String appName, String name) {
        return AmplifyGen3Service.named(appName).put("DomainName", name);
    }
}
