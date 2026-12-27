package io.floci.aws.services.mwaa.proxy;

import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.DeviceCode;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.Role;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.SignInException;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.User;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.Cookie;
import io.vertx.core.http.CookieSameSite;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

/**
 * The pages a user signs in to an environment with IAM Identity Center on, in place of Airflow's own login form: the
 * "Sign in to Airflow" page, the one-time code to confirm in the access portal, which waits by loading itself again,
 * and "Select Your Role" for a user with several Permission Sets. Then the browser gets Airflow's token.
 *
 * <p>A cookie ties a sign-in to the browser that started it, so whoever knows the one-time code alone gets nothing.
 *
 * <p>Airflow's tokens last as long as the environment's setting says, which can be longer than the session of the
 * role, so the end of each session is kept here and {@link #isSignedIn} no longer takes its token after that.
 */
final class IdentityCenterLogin {

    private static final Logger LOG = Logger.getLogger(IdentityCenterLogin.class);
    /** Airflow 3's login page, where its UI sends a browser that is not signed in. */
    private static final String AIRFLOW_LOGIN_PAGE = "/auth/login";
    static final String PATH = "/aws_mwaa/identity-center";
    static final String ROLE_PATH = PATH + "/role";
    private static final String RESTART = "An error occurred. Please restart the sign-in process.";
    private static final int REFRESH_SECONDS = 3;

    private final Vertx vertx;
    private final String environmentName;
    private final IdentityCenterSignIn signIn;
    private final BiFunction<Set<String>, String, Future<String>> airflowToken;
    private final BiFunction<String, Boolean, String> tokenCookie;
    private final String cookieName;
    private final Map<String, Attempt> attempts = new ConcurrentHashMap<>();
    /** Airflow's token of each session, and when the session ends. */
    private final Map<String, Instant> sessions = new ConcurrentHashMap<>();

    /**
     * {@code airflowToken} asks Airflow for a token of a user in the teams and with the session it is given, or none,
     * and {@code tokenCookie} gives its cookie, over HTTPS or not.
     */
    IdentityCenterLogin(Vertx vertx, String environmentName, IdentityCenterSignIn signIn,
                        BiFunction<Set<String>, String, Future<String>> airflowToken,
                        BiFunction<String, Boolean, String> tokenCookie) {
        this.vertx = vertx;
        this.environmentName = environmentName;
        this.signIn = signIn;
        this.airflowToken = airflowToken;
        this.tokenCookie = tokenCookie;
        // Cookies do not tell ports apart, so the environments of one host each need a name of their own.
        this.cookieName = "mwaa_sign_in_" + environmentName.replace('/', '-');
    }

    /** Answers the request when it is one of the sign-in's, and tells whether it was. */
    boolean handle(HttpServerRequest req) {
        String path = req.path();
        if (AIRFLOW_LOGIN_PAGE.equals(path) || (AIRFLOW_LOGIN_PAGE + "/").equals(path)) {
            signInPage(req, 200, null, localPath(req.getParam("next")));
        } else if (PATH.equals(path) && req.method() == HttpMethod.POST) {
            withForm(req, () -> start(req));
        } else if (PATH.equals(path)) {
            attempt(req).ifPresentOrElse(attempt -> goOn(req, attempt), () -> signInPage(req, 400, RESTART, "/"));
        } else if (ROLE_PATH.equals(path) && req.method() == HttpMethod.POST) {
            withForm(req, () -> attempt(req).ifPresentOrElse(attempt -> takeRole(req, attempt),
                    () -> signInPage(req, 400, RESTART, "/")));
        } else {
            return false;
        }
        return true;
    }

    /** Whether every credential the request carries for Airflow is the token of a session that has not ended. */
    boolean isSignedIn(HttpServerRequest req) {
        Set<String> tokens = new HashSet<>();
        req.cookies(MwaaWebProxy.TOKEN_COOKIE).forEach(cookie -> tokens.add(cookie.getValue()));
        String authorization = req.getHeader("Authorization");
        if (authorization != null) {
            String bearer = MwaaWebProxy.extractBearerToken(authorization);
            tokens.add(bearer != null ? bearer : authorization);
        }
        Instant now = Instant.now();
        return !tokens.isEmpty()
                && tokens.stream().map(sessions::get).allMatch(end -> end != null && now.isBefore(end));
    }

    private static void withForm(HttpServerRequest req, Runnable handler) {
        req.setExpectMultipart(true);
        req.endHandler(ignored -> handler.run());
    }

    private void start(HttpServerRequest req) {
        String next = localPath(req.getFormAttribute("next"));
        vertx.executeBlocking(signIn::start, false).onSuccess(code -> {
            String id = UUID.randomUUID().toString();
            attempts.put(id, new Attempt(id, code, next));
            vertx.setTimer(Math.max(1, Duration.between(Instant.now(), code.expiresAt()).toMillis()),
                    ignored -> attempts.remove(id));
            req.response().addCookie(Cookie.cookie(cookieName, id).setPath(PATH).setHttpOnly(true)
                    .setSecure(req.isSSL()).setSameSite(CookieSameSite.LAX));
            redirect(req, PATH);
        }).onFailure(e -> fail(req, e, next));
    }

    private Optional<Attempt> attempt(HttpServerRequest req) {
        Cookie cookie = req.getCookie(cookieName);
        return Optional.ofNullable(cookie).map(Cookie::getValue).map(attempts::get)
                .filter(attempt -> Instant.now().isBefore(attempt.code.expiresAt()));
    }

