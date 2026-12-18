package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.appconfig.model.Deployment;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersion;
import io.floci.core.storage.StorageBackend;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Profile-local version allocation and exact label lookup. Callers hold the AppConfig service lock. */
final class HostedVersionIndex {
    private static final int MAX_CACHED_PROFILES = 256;
    private final RegionResolver regions;
    private final StorageBackend<String, HostedConfigurationVersion> versions;
    private final StorageBackend<String, Deployment> deployments;
    private final StorageBackend<String, Integer> lastNumbers;
    private final LinkedHashMap<ProfileScope, ProfileVersions> profiles = new LinkedHashMap<>(16, 0.75f, true);

    HostedVersionIndex(RegionResolver regions, StorageBackend<String, HostedConfigurationVersion> versions,
                       StorageBackend<String, Deployment> deployments, StorageBackend<String, Integer> lastNumbers) {
        this.regions = regions;
        this.versions = versions;
        this.deployments = deployments;
        this.lastNumbers = lastNumbers;
    }

    int reserve(String appId, String profileId, Integer expectedLatest, String label) {
        ProfileScope scope = scopeOf(appId, profileId);
        String prefix = scope.key() + "::";
        ProfileVersions profile = load(scope);
        if (expectedLatest != null) {
            int latest = versions.keys().stream().filter(key -> key.startsWith(prefix))
                    .mapToInt(key -> Integer.parseInt(key.substring(prefix.length()))).max().orElse(0);
            if (expectedLatest != latest) {
                throw new AwsException("ConflictException",
                        "Expected latest version " + expectedLatest + " does not match actual latest version " + latest, 409);
            }
        }
        if (label != null && indexedVersion(prefix, profile, label).isPresent()) {
            throw new AwsException("BadRequestException", "VersionLabel is already in use in this profile.", 400);
        }

        // Reserve before writing content. An interrupted create may leave a gap.
        int next = Math.incrementExact(profile.lastIssued);
        lastNumbers.put(scope.key(), next);
        profile.lastIssued = next;
        if (label != null) {
            profile.labels.put(label, next);
        }
        return next;
    }

    Optional<HostedConfigurationVersion> findLabel(String appId, String profileId, String label) {
        ProfileScope scope = scopeOf(appId, profileId);
        return indexedVersion(scope.key() + "::", load(scope), label);
    }

    private Optional<HostedConfigurationVersion> indexedVersion(String prefix, ProfileVersions profile, String label) {
        Integer number = profile.labels.get(label);
        return number == null ? Optional.empty() : versions.get(prefix + number)
                .filter(version -> label.equals(version.getVersionLabel()));
    }

    private ProfileVersions load(ProfileScope scope) {
        Optional<Integer> stored = lastNumbers.get(scope.key());
        ProfileVersions cached = profiles.get(scope);
        if (cached != null && stored.isPresent() && cached.lastIssued == stored.get()) {
            return cached;
        }
        ProfileVersions profile = rebuild(scope, stored.orElse(0));
        lastNumbers.put(scope.key(), profile.lastIssued);
        profiles.put(scope, profile);
        if (profiles.size() > MAX_CACHED_PROFILES) {
            profiles.pollFirstEntry();
        }
        return profile;
    }

    private ProfileVersions rebuild(ProfileScope scope, int lastIssued) {
        ProfileVersions profile = new ProfileVersions();
        profile.lastIssued = lastIssued;
        String prefix = scope.key() + "::";
        for (String key : versions.keys()) {
            if (key.startsWith(prefix)) {
                HostedConfigurationVersion version = versions.get(key).orElseThrow();
                profile.lastIssued = Math.max(profile.lastIssued, version.getVersionNumber());
                if (version.getVersionLabel() != null) {
                    profile.labels.put(version.getVersionLabel(), version.getVersionNumber());
                }
            }
        }
        // Older stores have no allocation counter, and a deployment can outlive its hosted content.
        for (Deployment deployment : deployments.scan(key -> key.startsWith(scope.appId() + "::"))) {
            if (scope.profileId().equals(deployment.getConfigurationProfileId())) {
                try {
                    profile.lastIssued = Math.max(profile.lastIssued, Integer.parseInt(deployment.getConfigurationVersion()));
                } catch (NumberFormatException ignored) {
                    // An older deployment can contain an unresolved label.
                }
            }
        }
        return profile;
    }

    void deleteVersion(String appId, String profileId, int number) {
        ProfileScope scope = scopeOf(appId, profileId);
        String key = scope.key() + "::" + number;
        Optional<HostedConfigurationVersion> version = versions.get(key);
        if (version.isPresent()) {
            ProfileVersions profile = load(scope);
            versions.delete(key);
            profile.labels.remove(version.get().getVersionLabel(), number);
        }
    }

    void deleteProfile(String appId, String profileId) {
        ProfileScope scope = scopeOf(appId, profileId);
        lastNumbers.delete(scope.key());
        profiles.remove(scope);
    }

    private ProfileScope scopeOf(String appId, String profileId) {
        return new ProfileScope(regions.getAccountId(), regions.getRegion(), appId, profileId);
    }

    private record ProfileScope(String account, String region, String appId, String profileId) {
        String key() {
            return appId + "::" + profileId;
        }
    }

    private static final class ProfileVersions {
        private final Map<String, Integer> labels = new HashMap<>();
        private int lastIssued;
    }
}
