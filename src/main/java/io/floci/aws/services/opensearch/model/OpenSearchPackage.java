package io.floci.aws.services.opensearch.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * A package of an account in one Region, with its versions, oldest first, and its associations by domain name. Times
 * are epoch milliseconds. {@code failure} says why its last import was not accepted, null when it was.
 */
@RegisterForReflection
public record OpenSearchPackage(String id, String name, String type, String description, String engineVersion,
                                String ownerId, String region, long createdAt, long lastUpdatedAt,
                                Boolean vendingEnabled, Encryption encryption, List<Version> versions,
                                Map<String, Association> associations, String failure) {

    public static final String DICTIONARY = "TXT-DICTIONARY";
    public static final String PLUGIN = "ZIP-PLUGIN";

    public OpenSearchPackage {
        versions = versions == null ? List.of() : List.copyOf(versions);
        associations = associations == null ? Map.of() : Map.copyOf(associations);
    }

    @RegisterForReflection
    public record Encryption(Boolean enabled, String kmsKeyIdentifier) {
    }

    @RegisterForReflection
    public record Configuration(String licenseRequirement, String licenseFilepath, String configurationRequirement,
                                Boolean requiresRestart) {
    }

    @RegisterForReflection
    public record Plugin(String name, String description, String version, String className, long uncompressedSize) {
    }

    @RegisterForReflection
    public record Version(int number, String commitMessage, long createdAt, Configuration configuration,
                          Plugin plugin) {
        public String label() {
            return "v" + number;
        }
    }

    @RegisterForReflection
    public record KeyStoreAccess(Boolean enabled, String roleArn) {
    }

    /** The version a domain uses, which stays the same until the package is associated with it again. */
    @RegisterForReflection
    public record Association(int version, long updatedAt, List<String> prerequisites, KeyStoreAccess keyStoreAccess,
                              String failure) {
    }

    /** A package's file, as Floci keeps it. */
    @RegisterForReflection
    public record PackageFile(byte[] content) {
    }

    public Version current() {
        return versions.isEmpty() ? null : versions.getLast();
    }

    public String status() {
        return failure == null ? "AVAILABLE" : "VALIDATION_FAILED";
    }

    public OpenSearchPackage withAssociations(Map<String, Association> changed) {
        return new OpenSearchPackage(id, name, type, description, engineVersion, ownerId, region, createdAt,
                lastUpdatedAt, vendingEnabled, encryption, versions, changed, failure);
    }
}
