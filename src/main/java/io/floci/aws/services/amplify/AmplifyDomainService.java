package io.floci.aws.services.amplify;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.CloudFrontEdgeDomain;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.acm.model.ResourceRecord;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.DomainAssociation;
import io.floci.aws.services.amplify.model.DomainAssociation.SubDomain;
import io.floci.aws.services.amplify.model.DomainAssociation.Verification;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The domain associations of Amplify apps, answered in the form the API describes. */
@ApplicationScoped
public class AmplifyDomainService {

    // Amplify Hosting User Guide, "Amplify Hosting service quotas".
    private static final int MAX_DOMAINS_PER_APP = 5;
    private static final int MAX_PER_PAGE = 50;
    private static final String CUSTOM = "CUSTOM";
    private static final String FAILED = "FAILED";
    private static final String ROOT = "*";
    private static final Pattern PREFIX = Pattern.compile("(?:[A-Za-z0-9_](?:[A-Za-z0-9_-]*[A-Za-z0-9_])?(?:\\.|$))+");

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AmplifyService amplify;
    private final AmplifyDomainStore domains;
    private final AcmService acm;
    private final RegionResolver regionResolver;
    private final String cloudFrontSuffix;

    @Inject
    public AmplifyDomainService(AmplifyService amplify, AmplifyDomainStore domains, AcmService acm,
                                RegionResolver regionResolver, EmulatorConfig config) {
        this.amplify = amplify;
        this.domains = domains;
        this.acm = acm;
        this.regionResolver = regionResolver;
        this.cloudFrontSuffix = config.services().cloudfront().domainSuffix().orElse(null);
    }

    public ObjectNode create(String appId, JsonNode body, String region) {
        AmplifyRequestShapes.check("CreateDomainAssociation", AmplifyService.identified(body).put("appId", appId));
        String name = body.path("domainName").stringValue("");
        DomainAssociation created;
        synchronized (amplify.lock(region)) {
            App app = amplify.requireApp(appId, region);
            if (domains.find(region, appId, name).isPresent()) {
                throw badRequest("Failed to create domain association. The domain " + name
                        + " already exists for the app " + appId);
            }
            if (domains.ofApp(region, appId).size() >= MAX_DOMAINS_PER_APP) {
                throw limitExceeded("You have reached the maximum number of domains in this app: "
                        + MAX_DOMAINS_PER_APP + ".");
            }
            requireOwnDomain(region, name, body.path("subDomainSettings"));
            String arn = app.getAppArn() + "/domains/" + name;
            synchronized (DomainDns.HOST_NAMES) {
                created = changed(new DomainAssociation(regionResolver.getAccountId(), region, appId,
                        arn, name, false, null, null, null, null, null,
                        CloudFrontEdgeDomain.create(regionResolver.partitionForRegion(region), cloudFrontSuffix)
                                .domainName(), List.of(), List.of(), domains.now(), false, null), body);
                domains.put(created);
            }
        }
        amplify.certify(hostsOf(created));
        return describe(created, "CREATING", true).putNull("updateStatus");
    }

    public ObjectNode get(String appId, String name, String region) {
        AmplifyRequestShapes.check("GetDomainAssociation", request(appId, name));
        return describe(require(appId, name, region));
    }

    /** The domain as it is stored, for {@link #restore}. */
    public Optional<DomainAssociation> find(String appId, String name, String region) {
        return domains.find(region, appId, name);
    }

    /** Puts {@code prior} back in place of what an update made of it. */
    public void restore(DomainAssociation prior) {
        synchronized (amplify.lock(prior.region())) {
            require(prior.appId(), prior.domainName(), prior.region());
            domains.put(prior);
        }
    }

    public PaginatedResult<ObjectNode> list(String appId, Integer maxResults, String nextToken, String region) {
        AmplifyRequestShapes.check("ListDomainAssociations",
                AmplifyService.page(MAPPER.createObjectNode().put("appId", appId), maxResults, nextToken));
        amplify.requireApp(appId, region);
        PaginatedResult<DomainAssociation> page = AmplifyService.paginate(domains.ofApp(region, appId),
                DomainAssociation::domainName, maxResults, MAX_PER_PAGE, nextToken,
                "domains/" + region + "/" + appId);
        return new PaginatedResult<>(page.items().stream().map(this::describe).toList(), page.nextToken());
    }

    public ObjectNode update(String appId, String name, JsonNode body, String region) {
        AmplifyRequestShapes.check("UpdateDomainAssociation",
                AmplifyService.identified(body).put("appId", appId).put("domainName", name));
        DomainAssociation updated;
        ObjectNode node;
        synchronized (amplify.lock(region)) {
            synchronized (DomainDns.HOST_NAMES) {
                updated = changed(require(appId, name, region), body);
                domains.put(updated);
            }
            node = describe(updated, "UPDATING", false).put("updateStatus", "PENDING_DEPLOYMENT");
        }
        amplify.certify(hostsOf(updated));
        return node;
    }