    private void goOn(HttpServerRequest req, Attempt attempt) {
        vertx.executeBlocking(() -> attempt.user(signIn), false).onSuccess(user -> {
            if (user.isEmpty()) {
                page(req, 200, codePage(attempt.code), true);
            } else if (user.get().roles().size() == 1) {
                finish(req, attempt, user.get(), user.get().roles().getFirst());
            } else {
                page(req, 200, rolePage(user.get().roles()), false);
            }
        }).onFailure(e -> {
            attempts.remove(attempt.id);
            fail(req, e, attempt.next);
        });
    }

    private void takeRole(HttpServerRequest req, Attempt attempt) {
        String chosen = req.getFormAttribute("role");
        attempt.confirmedUser().ifPresentOrElse(user -> user.roles().stream()
                        .filter(role -> role.name().equals(chosen)).findFirst()
                        .ifPresentOrElse(role -> finish(req, attempt, user, role), () -> redirect(req, PATH)),
                () -> redirect(req, PATH));
    }

    private void finish(HttpServerRequest req, Attempt attempt, User user, Role role) {
        attempts.remove(attempt.id);
        vertx.executeBlocking(() -> signIn.session(user, role).orElse(null), false)
                .compose(session -> airflowToken.apply(user.teams(), session)).onSuccess(token -> {
            Instant now = Instant.now();
            sessions.values().removeIf(end -> !now.isBefore(end));
            sessions.put(token, now.plus(role.session()));
            req.response().putHeader("Set-Cookie", tokenCookie.apply(token, req.isSSL())
                    + "; Max-Age=" + role.session().toSeconds());
            redirect(req, attempt.next);
        }).onFailure(e -> fail(req, e, attempt.next));
    }

    private void fail(HttpServerRequest req, Throwable failure, String next) {
        if (failure instanceof SignInException refused) {
            LOG.warnv("IAM Identity Center sign-in to MWAA environment {0} refused: {1}", environmentName,
                    refused.getMessage());
            signInPage(req, refused.status(), refused.getMessage(), next);
        } else {
            LOG.warnv(failure, "IAM Identity Center sign-in to MWAA environment {0} failed: {1}", environmentName,
                    failure.getMessage());
            signInPage(req, 502, RESTART, next);
        }
    }

    private static void redirect(HttpServerRequest req, String location) {
        req.response().setStatusCode(303).putHeader("Location", location).putHeader("Cache-Control", "no-store").end();
    }

    private static void signInPage(HttpServerRequest req, int status, String error, String next) {
        page(req, status, (error == null ? "" : "<p role=\"alert\">" + escape(error) + "</p>")
                + "<form method=\"post\" action=\"" + PATH + "\"><input type=\"hidden\" name=\"next\" value=\""
                + escape(next) + "\"><button>Sign in with IAM Identity Center</button></form>", false);
    }

    private static String codePage(DeviceCode code) {
        return "<p>Confirm this one-time code in the IAM Identity Center access portal:</p><p><strong>"
                + escape(code.userCode()) + "</strong></p><p><a href=\"" + escape(code.verificationUri())
                + "\" target=\"_blank\" rel=\"noopener noreferrer\">Open Identity Provider</a></p>"
                + "<p>Keep this page open: it goes on once the code is confirmed.</p>";
    }

    private static String rolePage(List<Role> roles) {
        StringBuilder form = new StringBuilder("<h2>Select Your Role</h2><form method=\"post\" action=\"")
                .append(ROLE_PATH).append("\">");
        for (Role role : roles) {
            String name = escape(role.name());
            form.append("<p><label><input type=\"radio\" name=\"role\" required value=\"").append(name).append("\"> ")
                    .append(name).append("</label></p>");
        }
        return form.append("<button>Continue</button></form>").toString();
    }

    private static void page(HttpServerRequest req, int status, String body, boolean waits) {
        req.response().setStatusCode(status)
                .putHeader("Content-Type", "text/html; charset=utf-8")
                .putHeader("Cache-Control", "no-store")
                .putHeader("X-Frame-Options", "DENY")
                .end("<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Sign in to Airflow</title>"
                        + (waits ? "<meta http-equiv=\"refresh\" content=\"" + REFRESH_SECONDS + "\">" : "")
                        + "</head><body><h1>Sign in to Airflow</h1>" + body + "</body></html>");
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    /**
     * The path and query of the page Airflow's UI wants to go back to, which it may give as a full URL, so that a
     * sign-in never leads to another host; the start page for anything else.
     */
    static String localPath(String next) {
        if (next == null) {
            return "/";
        }
        try {
            URI uri = URI.create(next);
            String path = uri.getRawPath();
            if (path == null || !path.startsWith("/") || path.startsWith("//") || path.startsWith(AIRFLOW_LOGIN_PAGE)) {
                return "/";
            }
            return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
        } catch (IllegalArgumentException e) {
            LOG.debugv("Ignoring where to go after the sign-in, as it is no URL: {0}", e.getMessage());
            return "/";
        }
    }

    /** One browser's sign-in. */
    private static final class Attempt {

        private final String id;
        private final DeviceCode code;
        private final String next;
        private User user;

        private Attempt(String id, DeviceCode code, String next) {
            this.id = id;
            this.code = code;
            this.next = next;
        }

        /** The user, asked for until the code is confirmed; empty before. */
        private synchronized Optional<User> user(IdentityCenterSignIn signIn) {
            if (user == null) {
                user = signIn.user(code).orElse(null);
            }
            return Optional.ofNullable(user);
        }

        private synchronized Optional<User> confirmedUser() {
            return Optional.ofNullable(user);
        }
    }
}
