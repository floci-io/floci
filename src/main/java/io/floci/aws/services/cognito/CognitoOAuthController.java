package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.services.cognito.CognitoUiCustomizations.Logo;
import io.floci.aws.services.cognito.model.CognitoAuthorizationCode;
import io.floci.aws.services.cognito.model.CognitoAuthorizationTransaction;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

@ApplicationScoped
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class CognitoOAuthController {

    /** What the hosted sign-in form shows for a wrong password; not the IDP API's wording, which ends in a period. */
    private static final String PAGE_INCORRECT_CREDENTIALS = "Incorrect username or password";
    private static final Logger LOG = Logger.getLogger(CognitoOAuthController.class);

    private static final Map<String, String> MFA_LABELS = Map.of(
            "SMS_MFA", "Text message", "SOFTWARE_TOKEN_MFA", "Authenticator app", "EMAIL_OTP", "Email");
    /** The {@code identity_provider} value, and the SupportedIdentityProviders entry, of the pool's own users. */
    private static final String COGNITO_PROVIDER = "COGNITO";
    static final String ACCOUNT_PAGES = "signup|confirm|forgotPassword|confirmforgotPassword";
    private static final String ACCOUNT_PATH = "/cognito-idp/{page:" + ACCOUNT_PAGES + "}";
    /** AWS's managed login cookie names: the session, and the CSRF token that the sign-in form echoes. */
    private static final String SESSION_COOKIE = "cognito";
    private static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final String CSRF_FIELD = "_csrf";
    /** The only PKCE method Cognito accepts; its challenge is an unpadded base64url SHA-256 hash. */
    private static final String PKCE_METHOD = "S256";
    private static final Pattern CODE_CHALLENGE_PATTERN = Pattern.compile("[A-Za-z0-9_-]{43}");
    /** RFC 7636 section 4.1: 43 to 128 characters of the unreserved set. */
    private static final Pattern CODE_VERIFIER_PATTERN = Pattern.compile("[A-Za-z0-9._~-]{43,128}");
    /** AWS's description of a revocation without a token. */
    private static final String INVALID_PARAMETER = "Invalid parameter in request";

    private final CognitoService cognitoService;
    private final ObjectMapper objectMapper;
    private final CognitoFederationService federationService;
    private final CognitoFederationStateStore stateStore;
    private final CognitoManagedLoginService managedLoginService;

    @Inject
    public CognitoOAuthController(CognitoService cognitoService, ObjectMapper objectMapper,
                                  CognitoFederationService federationService,
                                  CognitoFederationStateStore stateStore,
                                  CognitoManagedLoginService managedLoginService) {
        this.cognitoService = cognitoService;
        this.objectMapper = objectMapper;
        this.federationService = federationService;
        this.stateStore = stateStore;
        this.managedLoginService = managedLoginService;
    }

    /**
     * Without an {@code identity_provider}, offers the client's sign-in providers through managed
     * login. An explicit provider selects native sign-in or external federation.
     */
    @GET
    @Path("/cognito-idp/oauth2/authorize")
    public Response authorize(@Context ContainerRequestContext requestContext,
                              @QueryParam("client_id") String clientId,
                              @QueryParam("redirect_uri") String redirectUri,
                              @QueryParam("response_type") String responseType,
                              @QueryParam("scope") String scope,
                              @QueryParam("nonce") String nonce,
                              @QueryParam("identity_provider") String providerName,
                              @QueryParam("state") String relyingPartyState,
                              @QueryParam("code_challenge") String codeChallenge,
                              @QueryParam("code_challenge_method") String codeChallengeMethod,
                              @QueryParam("login_hint") String loginHint,
                              @CookieParam(SESSION_COOKIE) String sessionId) {
        AuthorizationRequest request = new AuthorizationRequest(responseType, clientId, redirectUri, scope,
                relyingPartyState, nonce, codeChallenge, codeChallengeMethod, loginHint, lang(requestContext));
        String provider = trimToNull(providerName);
        if (provider == null || COGNITO_PROVIDER.equals(provider)) {
            return authorizeWithManagedLogin(requestContext, request, sessionId, provider != null);
        }

        AuthorizationCheck check = checkAuthorizationRequest(requestContext, request);
        if (check.error() != null) {
            return check.error();
        }
        List<String> requestedScopes = splitScopes(scope);
        try {
            String location = federationService.beginAuthorization(check.client().getUserPoolId(), clientId,
                    redirectUri, requestedScopes, CognitoService.grantedScopes(check.client(), requestedScopes),
                    trimToNull(nonce), providerName, relyingPartyState, trimToNull(codeChallenge));
            return Response.status(Response.Status.FOUND).location(URI.create(location)).build();
        } catch (AwsException e) {
            return oauthError("invalid_request", e.getMessage());
        }
    }

    /**
     * AWS skips the sign-in form for a browser that already has a session in the pool, and otherwise
     * redirects to the login endpoint with the request's parameters.
     */
    private Response authorizeWithManagedLogin(ContainerRequestContext requestContext, AuthorizationRequest request,
                                               String sessionId, boolean nativeProvider) {
        AuthorizationCheck check = nativeProvider
                ? checkManagedLoginRequest(requestContext, request)
                : checkAuthorizationRequest(requestContext, request);
        if (check.error() != null) {
            return check.error();
        }
        Optional<String> code = check.client().getSupportedIdentityProviders().contains(COGNITO_PROVIDER)
                ? issueAuthorizationCode(sessionId, check.client(), request) : Optional.empty();
        if (code.isPresent()) {
            return redirectWithCode(request, code.get());
        }
        return Response.status(Response.Status.FOUND)
                .header(HttpHeaders.LOCATION, pageUrl(requestContext, "/login", request.parameters()))
                .build();
    }

    /** The language the browser asked the pages in, which AWS carries from page to page. */
    private static String lang(ContainerRequestContext context) {
        return context.getUriInfo().getQueryParameters().getFirst("lang");
    }

    /** The logo of a classic hosted UI customization, at the {@code ImageUrl} GetUICustomization gives. */
    @GET
    @Path("/cognito-idp/{poolId}/{clientId}/{version}/assets/images/image.jpg")
    public Response logo(@PathParam("poolId") String poolId, @PathParam("clientId") String clientId,
                         @PathParam("version") String version) {
        Optional<Logo> logo;
        try {
            logo = cognitoService.uiCustomizations().logo(poolId, clientId, version);
        } catch (AwsException e) {
            LOG.debugv("No logo for client {0} of user pool {1}: {2}", clientId, poolId, e.getMessage());
            logo = Optional.empty();
        }
        return logo.map(found -> Response.ok(found.bytes()).type(found.mediaType())
                        .header("X-Content-Type-Options", "nosniff"))
                .orElseGet(() -> Response.status(Response.Status.NOT_FOUND))
                .build();
    }

    @GET
    @Path("/cognito-idp/login")
    @Produces({MediaType.TEXT_HTML, MediaTypes.APPLICATION_JSON_UTF8})
    public Response loginPage(@Context ContainerRequestContext requestContext,
                              @QueryParam("client_id") String clientId,
                              @QueryParam("redirect_uri") String redirectUri,
                              @QueryParam("response_type") String responseType,
                              @QueryParam("scope") String scope,
                              @QueryParam("nonce") String nonce,
                              @QueryParam("state") String state,
                              @QueryParam("code_challenge") String codeChallenge,
                              @QueryParam("code_challenge_method") String codeChallengeMethod,
                              @QueryParam("login_hint") String loginHint) {
        AuthorizationRequest request = new AuthorizationRequest(responseType, clientId, redirectUri, scope, state,
                nonce, codeChallenge, codeChallengeMethod, loginHint, lang(requestContext));
        AuthorizationCheck check = checkAuthorizationRequest(requestContext, request);
        if (check.error() != null) {
            return check.error();
        }
        return firstPage(requestContext, request, !managedLoginService.choiceBasedFactors(check.client()).isEmpty(),
                Response.Status.OK, null, null);
    }

    /**
     * Signs the user in and redirects to the callback with a code. A failed sign-in shows the form
     * again with the reason; a missing or wrong CSRF token shows it with a fresh token instead. With
     * choice-based sign-in, a post without a password is one step of it instead.
     */
    @POST
    @Path("/cognito-idp/login")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces({MediaType.TEXT_HTML, MediaTypes.APPLICATION_JSON_UTF8})
    public Response login(@Context ContainerRequestContext requestContext,
                          @CookieParam(CSRF_COOKIE) String csrfCookie,
                          MultivaluedMap<String, String> formParams) {
        // The form carries the request in hidden fields. AWS's own form posts it in the query string
        // instead, so a script that replays AWS's form by posting only the credentials works too.
        AuthorizationRequest request = AuthorizationRequest.from(formParams.containsKey("client_id")
                ? formParams : requestContext.getUriInfo().getQueryParameters());
        AuthorizationCheck check = checkManagedLoginRequest(requestContext, request);
        if (check.error() != null) {
            return check.error();
        }
        List<String> choiceFactors = managedLoginService.choiceBasedFactors(check.client());
        String username = formParams.getFirst("username");
        if (!csrfTokenMatches(csrfCookie, formParams.getFirst(CSRF_FIELD))) {
            return firstPage(requestContext, request, !choiceFactors.isEmpty(), Response.Status.FORBIDDEN,
                    "Your sign-in page expired. Sign in again.", username);
        }
        if (formParams.containsKey("mfa")) {
            return passwordSignIn(requestContext, request, check.client(), !choiceFactors.isEmpty(), username, formParams);
        }
        if (!choiceFactors.isEmpty() && !formParams.containsKey("password")) {
            return continueChoiceBasedSignIn(requestContext, request, check.client(), choiceFactors, username,
                    formParams);
        }
        String password = formParams.getFirst("password");
        if (trimToNull(username) == null || password == null || password.isEmpty()) {
            return passwordPage(requestContext, request, Response.Status.BAD_REQUEST,
                    "Enter your username and password.", username);
        }
        if (!choiceFactors.isEmpty() && !choiceFactors.contains("PASSWORD")) {
            return usernamePage(requestContext, request, Response.Status.BAD_REQUEST,
                    "This user pool does not allow sign-in with a password.", username);
        }

        return passwordSignIn(requestContext, request, check.client(), !choiceFactors.isEmpty(), username, formParams);
    }

    private Response passwordSignIn(ContainerRequestContext context, AuthorizationRequest request,
                                     UserPoolClient client, boolean choiceBased, String username,
                                     MultivaluedMap<String, String> form) {
        String challenge = form.getFirst("mfa");
        try {
            Map<String, Object> result;
            if (!form.containsKey("mfa")) {
                result = cognitoService.authenticateManagedLogin(client, username, form.getFirst("password"));
            } else {
                String session = trimToNull(form.getFirst("session"));
                String code = trimToNull(form.getFirst("code"));
                if (trimToNull(username) == null || challenge == null || session == null || code == null) {
                    return passwordPage(context, request, Response.Status.BAD_REQUEST, "Restart sign-in.", username);
                }
                result = cognitoService.answerManagedLoginMfa(client, username, challenge, session, code);
            }
            if (result.get("User") instanceof CognitoUser user) {
                return completeSignIn(context, request, client, choiceBased,
                        managedLoginService.openSession(client, user), username);
            }
            String next = (String) result.get("ChallengeName");
            if (next != null && result.get("Session") instanceof String nextSession) {
                List<String> fields = new ArrayList<>();
                if ("MFA_SETUP".equals(next)) {
                    Map<String, Object> setup = cognitoService.associateSoftwareToken(null, nextSession);
                    nextSession = (String) setup.get("Session");
                    fields.add("<p>Add this setup key to your authenticator app, then enter its six-digit code.</p>");
                    fields.add("<code id=setup-key>" + CognitoHtml.escape((String) setup.get("SecretCode")) + "</code>");
                }
                if ("SELECT_MFA_TYPE".equals(next) && result.get("ChallengeParameters") instanceof Map<?, ?> params) {
                    fields.add("<p>Choose your verification method</p>");
                    JsonNode choices = objectMapper.readTree((String) params.get("MFAS_CAN_CHOOSE"));
                    for (JsonNode choice : choices) {
                        String factor = choice.asString();
                        String label = MFA_LABELS.get(factor);
                        if (label != null) {
                            fields.add("<button type=submit name=code value=" + factor + ">" + label + "</button>");
                        }
                    }
                } else if (MFA_LABELS.containsKey(next) || "MFA_SETUP".equals(next)) {
                    String factor = "MFA_SETUP".equals(next) ? "SOFTWARE_TOKEN_MFA" : next;
                    fields.add("<label for=code>Verification code (" + MFA_LABELS.get(factor) + ")</label>");
                    fields.add("<input id=code name=code inputmode=numeric autocomplete=one-time-code required maxlength=6>");
                    fields.add("<button type=submit>Verify</button>");
                } else {
                    return passwordPage(context, request, Response.Status.BAD_REQUEST, "Unsupported challenge.", username);
                }
                fields.add(hiddenField("username", username));
                fields.add(hiddenField("mfa", next));
                fields.add(hiddenField("session", nextSession));
                return signInPage(context, request, Response.Status.OK, null, fields);
            }
        } catch (AwsException e) {
            return passwordPage(context, request, Response.Status.BAD_REQUEST,
                    challenge == null ? signInError(e) : "Verification failed or expired. Sign in again.", username);
        }
        return passwordPage(context, request, Response.Status.BAD_REQUEST, "Verification required.", username);
    }

    /**
     * One step of choice-based sign-in, which takes the username, then the factor when the policy offers
     * more than one, then the password or the emailed code. Every username gets the same steps, so they
     * do not tell who has an account, which factors they have, or whether they can sign in. The username
     * travels between the steps in a hidden field, and the code step's USER_AUTH session with it.
     */
    private Response continueChoiceBasedSignIn(ContainerRequestContext requestContext, AuthorizationRequest request,
                                               UserPoolClient client, List<String> factors, String username,
                                               MultivaluedMap<String, String> formParams) {
        if (trimToNull(username) == null) {
            return usernamePage(requestContext, request, Response.Status.BAD_REQUEST, "Enter your username.", null);
        }
        if (formParams.containsKey("code")) {
            return signInWithEmailCode(requestContext, request, client, username, formParams.getFirst("session"),
                    formParams.getFirst("code"));
        }
        String factor = formParams.getFirst("challenge");
        if (factor == null && factors.size() == 1) {
            factor = factors.get(0);
        }
        if (factor == null) {
            return factorPage(requestContext, request, Response.Status.OK, null, username, factors);
        }
        if (!factors.contains(factor)) {
            return factorPage(requestContext, request, Response.Status.BAD_REQUEST, "Choose how to sign in.",
                    username, factors);
        }
        if ("PASSWORD".equals(factor)) {
            return passwordPage(requestContext, request, Response.Status.OK, null, username);
        }
        String userAuthSession;
        try {
            userAuthSession = managedLoginService.sendEmailCode(client, username);
        } catch (AwsException e) {
            return usernamePage(requestContext, request, Response.Status.BAD_REQUEST, signInError(e), username);
        }
        return codePage(requestContext, request, Response.Status.OK, null, username, userAuthSession);
    }

    /**
     * The code step of choice-based sign-in. A wrong or expired code shows the code form again with the
     * same session. Any other failure sends the user back to the username: the session is gone or expired,
     * or the code was right and has spent it, as when the user cannot sign in or PostAuthentication fails.
     */
    private Response signInWithEmailCode(ContainerRequestContext requestContext, AuthorizationRequest request,
                                         UserPoolClient client, String username, String userAuthSession,
                                         String code) {
        if (trimToNull(userAuthSession) == null) {
            return usernamePage(requestContext, request, Response.Status.BAD_REQUEST,
                    "Your sign-in page expired. Sign in again.", username);
        }
        if (trimToNull(code) == null) {
            return codePage(requestContext, request, Response.Status.BAD_REQUEST, "Enter the code from your email.",
                    username, userAuthSession);
        }
        String sessionId;
        try {
            sessionId = managedLoginService.signInWithEmailCode(client, userAuthSession, code.trim());
        } catch (AwsException e) {
            if ("CodeMismatchException".equals(e.getErrorCode()) || "ExpiredCodeException".equals(e.getErrorCode())) {
                return codePage(requestContext, request, Response.Status.BAD_REQUEST, e.getMessage(), username,
                        userAuthSession);
            }
            return usernamePage(requestContext, request, Response.Status.BAD_REQUEST, signInError(e), username);
        }
        return completeSignIn(requestContext, request, client, true, sessionId, username);
    }

    /** Redirects a signed-in user to the callback with a code, and sets the session cookie that skips the form. */
    private Response completeSignIn(ContainerRequestContext requestContext, AuthorizationRequest request,
                                    UserPoolClient client, boolean choiceBased, String sessionId, String username) {
        Optional<String> code = issueAuthorizationCode(sessionId, client, request);
        if (code.isEmpty()) {
            return firstPage(requestContext, request, choiceBased, Response.Status.BAD_REQUEST,
                    PAGE_INCORRECT_CREDENTIALS, username);
        }
        return Response.fromResponse(redirectWithCode(request, code.get()))
                .header(HttpHeaders.SET_COOKIE, cookie(SESSION_COOKIE, sessionId,
                        CognitoManagedLoginService.SESSION_LIFETIME.toSeconds(), isHttps(requestContext)))
                .build();
    }

    /**
     * Signs the browser out of managed login. With {@code logout_uri}, which wins when both are
     * given, redirects there and nowhere else, as AWS does; with {@code redirect_uri}, redirects to
     * the login endpoint with the request's authorization parameters so the user signs in again.
     * A session cookie of another pool is left as it is: on AWS that pool has its own domain.
     */
    @GET
    @Path("/cognito-idp/logout")
    public Response logout(@Context ContainerRequestContext requestContext,
                           @QueryParam("client_id") String clientId,
                           @QueryParam("logout_uri") String logoutUri,
                           @QueryParam("redirect_uri") String redirectUri,
                           @QueryParam("response_type") String responseType,
                           @QueryParam("scope") String scope,
                           @QueryParam("nonce") String nonce,
                           @QueryParam("state") String state,
                           @QueryParam("code_challenge") String codeChallenge,
                           @QueryParam("code_challenge_method") String codeChallengeMethod,
                           @CookieParam(SESSION_COOKIE) String sessionId) {
        UserPoolClient client;
        Response redirect;
        if (trimToNull(logoutUri) != null) {
            if (trimToNull(clientId) == null) {
                return oauthError("invalid_request", "client_id is required");
            }
            AuthorizationCheck check = lookUpClient(requestContext, clientId);
            if (check.error() != null) {
                return check.error();
            }
            if (!check.client().getLogoutURLs().contains(logoutUri)) {
                return oauthError("invalid_request", "logout_uri is not registered for this client");
            }
            client = check.client();
            redirect = Response.status(Response.Status.FOUND).location(URI.create(logoutUri)).build();
        } else if (trimToNull(redirectUri) != null) {
            AuthorizationRequest request = new AuthorizationRequest(responseType, clientId, redirectUri, scope,
                    state, nonce, codeChallenge, codeChallengeMethod, null, lang(requestContext));
            AuthorizationCheck check = checkManagedLoginRequest(requestContext, request);
            if (check.error() != null) {
                return check.error();
            }
            client = check.client();
            redirect = Response.status(Response.Status.FOUND)
                    .header(HttpHeaders.LOCATION, pageUrl(requestContext, "/login", request.parameters()))
                    .build();
        } else {
            return oauthError("invalid_request", "logout_uri or redirect_uri is required");
        }
        if (!managedLoginService.signOut(sessionId, client.getUserPoolId())) {
            return redirect;
        }
        return Response.fromResponse(redirect)
                .header(HttpHeaders.SET_COOKIE, cookie(SESSION_COOKIE, "", 0L, isHttps(requestContext)))
                .build();
    }

    @GET
    @Path("/cognito-idp/oauth2/idpresponse")
    public Response idpResponse(@Context ContainerRequestContext requestContext,
                                @QueryParam("state") String state,
                                @QueryParam("code") String providerCode,
                                @QueryParam("error") String error,
                                @QueryParam("error_description") String errorDescription) {
        String normalizedState = trimToNull(state);
        if (normalizedState == null) {
            return oauthError("invalid_request", "state is required");
        }
        Optional<CognitoAuthorizationTransaction> transaction = stateStore.consumeTransaction(normalizedState);
        if (transaction.isEmpty()) {
            return oauthError("invalid_request", "Invalid federation state");
        }
        String domainPoolId = (String) requestContext.getProperty(CognitoCustomDomainFilter.POOL_PROPERTY);
        if (domainPoolId != null && !domainPoolId.equals(transaction.get().userPoolId())) {
            return oauthError("invalid_request", "Invalid federation state");
        }
        if (trimToNull(error) != null) {
            Map<String, String> errorParameters = new LinkedHashMap<>();
            errorParameters.put("error", error);
            errorParameters.put("error_description", errorDescription == null ? "" : errorDescription);
            putRelyingPartyState(errorParameters, transaction.get());
            return redirect(transaction.get().redirectUri(), errorParameters);
        }
        if (trimToNull(providerCode) == null) {
            return oauthError("invalid_request", "code is required");
        }
        try {
            String authorizationCode = federationService.completeAuthorization(transaction.get(), providerCode);
            Map<String, String> parameters = new LinkedHashMap<>();
            parameters.put("code", authorizationCode);
            putRelyingPartyState(parameters, transaction.get());
            return redirect(transaction.get().redirectUri(), parameters);
        } catch (CognitoService.PreSignUpRejected e) {
            return errorRedirect(transaction.get(), e.getMessage(), "invalid_request");
        } catch (AwsException e) {
            return oauthError("invalid_request", e.getMessage());
        }
    }

    /**
     * The assertion consumer service of a SAML provider (HTTP-POST binding). The {@code RelayState}
     * is the state Floci sent with the {@code AuthnRequest}, so it names the transaction; the
     * response must answer that request.
     */
    @POST
    @Path("/cognito-idp/saml2/idpresponse")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response samlIdpResponse(@Context ContainerRequestContext requestContext,
                                    MultivaluedMap<String, String> formParams) {
        String samlResponse = trimToNull(formParams.getFirst("SAMLResponse"));
        String relayState = trimToNull(formParams.getFirst("RelayState"));
        if (samlResponse == null || relayState == null) {
            return oauthError("invalid_request", "SAMLResponse and RelayState are required");
        }
        Optional<CognitoAuthorizationTransaction> transaction = stateStore.consumeTransaction(relayState);
        if (transaction.isEmpty()) {
            return oauthError("invalid_request", "Invalid relayState from identity provider");
        }
        String domainPoolId = (String) requestContext.getProperty(CognitoCustomDomainFilter.POOL_PROPERTY);
        if (domainPoolId != null && !domainPoolId.equals(transaction.get().userPoolId())) {
            return oauthError("invalid_request", "Invalid relayState from identity provider");
        }
        try {
            String authorizationCode = federationService.completeSamlAuthorization(transaction.get(), relayState,
                    samlResponse);
            Map<String, String> parameters = new LinkedHashMap<>();
            parameters.put("code", authorizationCode);
            putRelyingPartyState(parameters, transaction.get());
            return redirect(transaction.get().redirectUri(), parameters);
        } catch (CognitoSamlProtocol.Rejected e) {
            return errorRedirect(transaction.get(), e.getMessage(), "server_error");
        } catch (CognitoService.PreSignUpRejected e) {
            return errorRedirect(transaction.get(), e.getMessage(), "invalid_request");
        } catch (AwsException e) {
            return oauthError("invalid_request", e.getMessage());
        }
    }

    @POST
    @Path("/cognito-idp/oauth2/token")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response token(@HeaderParam("Authorization") String authorization,
                          @Context ContainerRequestContext requestContext,
                          MultivaluedMap<String, String> formParams) {
        String domainPoolId = (String) requestContext.getProperty(CognitoCustomDomainFilter.POOL_PROPERTY);
        return issueToken(authorization, formOrQueryParameters(requestContext, formParams), domainPoolId);
    }

    /**
     * Revokes a refresh token and every access and ID token minted from it. A public client names
     * itself with {@code client_id}; a client with a secret presents it in a Basic header, the only
     * place AWS takes it from here. Success, and a token that is not valid or already revoked, are 200
     * with an empty body, as on AWS. Errors are JSON whatever the {@code Accept} header asks for.
     */
    @POST
    @Path("/cognito-idp/oauth2/revoke")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.WILDCARD)
    public Response revoke(@HeaderParam("Authorization") String authorization,
                           @Context ContainerRequestContext requestContext,
                           MultivaluedMap<String, String> formParams) {
        MultivaluedMap<String, String> parameters = formOrQueryParameters(requestContext, formParams);
        String token = trimToNull(parameters.getFirst("token"));
        if (token == null) {
            return oauthError("invalid_request", INVALID_PARAMETER);
        }
        Optional<BasicCredentials> client = revokingClient(authorization,
                trimToNull(parameters.getFirst("client_id")));
        String domainPoolId = (String) requestContext.getProperty(CognitoCustomDomainFilter.POOL_PROPERTY);
        if (client.isEmpty() || (domainPoolId != null && !isClientOfPool(client.get().clientId(), domainPoolId))) {
            return invalidClient();
        }
        try {
            cognitoService.revokeToken(client.get().clientId(), token, client.get().clientSecret());
        } catch (AwsException e) {
            return revocationError(e, token);
        }
        return Response.ok().build();
    }

    /**
     * The OAuth 2.0 parameters of a request: its form body, and for any the body leaves out, its query
     * string. AWS reads both endpoints from either place, and a client that posts an empty body sends
     * them all in the query string. A body parameter wins, because the form post is the shape the
     * specification describes.
     */
    private static MultivaluedMap<String, String> formOrQueryParameters(ContainerRequestContext requestContext,
                                                                       MultivaluedMap<String, String> formParams) {
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>(formParams);
        requestContext.getUriInfo().getQueryParameters()
                .forEach((name, values) -> parameters.putIfAbsent(name, values));
        return parameters;
    }

    /**
     * The client a revocation authenticates as, or empty when its credentials are refused. Unlike the
     * token endpoint, AWS takes a secret only from a Basic header, and refuses one that is empty.
     */
    private Optional<BasicCredentials> revokingClient(String authorization, String bodyClientId) {
        BasicCredentials basicCredentials;
        try {
            basicCredentials = parseBasicCredentials(authorization);
        } catch (IllegalArgumentException expected) {
            // A malformed Basic header authenticates no client, like a wrong secret.
            return Optional.empty();
        }
        if (basicCredentials == null) {
            return Optional.ofNullable(bodyClientId).map(clientId -> new BasicCredentials(clientId, null));
        }
        if (basicCredentials.clientId() == null || basicCredentials.clientSecret() == null
                || (bodyClientId != null && !bodyClientId.equals(basicCredentials.clientId()))) {
            return Optional.empty();
        }
        return Optional.of(basicCredentials);
    }

    /**
     * AWS's answer to a revocation that {@code RevokeToken} refuses. A token that is not a refresh
     * token is refused only when it is a JWT, an access or ID token; any other token is not valid,
     * which AWS answers with 200.
     */
    private Response revocationError(AwsException e, String token) {
        return switch (e.getErrorCode()) {
            case "InvalidParameterException" -> oauthError("invalid_request", INVALID_PARAMETER);
            case "UnsupportedOperationException" -> oauthError("invalid_request", "Unsupported operation");
            case "ResourceNotFoundException", "UnauthorizedException" -> invalidClient();
            case "UnsupportedTokenTypeException" -> isJwt(token)
                    ? oauthError("unsupported_token_type", null)
                    : Response.ok().build();
            default -> {
                LOG.errorv(e, "Failed to revoke a Cognito token");
                yield oauthError("invalid_request", INVALID_PARAMETER);
            }
        };
    }

    /**
     * Whether AWS takes the token for a JWT, which it decides by shape without checking the signature:
     * three parts, the last not empty, and a header naming its {@code alg}.
     */
    private boolean isJwt(String token) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[2].isEmpty()) {
            return false;
        }
        try {
            return objectMapper.readTree(Base64.getUrlDecoder().decode(parts[0])).path("alg").isString();
        } catch (IllegalArgumentException | JacksonException expected) {
            // A header that is not Base64url JSON is not a JWT's, so AWS takes the token as not valid.
            return false;
        }
    }

    /** AWS's answer to every client the revocation endpoint cannot authenticate. */
    private Response invalidClient() {
        return Response.fromResponse(oauthError(Response.Status.UNAUTHORIZED, "invalid_client",
                        "Invalid client credentials in request"))
                .header(HttpHeaders.WWW_AUTHENTICATE, "Basic")
                .build();
    }

    private boolean isClientOfPool(String clientId, String poolId) {
        try {
            return poolId.equals(cognitoService.describeUserPoolClient(clientId).getUserPoolId());
        } catch (AwsException e) {
            return false;
        }
    }

    private Response issueToken(String authorization, MultivaluedMap<String, String> formParams,
                                String domainPoolId) {
        String grantType = trimToNull(formParams.getFirst("grant_type"));
        if (grantType == null) {
            return oauthError("invalid_request");
        }
        if ("refresh_token".equals(grantType)) {
            return refreshTokens(authorization, formParams, domainPoolId);
        }
        BasicCredentials basicCredentials;
        try {
            basicCredentials = parseBasicCredentials(authorization);
        } catch (IllegalArgumentException e) {
            return oauthError("invalid_request", e.getMessage());
        }

        String bodyClientId = trimToNull(formParams.getFirst("client_id"));
        String bodyClientSecret = trimToNull(formParams.getFirst("client_secret"));
        String basicClientId = basicCredentials != null ? basicCredentials.clientId() : null;
        String basicClientSecret = basicCredentials != null ? basicCredentials.clientSecret() : null;

        if (bodyClientSecret != null && basicClientSecret != null && !secretsEqual(bodyClientSecret, basicClientSecret)) {
            return oauthError("invalid_request", "client_secret does not match Authorization header");
        }

        if (bodyClientId != null && basicClientId != null && !bodyClientId.equals(basicClientId)) {
            return oauthError("invalid_request", "client_id does not match Authorization header");
        }

        String clientId = bodyClientId != null ? bodyClientId : basicClientId;
        if (clientId == null) {
            return oauthError("invalid_request", "client_id is required");
        }

        String clientSecret = bodyClientSecret != null ? bodyClientSecret : basicClientSecret;
        if ("authorization_code".equals(grantType)) {
            return redeemAuthorizationCode(clientId, clientSecret, formParams, domainPoolId);
        }
        if (!"client_credentials".equals(grantType)) {
            return oauthError("unsupported_grant_type",
                    "Only client_credentials, authorization_code and refresh_token are supported");
        }
        String scope = trimToNull(formParams.getFirst("scope"));
        Optional<Map<String, String>> clientMetadata =
                parseClientMetadata(trimToNull(formParams.getFirst("aws_client_metadata")));
        if (clientMetadata.isEmpty()) {
            return oauthError("invalid_request", "aws_client_metadata must be a JSON object of strings");
        }

        try {
            Map<String, Object> result = cognitoService.issueClientCredentialsToken(
                    clientId, clientSecret, scope, domainPoolId, clientMetadata.get());
            return Response.ok(objectMapper.valueToTree(result))
                    .type(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store")
                    .header("Pragma", "no-cache")
                    .build();
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return oauthError("invalid_client", "Client not found");
            }
            if ("InvalidClientException".equals(e.getErrorCode())) {
                return oauthError("invalid_client", e.getMessage());
            }
            if ("UnauthorizedClientException".equals(e.getErrorCode())) {
                return oauthError("unauthorized_client", e.getMessage());
            }
            if ("InvalidScopeException".equals(e.getErrorCode())) {
                return oauthError("invalid_scope", e.getMessage());
            }
            LOG.error("Failed to issue Cognito OAuth token", e);
            return oauthError("invalid_request", e.getMessage());
        }
    }

    /**
     * The client-credentials {@code aws_client_metadata} parameter, or empty when it is not a JSON
     * object of string values. An absent parameter is an empty map.
     */
    private Optional<Map<String, String>> parseClientMetadata(String raw) {
        if (raw == null) {
            return Optional.of(Map.of());
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(raw);
        } catch (JacksonException e) {
            LOG.debugv(e, "Rejecting malformed aws_client_metadata");
            return Optional.empty();
        }
        if (root == null || root.isNull()) {
            return Optional.of(Map.of());
        }
        if (!root.isObject()) {
            return Optional.empty();
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> member : root.properties()) {
            if (!member.getValue().isString()) {
                return Optional.empty();
            }
            metadata.put(member.getKey(), member.getValue().stringValue(null));
        }
        return Optional.of(metadata);
    }

    private Response redeemAuthorizationCode(String clientId, String clientSecret,
                                             MultivaluedMap<String, String> formParams, String domainPoolId) {
        String code = trimToNull(formParams.getFirst("code"));
        String redirectUri = trimToNull(formParams.getFirst("redirect_uri"));
        if (code == null || redirectUri == null) {
            return oauthError("invalid_request", "code and redirect_uri are required");
        }
        UserPoolClient client;
        try {
            client = cognitoService.describeUserPoolClient(clientId);
        } catch (AwsException e) {
            return oauthError("invalid_client", "Client not found");
        }
        if (!clientSecretMatches(client, clientSecret)) {
            return oauthError("invalid_client", "Client secret is invalid");
        }

        Optional<CognitoAuthorizationCode> authorizationCode = stateStore.findAuthorizationCode(code);
        if (authorizationCode.isEmpty()) {
            return oauthError("invalid_grant", "Authorization code is invalid or has expired");
        }
        CognitoAuthorizationCode storedCode = authorizationCode.get();
        if (!clientId.equals(storedCode.clientId()) || !redirectUri.equals(storedCode.redirectUri())
                || (domainPoolId != null && !domainPoolId.equals(storedCode.userPoolId()))
                || !storedCode.userPoolId().equals(client.getUserPoolId())) {
            return oauthError("invalid_grant", "Authorization code was not issued to this client");
        }
        Optional<CognitoAuthorizationCode> consumed = stateStore.consumeAuthorizationCode(code);
        if (consumed.isEmpty()) {
            return oauthError("invalid_grant", "Authorization code is invalid or has expired");
        }
        CognitoAuthorizationCode consumedCode = consumed.get();
        // Checked after the code is spent: a code that fails its PKCE check may have been intercepted,
        // so it gets no second attempt, unlike a request that names the wrong client or redirect_uri.
        String pkceError = pkceError(consumedCode.codeChallenge(), trimToNull(formParams.getFirst("code_verifier")));
        if (pkceError != null) {
            return oauthError("invalid_grant", pkceError);
        }
        try {
            UserPool pool = cognitoService.describeUserPool(consumedCode.userPoolId());
            CognitoUser user = cognitoService.adminGetUser(consumedCode.userPoolId(), consumedCode.userId());
            Map<String, Object> authentication = cognitoService.generateAuthResultForHostedAuth(user, pool, client,
                    nonceClaim(consumedCode.nonce()), consumedCode.scopes(), consumedCode.authTime());
            return tokenResponse(authentication);
        } catch (AwsException e) {
            LOG.error("Failed to redeem Cognito authorization code", e);
            return oauthError("invalid_grant", e.getMessage());
        }
    }

    /**
     * Renews a session through the refresh shared with {@code GetTokensFromRefreshToken}, answering as
     * AWS does. The client is checked before the refresh token: a Basic header names it whatever the
     * body says, and authenticates it with the header's secret. A public client has none, so a secret
     * there is wrong and an empty one names no client; its body {@code client_secret} is ignored.
     * On a custom domain it must be a client of the domain's pool. Unlike the API's refresh, AWS does
     * not require {@code ALLOW_REFRESH_TOKEN_AUTH} or any OAuth setting here. A refreshed access token
     * keeps the scopes of the original grant, so no {@code scope} is read, and, as refresh token
     * rotation is not implemented, no new refresh token is issued.
     */
    private Response refreshTokens(String authorization, MultivaluedMap<String, String> formParams,
                                   String domainPoolId) {
        BasicCredentials basic;
        try {
            basic = parseBasicCredentials(authorization);
        } catch (IllegalArgumentException e) {
            return oauthError("invalid_client");
        }
        String clientId = basic != null ? basic.clientId() : trimToNull(formParams.getFirst("client_id"));
        String clientSecret = basic != null ? basic.clientSecret() : trimToNull(formParams.getFirst("client_secret"));
        UserPoolClient client = clientId == null ? null : clientOfDomain(clientId, domainPoolId);
        if (client == null || (basic != null && !hasSecret(client) && clientSecret == null)) {
            return oauthError("invalid_client");
        }
        if (!clientSecretMatches(client, clientSecret) || (basic != null && !hasSecret(client))) {
            return oauthError("invalid_client", "invalid_client_secret");
        }
        String refreshToken = trimToNull(formParams.getFirst("refresh_token"));
        if (refreshToken == null) {
            return oauthError("invalid_request", "invalid_refresh_token");
        }
        try {
            Map<String, Object> result = cognitoService.getTokensFromRefreshToken(clientId, refreshToken);
            return tokenResponse((Map<?, ?>) result.get("AuthenticationResult"));
        } catch (AwsException e) {
            LOG.debugv("Refused a refresh_token grant for client {0}: {1} {2}", clientId, e.getErrorCode(),
                    e.getMessage());
            return oauthError("invalid_grant");
        }
    }

    /** The client, or null when it does not exist or, on a custom domain, belongs to another pool. */
    private UserPoolClient clientOfDomain(String clientId, String domainPoolId) {
        UserPoolClient client;
        try {
            client = cognitoService.describeUserPoolClient(clientId);
        } catch (AwsException e) {
            return null;
        }
        return domainPoolId == null || domainPoolId.equals(client.getUserPoolId()) ? client : null;
    }

    private static boolean hasSecret(UserPoolClient client) {
        return client.getClientSecret() != null && !client.getClientSecret().isBlank();
    }

    /** A client with a secret must present it; a public client needs none. */
    private boolean clientSecretMatches(UserPoolClient client, String clientSecret) {
        return !hasSecret(client) || secretsEqual(client.getClientSecret(), clientSecret);
    }

    /** The token endpoint's answer for minted tokens, with an ID or refresh token only when one was minted. */
    private Response tokenResponse(Map<?, ?> authentication) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("access_token", (String) authentication.get("AccessToken"));
        if (authentication.get("IdToken") instanceof String idToken) {
            body.put("id_token", idToken);
        }
        if (authentication.get("RefreshToken") instanceof String refreshToken) {
            body.put("refresh_token", refreshToken);
        }
        body.put("expires_in", ((Number) authentication.get("ExpiresIn")).longValue());
        body.put("token_type", (String) authentication.get("TokenType"));
        return Response.ok(body).type(MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store").header("Pragma", "no-cache").build();
    }

    private Response redirect(String redirectUri, Map<String, String> parameters) {
        String location = redirectUri + (redirectUri.contains("?") ? '&' : '?') + formEncode(parameters);
        return Response.status(Response.Status.FOUND).location(URI.create(location)).build();
    }

    private static String formEncode(Map<String, String> parameters) {
        StringBuilder query = new StringBuilder();
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            if (!query.isEmpty()) {
                query.append('&');
            }
            query.append(URLEncoder.encode(parameter.getKey(), StandardCharsets.UTF_8));
            query.append('=').append(URLEncoder.encode(parameter.getValue(), StandardCharsets.UTF_8));
        }
        return query.toString();
    }

    private Response redirectWithCode(AuthorizationRequest request, String code) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("code", code);
        if (request.state() != null) {
            parameters.put("state", request.state());
        }
        return redirect(request.redirectUri(), parameters);
    }

    /** Binds the code to the scopes the request is granted now; redemption never widens them. */
    private Optional<String> issueAuthorizationCode(String sessionId, UserPoolClient client,
                                                    AuthorizationRequest request) {
        return managedLoginService.issueAuthorizationCode(sessionId, client, request.redirectUri(),
                CognitoService.grantedScopes(client, splitScopes(request.scope())), trimToNull(request.nonce()),
                trimToNull(request.codeChallenge()));
    }

    /**
     * The checks every authorization request passes, for managed login and federation alike. Errors
     * are 400 JSON, including most of those found after redirect_uri is known to be registered, where
     * AWS redirects the error to it instead. A scope the client is not allowed is redirected, as AWS
     * does.
     */
    private AuthorizationCheck checkAuthorizationRequest(ContainerRequestContext requestContext,
                                                         AuthorizationRequest request) {
        if (!"code".equals(trimToNull(request.responseType()))) {
            return AuthorizationCheck.rejected(
                    oauthError("unsupported_response_type", "Only response_type=code is supported"));
        }
        if (trimToNull(request.clientId()) == null || trimToNull(request.redirectUri()) == null) {
            return AuthorizationCheck.rejected(oauthError("invalid_request", "client_id and redirect_uri are required"));
        }
        AuthorizationCheck check = lookUpClient(requestContext, request.clientId());
        if (check.error() != null) {
            return check;
        }
        UserPoolClient client = check.client();
        if (!client.isAllowedOAuthFlowsUserPoolClient() || !client.getAllowedOAuthFlows().contains("code")) {
            return AuthorizationCheck.rejected(
                    oauthError("unauthorized_client", "Client is not allowed to use the authorization code flow"));
        }
        if (!client.getCallbackURLs().contains(request.redirectUri())) {
            return AuthorizationCheck.rejected(
                    oauthError("invalid_request", "redirect_uri is not registered for this client"));
        }
        String pkceError = pkceRequestError(request);
        if (pkceError != null) {
            return AuthorizationCheck.rejected(oauthError("invalid_request", pkceError));
        }
        if (!allowsEveryScope(client, splitScopes(request.scope()))) {
            return AuthorizationCheck.rejected(invalidScopeRedirect(request));
        }
        return check;
    }

    private static boolean allowsEveryScope(UserPoolClient client, List<String> scopes) {
        List<String> allowed = client.getAllowedOAuthScopes();
        return scopes.isEmpty() || (allowed != null && allowed.containsAll(scopes));
    }

    /** AWS's redirect for a scope the client is not allowed, parameters in the order AWS sends them. */
    private Response invalidScopeRedirect(AuthorizationRequest request) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("error_description", "invalid_scope");
        if (request.state() != null) {
            parameters.put("state", request.state());
        }
        parameters.put("error", "invalid_request");
        return redirect(request.redirectUri(), parameters);
    }

    /** Validate an authorization request for a native managed login page. */
    private AuthorizationCheck checkManagedLoginRequest(ContainerRequestContext requestContext,
                                                        AuthorizationRequest request) {
        AuthorizationCheck check = checkAuthorizationRequest(requestContext, request);
        if (check.error() == null && !check.client().getSupportedIdentityProviders().contains(COGNITO_PROVIDER)) {
            return AuthorizationCheck.rejected(
                    oauthError("invalid_request", "COGNITO is not a supported identity provider for this client"));
        }
        return check;
    }

    /** As on AWS, a client of another pool does not exist on a pool's custom domain. */
    private AuthorizationCheck lookUpClient(ContainerRequestContext requestContext, String clientId) {
        UserPoolClient client;
        try {
            client = cognitoService.describeUserPoolClient(clientId);
        } catch (AwsException e) {
            return AuthorizationCheck.rejected(oauthError("invalid_client", "Client not found"));
        }
        String domainPoolId = (String) requestContext.getProperty(CognitoCustomDomainFilter.POOL_PROPERTY);
        if (domainPoolId != null && !domainPoolId.equals(client.getUserPoolId())) {
            return AuthorizationCheck.rejected(oauthError("invalid_client", "Client not found"));
        }
        return new AuthorizationCheck(client, null);
    }

    /** Why the request's PKCE parameters are unusable, or null when it has none or valid ones. */
    private String pkceRequestError(AuthorizationRequest request) {
        String challenge = trimToNull(request.codeChallenge());
        String method = trimToNull(request.codeChallengeMethod());
        if (challenge == null) {
            return method == null ? null : "code_challenge is required with code_challenge_method";
        }
        if (!PKCE_METHOD.equals(method)) {
            return "code_challenge_method must be S256";
        }
        if (!CODE_CHALLENGE_PATTERN.matcher(challenge).matches()) {
            return "code_challenge must be the unpadded base64url encoding of a SHA-256 hash";
        }
        return null;
    }

    /**
     * RFC 7636 section 4.6 with S256, or null when the verifier proves the challenge. A verifier sent
     * for a code issued without a challenge is refused, as RFC 9700 section 2.1.1 requires, so a code
     * obtained without PKCE cannot be injected into a client's PKCE flow.
     */
    static String pkceError(String codeChallenge, String codeVerifier) {
        if (codeChallenge == null) {
            return codeVerifier == null ? null
                    : "code_verifier was sent for an authorization code issued without a code_challenge";
        }
        if (codeVerifier == null) {
            return "code_verifier is required for this authorization code";
        }
        if (!CODE_VERIFIER_PATTERN.matcher(codeVerifier).matches()) {
            return "code_verifier must be 43 to 128 unreserved characters";
        }
        byte[] computed = Base64Url.encode(Digests.sha256(codeVerifier.getBytes(StandardCharsets.US_ASCII)))
                .getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(computed, codeChallenge.getBytes(StandardCharsets.US_ASCII))) {
            return "code_verifier does not match the code_challenge";
        }
        return null;
    }

    /** AWS puts the authorization request's nonce in the ID token. */
    private static CognitoService.ClaimsOverride nonceClaim(String nonce) {
        if (nonce == null) {
            return null;
        }
        return new CognitoService.ClaimsOverride(Map.of("nonce", nonce), null, null, null, null, null, null, null,
                null);
    }

    /** Managed login's endpoints are served at the root of a custom domain, and under /cognito-idp elsewhere. */
    private static String pagePath(ContainerRequestContext context, String path) {
        return context.getProperty(CognitoCustomDomainFilter.POOL_PROPERTY) != null ? path : "/cognito-idp" + path;
    }

    private static String pageUrl(ContainerRequestContext context, String path, Map<String, String> parameters) {
        return pagePath(context, path) + "?" + formEncode(parameters);
    }

    /** Only offer a form when it can collect every required attribute and confirm by email code. */
    private record Registration(boolean nameRequired) {
        static Registration forPool(UserPool pool) {
            Map<String, Object> config = pool.getAdminCreateUserConfig();
            Map<String, Object> template = pool.getVerificationMessageTemplate();
            if ((config != null && Boolean.TRUE.equals(config.get("AllowAdminCreateUserOnly")))
                    || !List.of("email").equals(pool.getUsernameAttributes())
                    || pool.getAutoVerifiedAttributes() == null || !pool.getAutoVerifiedAttributes().contains("email")
                    || (template != null && "CONFIRM_WITH_LINK".equals(template.get("DefaultEmailOption")))) {
                return null;
            }
            boolean nameRequired = false;
            for (Map<String, Object> attribute : CognitoStandardAttributes.merge(pool.getSchemaAttributes())) {
                if (Boolean.parseBoolean(String.valueOf(attribute.get("Required")))) {
                    String name = String.valueOf(attribute.get("Name"));
                    if ("name".equals(name)) {
                        nameRequired = true;
                    } else if (!"email".equals(name) && !"sub".equals(name)) {
                        return null;
                    }
                }
            }
            return new Registration(nameRequired);
        }
    }

    @GET
    @Path(ACCOUNT_PATH)
    @Produces({MediaType.TEXT_HTML, MediaTypes.APPLICATION_JSON_UTF8})
    public Response accountPage(@Context ContainerRequestContext context, @PathParam("page") String page) {
        return handleAccountPage(context, page, context.getUriInfo().getQueryParameters(), null, false);
    }

    @POST
    @Path(ACCOUNT_PATH)
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces({MediaType.TEXT_HTML, MediaTypes.APPLICATION_JSON_UTF8})
    public Response submitAccountForm(@Context ContainerRequestContext context, @PathParam("page") String page,
                                      @CookieParam(CSRF_COOKIE) String cookie, MultivaluedMap<String, String> form) {
        return handleAccountPage(context, page, form, cookie, true);
    }

    private Response handleAccountPage(ContainerRequestContext context, String page,
                                       MultivaluedMap<String, String> params, String cookie, boolean submit) {
        AuthorizationRequest request = AuthorizationRequest.from(params);
        AuthorizationCheck check = checkManagedLoginRequest(context, request);
        if (check.error() != null) {
            return check.error();
        }
        UserPoolClient client = check.client();
        if (submit && !csrfTokenMatches(cookie, params.getFirst(CSRF_FIELD))) {
            return firstPage(context, request, !managedLoginService.choiceBasedFactors(client).isEmpty(),
                    Response.Status.FORBIDDEN, "Your page expired. Sign in again.", null);
        }
        String username = trimToNull(params.getFirst("username"));
        MultivaluedMap<String, String> form = submit ? params : null;
        UserPool pool = cognitoService.describeUserPool(client.getUserPoolId());
        if ("forgotPassword".equals(page) || "confirmforgotPassword".equals(page)) {
            if (!canRecoverPassword(client, pool)) {
                return oauthError("invalid_request", "Password recovery unavailable");
            }
            return "forgotPassword".equals(page)
                    ? forgotPasswordPage(context, request, username, submit)
                    : resetPasswordPage(context, request, username, form);
        }
        Registration policy = Registration.forPool(pool);
        if (policy == null) {
            return oauthError("invalid_request", "Registration unavailable");
        }
        return "signup".equals(page)
                ? signUpPage(context, request, policy, username, form)
                : confirmPage(context, request, username, form);
    }

    private boolean canRecoverPassword(UserPoolClient client, UserPool pool) {
        List<String> factors = cognitoService.managedLoginFirstFactors(client);
        return cognitoService.allowsPasswordRecovery(pool) && (factors.isEmpty() || factors.contains("PASSWORD"));
    }

    private static Response confirmationRedirect(ContainerRequestContext context, AuthorizationRequest request,
                                                 String path, String username) {
        Map<String, String> query = request.parameters();
        query.put("username", username);
        return Response.status(Response.Status.SEE_OTHER).header(HttpHeaders.LOCATION, pageUrl(context, path, query))
                .build();
    }

    private Response forgotPasswordPage(ContainerRequestContext context, AuthorizationRequest request,
                                        String username, boolean submit) {
        String error = null;
        if (submit && username != null) {
            try {
                cognitoService.forgotPassword(request.clientId(), username);
            } catch (AwsException e) {
                // A missing account, unavailable destination or per-user cooldown must look like an ordinary request.
                error = switch (e.getErrorCode()) {
                    case "UserNotFoundException", "InvalidParameterException", "NotAuthorizedException",
                            "LimitExceededException" -> {
                        LOG.debugv("Password recovery unavailable: {0}", e.getErrorCode());
                        yield null;
                    }
                    default -> {
                        LOG.warnv(e, "Failed to send a password reset code: {0}", e.getErrorCode());
                        yield "Could not send a reset code. Try again later.";
                    }
                };
            }
            if (error == null) {
                return confirmationRedirect(context, request, "/confirmforgotPassword", username);
            }
        } else if (submit) {
            error = "Enter your username.";
        }
        return accountForm(context, request, "/forgotPassword", "Forgot password", error, List.of(
                "<label for=username>Username</label>", usernameInput(request, username),
                "<button type=submit>Send reset code</button>"));
    }

    private Response resetPasswordPage(ContainerRequestContext context, AuthorizationRequest request,
                                       String username, MultivaluedMap<String, String> form) {
        if (username == null) {
            return oauthError("invalid_request", "Missing username");
        }
        if (form != null && form.containsKey("resend")) {
            return forgotPasswordPage(context, request, username, true);
        }
        String error = null;
        if (form != null) {
            String code = trimToNull(form.getFirst("code"));
            String password = form.getFirst("new_password");
            if (code == null || password == null || password.isEmpty()) {
                error = "Enter the reset code and a new password.";
            } else {
                try {
                    cognitoService.confirmForgotPassword(request.clientId(), username, code, password);
                    return Response.status(Response.Status.SEE_OTHER)
                            .header(HttpHeaders.LOCATION, pageUrl(context, "/login", request.parameters())).build();
                } catch (AwsException e) {
                    error = switch (e.getErrorCode()) {
                        case "InvalidPasswordException", "PasswordHistoryPolicyViolationException" ->
                                "Password rejected. Request a new code and choose a different password.";
                        case "LimitExceededException" -> "Too many attempts. Try again later.";
                        default -> "Could not reset the password. Check the code or request a new one.";
                    };
                }
            }
        }
        return accountForm(context, request, "/confirmforgotPassword", "Reset password", error, List.of(
                hiddenField("username", username),
                "<p>Use your latest reset code. If none arrives, wait a moment before requesting another.</p>",
                "<label for=code>Reset code</label>",
                "<input id=code name=code autocomplete=one-time-code inputmode=numeric required>",
                "<label for=new_password>New password</label>",
                "<input id=new_password name=new_password type=password autocomplete=new-password required>",
                "<button type=submit>Reset password</button>",
                "<button type=submit name=resend value=true formnovalidate>Resend code</button>"));
    }

    private Response signUpPage(ContainerRequestContext context, AuthorizationRequest request, Registration policy,
                                String email, MultivaluedMap<String, String> form) {
        String error = null;
        if (form != null) {
            String name = trimToNull(form.getFirst("name"));
            String password = form.getFirst("password");
            if (email == null || password == null || password.isEmpty() || (policy.nameRequired() && name == null)) {
                error = "Complete the required fields.";
            } else {
                Map<String, String> attributes = name == null ? Map.of("email", email)
                        : Map.of("email", email, "name", name);
                try {
                    cognitoService.refuseBlockedAddress(
                            cognitoService.describeUserPoolClient(request.clientId()), null);
                    CognitoUser user = cognitoService.signUp(request.clientId(), email, password,
                            attributes, Map.of(), Map.of());
                    if ("CONFIRMED".equals(user.getUserStatus())) {
                        return afterConfirmation(context, request, email, null);
                    }
                } catch (AwsException e) {
                    if (!"UsernameExistsException".equals(e.getErrorCode())) {
                        error = "Check your email address and password and try again.";
                    }
                }
                if (error == null) {
                    return confirmationRedirect(context, request, "/confirm", email);
                }
            }
        }
        return accountForm(context, request, "/signup", "Create account", error, List.of(
                "<label for=name>Full name</label><input id=name name=name autocomplete=name"
                        + (policy.nameRequired() ? " required>" : ">"),
                "<label for=username>Email</label><input id=username name=username type=email required autocomplete=email>",
                "<label for=password>Password</label>",
                "<input id=password name=password type=password required autocomplete=new-password>",
                "<button type=submit>Create account</button>"));
    }

    private Response confirmPage(ContainerRequestContext context, AuthorizationRequest request, String email,
                                 MultivaluedMap<String, String> form) {
        String error = null;
        if (email == null) {
            return oauthError("invalid_request", "Missing username");
        }
        if (form != null && form.containsKey("resend")) {
            try {
                cognitoService.resendConfirmationCode(request.clientId(), email);
            } catch (AwsException e) {
                error = "Could not resend the code. Try again later or sign in.";
            }
        } else if (form != null) {
            String code = trimToNull(form.getFirst("confirmation"));
            if (code == null) {
                error = "Enter the confirmation code.";
            } else {
                try {
                    String session = cognitoService.confirmSignUp(request.clientId(), email, code, Map.of());
                    return afterConfirmation(context, request, email, session);
                } catch (AwsException e) {
                    error = switch (e.getErrorCode()) {
                        case "CodeMismatchException", "ExpiredCodeException" -> "Invalid or expired code.";
                        default -> "Could not complete confirmation. Try signing in.";
                    };
                }
            }
        }
        return accountForm(context, request, "/confirm", "Confirm email", error, List.of(
                hiddenField("username", email),
                "<p>If you already have an account, sign in.</p>",
                "<label for=confirmation>Email code</label>",
                "<input id=confirmation name=confirmation required inputmode=numeric autocomplete=one-time-code maxlength=6>",
                "<button type=submit>Confirm email</button>",
                "<button type=submit name=resend value=true formnovalidate>Resend code</button>"));
    }

    private Response afterConfirmation(ContainerRequestContext context, AuthorizationRequest request, String email,
                                       String session) {
        UserPoolClient client = cognitoService.describeUserPoolClient(request.clientId());
        if (session != null) {
            try {
                CognitoUser user = cognitoService.signInAfterConfirmation(client, session);
                return completeSignIn(context, request, client, true,
                        managedLoginService.openSession(client, user), email);
            } catch (AwsException e) {
                return usernamePage(context, request, Response.Status.BAD_REQUEST, signInError(e), email);
            }
        }
        return firstPage(context, request, !managedLoginService.choiceBasedFactors(client).isEmpty(),
                Response.Status.OK, null, email);
    }

    private Response accountForm(ContainerRequestContext context, AuthorizationRequest request, String path,
                                 String title, String error, List<String> fields) {
        return managedPage(context, request, error == null ? Response.Status.OK : Response.Status.BAD_REQUEST,
                error, fields, path, title);
    }

    /**
     * The first page of the sign-in: the username and password form, or, with choice-based sign-in,
     * the username alone.
     */
    private Response firstPage(ContainerRequestContext requestContext, AuthorizationRequest request,
                               boolean choiceBased, Response.Status status, String error, String username) {
        return choiceBased
                ? usernamePage(requestContext, request, status, error, username)
                : passwordPage(requestContext, request, status, error, username);
    }

    private Response passwordPage(ContainerRequestContext requestContext, AuthorizationRequest request,
                                  Response.Status status, String error, String username) {
        return signInPage(requestContext, request, status, error, List.of(
                "<label for=\"username\">Username</label>",
                usernameInput(request, username),
                "<label for=\"password\">Password</label>",
                "<input id=\"password\" name=\"password\" type=\"password\" autocomplete=\"current-password\""
                        + " required>",
                "<button type=\"submit\">Sign in</button>"));
    }

    private Response usernamePage(ContainerRequestContext requestContext, AuthorizationRequest request,
                                  Response.Status status, String error, String username) {
        return signInPage(requestContext, request, status, error, List.of(
                "<label for=\"username\">Username</label>",
                usernameInput(request, username),
                "<button type=\"submit\">Next</button>"));
    }

    /** One button per factor, each posting its name as {@code challenge}. */
    private Response factorPage(ContainerRequestContext requestContext, AuthorizationRequest request,
                                Response.Status status, String error, String username, List<String> factors) {
        List<String> fields = new ArrayList<>();
        fields.add(hiddenField("username", username));
        for (String factor : factors) {
            String label = "PASSWORD".equals(factor) ? "Sign in with your password" : "Email me a sign-in code";
            fields.add("<button type=\"submit\" name=\"challenge\" value=\"" + CognitoHtml.escape(factor) + "\">"
                    + label + "</button>");
        }
        return signInPage(requestContext, request, status, error, fields);
    }

    private Response codePage(ContainerRequestContext requestContext, AuthorizationRequest request,
                              Response.Status status, String error, String username, String userAuthSession) {
        return signInPage(requestContext, request, status, error, List.of(
                hiddenField("username", username),
                hiddenField("session", userAuthSession),
                "<p>Enter the code we sent to your email address.</p>",
                "<label for=\"code\">Code</label>",
                "<input id=\"code\" name=\"code\" type=\"text\" inputmode=\"numeric\""
                        + " autocomplete=\"one-time-code\" required>",
                "<button type=\"submit\">Sign in</button>"));
    }

    /** The username input, filled with the username given so far, or else with the request's {@code login_hint}. */
    private static String usernameInput(AuthorizationRequest request, String username) {
        String value = username != null ? username : request.loginHint();
        return "<input id=\"username\" name=\"username\" type=\"text\" autocomplete=\"username\""
                + " autocapitalize=\"none\"" + (value == null ? "" : " value=\"" + CognitoHtml.escape(value) + "\"")
                + " required>";
    }

    private static String hiddenField(String name, String value) {
        return "<input type=\"hidden\" name=\"" + CognitoHtml.escape(name) + "\" value=\"" + CognitoHtml.escape(value) + "\">";
    }

    /**
     * A sign-in page, deliberately plain: {@code fields}, and the authorization request in hidden
     * fields. Each rendering sets a fresh CSRF token cookie that the form echoes back.
     */
    private Response signInPage(ContainerRequestContext requestContext, AuthorizationRequest request,
                                Response.Status status, String error, List<String> fields) {
        return managedPage(requestContext, request, status, error, fields, "/login", "Sign in");
    }

    private static String pageLink(ContainerRequestContext context, String path, Map<String, String> parameters,
                                   String text) {
        return "    <p><a href=\"" + CognitoHtml.escape(pageUrl(context, path, parameters))
                + "\">" + CognitoHtml.escape(text) + "</a></p>";
    }

    private Response managedPage(ContainerRequestContext requestContext, AuthorizationRequest request,
                                 Response.Status status, String error, List<String> fields, String path, String title) {
        UserPoolClient client = cognitoService.describeUserPoolClient(request.clientId());
        if (client.getSupportedIdentityProviders().isEmpty() && error == null) {
            error = "No sign-in providers are enabled for this application. Contact your administrator.";
        }
        List<String> providerLinks = new ArrayList<>();
        for (String provider : client.getSupportedIdentityProviders()) {
            if (COGNITO_PROVIDER.equals(provider)) {
                continue;
            }
            Map<String, String> parameters = request.parameters();
            parameters.put("identity_provider", provider);
            providerLinks.add(pageLink(requestContext, "/oauth2/authorize", parameters, "Sign in with " + provider));
        }
        if (client.getSupportedIdentityProviders().contains(COGNITO_PROVIDER)) {
            if (!"/login".equals(path)) {
                providerLinks.add(pageLink(requestContext, "/login", request.parameters(), "Back to sign in"));
            } else {
                UserPool pool = cognitoService.describeUserPool(client.getUserPoolId());
                if (Registration.forPool(pool) != null) {
                    providerLinks.add(pageLink(requestContext, "/signup", request.parameters(), "Create account"));
                }
                if (canRecoverPassword(client, pool)) {
                    providerLinks.add(pageLink(requestContext, "/forgotPassword", request.parameters(),
                            "Forgot password?"));
                }
            }
        }
        boolean classic = cognitoService.servesClassicPages(client.getUserPoolId(),
                (String) requestContext.getProperty(CognitoCustomDomainFilter.DOMAIN_PROPERTY));
        CognitoPageBranding branding = classic ? classicBranding(client) : CognitoPageBranding.NONE;
        String agreement = classic || !"/signup".equals(path)
                ? "" : CognitoPageBranding.termsAgreement(client, request.lang());
        String csrfToken = stateStore.generateOpaqueKey();
        List<String> formFields = new ArrayList<>();
        for (Map.Entry<String, String> parameter : request.parameters().entrySet()) {
            formFields.add("      " + hiddenField(parameter.getKey(), parameter.getValue()));
        }
        for (String field : fields) {
            formFields.add("      " + field);
        }
        if (!agreement.isEmpty()) {
            formFields.add("      " + agreement);
        }
        String form = client.getSupportedIdentityProviders().contains(COGNITO_PROVIDER) ? """
                    <form method="post" action="%s">
                      <input type="hidden" name="%s" value="%s">
                %s
                    </form>
                """.formatted(CognitoHtml.escape(pagePath(requestContext, path)), CSRF_FIELD, CognitoHtml.escape(csrfToken),
                String.join("\n", formFields)) : "";
        String body = branding.classed("""
                <body>
                  <main>
                %s    <h1>%s</h1>
                %s
                %s
                %s
                  </main>
                </body>
                """.formatted(branding.banner(), title,
                error == null ? "" : "    <p role=\"alert\">" + CognitoHtml.escape(error) + "</p>",
                String.join("\n", providerLinks), form));
        String page = """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <title>%s</title>
                %s</head>
                %s</html>
                """.formatted(title, branding.style(), body);
        // No form-action directive: browsers apply it to the redirect after the form is submitted,
        // which goes to the client's callback on another origin.
        return Response.status(status)
                .type(MediaType.TEXT_HTML)
                .entity(page)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("Referrer-Policy", "no-referrer")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", branding.contentSecurityPolicy())
                .header(HttpHeaders.SET_COOKIE, cookie(CSRF_COOKIE, csrfToken, null, isHttps(requestContext)))
                .build();
    }

    private CognitoPageBranding classicBranding(UserPoolClient client) {
        UserPool pool = cognitoService.describeUserPool(client.getUserPoolId());
        return CognitoUiCustomizations.inEffect(pool, client)
                .map(applied -> new CognitoPageBranding(applied.customization().css(),
                        applied.customization().image() == null ? null
                                : cognitoService.uiLogoUrl(pool.getId(), applied)))
                .orElse(CognitoPageBranding.NONE);
    }

    /** The reason a sign-in failed, as the form shows it. An unknown user reads the same as a wrong password. */
    private static String signInError(AwsException e) {
        if ("UserNotFoundException".equals(e.getErrorCode())
                || CognitoErrors.INCORRECT_CREDENTIALS.equals(e.getMessage())) {
            return PAGE_INCORRECT_CREDENTIALS;
        }
        return e.getMessage();
    }

    private static boolean csrfTokenMatches(String cookieToken, String formToken) {
        if (cookieToken == null || cookieToken.isEmpty() || formToken == null) {
            return false;
        }
        return MessageDigest.isEqual(cookieToken.getBytes(StandardCharsets.UTF_8),
                formToken.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * A managed login cookie: host-only, sent on every path, hidden from scripts, left off cross-site
     * subrequests, and Secure on HTTPS. A null {@code maxAgeSeconds} lasts until the browser closes.
     */
    private static String cookie(String name, String value, Long maxAgeSeconds, boolean secure) {
        StringBuilder cookie = new StringBuilder(name).append('=').append(value).append("; Path=/");
        if (maxAgeSeconds != null) {
            cookie.append("; Max-Age=").append(maxAgeSeconds);
        }
        cookie.append("; HttpOnly; SameSite=Lax");
        if (secure) {
            cookie.append("; Secure");
        }
        return cookie.toString();
    }

    private static boolean isHttps(ContainerRequestContext requestContext) {
        return "https".equalsIgnoreCase(requestContext.getUriInfo().getRequestUri().getScheme());
    }

    private boolean secretsEqual(String expected, String actual) {
        if (expected == null || actual == null) {
            return expected == actual;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Sends a federated sign-in's error back to the app's callback URL, as "Errors that Amazon Cognito appends to
     * request parameters" describes, in the order AWS sends them.
     */
    private Response errorRedirect(CognitoAuthorizationTransaction transaction, String description, String error) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("error_description", description);
        putRelyingPartyState(parameters, transaction);
        parameters.put("error", error);
        return redirect(transaction.redirectUri(), parameters);
    }

    private void putRelyingPartyState(Map<String, String> parameters, CognitoAuthorizationTransaction transaction) {
        if (transaction.relyingPartyState() != null) {
            parameters.put("state", transaction.relyingPartyState());
        }
    }

    private List<String> splitScopes(String scope) {
        String normalizedScope = trimToNull(scope);
        if (normalizedScope == null) {
            return List.of();
        }
        List<String> scopes = new ArrayList<>();
        for (String value : normalizedScope.split("\\s+")) {
            if (!value.isBlank()) {
                scopes.add(value);
            }
        }
        return scopes;
    }

    /** A 400 with no {@code error_description}, as AWS answers several token endpoint errors. */
    private Response oauthError(String error) {
        return oauthError(Response.Status.BAD_REQUEST, error, null);
    }

    private Response oauthError(String error, String description) {
        return oauthError(Response.Status.BAD_REQUEST, error, description);
    }

    private Response oauthError(Response.Status status, String error, String description) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("error", error);
        if (description != null) {
            body.put("error_description", description);
        }
        return Response.status(status)
                .type(MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store")
                .header("Pragma", "no-cache")
                .entity(body)
                .build();
    }

    private BasicCredentials parseBasicCredentials(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return null;
        }
        if (!authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            return null;
        }

        String encoded = authorization.substring(6).trim();
        if (encoded.isEmpty()) {
            throw new IllegalArgumentException("Basic Authorization header is malformed");
        }

        try {
            String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            int separator = decoded.indexOf(':');
            if (separator < 0) {
                throw new IllegalArgumentException("Basic Authorization header is malformed");
            }
            return new BasicCredentials(
                    trimToNull(decoded.substring(0, separator)),
                    trimToNull(decoded.substring(separator + 1))
            );
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Basic Authorization header is malformed");
        }
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private record BasicCredentials(String clientId, String clientSecret) {
    }

    /** The authorization request that managed login carries from the authorize endpoint to the sign-in form and back. */
    private record AuthorizationRequest(String responseType, String clientId, String redirectUri, String scope,
                                        String state, String nonce, String codeChallenge,
                                        String codeChallengeMethod, String loginHint, String lang) {

        static AuthorizationRequest from(MultivaluedMap<String, String> parameters) {
            return new AuthorizationRequest(parameters.getFirst("response_type"), parameters.getFirst("client_id"),
                    parameters.getFirst("redirect_uri"), parameters.getFirst("scope"), parameters.getFirst("state"),
                    parameters.getFirst("nonce"), parameters.getFirst("code_challenge"),
                    parameters.getFirst("code_challenge_method"), parameters.getFirst("login_hint"),
                    parameters.getFirst("lang"));
        }

        /** The parameters the request carried, in the order of AWS's redirect to the login endpoint. */
        Map<String, String> parameters() {
            Map<String, String> parameters = new LinkedHashMap<>();
            putIfPresent(parameters, "response_type", responseType);
            putIfPresent(parameters, "client_id", clientId);
            putIfPresent(parameters, "redirect_uri", redirectUri);
            putIfPresent(parameters, "scope", scope);
            putIfPresent(parameters, "state", state);
            putIfPresent(parameters, "nonce", nonce);
            putIfPresent(parameters, "code_challenge", codeChallenge);
            putIfPresent(parameters, "code_challenge_method", codeChallengeMethod);
            putIfPresent(parameters, "login_hint", loginHint);
            putIfPresent(parameters, "lang", lang);
            return parameters;
        }

        private static void putIfPresent(Map<String, String> parameters, String name, String value) {
            if (value != null) {
                parameters.put(name, value);
            }
        }
    }

    /** The client an authorization request names, or the error response that rejects the request. */
    private record AuthorizationCheck(UserPoolClient client, Response error) {

        static AuthorizationCheck rejected(Response error) {
            return new AuthorizationCheck(null, error);
        }
    }
}
