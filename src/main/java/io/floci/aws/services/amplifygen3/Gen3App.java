package io.floci.aws.services.amplifygen3;

import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplify.AmplifySiteFiles;
import io.floci.aws.services.amplify.SiteFileResponse;
import io.floci.aws.services.amplify.SiteServerProxy;
import io.floci.aws.services.amplify.SiteServerProxy.Call;
import io.floci.aws.services.amplify.SiteServerProxy.Reply;
import io.floci.aws.services.amplifygen3.Gen3Manifest.Answer;
import io.floci.aws.services.amplifygen3.Gen3Manifest.Middleware;
import io.floci.aws.services.amplifygen3.Gen3Manifest.Target;
import io.floci.aws.services.amplifygen3.Gen3Manifest.Visit;
import io.floci.aws.services.amplifygen3.Gen3SiteRules.Route;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Answers the visitors of a deployment with a server, by the manifest of its adapter. */
@ApplicationScoped
public class Gen3App {

    private static final Logger LOG = Logger.getLogger(Gen3App.class);
    // Amplify User Guide, "Service quotas". A request that takes longer gets a 500 with an empty body.
    private static final Duration SERVER_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration MIDDLEWARE_TIMEOUT = Duration.ofSeconds(10);
    private static final String SET_COOKIE = "set-cookie";
    /** The address of an image in the path of a request, as Nuxt has it. */
    private static final Pattern IMAGE_PATH = Pattern.compile("^/(?:.*/)?_ipx/[^/]+(/.+)$");

    private final Gen3Site site;
    private final Gen3DeploymentStore deployments;
    private final Gen3Servers servers;
    private final SiteServerProxy proxy;
    private final AmplifySiteFiles files;

    @Inject
    public Gen3App(Gen3Site site, Gen3DeploymentStore deployments, Gen3Servers servers, SiteServerProxy proxy,
                   AmplifySiteFiles files) {
        this.site = site;
        this.deployments = deployments;
        this.servers = servers;
        this.proxy = proxy;
        this.files = files;
    }

    /** What of a deployment answers a request, and how the middleware wants the answer changed. */
    private record Visited(Gen3Deployment deployment, Gen3Manifest manifest, Call call,
                           List<Gen3Middleware.Change> changes, String bucket, String folder) {

        String path() {
            return pathOf(call.uri());
        }
    }

    /** Called as the site's account, and blocks while a server starts. */
    Response.ResponseBuilder answer(Gen3Deployment deployment, Gen3Manifest manifest, HttpServerRequest request,
                                    String uri, InputStream body) {
        try {
            String bucket = AmplifyJobStore.bucket(deployment.accountId(), deployment.region());
            String folder = Gen3DeploymentStore.siteFolder(deployment);
            Optional<Route> route = Gen3Site.decoded(pathOf(uri)).flatMap(
                    path -> site.rules(bucket, folder, deployment.environmentName()).routeOf(path));
            if (route.isPresent() && route.get().status() != 200) {
                return Response.status(route.get().status()).header(HttpHeaders.LOCATION, route.get().to());
            }
            Call call = Call.of(request, route.map(Route::to).orElse(uri), body, SERVER_TIMEOUT);
            Optional<Middleware> middleware = manifest.middleware().filter(first -> first.sees(visit(call)));
            if (middleware.isEmpty()) {
                return routed(new Visited(deployment, manifest, call, List.of(), bucket, folder));
            }
            return passed(new Visited(deployment, manifest, call, List.of(), bucket, folder), middleware.get());
        } catch (SocketTimeoutException e) {
            LOG.warnv("A server of {0} did not answer in time", deployment.arn());
            return Response.status(500);
        } catch (IOException e) {
            LOG.warnv("A server of {0} did not answer: {1}", deployment.arn(), e.getMessage());
            return Response.status(502);
        }
    }

    /** Asks the middleware, and goes on with the request as it wants it. A body both are sent is kept in a file. */
    private Response.ResponseBuilder passed(Visited visited, Middleware middleware) throws IOException {
        Call call = visited.call();
        if (!middleware.withBody() || call.body() == null) {
            return passed(visited, middleware, null, call.body(), call.length());
        }
        Path kept = Files.createTempFile("floci-amplify-", ".body");
        try {
            long length = Files.copy(call.body(), kept, StandardCopyOption.REPLACE_EXISTING);
            try (InputStream first = Files.newInputStream(kept); InputStream second = Files.newInputStream(kept)) {
                return passed(visited, middleware, first, second, length);
            }
        } finally {
            Files.deleteIfExists(kept);
        }
    }

    /** @param first the body for the middleware, or null for none, and {@code second} is the one for the server */
    private Response.ResponseBuilder passed(Visited visited, Middleware middleware, InputStream first,
                                            InputStream second, long length) throws IOException {
        Call call = visited.call();
        Reply reply = ask(visited, middleware.server(), new Call(call.method(), call.host(), call.uri(),
                call.headers(), first, first == null ? -1 : length, MIDDLEWARE_TIMEOUT));
        Gen3Middleware decided = Gen3Middleware.of(reply);
        if (decided.answers()) {
            Response.ResponseBuilder response = reply.toResponse();
            reply.headers().stream().map(Map.Entry::getKey).filter(Gen3Middleware::isOwn)
                    .forEach(name -> response.header(name, null));
            return response;
        }
        reply.close();
        return routed(new Visited(visited.deployment(), visited.manifest(), new Call(
                decided.method() == null ? call.method() : decided.method(), call.host(),
                decided.uri() == null ? call.uri() : decided.uri(), decided.changed(call.headers()),
                second, length, SERVER_TIMEOUT), decided.response(), visited.bucket(), visited.folder()));
    }

