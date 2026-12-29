package io.floci.aws.services.amplifygen3;

import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/** The host the visitors of all sites with access control sign in at, which {@link Gen3SiteFilter} routes here. */
@Path(Gen3SiteFilter.SIGN_IN_PATH)
@RunOnVirtualThread
public class Gen3SignInController {

    private final Gen3SignIn signIn;

    @Inject
    public Gen3SignInController(Gen3SignIn signIn) {
        this.signIn = signIn;
    }

    @GET
    @Path(Gen3SignIn.CALLBACK_PATH)
    public Response callback(@QueryParam("state") String state, @QueryParam("code") String code,
                             @QueryParam("error") String error) {
        return signIn.callback(state, code, error);
    }

    @GET
    @Path(Gen3SignIn.TEAM_PATH)
    public Response askForUser(@QueryParam("state") String state) {
        return signIn.team(state, null);
    }

    @POST
    @Path(Gen3SignIn.TEAM_PATH)
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response signIn(@FormParam("state") String state, @FormParam("username") String userName) {
        return signIn.team(state, userName == null ? "" : userName);
    }
}
