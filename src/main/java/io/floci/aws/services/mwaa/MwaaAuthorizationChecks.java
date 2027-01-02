package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.Role;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.User;
import io.floci.aws.services.ssoportal.SsoPortalService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What a user signed in to Airflow with IAM Identity Center may do there: "Amazon MWAA evaluates authorization on each
 * Apache Airflow UI action using the {@code airflow:AccessAirflowResource} IAM action", with the policies of the
 * Permission Set they signed in with. The web server asks at each request, as the role of that Permission Set, which
 * AWS CloudTrail shows as {@code CheckAuthorization}.
 */
@ApplicationScoped
public class MwaaAuthorizationChecks {

    /** The namespace of Amazon MWAA, whose web server asks and whose signing name its credential is scoped to. */
    private static final String NAMESPACE = "airflow";
    private static final String OPERATION = IamConditionContextResolver.authorizedOperation(NAMESPACE);
    private static final String GROUPS = IamConditionContextResolver.identityCenterGroupsMember(OPERATION);

    private final IamEnforcementFilter iam;
    private final SsoPortalService portal;
    private final Clock clock;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /** A sign-in's role, by the access key of its session, and the user's groups. */
    private record Session(AwsArnUtils.Arn environment, String accessKeyId, List<String> groups, Instant end) {
    }

    @Inject
    public MwaaAuthorizationChecks(IamEnforcementFilter iam, SsoPortalService portal, Clock clock) {
        this.iam = iam;
        this.portal = portal;
        this.clock = clock;
    }

    /** The name of the user's new session, which lasts as long as the role's; empty with IAM not enforced. */
    Optional<String> open(String environmentArn, User user, Role role) {
        if (!iam.enforces()) {
            return Optional.empty();
        }
        AwsArnUtils.Arn environment = AwsArnUtils.parse(environmentArn);
        String accessKeyId = portal.roleCredentials(user.id(), environment.accountId(), role.permissionSetArn())
                .accessKeyId();
        Instant now = clock.instant();
        sessions.values().removeIf(session -> !now.isBefore(session.end()));
        String name = UUID.randomUUID().toString();
        sessions.put(name, new Session(environment, accessKeyId, List.copyOf(user.groups()),
                now.plus(role.session())));
        return Optional.of(name);
    }

    /**
     * Refuses the request to Airflow {@code members} describe, as the parameters of a {@code CheckAuthorization} do,
     * when the policies of the session's role do not allow it.
     *
     * @throws AwsException {@code AccessDenied} with IAM's message, or for a session that has ended
     */
    void check(String name, Map<String, String> members) {
        if (!iam.enforces()) {
            return;
        }
        Session session = name == null ? null : sessions.get(name);
        if (session == null || !clock.instant().isBefore(session.end())) {
            throw new AwsException("AccessDenied", "The session has ended", 403);
        }
        Map<String, List<String>> request = new HashMap<>();
        members.forEach((member, value) -> request.put(member, List.of(value)));
        // A user in no group has none, rather than an empty list of them.
        if (!session.groups().isEmpty()) {
            request.put(GROUPS, session.groups());
        }
        AwsArnUtils.Arn environment = session.environment();
        String credential = AccountResolver.SIGV4_SCHEME + " Credential=" + session.accessKeyId() + "/"
                + LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE) + "/"
                + environment.region() + "/" + NAMESPACE + "/aws4_request, SignedHeaders=host, Signature=0";
        RequestScopes.callAs(environment.accountId(), environment.region(), () -> iam.signedCallerOperationRefusal(
                        credential, OPERATION, environment.toString(), request))
                .ifPresent(refusal -> {
                    throw new AwsException("AccessDenied", refusal.message(), 403);
                });
    }
}