    public ObjectNode delete(String appId, String name, String region) {
        AmplifyRequestShapes.check("DeleteDomainAssociation", request(appId, name));
        synchronized (amplify.lock(region)) {
            DomainAssociation domain = require(appId, name, region);
            // Described first, as its records say how far it had come.
            ObjectNode node = describe(domain);
            domains.delete(domain);
            return node;
        }
    }

    // -------------------------------------------------------------- requests

    /** {@code current} with the members {@code body} sends. */
    private DomainAssociation changed(DomainAssociation current, JsonNode body) {
        List<SubDomain> subDomains = body.path("subDomainSettings").isArray()
                ? subDomains(current, body.path("subDomainSettings")) : current.subDomains();
        String certificate = body.path("certificateSettings").path("type").stringValue(
                current.certificateType() == null ? AmplifyDomainStore.MANAGED : current.certificateType());
        String customArn = current.customCertificateArn();
        if (body.path("certificateSettings").isObject()) {
            customArn = CUSTOM.equals(certificate)
                    ? body.path("certificateSettings").path("customCertificateArn").stringValue("") : null;
        }
        if (customArn != null
                && (body.path("certificateSettings").isObject() || body.path("subDomainSettings").isArray())) {
            requireUsable(customArn, current.region(), subDomains.stream().map(current::hostOf).toList());
        }
        boolean sameCertificate = certificate.equals(current.certificateType());
        Verification verification = current.verification();
        String issuance = current.issuance();
        if (!sameCertificate) {
            // ACM fails a name it wants to review at once, with no record to verify it by.
            boolean review = !CUSTOM.equals(certificate) && DomainDns.needsReview(current.domainName());
            verification = review || CUSTOM.equals(certificate) ? null : verification(current.domainName());
            issuance = review ? DomainDns.REVIEW_FAILURE : null;
        }
        JsonNode patterns = body.path("autoSubDomainCreationPatterns");
        return new DomainAssociation(current.accountId(), current.region(), current.appId(), current.arn(),
                current.domainName(), body.path("enableAutoSubDomain").booleanValue(current.enableAutoSubDomain()),
                patterns.isArray() ? patterns.valueStream().map(pattern -> pattern.stringValue("")).toList()
                        : current.autoSubDomainCreationPatterns(),
                body.path("autoSubDomainIAMRole").stringValue(current.autoSubDomainIAMRole()), certificate, customArn,
                verification, current.target(), subDomains, current.records(),
                sameCertificate ? current.since() : domains.now(), current.certificateType() != null, issuance);
    }

    private List<SubDomain> subDomains(DomainAssociation domain, JsonNode settings) {
        if (settings.size() > AmplifyDomainStore.MAX_SUBDOMAINS) {
            throw limitExceeded("You have reached the maximum number of subdomains in this domain: "
                    + AmplifyDomainStore.MAX_SUBDOMAINS + ".");
        }
        List<SubDomain> subDomains = new ArrayList<>();
        Set<String> prefixes = new HashSet<>();
        for (JsonNode setting : settings) {
            SubDomain subDomain = new SubDomain(setting.path("prefix").stringValue(""),
                    setting.path("branchName").stringValue(""));
            requirePrefix(subDomain.prefix());
            if (!prefixes.add(DomainNames.asciiLowerCase(subDomain.prefix()))) {
                throw badRequest("The subdomain prefix " + subDomain.prefix() + " is used more than once.");
            }
            amplify.requireBranch(domain.appId(), subDomain.branchName(), domain.region());
            requireFree(domain, domain.hostOf(subDomain));
            subDomains.add(subDomain);
        }
        return List.copyOf(subDomains);
    }

    /** The asterisk stands alone (User Guide, "Setting up wildcard subdomains"). */
    private static void requirePrefix(String prefix) {
        if (!prefix.isEmpty() && !ROOT.equals(prefix)
                && (!PREFIX.matcher(prefix).matches() || prefix.endsWith("."))) {
            throw badRequest("The subdomain prefix " + prefix + " is invalid.");
        }
    }

    /** A host is of one distribution at a time (User Guide, "I get a CNAMEAlreadyExistsException error"). */
    private void requireFree(DomainAssociation domain, String host) {
        if (domains.isTaken(domain, host)) {
            throw badRequest("The host name " + host + " is already used by another domain association.");
        }
    }

    /** User Guide, "I get a 400 error for cross-account domain association", which a subdomain avoids. */
    private void requireOwnDomain(String region, String name, JsonNode settings) {
        boolean elsewhere = domains.inEveryAccount().stream().anyMatch(other ->
                !other.accountId().equals(regionResolver.getAccountId()) && other.region().equals(region)
                        && other.domainName().equalsIgnoreCase(name));
        if (elsewhere && settings.valueStream().allMatch(setting -> setting.path("prefix").stringValue("").isEmpty())) {
            throw badRequest("The requested domain cannot be used by this AWS account. Please contact AWS support for "
                    + "assistance.");
        }
    }

