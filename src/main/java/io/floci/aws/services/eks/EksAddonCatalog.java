package io.floci.aws.services.eks;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eks.model.AddonInfo;
import io.floci.aws.services.eks.model.AddonVersionInfo;
import io.floci.aws.services.eks.model.Compatibility;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@ApplicationScoped
public class EksAddonCatalog {

    private static final Logger LOG = Logger.getLogger(EksAddonCatalog.class);
    private static final String CATALOG_RESOURCE_NAME = "eks/addon-versions.json";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private volatile List<AddonInfo> addons;

    public EksAddonCatalog() {
        // Loaded lazily on first access.
    }

    public EksAddonCatalog(List<AddonInfo> addons) {
        this.addons = addons != null ? List.copyOf(addons) : List.of();
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    record CatalogWrapper(List<AddonInfo> addons) {}

    private List<AddonInfo> getAddons() {
        if (addons == null) {
            synchronized (this) {
                if (addons == null) {
                    addons = loadCatalog();
                }
            }
        }
        return addons;
    }

    private List<AddonInfo> loadCatalog() {
        try (InputStream is = Thread.currentThread().getContextClassLoader().getResourceAsStream(CATALOG_RESOURCE_NAME)) {
            if (is == null) {
                LOG.warnv("EKS addon versions catalog resource not found: {0}", CATALOG_RESOURCE_NAME);
                return List.of();
            }
            CatalogWrapper wrapper = MAPPER.readValue(is, CatalogWrapper.class);
            return wrapper.addons() != null ? List.copyOf(wrapper.addons()) : List.of();
        } catch (JacksonException | IOException e) {
            LOG.errorv(e, "Failed to load EKS addon versions catalog from {0}", CATALOG_RESOURCE_NAME);
            return List.of();
        }
    }

    public List<AddonInfo> allAddons() {
        return getAddons();
    }

    public Optional<AddonInfo> findAddon(String addonName) {
        if (addonName == null || addonName.isBlank()) {
            return Optional.empty();
        }
        String normalized = addonName.trim();
        return getAddons().stream()
                .filter(a -> a.addonName().equalsIgnoreCase(normalized))
                .findFirst();
    }

    public boolean isKnownAddon(String addonName) {
        return findAddon(addonName).isPresent();
    }

    public boolean isClusterVersionInCatalog(String kubernetesVersion) {
        if (kubernetesVersion == null || kubernetesVersion.isBlank()) {
            return false;
        }
        String k8s = normalizeK8sVersion(kubernetesVersion);
        return getAddons().stream()
                .flatMap(a -> a.addonVersions().stream())
                .filter(v -> v.compatibilities() != null)
                .flatMap(v -> v.compatibilities().stream())
                .anyMatch(c -> k8s.equals(c.clusterVersion()));
    }

    public boolean isVersionSupported(String addonName, String addonVersion) {
        return isVersionSupported(addonName, addonVersion, null);
    }

    public boolean isVersionSupported(String addonName, String addonVersion, String kubernetesVersion) {
        if (addonName == null || addonName.isBlank() || addonVersion == null || addonVersion.isBlank()) {
            return false;
        }
        String k8s = kubernetesVersion != null && isClusterVersionInCatalog(kubernetesVersion)
                ? normalizeK8sVersion(kubernetesVersion) : null;
        return findAddon(addonName)
                .map(AddonInfo::addonVersions)
                .orElse(List.of())
                .stream()
                .filter(v -> v.addonVersion().equalsIgnoreCase(addonVersion.trim()))
                .anyMatch(v -> k8s == null || isCompatible(v, k8s, false));
    }

    public Optional<String> resolveDefaultVersion(String addonName, String kubernetesVersion) {
        List<AddonVersionInfo> versions = findAddon(addonName)
                .map(AddonInfo::addonVersions)
                .orElse(List.of());
        if (versions.isEmpty()) {
            return Optional.empty();
        }

        String k8s = kubernetesVersion != null && !kubernetesVersion.isBlank()
                ? normalizeK8sVersion(kubernetesVersion) : null;
        if (k8s != null) {
            Optional<String> def = versions.stream()
                    .filter(v -> isCompatible(v, k8s, true))
                    .map(AddonVersionInfo::addonVersion)
                    .findFirst();
            if (def.isPresent()) {
                return def;
            }
            Optional<String> any = versions.stream()
                    .filter(v -> isCompatible(v, k8s, false))
                    .map(AddonVersionInfo::addonVersion)
                    .findFirst();
            if (any.isPresent()) {
                return any;
            }
        }

        return versions.stream()
                .filter(v -> isCompatible(v, null, true))
                .map(AddonVersionInfo::addonVersion)
                .findFirst()
                .or(() -> Optional.of(versions.getFirst().addonVersion()));
    }

    public List<AddonInfo> describeVersions(String addonName, String kubernetesVersion,
                                            List<String> publishers, List<String> types, List<String> owners) {
        String k8s = kubernetesVersion != null && !kubernetesVersion.isBlank()
                ? normalizeK8sVersion(kubernetesVersion) : null;
        return getAddons().stream()
                .filter(a -> addonName == null || addonName.isBlank() || a.addonName().equalsIgnoreCase(addonName.trim()))
                .filter(a -> publishers == null || publishers.isEmpty() || publishers.contains(a.publisher()))
                .filter(a -> types == null || types.isEmpty() || types.contains(a.type()))
                .filter(a -> owners == null || owners.isEmpty() || owners.contains(a.owner()))
                .map(a -> k8s == null ? a : filterByK8s(a, k8s))
                .filter(Objects::nonNull)
                .toList();
    }

    private static AddonInfo filterByK8s(AddonInfo addon, String k8s) {
        // Like AWS, a version-filtered answer keeps only that version's compatibility: clients such
        // as Terraform's aws_eks_addon_version take the first entry flagged default.
        List<AddonVersionInfo> filtered = addon.addonVersions().stream()
                .filter(v -> isCompatible(v, k8s, false))
                .map(v -> new AddonVersionInfo(v.addonVersion(), v.architecture(),
                        v.compatibilities().stream().filter(c -> k8s.equals(c.clusterVersion())).toList(),
                        v.requiresConfiguration(), v.requiresIamPermissions()))
                .toList();
        return filtered.isEmpty() ? null
                : new AddonInfo(addon.addonName(), addon.type(), filtered, addon.publisher(), addon.owner());
    }

    private static boolean isCompatible(AddonVersionInfo versionInfo, String k8s, boolean defaultOnly) {
        if (versionInfo.compatibilities() == null) {
            return false;
        }
        return versionInfo.compatibilities().stream().anyMatch(c ->
                (!defaultOnly || Boolean.TRUE.equals(c.defaultVersion()))
                && (k8s == null || k8s.equals(c.clusterVersion())));
    }

    private static String normalizeK8sVersion(String version) {
        if (version == null) {
            return "";
        }
        String v = version.trim();
        if (v.startsWith("v")) {
            v = v.substring(1);
        }
        String[] parts = v.split("\\.");
        return parts.length >= 2 ? parts[0] + "." + parts[1] : v;
    }
}
