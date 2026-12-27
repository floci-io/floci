package io.floci.aws.services.amplify;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.amplify.AmplifyDeployManifest.Compute;
import io.floci.aws.services.amplify.AmplifyDeployManifest.Kind;
import io.floci.aws.services.amplify.AmplifyDeployManifest.Route;
import io.floci.aws.services.amplify.AmplifyDeployManifest.Target;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntFunction;

/** Decides what answers a visitor of a site: a file of its deployed job, its server, a redirect or a refusal. */
@ApplicationScoped
class AmplifySite {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String INDEX = "index.html";
    private static final String HTML = ".html";
    private static final String HEADERS_FILE = "customHttp.yml";
    private static final int MAX_HEADERS_FILE_BYTES = 25_000;
    private static final String BASIC = "Basic ";
    static final String WEB_COMPUTE = "WEB_COMPUTE";
    private static final String GET = "GET";
    private static final Set<String> READS = Set.of(GET, "HEAD");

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
     * @param server   what to ask the site's server for the answer, or null when it is not to be asked
     * @param headers  the custom headers of the site for the path
     */
    record Answer(int status, String bucket, String key, String location, ServerCall server,
                  Map<String, String> headers) {

        private static Answer of(int status) {
            return new Answer(status, null, null, null, null, Map.of());
        }
    }

    /**
     * A request for the server of {@code job}.
     *
     * @param uri      the path and query to ask it for
     * @param fallback whether the server stands in for a file, which it does without the body of the request
     * @param notFound the answer in place of its 404, or empty when that one stands
     * @param headers  the custom headers of the site for a status the server answers
     */
    record ServerCall(Job job, Compute compute, String uri, boolean fallback, Optional<Answer> notFound,
                      IntFunction<Map<String, String>> headers) {
    }

    /** What a request is answered before the site's custom headers are added. */
    private record Found(int status, String key, String location, String cacheControl, String serverUri,
                         boolean fallback, Found notFound) {

        private Found(int status, String key, String location) {
            this(status, key, location, null, null, false, null);
        }

        private static Found server(String uri, boolean fallback, Found notFound) {
            return new Found(0, null, null, null, uri, fallback, notFound);
        }

        private Found withStatus(int changed) {
            return new Found(changed, key, location, cacheControl, serverUri, fallback, notFound);
        }
    }

    /** What a request is for, and the files that may answer it. {@code manifest} is empty for a static site. */
    private record Place(String bucket, String folder, Optional<AmplifyDeployManifest> manifest, String method) {
    }

    Answer answer(HostedBranch hosted, String method, String host, String rawPath, String rawQuery,
                  String authorization) {
        if (!authorized(hosted, authorization)) {
            return Answer.of(401);
        }
        if (hosted.deployed().isEmpty()) {
            return Answer.of(READS.contains(method) ? 404 : 405);
        }
        Job deployed = hosted.deployed().get();
        String bucket = AmplifyJobStore.bucket(deployed);
        String folder = AmplifyJobStore.siteFolder(deployed);
        Place place = new Place(bucket, folder, manifest(deployed, bucket, folder), method);
        if (place.manifest().isEmpty() && !READS.contains(method)) {
            return Answer.of(405);
        }
        Found found = find(hosted.app(), place, host, rawPath, rawQuery);
        String rules = headerRules(hosted.app(), bucket, folder);
        String path = decoded(rawPath).orElse(rawPath);
        return answer(found, deployed, place, status -> AmplifyHeaderRules.of(rules, MAPPER, path, status));
    }

