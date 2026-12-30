package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.RequestHost;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplify.AmplifySiteFiles;
import io.floci.aws.services.amplifygen3.Gen3SiteRules.Route;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Domain;
import io.floci.aws.services.amplifygen3.model.Gen3Domain.Routing;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the deployment that serves a visitor of an {@code amplify.app} host or a custom domain, and what of it answers
 * the request.
 */
@ApplicationScoped
public class Gen3Site {

    /** What a server certificate needs for the local names of the sites. */
    static final List<String> LOCAL_HOSTS = List.of("*.amplify.localhost.floci.io", "*.amplify.localhost");

    private static final Pattern HOST = Pattern.compile(
            "([a-z0-9._-]+)\\.amplify\\.(?:app|localhost(?:\\.floci\\.io)?)(?::\\d+)?");
    private static final Pattern DEPLOYMENT = Pattern.compile("([a-z0-9]{10})--(.+)");
    private static final Set<String> READS = Set.of("GET", "HEAD");
    private static final String INDEX = "index.html";
    /** What a zip holds for Amplify itself, which is not part of the site. */
    private static final List<String> NOT_SERVED = List.of(Gen3SiteRules.FILE, "migrations/", "email-templates/");

    private final AmplifyGen3Service gen3;
    private final Gen3Aliases aliases;
    private final Gen3DeploymentStore deployments;
    private final Gen3DomainStore domains;
    private final AmplifySiteFiles files;
    private final IntSupplier percent;

    @Inject
    public Gen3Site(AmplifyGen3Service gen3, Gen3Aliases aliases, Gen3DeploymentStore deployments,
                    Gen3DomainStore domains, AmplifySiteFiles files) {
        this(gen3, aliases, deployments, domains, files, () -> ThreadLocalRandom.current().nextInt(100));
    }

    /** @param percent draws a number from 0 to 99, which decides who gets the new deployment during a rollout */
    Gen3Site(AmplifyGen3Service gen3, Gen3Aliases aliases, Gen3DeploymentStore deployments, Gen3DomainStore domains,
             AmplifySiteFiles files, IntSupplier percent) {
        this.gen3 = gen3;
        this.aliases = aliases;
        this.deployments = deployments;
        this.domains = domains;
        this.files = files;
        this.percent = percent;
    }

    /** What a host names: the alias of an environment, one deployment, or a redirect. The others are null. */
    record Hosted(Gen3Alias alias, Gen3Deployment deployment, Redirect redirect) {

        String accountId() {
            return alias == null ? deployment.accountId() : alias.accountId();
        }

        String appName() {
            return alias == null ? deployment.appName() : alias.appName();
        }

        String environmentName() {
            return alias == null ? deployment.environmentName() : alias.environmentName();
        }

        String region() {
            return alias == null ? deployment.region() : alias.region();
        }
    }

    /** The redirect of a custom domain, which answers with {@code status}. */
    record Redirect(int status, String target) {

        private static final Pattern HOST_ALONE = Pattern.compile("(https://[^/?#]+)/?");

        /** AWS does not document what becomes of the path. Floci keeps it for a target that is no more than a host. */
        String location(String rawPath, String rawQuery) {
            Matcher host = HOST_ALONE.matcher(target);
            return host.matches() ? host.group(1) + rawPath + (rawQuery == null ? "" : "?" + rawQuery) : target;
        }
    }

    /**
     * The deployment for a visitor.
     *
     * @param cookieMaxAge how long the visitor's page stays on it, or null when no cookie is to be set
     */
    record Chosen(Gen3Deployment deployment, Integer cookieMaxAge) {
    }

    /** @param key the object that is the body, or null for none */
    record Answer(int status, String bucket, String key, String location) {
    }

    /** Looked up in every account, since a visitor signs nothing. */
    Optional<Hosted> hosted(String host) {
        String name = host.toLowerCase(Locale.ROOT);
        if (name.contains(".amplify.")) {
            Matcher site = HOST.matcher(name);
            if (site.matches()) {
                return hostedUnderAmplify(site.group(1));
            }
        }
        return domains.serving(RequestHost.withoutPort(host)).map(this::hosted);
    }

    private Optional<Hosted> hostedUnderAmplify(String label) {
        Optional<Hosted> alias = deployments.aliasOfHost(label + Gen3Aliases.DOMAIN)
                .map(found -> new Hosted(found, null, null));
        Matcher own = DEPLOYMENT.matcher(label);
        return alias.isPresent() || !own.matches() ? alias
                : deployments.inAnyAccount(own.group(2), own.group(1)).map(found -> new Hosted(null, found, null));
    }

    /** An alias that was deleted leaves its domain with nothing to serve. */
    private Hosted hosted(Gen3Domain domain) {
        Routing routing = domain.routing();
        return routing.aliasArn() == null
                ? new Hosted(null, null, new Redirect(routing.redirectStatus(), routing.targetUrl()))
                : new Hosted(deployments.aliasOfArn(routing.aliasArn()).orElse(null), null, null);
    }

