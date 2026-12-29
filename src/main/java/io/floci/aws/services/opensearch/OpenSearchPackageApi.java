package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.opensearch.OpenSearchPackageService.DomainPackage;
import io.floci.aws.services.opensearch.OpenSearchPackageService.Filter;
import io.floci.aws.services.opensearch.OpenSearchPackageService.NewPackage;
import io.floci.aws.services.opensearch.OpenSearchPackageService.PackageUpdate;
import io.floci.aws.services.opensearch.OpenSearchPackageService.RequestedAssociation;
import io.floci.aws.services.opensearch.OpenSearchPackageService.Source;
import io.floci.aws.services.opensearch.model.OpenSearchPackage;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.Association;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.Configuration;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.Encryption;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.KeyStoreAccess;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.Plugin;
import io.floci.aws.services.opensearch.model.OpenSearchPackage.Version;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Reads the requests and writes the answers of the package operations, which the OpenSearch Service API and the legacy
 * one share: a legacy answer leaves out the members that API does not have.
 */
@ApplicationScoped
public class OpenSearchPackageApi {

    private final OpenSearchPackageService packages;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public OpenSearchPackageApi(OpenSearchPackageService packages, RegionResolver regionResolver,
                                ObjectMapper objectMapper) {
        this.packages = packages;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    Response create(HttpHeaders headers, String body, boolean legacy) {
        ObjectNode request = checked("CreatePackage", body, legacy);
        OpenSearchPackage created = packages.create(new NewPackage(text(request, "PackageName"),
                text(request, "PackageType"), text(request, "PackageDescription"), text(request, "EngineVersion"),
                source(request), configuration(request.path("PackageConfiguration")),
                bool(request.path("PackageVendingOptions"), "VendingEnabled"), encryption(request)),
                regionResolver.resolveRegion(headers));
        return details(created, "COPYING", null, legacy);
    }

    Response update(HttpHeaders headers, String body, boolean legacy) {
        ObjectNode request = checked("UpdatePackage", body, legacy);
        String id = checkedId(text(request, "PackageID"));
        OpenSearchPackage updated = packages.update(new PackageUpdate(id, text(request, "PackageDescription"),
                text(request, "CommitMessage"), source(request), configuration(request.path("PackageConfiguration")),
                encryption(request)), regionResolver.resolveRegion(headers));
        // The new version becomes the available one once it is copied, so this answer still names the one before.
        List<Version> versions = updated.versions();
        int available = updated.failure() == null ? versions.size() - 2 : versions.size() - 1;
        return details(updated, "COPYING", available < 0 ? null : versions.get(available), legacy);
    }

    Response delete(HttpHeaders headers, String id, boolean legacy) {
        OpenSearchPackage deleted = packages.delete(checkedId(id), regionResolver.resolveRegion(headers));
        return details(deleted, "DELETED", deleted.current(), legacy);
    }

    Response describe(HttpHeaders headers, String body, boolean legacy) {
        ObjectNode request = checked("DescribePackages", body, legacy);
        List<Filter> filters = new ArrayList<>();
        request.path("Filters").forEach(filter -> filters.add(new Filter(text(filter, "Name") == null ? ""
                : text(filter, "Name"), JsonNodes.asTexts(filter.path("Value")))));
        return page("PackageDetailsList", packages.describe(filters, maxResults(request), text(request, "NextToken"),
                regionResolver.resolveRegion(headers)),
                stored -> packageDetails(stored, stored.status(), stored.current(), legacy));
    }

    Response updateScope(HttpHeaders headers, String body) {
        ObjectNode request = checked("UpdatePackageScope", body, false);
        packages.updateScope(text(request, "PackageID"), regionResolver.resolveRegion(headers));
        return Response.ok(request).build();
    }

    Response history(HttpHeaders headers, String id, String maxResults, String nextToken, boolean legacy) {
        ObjectNode request = listRequest("GetPackageVersionHistory", "PackageID", checkedId(id), maxResults, nextToken,
                legacy);
        ObjectNode response = pageNode("PackageVersionHistoryList", packages.history(id, maxResults(request), nextToken,
                regionResolver.resolveRegion(headers)), version -> version(version, legacy));
        return Response.ok(response.put("PackageID", id)).build();
    }

    Response domainsOf(HttpHeaders headers, String id, String maxResults, String nextToken, boolean legacy) {
        ObjectNode request = listRequest("ListDomainsForPackage", "PackageID", checkedId(id), maxResults, nextToken,
                legacy);
        return page("DomainPackageDetailsList", packages.domainsOf(id, maxResults(request), nextToken,
                regionResolver.resolveRegion(headers)), entry -> domainPackage(entry, legacy));
    }

    Response packagesOf(HttpHeaders headers, String domain, String maxResults, String nextToken, boolean legacy) {
        ObjectNode request = listRequest("ListPackagesForDomain", "DomainName", domain, maxResults, nextToken, legacy);
        return page("DomainPackageDetailsList", packages.packagesOf(domain, maxResults(request), nextToken,
                regionResolver.resolveRegion(headers)), entry -> domainPackage(entry, legacy));
    }

    Response associate(HttpHeaders headers, String id, String domain, String body, boolean legacy) {
        ObjectNode request = OpenSearchRequestShapes.read(objectMapper, body);
        request.put("PackageID", id).put("DomainName", domain);
        OpenSearchRequestShapes.check("AssociatePackage", request);
        return domainPackageDetails(packages.associate(association(request), domain,
                regionResolver.resolveRegion(headers)), legacy);
    }

    Response associateAll(HttpHeaders headers, String body) {
        ObjectNode request = checked("AssociatePackages", body, false);
        List<RequestedAssociation> requested = new ArrayList<>();
        request.path("PackageList").forEach(entry -> requested.add(association(entry)));
        return domainPackageList(packages.associateAll(requested, text(request, "DomainName"),
                regionResolver.resolveRegion(headers)));
    }

    Response dissociate(HttpHeaders headers, String id, String domain, boolean legacy) {
        OpenSearchRequestShapes.check("DissociatePackage",
                objectMapper.createObjectNode().put("PackageID", id).put("DomainName", domain));
        return domainPackageDetails(packages.dissociate(id, domain, regionResolver.resolveRegion(headers)), legacy);
    }

    Response dissociateAll(HttpHeaders headers, String body) {
        ObjectNode request = checked("DissociatePackages", body, false);
        return domainPackageList(packages.dissociateAll(JsonNodes.asTexts(request.path("PackageList")),
                text(request, "DomainName"), regionResolver.resolveRegion(headers)));
    }

    private ObjectNode checked(String operation, String body, boolean legacy) {
        ObjectNode request = OpenSearchRequestShapes.read(objectMapper, body);
        check(operation, request, legacy);
        return request;
    }

    private static void check(String operation, ObjectNode request, boolean legacy) {
        if (legacy) {
            OpenSearchRequestShapes.checkLegacy(operation, request);
        } else {
            OpenSearchRequestShapes.check(operation, request);
        }
    }

    /** The legacy model publishes no pattern for a package ID, and AWS was captured applying the newer API's there. */
    private String checkedId(String id) {
        OpenSearchRequestShapes.check("DeletePackage", objectMapper.createObjectNode().put("PackageID", id));
        return id;
    }

    /** A list operation's request as its shape describes it, its page size a number when the query gives one. */
    private ObjectNode listRequest(String operation, String member, String value, String maxResults,
                                   String nextToken, boolean legacy) {
        ObjectNode request = objectMapper.createObjectNode().put(member, value);
        if (maxResults != null) {
            if (maxResults.matches("-?[0-9]{1,9}")) {
                request.put("MaxResults", Integer.parseInt(maxResults));
            } else {
                request.put("MaxResults", maxResults);
            }
        }
        if (nextToken != null) {
            request.put("NextToken", nextToken);
        }
        check(operation, request, legacy);
        return request;
    }

    private static RequestedAssociation association(JsonNode entry) {
        JsonNode keyStore = entry.path("AssociationConfiguration").path("KeyStoreAccessOption");
        return new RequestedAssociation(text(entry, "PackageID"), entry.hasNonNull("PrerequisitePackageIDList")
                ? JsonNodes.asTexts(entry.path("PrerequisitePackageIDList")) : null, keyStore.isObject()
                ? new KeyStoreAccess(bool(keyStore, "KeyStoreAccessEnabled"), text(keyStore, "KeyAccessRoleArn"))
                : null);
    }

    private static Source source(JsonNode request) {
        JsonNode source = request.path("PackageSource");
        return new Source(text(source, "S3BucketName"), text(source, "S3Key"));
    }

    private static Configuration configuration(JsonNode node) {
        return !node.isObject() ? null : new Configuration(text(node, "LicenseRequirement"),
                text(node, "LicenseFilepath"), text(node, "ConfigurationRequirement"),
                bool(node, "RequiresRestartForConfigurationUpdate"));
    }

    private static Encryption encryption(JsonNode request) {
        JsonNode node = request.path("PackageEncryptionOptions");
        return !node.isObject() ? null : new Encryption(bool(node, "EncryptionEnabled"),
                text(node, "KmsKeyIdentifier"));
    }

    private Response details(OpenSearchPackage stored, String status, Version available, boolean legacy) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("PackageDetails", packageDetails(stored, status, available, legacy));
        return Response.ok(response).build();
    }