    private static Answer answer(Found found, Job deployed, Place place, IntFunction<Map<String, String>> custom) {
        if (found.serverUri() != null) {
            return new Answer(0, null, null, null, new ServerCall(deployed,
                    place.manifest().flatMap(AmplifyDeployManifest::compute).orElseThrow(), found.serverUri(),
                    found.fallback(),
                    Optional.ofNullable(found.notFound()).map(other -> answer(other, deployed, place, custom)),
                    custom), Map.of());
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (found.cacheControl() != null && found.status() == 200) {
            headers.put("Cache-Control", found.cacheControl());
        }
        // After the manifest's, which they win over.
        headers.putAll(custom.apply(found.status()));
        return new Answer(found.status(), place.bucket(), found.key(), found.location(), null, headers);
    }

    /**
     * Whether the site of {@code job} can have a server: only a build's can, as a manual deployment does not support
     * server-side rendering (User Guide, "Deploying an application to Amplify without a Git repository").
     */
    static boolean isServerSide(Job job) {
        return job.build() != null && job.build().serverSide();
    }

    private Optional<AmplifyDeployManifest> manifest(Job deployed, String bucket, String folder) {
        String key = folder + AmplifyDeployManifest.FILE;
        if (!isServerSide(deployed) || !files.exists(bucket, key)) {
            return Optional.empty();
        }
        try {
            return Optional.of(AmplifyDeployManifest.parse(
                    new String(files.head(bucket, key, Integer.MAX_VALUE), StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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
    private Found find(App app, Place place, String host, String rawPath, String rawQuery) {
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
                    return rewritten(place, rule.withQuery(target.get(), rawQuery), 200);
                }
                case AmplifyRewriteRule.NOT_FOUND, AmplifyRewriteRule.NOT_FOUND_REWRITE -> {
                    if (lookup(place, rawPath, rawQuery).isEmpty()) {
                        return rewritten(place, rule.withQuery(target.get(), rawQuery),
                                AmplifyRewriteRule.NOT_FOUND.equals(rule.status()) ? 404 : 200);
                    }
                }
                default -> {
                    // A status that is none of the API's does nothing.
                }
            }
        }
        return lookup(place, rawPath, rawQuery).orElseGet(() -> place.manifest().isEmpty() && hasNoExtension(rawPath)
                // Measured on AWS: a missing path without an extension is redirected before it is not found.
                ? new Found(301, null, withSlash(rawPath, rawQuery)) : new Found(404, null, null));
    }

    private Found rewritten(Place place, String target, int status) {
        if (!target.startsWith("/")) {
            // A reverse proxy to another host, which Floci does not do.
            return new Found(502, null, null);
        }
        int query = target.indexOf('?');
        String path = query < 0 ? target : target.substring(0, query);
        Optional<Found> found = place.manifest().isEmpty()
                ? stored(place.bucket(), place.folder(), path).map(key -> new Found(200, key, null))
                : lookup(place, path, query < 0 ? null : target.substring(query + 1));
        return found.map(file -> file.key() == null ? file : file.withStatus(status))
                .orElseGet(() -> new Found(404, null, null));
    }

    private Optional<Found> lookup(Place place, String rawPath, String rawQuery) {
        if (place.manifest().isEmpty()) {
            return file(place.bucket(), place.folder(), rawPath, rawQuery);
        }
        Route route = place.manifest().get().routeOf(decoded(rawPath).orElse(rawPath));
        Optional<Found> found = at(route.target(), place, rawPath, rawQuery);
        // "Fallbacks are only supported for GET requests that don't have a body. If a body is present in the request,
        // it will be dropped during the fallback." (User Guide, "Using the routes attribute")
        if (route.fallback() == null || !GET.equals(place.method())) {
            return found;
        }
        if (found.isEmpty()) {
            return at(route.fallback(), place, rawPath, rawQuery).map(second -> second.serverUri() == null ? second
                    : Found.server(second.serverUri(), true, null));
        }
        return found.map(first -> first.serverUri() == null ? first : Found.server(first.serverUri(), false,
                at(route.fallback(), place, rawPath, rawQuery)
                        .orElseGet(() -> new Found(404, null, null))));
    }

    /** What a target of the deploy manifest answers, or empty when it has no file for the path. */
    private Optional<Found> at(Target target, Place place, String rawPath, String rawQuery) {
        if (target.kind() == Kind.COMPUTE) {
            return Optional.of(Found.server(rawQuery == null ? rawPath : rawPath + "?" + rawQuery, false, null));
        }
        if (target.kind() == Kind.IMAGE_OPTIMIZATION) {
            return Optional.of(new Found(501, null, null));
        }
        if (!READS.contains(place.method())) {
            return Optional.of(new Found(405, null, null));
        }
        // "accessible at the root (/) of the application URL without any changes to their content, file name, or
        // extension" (User Guide, "The .amplify-hosting/static directory"), so there is no clean URL for an .html file.
        return own(place.bucket(), place.folder() + AmplifyDeployManifest.STATIC_FOLDER, rawPath)
                .map(key -> new Found(200, key, null, target.cacheControl(), null, false, null));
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

    /** The file of a path or its {@code .html} one. */
    private Optional<String> stored(String bucket, String folder, String rawPath) {
        Optional<String> own = own(bucket, folder, rawPath);
        return own.isPresent() || !hasNoExtension(rawPath) ? own : own(bucket, folder, rawPath + HTML);
    }

    /** The file of a path, which for a folder is its index. */
    private Optional<String> own(String bucket, String folder, String rawPath) {
        Optional<String> decoded = decoded(rawPath);
        if (decoded.isEmpty() || Arrays.asList(decoded.get().split("/")).contains("..")) {
            return Optional.empty();
        }
        String path = decoded.get().substring(1);
        return existing(bucket, folder + path + (path.isEmpty() || path.endsWith("/") ? INDEX : ""));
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
