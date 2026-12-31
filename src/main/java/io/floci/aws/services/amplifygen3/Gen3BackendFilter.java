package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.RequestHost;
import io.floci.aws.services.amplify.AmplifySiteFilter;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.ext.Provider;

import java.util.Optional;

/**
 * Routes a request to the backend of a branch, by its {@code Host}, to {@link Gen3BackendController}. Like
 * {@link Gen3SiteFilter} it runs before the S3 virtual-host filter, which would take the host for a bucket's.
 */
@Provider
@PreMatching
@Priority(16)
public class Gen3BackendFilter implements ContainerRequestFilter {

    static final String BACKEND_PATH = "/_amplifygen3-backend";
    static final String BRANCH_KEY = Gen3BackendFilter.class.getName() + ".branch";

    // Looked up on use: a pre-matching filter is made at build time.
    private final Instance<Gen3BranchStore> branches;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public Gen3BackendFilter(Instance<Gen3BranchStore> branches, CurrentVertxRequest currentVertxRequest) {
        this.branches = branches;
        this.currentVertxRequest = currentVertxRequest;
    }

    @Override
    public void filter(ContainerRequestContext request) {
        String host = RequestHost.of(request);
        if (host == null || AmplifySiteFilter.isRouted(request)) {
            return;
        }
        Optional<Gen3Branch> branch = Gen3BackendHost.branchIdOf(host).flatMap(id -> branches.get().inAnyAccount(id));
        if (branch.isEmpty()) {
            // No backend's host, so it may be the name of a bucket.
            return;
        }
        currentVertxRequest.getCurrent().put(BRANCH_KEY, branch.get());
        request.setProperty(AmplifySiteFilter.ROUTED_PROPERTY, Boolean.TRUE);
        request.setRequestUri(UriBuilder.fromUri(request.getUriInfo().getRequestUri()).replacePath(BACKEND_PATH)
                .replaceQuery(null).build());
    }
}
