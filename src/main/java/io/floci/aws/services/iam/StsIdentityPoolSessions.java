package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.IdentityPoolSessions;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;

/**
 * Opens an identity's session as Cognito does, with a request of its own to STS, as the generated
 * {@code identitySessions} gives it: the action, and the members taking the role, the identity pool's token and the
 * session name Cognito gives every session. A guest's request carries the session policies the Cognito Developer
 * Guide gives, "The inline session policy for guest users" and "The AWS managed session policy for guests", which
 * leave a guest what they and its role both allow.
 */
@ApplicationScoped
public class StsIdentityPoolSessions implements IdentityPoolSessions {

    private static final Logger LOG = Logger.getLogger(StsIdentityPoolSessions.class);
    private static final String SERVICE = ServicePrincipals.of("cognito-identity");

    private final StsQueryHandler sts;
    private final StsCloudTrailEvents events;
    private final IamService iamService;
    private final RegionResolver regionResolver;

    @Inject
    public StsIdentityPoolSessions(StsQueryHandler sts, StsCloudTrailEvents events, IamService iamService,
                                   RegionResolver regionResolver) {
        this.sts = sts;
        this.events = events;
        this.iamService = iamService;
        this.regionResolver = regionResolver;
    }

    @Override
    public Optional<Session> open(String roleArn, String token, boolean guest) {
        IamAuthorizedActions.IdentitySession session = IamAuthorizedActions.identitySession(SERVICE)
                .orElseThrow(() -> new IllegalStateException("The generated table gives " + SERVICE
                        + " no identity session"));
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        request.putSingle(session.role(), roleArn);
        request.putSingle(session.sessionName().member(), session.sessionName().value());
        request.putSingle(session.token(), token);
        if (guest) {
            IamAuthorizedActions.GuestSessionPolicy policy = IamAuthorizedActions.guestSessionPolicy();
            request.putSingle(session.inlinePolicy(), optedIn(regionResolver.getRegion()) ? policy.otherRegions()
                    : policy.defaultRegions());
            AwsQueryLists.putEntries(request, session.managedPolicies().member(), session.managedPolicies().entry(),
                    List.of(AwsManagedPolicies.forPartition(regionResolver.getPartition()).stream()
                            .filter(managed -> managed.name().equals(policy.managedPolicy()))
                            .findFirst().orElseThrow().arn()));
        }
        StsQueryHandler.ServiceSession answered;
        try {
            answered = sts.assumeRoleWithWebIdentityForService(session.action(), session.assumeOperation(), request);
        } catch (AwsException e) {
            return refused(roleArn, e.getErrorCode() + ": " + e.getMessage());
        }
        if (answered.session() == null) {
            return refused(roleArn, String.valueOf(answered.response().getEntity()));
        }
        events.recordServiceCall(session.assumeOperation(), request, SERVICE, answered.response());
        return Optional.of(answered.session());
    }

    // The caller is told only that the pool's roles are misconfigured, so what STS said is logged.
    private static Optional<Session> refused(String roleArn, String answer) {
        LOG.warnv("STS gave an identity no session of {0}: {1}", roleArn, answer);
        return Optional.empty();
    }

    @Override
    public Optional<String> providerOf(String accessKeyId) {
        return iamService.findSessionOrigin(accessKeyId).map(IamService.SessionOrigin::webIdentityProvider);
    }

    /** Whether an account has to enable {@code region}, one of those the guide calls "all other Regions". */
    private static boolean optedIn(String region) {
        return AwsPartitions.forRegionOrCommercial(region).region(region)
                .map(AwsPartition.Region::optIn).orElse(false);
    }
}
