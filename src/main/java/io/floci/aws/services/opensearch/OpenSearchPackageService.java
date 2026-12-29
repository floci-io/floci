package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.OpenSearchPackage;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.Association;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.Configuration;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.Encryption;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.KeyStoreAccess;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.Plugin;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.Version;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Packages and their associations with domains. A change has taken effect by the next read; its own answer carries the
 * status AWS answers first. A dictionary's file is placed in the domain's container, where an analyzer reads it at
 * {@code analyzers/<package ID>}.
 */
@ApplicationScoped
public class OpenSearchPackageService {

    private static final Logger LOG = Logger.getLogger(OpenSearchPackageService.class);

    private static final int MAX_PAGE = 100;
    private static final int MAX_CUSTOM_PLUGINS = 25;
    private static final int MAX_DOMAIN_PLUGINS = 20;
    private static final String NOT_FOUND = "Package not found.";
    // As captured, the space at the end included.
    private static final String NOT_READY =
            "The domain is not on the latest software version. Upgrade the domain to start using this feature. ";
    private static final Map<String, Function<OpenSearchPackage, String>> FILTERS = Map.of(
            "PackageID", OpenSearchPackage::id,
            "PackageName", OpenSearchPackage::name,
            "PackageStatus", OpenSearchPackage::status,
            "PackageType", OpenSearchPackage::type,
            "EngineVersion", stored -> String.valueOf(stored.engineVersion()),
            "PackageOwner", OpenSearchPackage::ownerId);

    private final OpenSearchPackageStore store;
    private final OpenSearchService domains;
    private final OpenSearchDomainManager domainManager;
    private final S3Service s3;
    private final RegionResolver regionResolver;
    private final Clock clock;