    private ObjectNode packageDetails(OpenSearchPackage stored, String status, Version available, boolean legacy) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("PackageID", stored.id()).put("PackageName", stored.name()).put("PackageType", stored.type())
                .put("PackageDescription", stored.description()).put("PackageStatus", status)
                .put("CreatedAt", seconds(stored.createdAt())).put("LastUpdatedAt", seconds(stored.lastUpdatedAt()))
                .put("AvailablePackageVersion", available == null ? null : available.label());
        node.set("ErrorDetails", error(stored.status().equals(status) ? stored.failure() : null));
        if (legacy) {
            return node;
        }
        if (stored.engineVersion() != null) {
            node.put("EngineVersion", stored.engineVersion());
        }
        if (!OpenSearchPackage.DICTIONARY.equals(stored.type())) {
            node.put("PackageOwner", stored.ownerId()).putArray("AllowListedUserList");
        }
        if (stored.vendingEnabled() != null) {
            node.putObject("PackageVendingOptions").put("VendingEnabled", stored.vendingEnabled());
        }
        if (stored.encryption() != null) {
            node.putObject("PackageEncryptionOptions").put("EncryptionEnabled", stored.encryption().enabled())
                    .put("KmsKeyIdentifier", stored.encryption().kmsKeyIdentifier());
        }
        if (available != null && available.plugin() != null) {
            node.set("AvailablePluginProperties", plugin(available.plugin()));
        }
        if (available != null && available.configuration() != null) {
            node.set("AvailablePackageConfiguration", configuration(available.configuration()));
        }
        return node;
    }

    private ObjectNode version(Version version, boolean legacy) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("PackageVersion", version.label()).put("CommitMessage", version.commitMessage())
                .put("CreatedAt", seconds(version.createdAt()));
        if (!legacy && version.plugin() != null) {
            node.set("PluginProperties", plugin(version.plugin()));
        }
        if (!legacy && version.configuration() != null) {
            node.set("PackageConfiguration", configuration(version.configuration()));
        }
        return node;
    }

    private ObjectNode plugin(Plugin plugin) {
        return objectMapper.createObjectNode().put("Name", plugin.name()).put("Description", plugin.description())
                .put("Version", plugin.version()).put("ClassName", plugin.className())
                .put("UncompressedSizeInBytes", plugin.uncompressedSize());
    }

    private ObjectNode configuration(Configuration configuration) {
        return objectMapper.createObjectNode().put("LicenseRequirement", configuration.licenseRequirement())
                .put("LicenseFilepath", configuration.licenseFilepath())
                .put("ConfigurationRequirement", configuration.configurationRequirement())
                .put("RequiresRestartForConfigurationUpdate", configuration.requiresRestart());
    }

    private Response domainPackageDetails(DomainPackage entry, boolean legacy) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("DomainPackageDetails", domainPackage(entry, legacy));
        return Response.ok(response).build();
    }

    private Response domainPackageList(List<DomainPackage> entries) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = response.putArray("DomainPackageDetailsList");
        entries.forEach(entry -> list.add(domainPackage(entry, false)));
        return Response.ok(response).build();
    }

    private ObjectNode domainPackage(DomainPackage entry, boolean legacy) {
        OpenSearchPackage associated = entry.associated();
        Association association = entry.association();
        boolean associating = "ASSOCIATING".equals(entry.status());
        ObjectNode node = objectMapper.createObjectNode();
        node.put("PackageID", associated.id()).put("PackageName", associated.name())
                .put("PackageType", associated.type()).put("DomainName", entry.domainName())
                .put("DomainPackageStatus", entry.status()).put("LastUpdated", seconds(association.updatedAt()))
                .put("PackageVersion", "v" + association.version())
                .put("ReferencePath", associating || !OpenSearchPackage.DICTIONARY.equals(associated.type()) ? null
                        : OpenSearchDomainManager.dictionaryPath(associated.id()));
        node.set("ErrorDetails", error(associating ? null : association.failure()));
        if (legacy) {
            return node;
        }
        node.set("PrerequisitePackageIDList", association.prerequisites() == null ? null
                : objectMapper.valueToTree(association.prerequisites()));
        ObjectNode configuration = null;
        if (association.keyStoreAccess() != null) {
            configuration = objectMapper.createObjectNode();
            configuration.putObject("KeyStoreAccessOption")
                    .put("KeyStoreAccessEnabled", association.keyStoreAccess().enabled())
                    .put("KeyAccessRoleArn", association.keyStoreAccess().roleArn());
        }
        node.set("AssociationConfiguration", configuration);
        return node;
    }

    private ObjectNode error(String message) {
        return message == null ? null
                : objectMapper.createObjectNode().put("ErrorType", "").put("ErrorMessage", message);
    }

    private <T> Response page(String member, PaginatedResult<T> page, Function<T, ObjectNode> node) {
        return Response.ok(pageNode(member, page, node)).build();
    }

    private <T> ObjectNode pageNode(String member, PaginatedResult<T> page, Function<T, ObjectNode> node) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = response.putArray(member);
        page.items().forEach(item -> list.add(node.apply(item)));
        return response.put("NextToken", page.nextToken());
    }

    private static double seconds(long millis) {
        return millis / 1000.0;
    }

    private static Integer maxResults(JsonNode request) {
        return request.hasNonNull("MaxResults") ? JsonNodes.asInt(request.get("MaxResults"), 0) : null;
    }

    private static String text(JsonNode node, String member) {
        return JsonNodes.asText(node.path(member), null);
    }

    private static Boolean bool(JsonNode node, String member) {
        return node.hasNonNull(member) ? JsonNodes.asBoolean(node.get(member), false) : null;
    }
}