    private Response.ResponseBuilder routed(Visited visited) throws IOException {
        Optional<Answer> answer = visited.manifest().answer(visit(visited.call()));
        Response.ResponseBuilder response = answer.isEmpty() || answer.get().target() == null ? Response.status(404)
                : target(visited, answer.get());
        answer.ifPresent(found -> found.headers().forEach((name, value) -> set(response, name, value)));
        visited.changes().forEach(change -> set(response, change.name(), change.value()));
        return response;
    }

    private Response.ResponseBuilder target(Visited visited, Answer answer) throws IOException {
        Optional<Response.ResponseBuilder> own = target(visited, answer.target(), answer.status());
        if (own.isPresent()) {
            return own.get();
        }
        Optional<Response.ResponseBuilder> fallback = answer.fallback().isEmpty() ? Optional.empty()
                : target(visited, answer.fallback().get(), answer.status());
        return fallback.orElseGet(() -> Response.status(404));
    }

    /** Empty when the target is a file that the deployment does not have. */
    private Optional<Response.ResponseBuilder> target(Visited visited, Target target, Integer status)
            throws IOException {
        return switch (target.kind()) {
            case "static" -> file(visited, visited.path(), target.cacheControl());
            case "rewrite" -> file(visited, pathOf(target.uri()), target.cacheControl());
            case "imageOptimization" -> image(visited, target.cacheControl());
            case "redirect" -> Optional.of(Response.status(status == null ? target.status() : status)
                    .header(HttpHeaders.LOCATION, target.uri()));
            default -> {
                Response.ResponseBuilder response = ask(visited, target.server(), visited.call()).toResponse();
                yield Optional.of(status == null ? response : response.status(status));
            }
        };
    }

    private Reply ask(Visited visited, String server, Call call) throws IOException {
        Gen3Deployment deployment = visited.deployment();
        return proxy.ask(() -> servers.serverOf(deployment, server, visited.manifest().servers().get(server),
                () -> deployments.find(deployment.region(), deployment.appName(), deployment.environmentName(),
                        deployment.id()).filter(found -> Gen3Deployment.SUCCEEDED.equals(found.status())).isPresent()),
                servers::hasExited, call);
    }

    private Optional<Response.ResponseBuilder> file(Visited visited, String rawPath, String cacheControl) {
        if (visited.manifest().files().isEmpty()) {
            return Optional.empty();
        }
        return Gen3Site.decoded(rawPath)
                .flatMap(path -> site.fileOrIndex(visited.bucket(),
                        visited.folder() + visited.manifest().files(), path))
                .map(key -> {
                    Response.ResponseBuilder response = Response.ok();
                    SiteFileResponse.add(response, files.open(visited.bucket(), key), 200, visited.call().method(),
                            first(visited.call().headers(), HttpHeaders.IF_NONE_MATCH));
                    return cacheControl == null ? response : response.header(HttpHeaders.CACHE_CONTROL, cacheControl);
                });
    }

    /** The image as it is. One of another host is left to the browser, so that Floci asks no address for a visitor. */
    private Optional<Response.ResponseBuilder> image(Visited visited, String cacheControl) {
        Map<String, String> parameters = new HashMap<>();
        visit(visited.call()).parameters().forEach(entry -> parameters.putIfAbsent(entry.getKey(), entry.getValue()));
        String source = parameters.getOrDefault("url", parameters.get("href"));
        Matcher inPath = IMAGE_PATH.matcher(visited.path());
        if (source == null && inPath.matches()) {
            source = inPath.group(1);
        }
        if (source == null) {
            return Optional.empty();
        }
        if (AmplifySiteFiles.isHttp(source.contains("://") ? source.substring(0, source.indexOf("://")) : null)) {
            return visited.manifest().showsImage(source)
                    ? Optional.of(Response.status(302).header(HttpHeaders.LOCATION, source)) : Optional.empty();
        }
        return file(visited, pathOf(source.startsWith("/") ? source : "/" + source), cacheControl);
    }

    /** Sets a header, or removes it for the value null. A cookie comes beside those that are there. */
    private static void set(Response.ResponseBuilder response, String name, String value) {
        if (value == null || !name.equalsIgnoreCase(SET_COOKIE)) {
            response.header(name, null);
        }
        if (value != null) {
            response.header(name, value);
        }
    }

    private static Visit visit(Call call) {
        List<Map.Entry<String, String>> parameters = new ArrayList<>();
        int query = call.uri().indexOf('?');
        for (String parameter : query < 0 ? new String[0] : call.uri().substring(query + 1).split("&")) {
            int value = parameter.indexOf('=');
            parameters.add(Map.entry(parameter(value < 0 ? parameter : parameter.substring(0, value)),
                    value < 0 ? "" : parameter(parameter.substring(value + 1))));
        }
        return new Visit(call.method(), pathOf(call.uri()), call.headers().stream()
                .map(header -> Map.entry(header.getKey().toLowerCase(Locale.ROOT), header.getValue())).toList(),
                parameters);
    }

    private static String parameter(String raw) {
        return Gen3Site.decoded(raw.replace("+", "%20")).orElse(raw);
    }

    private static String first(List<Map.Entry<String, String>> headers, String name) {
        return headers.stream().filter(header -> header.getKey().equalsIgnoreCase(name)).map(Map.Entry::getValue)
                .findFirst().orElse(null);
    }

    private static String pathOf(String uri) {
        int query = uri.indexOf('?');
        return query < 0 ? uri : uri.substring(0, query);
    }
}