    @Inject
    public OpenSearchPackageService(OpenSearchPackageStore store, OpenSearchService domains,
                                    OpenSearchDomainManager domainManager, S3Service s3,
                                    RegionResolver regionResolver, Clock clock) {
        this.store = store;
        this.domains = domains;
        this.domainManager = domainManager;
        this.s3 = s3;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    /** Where a package's file is. */
    public record Source(String bucket, String key) {
    }

    public record NewPackage(String name, String type, String description, String engineVersion, Source source,
                             Configuration configuration, Boolean vendingEnabled, Encryption encryption) {
    }

    /** What an update changes besides the file; a null member stays as it is. */
    public record PackageUpdate(String id, String description, String commitMessage, Source source,
                                Configuration configuration, Encryption encryption) {
    }

    public record RequestedAssociation(String packageId, List<String> prerequisites, KeyStoreAccess keyStoreAccess) {
    }

    /** A package's association with a domain, in {@code status}. */
    public record DomainPackage(OpenSearchPackage associated, String domainName, Association association,
                                String status) {
    }

    /** One filter of a describe request. */
    public record Filter(String name, List<String> values) {
    }

    public OpenSearchPackage create(NewPackage requested, String region) {
        boolean plugin = OpenSearchPackage.PLUGIN.equals(requested.type());
        if (OpenSearchPackage.DICTIONARY.equals(requested.type()) && requested.encryption() != null) {
            throw unsupported("PackageEncryptionOptions");
        }
        if (!plugin && requested.engineVersion() != null) {
            throw unsupported("EngineVersion");
        }
        if (plugin && requested.engineVersion() == null) {
            throw invalid("EngineVersion is required for a package of type ZIP-PLUGIN.");
        }
        byte[] content = read(requested.source(), region);
        Optional<Plugin> read = plugin ? OpenSearchPluginArchive.read(content, requested.engineVersion())
                : Optional.empty();
        String accountId = regionResolver.getAccountId();
        synchronized (store.lock(accountId, region)) {
            List<OpenSearchPackage> existing = store.list(accountId, region);
            // A plugin's packages for the engine versions a domain is upgraded through share their name.
            if (existing.stream().anyMatch(other -> other.name().equals(requested.name())
                    && !(plugin && isPlugin(other) && !requested.engineVersion().equals(other.engineVersion())))) {
                throw new AwsException("BaseException", "Package is already in desired state", 400);
            }
            if (plugin && existing.stream().filter(OpenSearchPackageService::isPlugin).count() >= MAX_CUSTOM_PLUGINS) {
                throw new AwsException("LimitExceededException", "An account can have at most " + MAX_CUSTOM_PLUGINS
                        + " custom plugins in a Region.", 409);
            }
            long now = clock.millis();
            String failure = failure(plugin, read);
            List<Version> versions = failure != null ? List.of()
                    : List.of(new Version(1, null, now, requested.configuration(), read.orElse(null)));
            OpenSearchPackage created = new OpenSearchPackage(newId(accountId, region), requested.name(),
                    requested.type(), requested.description(), requested.engineVersion(), accountId, region, now, now,
                    requested.vendingEnabled(), requested.encryption(), versions, Map.of(), failure);
            if (OpenSearchPackage.DICTIONARY.equals(requested.type())) {
                store.putFile(created, 1, content);
            }
            store.put(created);
            return created;
        }
    }

    /** Adds a version. The domains that use the package keep theirs until it is associated with them again. */
    public OpenSearchPackage update(PackageUpdate update, String region) {
        String accountId = regionResolver.getAccountId();
        OpenSearchPackage before = require(accountId, region, update.id());
        byte[] content = read(update.source(), region);
        boolean plugin = isPlugin(before);
        if (OpenSearchPackage.DICTIONARY.equals(before.type()) && update.encryption() != null) {
            throw unsupported("PackageEncryptionOptions");
        }
        Optional<Plugin> read = plugin ? OpenSearchPluginArchive.read(content, before.engineVersion())
                : Optional.empty();
        synchronized (store.lock(accountId, region)) {
            OpenSearchPackage stored = require(accountId, region, update.id());
            Version current = stored.current();
            int number = current == null ? 1 : current.number() + 1;
            long now = clock.millis();
            String failure = failure(plugin, read);
            List<Version> versions = new ArrayList<>(stored.versions());
            if (failure == null) {
                Configuration configuration = update.configuration() != null || current == null
                        ? update.configuration() : current.configuration();
                versions.add(new Version(number, update.commitMessage(), now, configuration, read.orElse(null)));
            }
            OpenSearchPackage updated = new OpenSearchPackage(stored.id(), stored.name(), stored.type(),
                    update.description() == null ? stored.description() : update.description(),
                    stored.engineVersion(), accountId, region, stored.createdAt(), now, stored.vendingEnabled(),
                    update.encryption() == null ? stored.encryption() : update.encryption(), versions,
                    stored.associations(), failure);
            if (OpenSearchPackage.DICTIONARY.equals(stored.type())) {
                store.putFile(updated, number, content);
            }
            store.put(updated);
            return updated;
        }
    }

    public OpenSearchPackage delete(String id, String region) {
        String accountId = regionResolver.getAccountId();
        synchronized (store.lock(accountId, region)) {
            OpenSearchPackage stored = require(accountId, region, id);
            if (!stored.associations().isEmpty()) {
                throw invalid("Operation not allowed. Package is in use.");
            }
            store.delete(stored);
            return stored;
        }
    }

    /** AWS lets only the accounts it has enrolled share a package, and refuses the others as captured. */
    public void updateScope(String id, String region) {
        require(regionResolver.getAccountId(), region, id);
        throw invalid("Operation not allowed. This account is not authorized to perform this operation.");
    }

    public PaginatedResult<OpenSearchPackage> describe(List<Filter> filters, Integer maxResults, String nextToken,
                                                       String region) {
        Predicate<OpenSearchPackage> matching = stored -> true;
        for (Filter filter : filters) {
            Function<OpenSearchPackage, String> member = FILTERS.get(filter.name());
            if (member == null) {
                throw invalid("A filter needs a Name.");
            }
            matching = matching.and(stored -> filter.values().contains(member.apply(stored)));
        }
        return page(store.list(regionResolver.getAccountId(), region).stream().filter(matching).toList(),
                OpenSearchPackage::id, maxResults, nextToken, "packages", region);
    }

    /** The package's versions, newest first. */
    public PaginatedResult<Version> history(String id, Integer maxResults, String nextToken, String region) {
        OpenSearchPackage stored = require(regionResolver.getAccountId(), region, id);
        return page(stored.versions(), version -> "%010d".formatted(Integer.MAX_VALUE - version.number()), maxResults,
                nextToken, "history:" + id, region);
    }

    /** The domains that use a package, none for one that does not exist, as captured. */
    public PaginatedResult<DomainPackage> domainsOf(String id, Integer maxResults, String nextToken, String region) {
        List<DomainPackage> associated = store.find(regionResolver.getAccountId(), region, id).stream()
                .flatMap(stored -> stored.associations().keySet().stream().map(domain -> settled(stored, domain)))
                .toList();
        return page(associated, DomainPackage::domainName, maxResults, nextToken, "domains:" + id, region);
    }

    /** The packages a domain uses, none for a domain that does not exist, as captured. */
    public PaginatedResult<DomainPackage> packagesOf(String domainName, Integer maxResults, String nextToken,
                                                     String region) {
        List<DomainPackage> associated = store.list(regionResolver.getAccountId(), region).stream()
                .filter(stored -> stored.associations().containsKey(domainName))
                .map(stored -> settled(stored, domainName)).toList();
        return page(associated, entry -> entry.associated().id(), maxResults, nextToken, "domain:" + domainName,
                region);
    }

    public DomainPackage associate(RequestedAssociation requested, String domainName, String region) {
        return associate(List.of(requested), domainName, region, id -> NOT_FOUND).getFirst();
    }

    public List<DomainPackage> associateAll(List<RequestedAssociation> requested, String domainName, String region) {
        return associate(requested, domainName, region,
                id -> "Operation not allowed. Package with id " + id + " not found.");
    }

    /** Associates each package in its current version, or none when one of them is refused. */
    private List<DomainPackage> associate(List<RequestedAssociation> requested, String domainName, String region,
                                          Function<String, String> notFound) {
        String accountId = regionResolver.getAccountId();
        List<DomainPackage> answer = new ArrayList<>();
        Domain domain;
        boolean newVersion = false;
        synchronized (store.lock(accountId, region)) {
            domain = domains.findDomain(domainName, region).filter(found -> !found.isDeleted())
                    .orElseThrow(() -> invalid("The domain " + domainName + " does not exist."));
            Set<String> ids = distinct(requested.stream().map(RequestedAssociation::packageId).toList());
            List<OpenSearchPackage> packages = requested.stream().map(entry -> store
                    .find(accountId, region, entry.packageId())
                    .orElseThrow(() -> invalid(notFound.apply(entry.packageId())))).toList();
            if (domain.isProcessing()) {
                throw invalid(NOT_READY);
            }
            requireAssociable(requested, packages, domain, ids, region);
            for (int index = 0; index < packages.size(); index++) {
                OpenSearchPackage stored = packages.get(index);
                RequestedAssociation entry = requested.get(index);
                Association before = stored.associations().get(domainName);
                int version = stored.current().number();
                Association association = new Association(version, clock.millis(), entry.prerequisites(),
                        entry.keyStoreAccess(), place(domain, stored, version));
                OpenSearchPackage updated = store.putAssociation(stored, domainName, association);
                newVersion |= before != null && before.version() != version;
                answer.add(new DomainPackage(updated, domainName, association, "ASSOCIATING"));
            }
        }
        if (newVersion) {
            domainManager.refreshSearchAnalyzers(domain);
        }
        return answer;
    }

    private void requireAssociable(List<RequestedAssociation> requested, List<OpenSearchPackage> packages,
                                   Domain domain, Set<String> ids, String region) {
        List<OpenSearchPackage> associated = store.list(regionResolver.getAccountId(), region).stream()
                .filter(stored -> stored.associations().containsKey(domain.getDomainName())).toList();
        Set<String> present = new HashSet<>(ids);
        associated.forEach(stored -> present.add(stored.id()));
        for (RequestedAssociation entry : requested) {
            for (String prerequisite : entry.prerequisites() == null ? List.<String>of() : entry.prerequisites()) {
                if (!present.contains(prerequisite)) {
                    throw invalid("Operation not allowed. Prerequisite package " + prerequisite
                            + " is not associated to this domain.");
                }
            }
        }
        for (OpenSearchPackage stored : packages) {
            if (stored.failure() != null) {
                throw invalid("Operation not allowed. Package " + stored.id() + " is not available.");
            }
            if (isPlugin(stored)) {
                requirePluginPrerequisites(stored, domain);
            }
        }
        Set<String> plugins = new HashSet<>();
        associated.stream().filter(OpenSearchPackageService::isPlugin).forEach(stored -> plugins.add(stored.id()));
        packages.stream().filter(OpenSearchPackageService::isPlugin).forEach(stored -> plugins.add(stored.id()));
        if (plugins.size() > MAX_DOMAIN_PLUGINS) {
            throw invalid("Operation not allowed. A domain can have at most " + MAX_DOMAIN_PLUGINS + " plugins.");
        }
    }

    /** The Developer Guide's prerequisites for a custom plugin. */
    private static void requirePluginPrerequisites(OpenSearchPackage plugin, Domain domain) {
        if (!plugin.engineVersion().equals(domain.getEngineVersion())) {
            throw invalid("Operation not allowed. Package " + plugin.id() + " is for " + plugin.engineVersion()
                    + ", and the domain runs " + domain.getEngineVersion() + ".");
        }
        if (domain.getNodeToNodeEncryptionOptions() == null || !domain.getNodeToNodeEncryptionOptions().isEnabled()
                || domain.getEncryptionAtRestOptions() == null || !domain.getEncryptionAtRestOptions().isEnabled()
                || domain.getDomainEndpointOptions() == null
                || !domain.getDomainEndpointOptions().isEnforceHttps()) {
            throw invalid("Operation not allowed. A plugin needs a domain with node-to-node encryption, encryption at"
                    + " rest and EnforceHTTPS enabled.");
        }
    }

    public DomainPackage dissociate(String id, String domainName, String region) {
        if (domains.findDomain(domainName, region).filter(found -> !found.isDeleted() && !found.isProcessing())
                .isEmpty()) {
            throw invalid(NOT_READY);
        }
        return dissociateAll(List.of(id), domainName, region).getFirst();
    }

    private static Set<String> distinct(List<String> ids) {
        Set<String> distinct = new HashSet<>(ids);
        if (distinct.size() < ids.size()) {
            throw invalid("Operation not allowed. Duplicate packages found in the request.");
        }
        return distinct;
    }

    /**
     * Ends the associations, or none when one of the packages is not associated. As the Developer Guide says of a
     * plugin and its license and configuration packages, the packages that need a dissociated one go with it.
     */
    public List<DomainPackage> dissociateAll(List<String> ids, String domainName, String region) {
        String accountId = regionResolver.getAccountId();
        synchronized (store.lock(accountId, region)) {
            Set<String> ended = distinct(ids);
            List<OpenSearchPackage> packages = ids.stream().map(id -> store.find(accountId, region, id)
                    .filter(stored -> stored.associations().containsKey(domainName))
                    .orElseThrow(() -> invalid("Package is not associated to this domain."))).toList();
            if (domains.findDomain(domainName, region).filter(Domain::isProcessing).isPresent()) {
                throw invalid(NOT_READY);
            }
            List<DomainPackage> answer = new ArrayList<>();
            for (OpenSearchPackage stored : packages) {
                answer.add(new DomainPackage(stored, domainName, stored.associations().get(domainName),
                        "DISSOCIATING"));
                store.putAssociation(stored, domainName, null);
            }
            Optional<OpenSearchPackage> dependent = dependent(accountId, region, domainName, ended);
            while (dependent.isPresent()) {
                store.putAssociation(dependent.get(), domainName, null);
                ended.add(dependent.get().id());
                dependent = dependent(accountId, region, domainName, ended);
            }
            return answer;
        }
    }

    private Optional<OpenSearchPackage> dependent(String accountId, String region, String domainName,
                                                  Set<String> ended) {
        return store.list(accountId, region).stream().filter(stored -> {
            Association association = stored.associations().get(domainName);
            return association != null && association.prerequisites() != null
                    && association.prerequisites().stream().anyMatch(ended::contains);
        }).findFirst();
    }

    /** Places a dictionary in the domain's container. Returns why it could not, null when it could. */
    private String place(Domain domain, OpenSearchPackage stored, int version) {
        Optional<byte[]> content = store.file(stored, version);
        if (content.isEmpty()) {
            return null;
        }
        try {
            domainManager.placeDictionary(domain, stored.id(), content.get());
            return null;
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not place package {0} in the container of OpenSearch domain {1}", stored.id(),
                    domain.getDomainName());
            return "The package could not be copied to the domain.";
        }
    }

