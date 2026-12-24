package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Where the auth manager of an environment with IAM Identity Center asks whether a user may do what they ask of
 * Airflow ({@link MwaaAuthorizationChecks}). AWS publishes no route of its {@code CheckAuthorization}, so this one is
 * Floci's, and a request names the session of the sign-in rather than carrying AWS credentials.
 */
@Path(MwaaAuthorizationController.PATH)
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class MwaaAuthorizationController {

    static final String PATH = "/_floci/mwaa/check-authorization";
    private static final String SESSION = "Session";
    private static final List<String> REQUIRED = List.of("ResourceType", "ResourceAction");

    private final MwaaAuthorizationChecks checks;

    @Inject
    public MwaaAuthorizationController(MwaaAuthorizationChecks checks) {
        this.checks = checks;
    }

    @POST
    public Map<String, String> check(Map<String, String> request) {
        Map<String, String> members = request == null ? new HashMap<>() : new HashMap<>(request);
        String session = members.remove(SESSION);
        for (String member : REQUIRED) {
            members.putIfAbsent(member, null);
        }
        members.forEach((member, value) -> {
            if (value == null) {
                throw new AwsException("ValidationException", member + " must not be null", 400);
            }
        });
        checks.check(session, members);
        return Map.of("Decision", "ALLOW");
    }
}
