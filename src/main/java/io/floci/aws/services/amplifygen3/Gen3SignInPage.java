package io.floci.aws.services.amplifygen3;

import io.vertx.core.http.HttpServerRequest;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The managed sign-in page of a backend, under {@code /auth/ui/} (Amplify User Guide, "Managed sign-in page"). AWS says
 * that its wording and HTML can change, so this is a page of Floci's own, with the addresses that the client SDK opens.
 */
final class Gen3SignInPage {

    static final String ROOT = "/auth/ui";
    /** Where the browser goes once the user is signed in, which {@code auth-server.mjs} answers. */
    static final String RETURN = ROOT + "/return";
    private static final Set<String> PAGES = Set.of("sign-in", "sign-up", "forgot-password", "reset-password");
    private static final List<String> LANGUAGES = List.of("en", "es", "zh");

    private Gen3SignInPage() {
    }

    /** What a request for {@code path} is told before anything is served, or null when nothing is wrong with it. */
    static Response.ResponseBuilder refusal(JsonNode settings, HttpServerRequest request, String path,
                                            Predicate<String> trusted) {
        boolean known = path.equals(RETURN)
                || path.startsWith(ROOT + "/") && PAGES.contains(path.substring(ROOT.length() + 1));
        if (!known || !Gen3AuthSettings.servesPage(settings)
                || !Set.of("GET", "HEAD").contains(request.method().name())) {
            return Gen3DataApi.notFound(path);
        }
        String lang = request.getParam("lang");
        if (lang != null && !LANGUAGES.contains(lang)) {
            return html(400, request, plain("This language is not supported",
                    "The page is served in " + String.join(", ", LANGUAGES) + "."));
        }
        String redirect = redirect(request);
        if (redirect == null || !trusted.test(redirect)) {
            return html(400, request, plain("This sign-in link is not valid",
                    "It has no redirect_uri on an origin that the backend trusts."));
        }
        return null;
    }

    /** @param url that of the backend */
    static Response.ResponseBuilder page(JsonNode settings, HttpServerRequest request, String path, String url) {
        JsonNode methods = Gen3AuthSettings.methods(settings, url);
        ObjectNode config = AmplifyGen3Service.object();
        config.put("page", path.substring(ROOT.length() + 1)).put("lang", language(request))
                .put("appName", Gen3AuthSettings.appName(settings)).put("key", request.getParam("key"))
                .put("to", Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(redirect(request).getBytes(StandardCharsets.UTF_8)))
                .put("passkey", Gen3AuthSettings.takesPasskeysOn(settings, url));
        config.set("methods", methods);
        String nonce = UUID.randomUUID().toString();
        // A "<" could end the script the settings are in.
        return html(200, request, Template.TEXT.replace("{lang}", language(request)).replace("{nonce}", nonce)
                .replace("{config}", config.toString().replace("<", "\\u003c")))
                .header("Content-Security-Policy", "default-src 'none'; script-src 'nonce-" + nonce
                        + "'; style-src 'nonce-" + nonce + "'; connect-src 'self'; base-uri 'none'; "
                        + "form-action 'self'; frame-ancestors 'none'");
    }

    /** The pages name it in base64url among themselves, since the library decodes the address in a link twice. */
    static String redirect(HttpServerRequest request) {
        String to = request.getParam("to");
        if (to == null) {
            return request.getParam("redirect_uri");
        }
        try {
            return new String(Base64.getUrlDecoder().decode(to), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String language(HttpServerRequest request) {
        String lang = request.getParam("lang");
        if (lang != null) {
            return lang;
        }
        String accepted = request.getHeader("Accept-Language");
        try {
            Locale best = accepted == null ? null : Locale.lookup(Locale.LanguageRange.parse(accepted),
                    LANGUAGES.stream().map(Locale::forLanguageTag).toList());
            return best == null ? LANGUAGES.getFirst() : best.getLanguage();
        } catch (IllegalArgumentException e) {
            return LANGUAGES.getFirst();
        }
    }

    private static String plain(String title, String text) {
        return "<!DOCTYPE html><html lang=\"en\"><title>" + title + "</title><h1>" + title + "</h1><p>" + text
                + "</p></html>";
    }

    private static Response.ResponseBuilder html(int status, HttpServerRequest request, String page) {
        return Response.status(status).type(MediaType.TEXT_HTML_TYPE.withCharset("utf-8"))
                .entity(request.method().name().equals("HEAD") ? null : page)
                .header("Cache-Control", "no-store").header("X-Frame-Options", "DENY")
                .header("X-Content-Type-Options", "nosniff").header("Referrer-Policy", "same-origin")
                .header("Cross-Origin-Opener-Policy", "same-origin")
                .header("Cross-Origin-Resource-Policy", "same-origin")
                .header("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=()");
    }

    private static final class Template {

        private static final String RESOURCE = "amplifygen3/sign-in.html";
        private static final String TEXT = read();

        private static String read() {
            try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    throw new IllegalStateException(RESOURCE + " is missing from the classpath");
                }
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
