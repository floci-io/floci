package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.iam.model.SessionCreds;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Hands the builds and servers of Amplify's sites, of either generation, a session of the role they run as, by the
 * credentials endpoint a CodeBuild build and an ECS task get theirs by. On Docker's default bridge, where no container
 * reaches that endpoint, the session is handed as keys.
 *
 * <p>With IAM enforcement on, a role that Amplify cannot assume gives no container. With it off, one that does not
 * exist gives the container the placeholder credentials of its account.
 */
@ApplicationScoped
public class RoleCredentials {

    private static final Logger LOG = Logger.getLogger(RoleCredentials.class);
    private static final List<String> KEYS = List.of("AWS_ACCESS_KEY_ID=", "AWS_SECRET_ACCESS_KEY=",
            "AWS_SESSION_TOKEN=");

    private final EcsTaskRoleCredentials sessions;
    private final ContainerCredentialsEndpoint endpoint;
    private final ServiceRoleAuthorizer authorizer;
    private final LaunchedContainerAwsEnv awsEnv;

    @Inject
    public RoleCredentials(EcsTaskRoleCredentials sessions, ContainerCredentialsEndpoint endpoint,
                           ServiceRoleAuthorizer authorizer, LaunchedContainerAwsEnv awsEnv) {
        this.sessions = sessions;
        this.endpoint = endpoint;
        this.authorizer = authorizer;
        this.awsEnv = awsEnv;
    }

    /**
     * A role and what it is assumed for.
     *
     * @param service       the service that assumes it, {@code amplify} or {@code amplifygen3}
     * @param sourceArn     the {@code aws:SourceArn} of the request that assumes it
     * @param sessionName   AWS does not document how Amplify names a session, so the names are Floci's own
     * @param sessionPolicy what the session is limited to, or null
     */
    public record Role(String service, String arn, String sourceArn, String accountId, String sessionName,
                       String sessionPolicy) {
    }

    /** What a container is made with: its {@code KEY=value} entries, and its address on the network or null. */
    public record Access(List<String> environment, String linkLocalAddress) {
    }

    /** A role that Amplify cannot assume. */
    public static final class NotAssumableException extends IOException {
        private NotAssumableException(String message) {
            super(message);
        }
    }

    /** Why the service cannot assume the role, or empty when it can. */
    public Optional<String> refusal(Role role) {
        return authorizer.refusal(role.arn(), role.accountId(), ServicePrincipals.of(role.service()),
                role.sourceArn(), List.of());
    }

    /**
     * Gives a container that is about to be made the Region, the endpoint and the credentials to call AWS with.
     *
     * @param owner   what {@link #takeBack} ends the session of
     * @param role    null for a container without one, which gets the placeholder credentials of its account
     * @param network the Docker network the container joins, empty for the default bridge
     */
    Access give(String owner, Role role, String accountId, String region, Optional<String> network)
            throws NotAssumableException {
        if (role == null) {
            return placeholders(accountId, region);
        }
        Optional<String> refusal = refusal(role);
        if (refusal.isPresent()) {
            throw new NotAssumableException("Amplify cannot assume the role: " + refusal.get());
        }
        // The role can be of another account than the resource it is used for.
        Optional<String> path = sessions.issueLimited(owner, role.arn(),
                AwsArnUtils.accountOrDefault(role.arn(), role.accountId()), role.sessionName(), role.sessionPolicy(),
                Instant.now());
        if (path.isEmpty()) {
            return placeholders(accountId, region);
        }
        try {
            Optional<String> address = endpoint.serve(network, owner);
            if (address.isPresent()) {
                List<String> environment = new ArrayList<>(placeholders(accountId, region).environment());
                // The SDKs prefer keys to the endpoint.
                environment.removeIf(entry -> KEYS.stream().anyMatch(entry::startsWith));
                environment.add(ContainerCredentialsEndpoint.RELATIVE_URI + "=" + path.get());
                return new Access(environment, address.get());
            }
        } catch (IllegalStateException e) {
            LOG.warnv("The credentials endpoint cannot be served on network {0} ({1}), so the session of {2} is "
                    + "handed as keys", network.orElse(null), e.getMessage(), role.arn());
        }
        SessionCredential session = sessions.resolveByPath(path.get(), Instant.now()).orElseThrow(() ->
                new IllegalStateException("The session of " + role.arn() + " was revoked as it was minted"));
        return new Access(awsEnv.sdkBaselineEnv(region, Optional.empty(), Optional.of(new SessionCreds(
                session.getAccessKeyId(), session.getSecretAccessKey(), session.getSessionToken())), accountId), null);
    }

    private Access placeholders(String accountId, String region) {
        return new Access(awsEnv.sdkBaselineEnv(region, Optional.empty(), Optional.empty(), accountId), null);
    }

    /** Ends the session of {@code owner}, whose container is gone. */
    void takeBack(String owner) {
        sessions.revoke(owner);
        endpoint.release(owner);
    }
}
