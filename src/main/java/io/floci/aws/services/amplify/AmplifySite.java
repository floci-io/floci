package io.floci.aws.services.amplify;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.amplify.AmplifyService.HostedBranch;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.Branch;
import io.floci.aws.services.amplify.model.CustomRule;
import io.floci.aws.services.amplify.model.Job;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Decides what a branch's site answers a visitor: a file of its deployed job, a redirect or a refusal. */
@ApplicationScoped
class AmplifySite {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String INDEX = "index.html";
    private static final String HTML = ".html";
    private static final String HEADERS_FILE = "customHttp.yml";
    private static final int MAX_HEADERS_FILE_BYTES = 25_000;
    private static final String BASIC = "Basic ";

    private final AmplifySiteFiles files;

    @Inject
    AmplifySite(AmplifySiteFiles files) {
        this.files = files;
    }

    /**
     * An answer to a visitor.
     *
     * @param key      the object in {@code bucket} that is the body, or null for none
     * @param location where a redirect goes, or null
     * @param headers  the custom headers of the site for the path
     */
    record Answer(int status, String bucket, String key, String location, Map<String, String> headers) {
    }

    /** What a request is answered before the site's custom headers are added. */
    private record Found(int status, String key, String location) {
    }

    Answer answer(HostedBranch hosted, String host, String rawPath, String rawQuery, String authorization) {
        if (!authorized(hosted, authorization)) {
            return new Answer(401, null, null, null, Map.of());
        }
        if (hosted.deployed().isEmpty()) {
            return new Answer(404, null, null, null, Map.of());
        }
        Job deployed = hosted.deployed().get();
        String bucket = AmplifyJobStore.bucket(deployed);
        String folder = AmplifyJobStore.siteFolder(deployed);
        Found found = find(hosted.app(), bucket, folder, host, rawPath, rawQuery);
        return new Answer(found.status(), bucket, found.key(), found.location(),
                AmplifyHeaderRules.of(headerRules(hosted.app(), bucket, folder), MAPPER,
                        decoded(rawPath).orElse(rawPath), found.status()));
    }

    /** The branch's own credentials win over the app's (Amplify Hosting User Guide, "Password protect branches"). */
    private static boolean authorized(HostedBranch hosted, String authorization) {
        App app = hosted.app();
        Branch branch = hosted.branch();
        String wanted;
        if (branch.isEnableBasicAuth()) {
            wanted = branch.getBasicAuthCredentials();
        } else if (app.isEnableBasicAuth()) {
            wanted = app.getBasicAuthCredentials();
        } else {
            return true;
        }
        if (wanted == null || authorization == null
                || !authorization.regionMatches(true, 0, BASIC, 0, BASIC.length())) {
            return false;
        }
        try {
            byte[] sent = Base64.getDecoder().decode(authorization.substring(BASIC.length()).strip());
            return MessageDigest.isEqual(wanted.getBytes(StandardCharsets.UTF_8),
                    Base64.getEncoder().encode(Digests.sha256(sent)));
        } catch (IllegalArgumentException notBase64) {
            // A visitor's malformed header is wrong credentials.
            return false;
        }
    }