    /**
     * The certificate has to be an issued one in US East (N. Virginia), where CloudFront's are, that covers every
     * subdomain (User Guide, "Using SSL/TLS certificates").
     */
    private void requireUsable(String arn, String region, List<String> hosts) {
        if (arn.isEmpty()) {
            throw badRequest("The customCertificateArn is required for a certificate of the type " + CUSTOM + ".");
        }
        String certificateRegion = AwsRegions.globalRegionFor(region);
        Certificate certificate;
        try {
            certificate = acm.describeCertificate(arn, certificateRegion);
        } catch (AwsException e) {
            throw badRequest("The certificate " + arn + " was not found in " + certificateRegion + ".");
        }
        if (!arn.equals(certificate.getArn())) {
            // ACM finds it by its id, and would not see the domain as a user of it by another ARN.
            throw badRequest("The certificate " + arn + " was not found in " + certificateRegion + ".");
        }
        if (certificate.getStatus() != CertificateStatus.ISSUED) {
            throw badRequest("The certificate " + arn + " is not issued.");
        }
        List<String> names = Stream.concat(Stream.of(certificate.getDomainName()),
                        Stream.ofNullable(certificate.getSubjectAlternativeNames()).flatMap(List::stream))
                .map(DomainNames::asciiLowerCase).toList();
        for (String host : hosts) {
            String covered = DomainNames.asciiLowerCase(host);
            if (names.stream().noneMatch(name -> DomainNames.isCertifiedBy(covered, name))) {
                throw badRequest("The certificate " + arn + " does not cover " + host + ".");
            }
        }
    }

    private static List<String> hostsOf(DomainAssociation domain) {
        return domain.subDomains().stream().map(domain::hostOf).toList();
    }

    private Verification verification(String domainName) {
        ResourceRecord record = acm.dnsValidationRecord(DomainNames.withoutTrailingDot(domainName));
        return new Verification(record.name(), record.value());
    }

    private DomainAssociation require(String appId, String name, String region) {
        amplify.requireApp(appId, region);
        return domains.find(region, appId, name)
                .orElseThrow(() -> new AwsException("NotFoundException", "Domain " + name + " not found.", 404));
    }

    // --------------------------------------------------------------- answers

    private ObjectNode describe(DomainAssociation read) {
        DomainAssociation domain = domains.settled(read);
        String status = domain.failure() != null ? FAILED : !domains.hasCertificate(domain) ? "PENDING_VERIFICATION"
                : domain.subDomains().stream().allMatch(subDomain -> domains.isVerified(domain, subDomain))
                        ? "AVAILABLE" : "AWAITING_APP_CNAME";
        ObjectNode node = describe(domain, status, false);
        if (domain.failure() != null) {
            node.put("statusReason", domain.failure());
        }
        String updateStatus = switch (status) {
            case "AVAILABLE" -> "UPDATE_COMPLETE";
            case FAILED -> "UPDATE_FAILED";
            default -> status;
        };
        return node.put("updateStatus", domain.updated() ? updateStatus : null);
    }

    /** @param created whether it is the answer of its creation, which knows no records and echoes an empty prefix */
    private ObjectNode describe(DomainAssociation domain, String status, boolean created) {
        String verification = created || domain.verification() == null ? null
                : domain.verification().name() + " CNAME " + domain.verification().target();
        ObjectNode node = MAPPER.createObjectNode()
                .put("domainAssociationArn", domain.arn())
                .put("domainName", domain.domainName())
                .put("enableAutoSubDomain", domain.enableAutoSubDomain())
                .put("autoSubDomainIAMRole", domain.autoSubDomainIAMRole())
                .put("domainStatus", status)
                .putNull("statusReason")
                .put("certificateVerificationDNSRecord", verification);
        if (domain.autoSubDomainCreationPatterns() == null) {
            node.putNull("autoSubDomainCreationPatterns");
        } else {
            ArrayNode patterns = node.putArray("autoSubDomainCreationPatterns");
            domain.autoSubDomainCreationPatterns().forEach(patterns::add);
        }
        node.putObject("certificate")
                .put("type", domain.certificateType())
                .put("customCertificateArn", domain.customCertificateArn())
                .put("certificateVerificationDNSRecord", verification);
        ArrayNode subDomains = node.putArray("subDomains");
        for (SubDomain subDomain : domain.subDomains()) {
            boolean root = subDomain.prefix().isEmpty();
            ObjectNode described = subDomains.addObject()
                    .put("verified", !created && domains.isVerified(domain, subDomain))
                    .put("dnsRecord", (root ? ROOT : subDomain.prefix()) + " CNAME "
                            + (created ? "<pending>" : domain.target()));
            described.putObject("subDomainSetting")
                    .put("prefix", root && !created ? null : subDomain.prefix())
                    .put("branchName", subDomain.branchName());
        }
        return node;
    }

    private static ObjectNode request(String appId, String name) {
        return MAPPER.createObjectNode().put("appId", appId).put("domainName", name);
    }

    private static AwsException badRequest(String message) {
        return new AwsException(AmplifyRequestShapes.BAD_REQUEST, message, 400);
    }

    private static AwsException limitExceeded(String message) {
        return new AwsException("LimitExceededException", message, 429);
    }
}
