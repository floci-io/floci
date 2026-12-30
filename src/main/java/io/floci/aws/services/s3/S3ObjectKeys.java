package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsArnUtils;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Reads the object key a request names from its path as it arrived. JAX-RS collapses consecutive
 * slashes in {@code UriInfo}, so a key that starts with a slash ({@code /email.txt}, sent as
 * {@code /bucket//email.txt}) would otherwise be read as another key; {@link S3Controller} and the
 * IAM condition resolver both read it here, so they look at the same object.
 */
public final class S3ObjectKeys {

    private S3ObjectKeys() {
    }

    /**
     * The decoded key in {@code rawPath}, the path as the client sent it, for a request on
     * {@code bucket}. {@code requestUriPath} is the request URI's decoded path, which
     * {@link S3VirtualHostFilter} rewrites to {@code /<bucket>} followed by the raw path for a
     * virtual-hosted request, whose raw path is then the key alone. Returns null when the raw path
     * does not carry the bucket, or does not decode.
     */
    public static String fromRawPath(String rawPath, String requestUriPath, String bucket) {
        String rawKey = rawKey(rawPath, requestUriPath, bucket);
        try {
            return rawKey == null ? null : decodePath(rawKey);
        } catch (IllegalArgumentException ignored) {
            // A malformed escape names no key; S3Controller refuses the request as BadRequest.
            return null;
        }
    }

    /** The key as {@link #fromRawPath} finds it, still percent-encoded: always the end of {@code rawPath}. */
    static String rawKey(String rawPath, String requestUriPath, String bucket) {
        if (isVirtualHostedRawPath(rawPath, requestUriPath, bucket)) {
            return rawPath.substring(1);
        }
        String bucketPrefix = "/" + bucket + "/";
        if (rawPath.startsWith(bucketPrefix)) {
            return rawPath.substring(bucketPrefix.length());
        }
        String accessPointKey = extractAccessPointRawKey(rawPath);
        if (accessPointKey != null) {
            return accessPointKey;
        }
        int prefixIndex = rawPath.indexOf(bucketPrefix);
        return prefixIndex < 0 ? null : rawPath.substring(prefixIndex + bucketPrefix.length());
    }

    /**
     * Extracts the raw object key from a path-style access point request ({@code /<alias>/<key>}
     * or {@code /<access-point-arn>/[object/]<key>}) without searching inside the key for the
     * resolved bucket name, preserving leading and repeated slashes.
     */
    static String extractAccessPointRawKey(String rawPath) {
        if (rawPath == null || rawPath.length() < 2 || rawPath.charAt(0) != '/') {
            return null;
        }
        int firstSlash = rawPath.indexOf('/', 1);
        if (firstSlash < 0) {
            return null;
        }
        String decodedFirst;
        try {
            decodedFirst = decodePath(rawPath.substring(1, firstSlash));
        } catch (IllegalArgumentException ignored) {
            // Malformed percent-escape in the first segment; let fromRawPath reject or fall back.
            return null;
        }
        if (decodedFirst.toLowerCase(Locale.ROOT).endsWith("-s3alias")) {
            return rawPath.substring(firstSlash + 1);
        }
        if (AwsArnUtils.isArnFor(decodedFirst, "s3", "accesspoint")) {
            return rawPath.substring(firstSlash + 1);
        }
        if (AwsArnUtils.isArnFor(decodedFirst, "s3")
                && "accesspoint".equals(AwsArnUtils.parse(decodedFirst).resource())) {
            int keySlash = rawPath.indexOf('/', firstSlash + 1);
            if (keySlash < 0) {
                return null;
            }
            return rawPath.substring(keySlash + 1);
        }
        return null;
    }

    /**
     * The decoded key an S3 request on {@code bucket} names, or null for a bucket-level request.
     * {@code sentPath} is the path as the client sent it, where a key's own slashes survive, and
     * {@code normalizedPath} the path JAX-RS matched, which stands in when the sent path carries no
     * bucket, as for a request no Vert.x request backs. {@link S3Controller}, the IAM condition
     * resolver and the resource ARN a request is checked against all read the key here, so the
     * object stored, the object the conditions describe and the object the policy is matched
     * against are the same one.
     */
    public static String objectKey(String sentPath, String requestUriPath, String normalizedPath,
                                   String bucket) {
        String key = sentPath == null ? null : fromRawPath(sentPath, requestUriPath, bucket);
        if (key == null) {
            key = fromNormalizedPath(normalizedPath);
        }
        return key == null || key.isEmpty() ? null : key;
    }

    /** The object key of a path-style (or filter-rewritten) S3 path, null for a bucket-level one. */
    static String fromNormalizedPath(String path) {
        if (path == null) {
            return null;
        }
        String stripped = path.startsWith("/") ? path.substring(1) : path;
        int slash = stripped.indexOf('/');
        if (slash < 0 || slash == stripped.length() - 1) {
            return null;
        }
        return stripped.substring(slash + 1);
    }

    /** Decodes a URL path, skipping the decoder when it holds no escape and no plus. */
    static String decodePath(String raw) {
        return raw.indexOf('%') < 0 && raw.indexOf('+') < 0
                ? raw : URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    /**
     * True when the raw request path carries no bucket prefix because the bucket came from the
     * Host header: the rewritten request URI is then exactly "/" + bucket + rawPath, which is
     * what {@link S3VirtualHostFilter} produces and what a path-style request never is. JAX-RS
     * collapses consecutive slashes before the filter sees the path, so a leading-slash key
     * ({@code //file.txt} on the wire) is rewritten to {@code /<bucket>/file.txt}; the collapsed
     * form is compared as well so that key keeps its slash.
     */
    static boolean isVirtualHostedRawPath(String rawPath, String requestUriPath, String bucket) {
        if (rawPath.isEmpty() || rawPath.charAt(0) != '/') {
            return false;
        }
        if (requestUriPath == null || requestUriPath.equals(rawPath)) {
            return false;
        }
        if (matchesVirtualHostedPath(rawPath, requestUriPath, bucket)) {
            return true;
        }
        if (rawPath.indexOf('%') < 0 && rawPath.indexOf('+') < 0) {
            return false;
        }
        String decodedRawPath;
        try {
            decodedRawPath = decodePath(rawPath);
        } catch (IllegalArgumentException ignored) {
            // Malformed percent-escape cannot match a decoded request URI path.
            return false;
        }
        if (requestUriPath.equals(decodedRawPath)) {
            return false;
        }
        return matchesVirtualHostedPath(decodedRawPath, requestUriPath, bucket);
    }

    private static boolean matchesVirtualHostedPath(String candidatePath, String requestUriPath, String bucket) {
        return requestUriPath.equals("/" + bucket + candidatePath)
                || requestUriPath.equals("/" + bucket + candidatePath.replaceAll("/{2,}", "/"));
    }
}
