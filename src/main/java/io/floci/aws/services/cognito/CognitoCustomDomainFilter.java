package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AccountContextFilter;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestUriRewrite;
import io.floci.aws.services.cognito.model.UserPoolDomain;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Routes Cognito custom-domain requests by Host. On AWS a custom domain serves
 * {@code https://<domain>/oauth2/token}, {@code /oauth2/revoke}, {@code /oauth2/userInfo},
 * {@code /oauth2/authorize}, {@code /oauth2/idpresponse}, a SAML provider's {@code /saml2/idpresponse},
 * managed login's {@code /login} and
 * {@code /logout}, registration and password recovery pages, and {@code /confirmUser}. Floci maps those onto
 * the {@code /cognito-idp/...} handlers and pins the pool and
 * the account that own the domain, since the request itself carries no AWS credential. Any other
 * path under {@code /oauth2/} is answered here with AWS's JSON 404, and a served path called with a
 * method it does not serve with an empty 405, so neither reaches S3 as a key of a bucket named
 * {@code cognito-idp}. On any other host these paths are left alone, so {@code /login} stays an S3
 * bucket path and {@code /logout} the SSO portal's.
 */
@Provider
@PreMatching
@Priority(12) // after ApiGatewayCustomDomainFilter (10), before CloudFrontDistributionFilter (15)
public class CognitoCustomDomainFilter implements ContainerRequestFilter {

    /**
     * The id of the pool whose custom domain the request arrived on. A request property, not a
     * header, so a caller cannot supply it, and resolved once here so the controllers never
     * fail open if the domain is deleted between the filter and the handler.
     */
    public static final String POOL_PROPERTY = CognitoCustomDomainFilter.class.getName() + ".poolId";
    /** The name of the custom domain a request came to. */
    static final String DOMAIN_PROPERTY = CognitoCustomDomainFilter.class.getName() + ".domain";

    private static final Logger LOG = Logger.getLogger(CognitoCustomDomainFilter.class);
    private static final String OAUTH_PREFIX = "/oauth2/";
    private static final String CONFIRM_USER_PATH = "/confirmUser";
    private static final String TARGET_PREFIX = "/cognito-idp";
    private static final List<String> FORM_METHODS = List.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.POST);
    /** The paths the Cognito handlers serve on a custom domain, and their methods. */
    private static final Map<String, List<String>> SERVED_ROUTES = servedRoutes();

    private static Map<String, List<String>> servedRoutes() {
        Map<String, List<String>> routes = new HashMap<>();
        routes.put("/oauth2/token", List.of(HttpMethod.POST));
        routes.put("/oauth2/revoke", List.of(HttpMethod.POST));
        routes.put("/oauth2/authorize", List.of(HttpMethod.GET, HttpMethod.HEAD));
        routes.put("/oauth2/idpresponse", List.of(HttpMethod.GET, HttpMethod.HEAD));
        routes.put("/oauth2/userInfo", List.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.POST));
        routes.put("/saml2/idpresponse", List.of(HttpMethod.POST));
        routes.put("/login", FORM_METHODS);
        for (String page : CognitoOAuthController.ACCOUNT_PAGES.split("\\|")) {
            routes.put("/" + page, FORM_METHODS);
        }
        // AWS refuses a HEAD here rather than sign the browser out.
        routes.put("/logout", List.of(HttpMethod.GET));
        routes.put(CONFIRM_USER_PATH, List.of(HttpMethod.GET, HttpMethod.HEAD));
        return Map.copyOf(routes);
    }

    /** AWS's answer to a path under /oauth2/ that its authorization server does not serve. */
    private static final String NOT_FOUND_BODY = "{\"error\":\"This URL doesn't exist on the authorization server.\"}";

    private final CognitoService cognitoService;

    @Inject
    public CognitoCustomDomainFilter(CognitoService cognitoService) {
        this.cognitoService = cognitoService;
    }

    @Override
    public void filter(ContainerRequestContext requestContext) {
        // Every request of every service passes here, so the URI is parsed only for a path this filter may serve.
        if (!mayServe(requestContext.getUriInfo().getPath())) {
            return;
        }
        URI originalUri = requestContext.getUriInfo().getRequestUri();
        String path = originalUri.getRawPath();
        if (path == null || !mayServe(path)) {
            return;
        }
        String host = RequestHost.of(requestContext);
        if (host == null) {
            return;
        }
        Optional<UserPoolDomain> domain = cognitoService.findCustomDomain(stripPort(host));
        if (domain.isEmpty()) {
            return;
        }
        // AWS documents the link with and without a trailing slash. Both hit the same handler.
        String routePath = isConfirmUser(path) ? CONFIRM_USER_PATH : path;
        List<String> methods = SERVED_ROUTES.get(routePath);
        if (methods == null) {
            requestContext.abortWith(Response.status(Response.Status.NOT_FOUND)
                    .type(MediaType.APPLICATION_JSON_TYPE.withCharset("UTF-8"))
                    .entity(NOT_FOUND_BODY)
                    .build());
            return;
        }
        // OPTIONS is left to the CORS filter and the existing routing, unchanged by this method check.
        String method = requestContext.getMethod();
        if (!methods.contains(method) && !HttpMethod.OPTIONS.equals(method)) {
            requestContext.abortWith(Response.status(Response.Status.METHOD_NOT_ALLOWED)
                    .header(HttpHeaders.ALLOW, String.join(", ", methods))
                    .build());
            return;
        }
        if (HttpMethod.HEAD.equals(method)) {
            // Served by the GET handler, as S3's HeadObject route would otherwise take the rewritten path;
            // the server still sends a HEAD no body.
            requestContext.setMethod(HttpMethod.GET);
        }

        URI newUri = UriBuilder.fromUri(originalUri)
                .replacePath(TARGET_PREFIX + routePath)
                .build();
        LOG.debugv("Cognito custom domain routing: {0}{1} -> {2}", host, path, newUri.getPath());
        requestContext.setProperty(POOL_PROPERTY, domain.get().getUserPoolId());
        requestContext.setProperty(DOMAIN_PROPERTY, domain.get().getDomain());
        requestContext.setProperty(AccountContextFilter.PINNED_ACCOUNT_PROPERTY, domain.get().getAwsAccountId());
        RequestUriRewrite.apply(requestContext, newUri);
    }

    private static boolean mayServe(String path) {
        return path.startsWith(OAUTH_PREFIX) || isConfirmUser(path) || SERVED_ROUTES.containsKey(path);
    }

    private static boolean isConfirmUser(String path) {
        return CONFIRM_USER_PATH.equals(stripTrailingSlash(path));
    }

    private static String stripTrailingSlash(String path) {
        if (path.length() > 1 && path.endsWith("/")) {
            return path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static String stripPort(String host) {
        int colonIndex = host.lastIndexOf(':');
        if (colonIndex > 0) {
            String maybePort = host.substring(colonIndex + 1);
            if (!maybePort.isEmpty() && maybePort.chars().allMatch(Character::isDigit)) {
                return host.substring(0, colonIndex);
            }
        }
        return host;
    }
}