    /**
     * Called as the site's account. A page is served by what the environment routes to, and what the page then asks for
     * by the deployment its cookie names, as long as that one can serve (Amplify User Guide, "Skew protection").
     */
    Optional<Chosen> choose(Hosted hosted, boolean page, String cookie) {
        if (hosted.alias() == null) {
            return Optional.of(hosted.deployment())
                    .filter(deployment -> Gen3Deployment.SUCCEEDED.equals(deployment.status()))
                    .map(deployment -> new Chosen(deployment, null));
        }
        Gen3Alias stored = hosted.alias();
        Optional<Gen3Alias> current;
        JsonNode skew;
        synchronized (gen3.lock()) {
            current = aliases.current(stored);
            if (current.isEmpty()) {
                return Optional.empty();
            }
            skew = gen3.requireEnvironment(stored.appName(), stored.environmentName(), stored.region()).settings()
                    .path("Web").path("SkewProtectionConfig");
        }
        boolean follows = "ENABLED".equals(skew.path("Status").stringValue(null));
        if (follows && !page && cookie != null) {
            Optional<Gen3Deployment> named = succeeded(stored, cookie);
            if (named.isPresent()) {
                return named.map(deployment -> new Chosen(deployment, null));
            }
        }
        return succeeded(stored, routed(current.get())).map(deployment -> new Chosen(deployment,
                follows && page ? Integer.valueOf(skew.path("CookieMaxAgeSeconds").intValue(0)) : null));
    }

    private Optional<Gen3Deployment> succeeded(Gen3Alias alias, String id) {
        return deployments.find(alias.region(), alias.appName(), alias.environmentName(), id)
                .filter(deployment -> Gen3Deployment.SUCCEEDED.equals(deployment.status()));
    }

    private String routed(Gen3Alias alias) {
        if (!alias.rolling()) {
            return alias.deploymentId();
        }
        int stage = alias.rollout().stageAt(aliases.now());
        return percent.getAsInt() < alias.rollout().stages().get(stage).weight() ? alias.rollout().targetId()
                : alias.deploymentId();
    }

    // ----------------------------------------------------------------- files

    Answer answer(Gen3Deployment deployment, String method, String rawPath) {
        String bucket = AmplifyJobStore.bucket(deployment.accountId(), deployment.region());
        String folder = Gen3DeploymentStore.siteFolder(deployment);
        Optional<String> path = decoded(rawPath);
        if (path.isEmpty()) {
            return new Answer(404, null, null, null);
        }
        Gen3SiteRules rules = rules(bucket, folder, deployment.environmentName());
        Optional<Route> route = rules.routeOf(path.get());
        if (route.isPresent() && route.get().status() != 200) {
            return new Answer(route.get().status(), null, null, route.get().to());
        }
        if (!READS.contains(method)) {
            return new Answer(405, null, null, null);
        }
        Optional<String> key;
        if (route.isPresent()) {
            String to = route.get().to();
            key = file(bucket, folder, to.contains("?") ? to.substring(0, to.indexOf('?')) : to);
        } else {
            key = file(bucket, folder, path.get());
            if (key.isEmpty() && path.get().indexOf('.', path.get().lastIndexOf('/')) < 0) {
                key = rules.fallback().flatMap(page -> file(bucket, folder, page));
            }
        }
        return key.map(found -> new Answer(200, bucket, found, null))
                .orElseGet(() -> new Answer(404, null, null, null));
    }

    /** Reads the rules of a deployment's site. Its deployment fails for those that cannot be applied. */
    Gen3SiteRules rules(String bucket, String folder, String environmentName) {
        String key = folder + Gen3SiteRules.FILE;
        if (!files.exists(bucket, key)) {
            return Gen3SiteRules.NONE;
        }
        try {
            byte[] text = files.head(bucket, key, Gen3SiteRules.MAX_BYTES + 1);
            if (text.length > Gen3SiteRules.MAX_BYTES) {
                throw new IllegalArgumentException(Gen3SiteRules.FILE + " is larger than 1 MB");
            }
            return Gen3SiteRules.parse(new String(text, StandardCharsets.UTF_8), environmentName);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The manifest of a deployment with a server. Its deployment fails for one that cannot be applied. */
    Optional<Gen3Manifest> manifest(String bucket, String folder) {
        String key = folder + Gen3Manifest.FILE;
        if (!files.exists(bucket, key)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Gen3Manifest.parse(new String(files.head(bucket, key, Gen3Manifest.MAX_BYTES),
                    StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The file of a path under {@code folder}, or the index of the folder it names. */
    Optional<String> fileOrIndex(String bucket, String folder, String path) {
        if (Arrays.asList(path.split("/")).contains("..")) {
            return Optional.empty();
        }
        String key = folder + path.replaceFirst("^/+", "");
        if (!key.endsWith("/") && files.exists(bucket, key)) {
            return Optional.of(key);
        }
        String index = key + (key.endsWith("/") ? "" : "/") + INDEX;
        return files.exists(bucket, index) ? Optional.of(index) : Optional.empty();
    }

    /** The file of a path, which for a folder is its index. */
    private Optional<String> file(String bucket, String folder, String path) {
        if (Arrays.asList(path.split("/")).contains("..")) {
            return Optional.empty();
        }
        String name = path.substring(1);
        if (NOT_SERVED.stream().anyMatch(own -> own.endsWith("/") ? name.startsWith(own) : name.equals(own))) {
            return Optional.empty();
        }
        String key = folder + name + (name.isEmpty() || name.endsWith("/") ? INDEX : "");
        return files.exists(bucket, key) ? Optional.of(key) : Optional.empty();
    }

    static Optional<String> decoded(String rawPath) {
        try {
            return Optional.of(URLDecoder.decode(rawPath.replace("+", "%2B"), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException malformed) {
            // A path that cannot be decoded names no file.
            return Optional.empty();
        }
    }
}
