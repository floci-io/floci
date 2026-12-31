package io.floci.aws.services.eks;

import io.floci.aws.core.common.MediaTypes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Kubernetes token-authentication webhook for k3s-backed EKS clusters.
 *
 * <p>The k3s API server is configured (see {@code EksClusterManager}) to POST a
 * {@code TokenReview} here whenever it receives a bearer token it does not recognise, notably the
 * {@code k8s-aws-v1.<presigned-sts-url>} token produced by {@code aws eks get-token}. Floci validates
 * the request signature, expiration, and signed cluster ID before resolving worker access entries.
 * Non-worker credentials retain the legacy cluster-admin compatibility behavior on clusters of the account they act in.
 *
 * <p>New clusters use {@code token-webhook/scope/{accountId}/{region}/{createdAt}/access-entries}, keeping
 * scope in the path because Kubernetes client-go replaces URL query parameters: an API server that also asks
 * Floci's authorization webhook ({@link EksAuthorizationWebhookController}), whose callers are the identities
 * their access entries name ({@link EksWorkerAuthentication#authenticateWithAccessEntries}). Clusters started
 * before keep {@code token-webhook/scope/{accountId}/{region}/{createdAt}}, and the base {@code token-webhook}
 * route retains query-parameter scope for legacy compatibility; unscoped requests cannot authenticate workers.
 *
 * <p>This is Floci plumbing under the {@code _floci/...} namespace, not an AWS API.
 */
@ApplicationScoped
@Path("_floci/eks/clusters/{clusterName}/token-webhook")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class EksTokenWebhookController {

    private static final Logger LOG = Logger.getLogger(EksTokenWebhookController.class);
    private final EksTokenValidator tokenValidator;
    private final EksWorkerAuthentication authentication;

    @Inject
    public EksTokenWebhookController(EksTokenValidator tokenValidator, EksWorkerAuthentication authentication) {
        this.tokenValidator = tokenValidator;
        this.authentication = authentication;
    }

    @POST
    @Path("scope/{accountId}/{region}/{createdAt}")
    public Response reviewScoped(@PathParam("clusterName") String clusterName,
                                 @PathParam("accountId") String accountId,
                                 @PathParam("region") String region,
                                 @PathParam("createdAt") String createdAt,
                                 Map<String, Object> tokenReview) {
        return review(clusterName, accountId, region, createdAt, tokenReview);
    }

    @POST
    @Path("scope/{accountId}/{region}/{createdAt}/access-entries")
    public Response reviewWithAccessEntries(@PathParam("clusterName") String clusterName,
                                            @PathParam("accountId") String accountId,
                                            @PathParam("region") String region,
                                            @PathParam("createdAt") String createdAt,
                                            Map<String, Object> tokenReview) {
        return review(tokenReview, clusterName, verified -> authentication.authenticateWithAccessEntries(verified,
                clusterName, accountId, region, createdAt));
    }

    @POST
    public Response review(@PathParam("clusterName") String clusterName, @QueryParam("accountId") String accountId,
                           @QueryParam("region") String region, @QueryParam("createdAt") String createdAt,
                           Map<String, Object> tokenReview) {
        return review(tokenReview, clusterName,
                verified -> authentication.authenticate(verified, clusterName, accountId, region, createdAt));
    }

    private Response review(Map<String, Object> tokenReview, String clusterName,
                            Function<EksTokenValidator.VerifiedToken, Optional<Map<String, Object>>> authenticate) {
        // The response apiVersion MUST match the request's (the kube-apiserver sends v1beta1 by
        // default and cannot convert a v1 response back). Echo whatever the apiserver sent.
        String apiVersion = tokenReview != null && tokenReview.get("apiVersion") instanceof String v
                ? v : "authentication.k8s.io/v1";

        String token = extractToken(tokenReview);
        Optional<Map<String, Object>> user = tokenValidator.verify(token, clusterName).flatMap(authenticate);

        if (user.isPresent()) {
            LOG.debugv("EKS token-webhook: authenticated aws-iam token for cluster {0}",
                    clusterName);
            return Response.ok(Map.of(
                    "apiVersion", apiVersion,
                    "kind", "TokenReview",
                    "status", Map.of(
                            "authenticated", true,
                            "user", user.get()))).build();
        }

        LOG.debugv("EKS token-webhook: rejected aws-iam token for cluster {0}", clusterName);
        return Response.ok(Map.of(
                "apiVersion", apiVersion,
                "kind", "TokenReview",
                "status", Map.of("authenticated", false))).build();
    }

    @SuppressWarnings("unchecked")
    private String extractToken(Map<String, Object> tokenReview) {
        if (tokenReview == null) {
            return null;
        }
        Object spec = tokenReview.get("spec");
        if (spec instanceof Map<?, ?> specMap) {
            Object token = ((Map<String, Object>) specMap).get("token");
            if (token instanceof String s) {
                return s;
            }
        }
        return null;
    }
}
