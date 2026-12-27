package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.Digests;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** What a {@code RevisionLocation} names, so two requests naming the same revision find the same one. */
final class RevisionLocations {

    private static final Set<String> BUNDLE_TYPES = Set.of("tar", "tgz", "zip", "YAML", "JSON");

    private RevisionLocations() {
    }

    /** The key of the revision at the location; empty when the location is not one CodeDeploy takes. */
    static Optional<String> key(Map<String, Object> location) {
        if (location == null || !(location.get("revisionType") instanceof String type)) {
            return Optional.empty();
        }
        List<String> parts = switch (type) {
            case "S3" -> s3Parts(member(location, "s3Location"));
            case "GitHub" -> gitHubParts(member(location, "gitHubLocation"));
            case "String" -> contentParts(member(location, "string"));
            case "AppSpecContent" -> contentParts(member(location, "appSpecContent"));
            default -> List.of();
        };
        return parts.isEmpty() ? Optional.empty() : Optional.of(Digests.sha256Hex(type + parts));
    }

    /** The location with the hash of its content, which CodeDeploy returns with every revision it holds by content. */
    static Map<String, Object> withHash(Map<String, Object> location) {
        Map<String, Object> copy = new LinkedHashMap<>(location);
        for (String name : List.of("string", "appSpecContent")) {
            Map<String, Object> member = member(location, name);
            if (member.get("content") instanceof String content) {
                Map<String, Object> hashed = new LinkedHashMap<>(member);
                hashed.put("sha256", Digests.sha256Hex(content));
                copy.put(name, hashed);
            }
        }
        return copy;
    }

    static Map<String, Object> s3Location(Map<String, Object> location) {
        return member(location, "s3Location");
    }

    private static List<String> s3Parts(Map<String, Object> s3) {
        String bundleType = text(s3, "bundleType");
        if (text(s3, "bucket") == null || text(s3, "key") == null
                || bundleType != null && !BUNDLE_TYPES.contains(bundleType)) {
            return List.of();
        }
        return quoted(text(s3, "bucket"), text(s3, "key"), bundleType, text(s3, "version"), text(s3, "eTag"));
    }

    private static List<String> gitHubParts(Map<String, Object> gitHub) {
        if (text(gitHub, "repository") == null || text(gitHub, "commitId") == null) {
            return List.of();
        }
        return quoted(text(gitHub, "repository"), text(gitHub, "commitId"));
    }

    private static List<String> contentParts(Map<String, Object> member) {
        String content = text(member, "content");
        String hash = content == null ? text(member, "sha256") : Digests.sha256Hex(content);
        return hash == null ? List.of() : List.of(hash);
    }

    /** Each part with its length, so no part can pass for two. */
    private static List<String> quoted(String... parts) {
        return Arrays.stream(parts).map(part -> part == null ? "-" : part.length() + ":" + part).toList();
    }

    private static String text(Map<String, Object> member, String name) {
        return member.get(name) instanceof String text && !text.isEmpty() ? text : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> member(Map<String, Object> location, String name) {
        return location.get(name) instanceof Map<?, ?> member ? (Map<String, Object>) member : Map.of();
    }
}
