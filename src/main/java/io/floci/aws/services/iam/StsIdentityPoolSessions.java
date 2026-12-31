package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.IdentityPoolSessions;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.XmlParser;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.Optional;

/**
 * Opens an identity's session as Cognito does, with an {@code AssumeRoleWithWebIdentity} of its own. A guest's request
 * carries the session policies the Cognito Developer Guide gives, "The inline session policy for guest users" and "The
 * AWS managed session policy for guests", which leave a guest what they and its role both allow.
 */
@ApplicationScoped
public class StsIdentityPoolSessions implements IdentityPoolSessions {

    private static final Logger LOG = Logger.getLogger(StsIdentityPoolSessions.class);
    private static final String ACTION = "AssumeRoleWithWebIdentity";
    /** The name AWS gives every session it opens for an identity. */
    private static final String SESSION_NAME = "CognitoIdentityCredentials";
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
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        request.putSingle("RoleArn", roleArn);
        request.putSingle("RoleSessionName", SESSION_NAME);
        request.putSingle("WebIdentityToken", token);
        if (guest) {
            IamAuthorizedActions.GuestSessionPolicy policy = IamAuthorizedActions.guestSessionPolicy();
            request.putSingle("Policy", optedIn(regionResolver.getRegion()) ? policy.otherRegions()
                    : policy.defaultRegions());
            request.putSingle("PolicyArns.member.1.arn", AwsManagedPolicies.forPartition(regionResolver.getPartition())
                    .stream().filter(managed -> managed.name().equals(policy.managedPolicy()))
                    .findFirst().orElseThrow().arn());
        }
        Response response;
        try {
            response = sts.assumeRoleWithWebIdentityForService(request);
        } catch (AwsException e) {
            return refused(roleArn, e.getErrorCode(), e.getMessage());
        }
        if (!(response.getEntity() instanceof String xml)) {
            throw new IllegalStateException("STS answered " + ACTION + " with no document");
        }
        if (response.getStatus() != 200) {
            return refused(roleArn, XmlParser.extractFirst(xml, "Code", null),
                    XmlParser.extractFirst(xml, "Message", null));
        }
        events.recordServiceCall(ACTION, request, SERVICE, response);
        return Optional.of(new Session(XmlParser.extractFirst(xml, "AccessKeyId", null),
                XmlParser.extractFirst(xml, "SecretAccessKey", null),
                XmlParser.extractFirst(xml, "SessionToken", null),
                Instant.parse(XmlParser.extractFirst(xml, "Expiration", null))));
    }

    // The caller is told only that the pool's roles are misconfigured, so what STS said is logged.
    private static Optional<Session> refused(String roleArn, String code, String message) {
        LOG.warnv("STS gave an identity no session of {0}: {1}: {2}", roleArn, code, message);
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