    private static DomainPackage settled(OpenSearchPackage stored, String domainName) {
        Association association = stored.associations().get(domainName);
        return new DomainPackage(stored, domainName, association,
                association.failure() == null ? "ACTIVE" : "ASSOCIATION_FAILED");
    }

    private byte[] read(Source source, String region) {
        if (source.bucket() != null && source.key() != null && s3.ownsBucket(source.bucket())
                && s3.findBucketRegion(source.bucket()).filter(region::equals).isPresent()) {
            try {
                return s3.getObject(source.bucket(), source.key()).getData();
            } catch (AwsException e) {
                LOG.debugv("Package file s3://{0}/{1} is not accessible: {2}", source.bucket(), source.key(),
                        e.getMessage());
            }
        }
        throw invalid("Package file not accessible. Please validate that you have access to the S3 object and S3"
                + " bucket is present in the same region.");
    }

    private <T> PaginatedResult<T> page(List<T> all, Function<T, String> cursorOf, Integer maxResults,
                                        String nextToken, String list, String region) {
        if (maxResults != null && maxResults < 0) {
            throw invalid("MaxResults must not be negative.");
        }
        return Pagination.paginate(all, cursorOf, maxResults == null || maxResults == 0 ? MAX_PAGE : maxResults,
                nextToken, "opensearch:" + list + ":" + regionResolver.getAccountId() + ":" + region,
                token -> invalid("Pagination token provided is invalid"));
    }

    private OpenSearchPackage require(String accountId, String region, String id) {
        return store.find(accountId, region, id).orElseThrow(() -> invalid(NOT_FOUND));
    }

    private String newId(String accountId, String region) {
        String id;
        do {
            id = "F" + ThreadLocalRandom.current().nextInt(100_000_000, 1_000_000_000);
        } while (store.find(accountId, region, id).isPresent());
        return id;
    }

    private static String failure(boolean plugin, Optional<Plugin> read) {
        return plugin && read.isEmpty()
                ? "PluginValidationFailureReason : The provided plugin could not be loaded" : null;
    }

    private static boolean isPlugin(OpenSearchPackage stored) {
        return OpenSearchPackage.PLUGIN.equals(stored.type());
    }

    private static AwsException unsupported(String option) {
        return invalid("Operation not allowed. Unsupported option [" + option + "] specified in the request.");
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
