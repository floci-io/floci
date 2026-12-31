package io.floci.aws.services.eks;

import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.services.eks.model.Cluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Kubernetes authorization webhook for k3s-backed EKS clusters, which decides requests on the access policies
 * associated with the caller's access entry, as EKS does beside Kubernetes RBAC.
 *
 * <p>The k3s API server is configured (see {@code EksClusterManager}) with the authorizers {@code Node,RBAC,Webhook},
 * so it POSTs a {@code SubjectAccessReview} here for a request neither the node authorizer nor RBAC allows. A request
 * of an identity the token webhook authenticated by its access entry carries that entry, signed, in its extra values
 * ({@link EksWorkerAuthentication#ACCESS_ENTRY_EXTRA}); it is allowed when an access policy associated with that entry
 * allows it in its access scope ({@link EksAccessPolicyPermissions}). Any other request gets no opinion, never a
 * denial, so RBAC's answer stands. That gives what the EKS user guide describes: access policies and the RBAC of the
 * entry's groups add up; {@code kubectl auth can-i --list} shows RBAC alone, as Kubernetes asks a webhook for no rule
 * list; RBAC's privilege-escalation checks count only RBAC, unless the access policy allows {@code escalate} or
 * {@code bind}, which Kubernetes asks the authorizers about; and an impersonating request, whose identity carries no
 * signed entry, is decided by RBAC alone.
 *
 * <p>This is Floci plumbing under the {@code _floci/...} namespace, not an AWS API.
 */
@ApplicationScoped
@Path("_floci/eks/clusters/{clusterName}/authorization-webhook")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class EksAuthorizationWebhookController {

    private final EksWorkerAuthentication authentication;
    private final EksAccessEntryService entries;

    @Inject
    public EksAuthorizationWebhookController(EksWorkerAuthentication authentication, EksAccessEntryService entries) {
        this.authentication = authentication;
        this.entries = entries;
    }

    @POST
    @Path("scope/{accountId}/{region}/{createdAt}")
    public Response review(@PathParam("clusterName") String clusterName,
                           @PathParam("accountId") String accountId,
                           @PathParam("region") String region,
                           @PathParam("createdAt") String createdAt,
                           Map<String, Object> review) {
        // As for a TokenReview, the answer is of the version the API server asked in.
        String apiVersion = review != null && review.get("apiVersion") instanceof String v
                ? v : "authorization.k8s.io/v1";
        boolean allowed = allowed(clusterName, accountId, region, createdAt, review);
        return Response.ok(Map.of(
                "apiVersion", apiVersion,
                "kind", "SubjectAccessReview",
                "status", Map.of("allowed", allowed))).build();
    }

    private boolean allowed(String clusterName, String accountId, String region, String createdAt,
                            Map<String, Object> review) {
        Map<?, ?> spec = review == null ? null : review.get("spec") instanceof Map<?, ?> value ? value : null;
        if (spec == null || !(spec.get("user") instanceof String user)) {
            return false;
        }
        String marker = extraValue(spec.get("extra"));
        Optional<EksAccessPolicyPermissions.Request> request = request(spec);
        if (marker == null || request.isEmpty()) {
            return false;
        }
        Optional<Cluster> cluster = authentication.scopedCluster(clusterName, accountId, region, createdAt);
        return cluster.isPresent() && entries.allows(cluster.get(), accountId, user, marker, request.get());
    }

    /** The one signed entry the identity's extra values carry, or null for none or several. */
    private static String extraValue(Object extra) {
        if (!(extra instanceof Map<?, ?> values)
                || !(values.get(EksWorkerAuthentication.ACCESS_ENTRY_EXTRA) instanceof List<?> marked)
                || marked.size() != 1 || !(marked.getFirst() instanceof String marker)) {
            return null;
        }
        return marker;
    }

    /** The request a SubjectAccessReview asks about: on a resource, or on a non-resource URL. */
    private static Optional<EksAccessPolicyPermissions.Request> request(Map<?, ?> spec) {
        if (spec.get("resourceAttributes") instanceof Map<?, ?> resource) {
            return Optional.of(EksAccessPolicyPermissions.Request.onResource(text(resource, "verb"),
                    text(resource, "namespace"), text(resource, "group"), text(resource, "resource"),
                    text(resource, "subresource")));
        }
        if (spec.get("nonResourceAttributes") instanceof Map<?, ?> nonResource) {
            return Optional.of(EksAccessPolicyPermissions.Request.onPath(text(nonResource, "verb"),
                    text(nonResource, "path")));
        }
        return Optional.empty();
    }

    private static String text(Map<?, ?> attributes, String key) {
        return attributes.get(key) instanceof String value ? value : null;
    }
}