    /** Rules apply from the top down. A 404 rule applies only when the path has no file of its own. */
    private Found find(App app, String bucket, String folder, String host, String rawPath, String rawQuery) {
        List<CustomRule> rules = app.getCustomRules() == null ? List.of() : app.getCustomRules();
        for (CustomRule stated : rules) {
            Optional<AmplifyRewriteRule> read = AmplifyRewriteRule.of(stated);
            Optional<String> target = read.flatMap(rule -> rule.targetOf(host, rawPath, rawQuery));
            if (target.isEmpty()) {
                continue;
            }
            AmplifyRewriteRule rule = read.get();
            switch (rule.status()) {
                case AmplifyRewriteRule.MOVED, AmplifyRewriteRule.FOUND -> {
                    return new Found(Integer.parseInt(rule.status()), null,
                            rule.withQuery(target.get(), rawQuery));
                }
                case AmplifyRewriteRule.REWRITE -> {
                    return rewritten(bucket, folder, target.get(), 200);
                }
                case AmplifyRewriteRule.NOT_FOUND, AmplifyRewriteRule.NOT_FOUND_REWRITE -> {
                    if (file(bucket, folder, rawPath, rawQuery).isEmpty()) {
                        return rewritten(bucket, folder, target.get(),
                                AmplifyRewriteRule.NOT_FOUND.equals(rule.status()) ? 404 : 200);
                    }
                }
                default -> {
                    // A status that is none of the API's does nothing.
                }
            }
        }
        return file(bucket, folder, rawPath, rawQuery).orElseGet(() -> hasNoExtension(rawPath)
                // Measured on AWS: a missing path without an extension is redirected before it is not found.
                ? new Found(301, null, withSlash(rawPath, rawQuery)) : new Found(404, null, null));
    }

    private Found rewritten(String bucket, String folder, String target, int status) {
        if (!target.startsWith("/")) {
            // A reverse proxy to another host, which Floci does not do.
            return new Found(502, null, null);
        }
        int query = target.indexOf('?');
        String path = query < 0 ? target : target.substring(0, query);
        return stored(bucket, folder, path).map(key -> new Found(status, key, null))
                .orElseGet(() -> new Found(404, null, null));
    }

    /** The file of a path: its own, {@code <path>.html}, or the slash that leads to its folder's index. */
    private Optional<Found> file(String bucket, String folder, String rawPath, String rawQuery) {
        Optional<String> key = stored(bucket, folder, rawPath);
        if (key.isPresent()) {
            return key.map(found -> new Found(200, found, null));
        }
        return hasNoExtension(rawPath) && stored(bucket, folder, rawPath + "/").isPresent()
                ? Optional.of(new Found(301, null, withSlash(rawPath, rawQuery))) : Optional.empty();
    }

    private Optional<String> stored(String bucket, String folder, String rawPath) {
        Optional<String> decoded = decoded(rawPath);
        if (decoded.isEmpty() || Arrays.asList(decoded.get().split("/")).contains("..")) {
            return Optional.empty();
        }
        String path = decoded.get().substring(1);
        if (path.isEmpty() || path.endsWith("/")) {
            return existing(bucket, folder + path + INDEX);
        }
        Optional<String> own = existing(bucket, folder + path);
        return own.isPresent() || !hasNoExtension(rawPath) ? own : existing(bucket, folder + path + HTML);
    }

    private Optional<String> existing(String bucket, String key) {
        return files.exists(bucket, key) ? Optional.of(key) : Optional.empty();
    }

    /** The rules of the {@code customHttp.yml} that was deployed, which win over the app's. */
    private String headerRules(App app, String bucket, String folder) {
        String key = folder + HEADERS_FILE;
        if (!files.exists(bucket, key)) {
            return app.getCustomHeaders();
        }
        try {
            return AmplifyService.headerRules(
                    new String(files.head(bucket, key, MAX_HEADERS_FILE_BYTES), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean hasNoExtension(String rawPath) {
        return decoded(rawPath)
                .filter(path -> !path.endsWith("/") && path.indexOf('.', path.lastIndexOf('/')) < 0).isPresent();
    }

    private static String withSlash(String rawPath, String rawQuery) {
        // One slash at the front: a browser reads two as the name of another host.
        return rawPath.replaceFirst("\\A/+", "/") + "/"
                + (rawQuery == null || rawQuery.isEmpty() ? "" : "?" + rawQuery);
    }

    private static Optional<String> decoded(String rawPath) {
        try {
            return Optional.of(URLDecoder.decode(rawPath.replace("+", "%2B"), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException malformed) {
            // A path that cannot be decoded names no file.
            return Optional.empty();
        }
    }
}
