package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamActionRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Response;

/** The error a filter refuses a request of any service with, in the form its caller reads. */
@ApplicationScoped
public class CallerErrorResponses {

    /** The code of a refusal that the services have no other name for. */
    static final Codes INVALID_REQUEST = new Codes("InvalidRequest", "InvalidRequest", "InvalidRequest");

    private final ProtocolClaimer claimer;
    private final ResolvedServiceCatalog catalog;

    @Inject
    public CallerErrorResponses(ProtocolClaimer claimer, ResolvedServiceCatalog catalog) {
        this.claimer = claimer;
        this.catalog = catalog;
    }

    /**
     * S3's, S3 Control's and EC2's own form for a request signed for them, the Query one for a request signed for
     * another REST-XML service, as {@link IamEnforcementFilter} answers it, and otherwise that of the protocol the
     * request is claimed for: by {@link AwsProtocolClaimFilter}, which moves a Query GET to another path then, by its
     * route once it has one, or here, ahead of both. One that repeats what names its protocol is answered in JSON.
     */
    Response of(ContainerRequestContext ctx, int status, Codes codes, String message) {
        ClaimSignals signals = ClaimSignals.from(ctx);
        String service = SigV4CredentialScope.serviceName(IamEnforcementFilter.requestAuthorization(
                signals.authorization(), signals.queryParameters())).orElse(null);
        if (service != null && AccountContextFilter.S3_SIGNING_NAMES.contains(service)) {
            return IamActionRegistry.isS3ControlRequest(service, ctx)
                    ? IamEnforcementFilter.s3ControlXmlError(codes.s3(), message, status)
                    : ProtocolErrorResponses.s3Xml(codes.s3(), message, null, status);
        }
        if ("ec2".equals(service)) {
            return Ec2ErrorResponses.of(codes.query(), message, status);
        }
        WireProtocol protocol = ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                ? claim.protocol() : claimer.claim(signals).map(ProtocolClaim::protocol).orElse(null);
        if (protocol == WireProtocol.AWS_QUERY || catalog.servesRestXml(service)) {
            return ProtocolErrorResponses.queryXml(codes.query(), message, status);
        }
        return ProtocolErrorResponses.isCbor(protocol)
                ? ProtocolErrorResponses.cbor(ctx, codes.json(), message, status)
                : AwsProtocolClaimFilter.errorResponse(status, codes.json(), message);
    }

    /** An error's code as S3 names it, as EC2 and the Query services do, and as the JSON services do. */
    record Codes(String s3, String query, String json) {
    }
}
