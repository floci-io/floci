package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamActionRegistry;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Refuses a request that sends a header more than once where AWS's APIs take one value, so that every reader of the
 * request sees the same one. A header the APIs bind to a list, an object's own metadata, the grants of an ACL, which
 * S3 reads joined, and a header proxies add to may come more than once, and so may any other header of HTTP.
 * {@code Authorization} may be repeated word for word, which leaves one signature to check.
 *
 * <p>Runs before any filter that reads or moves the request.
 */
@Provider
@PreMatching
@Priority(2) // after MissingHostHeaderFilter (1), ahead of the host-routing filters
public class RepeatedHeaderFilter implements ContainerRequestFilter {

    private static final Logger LOG = Logger.getLogger(RepeatedHeaderFilter.class);

    private static final String AUTHORIZATION = "authorization";
    private static final Set<String> SINGLE = Set.of(AUTHORIZATION, "content-type", "host", "smithy-protocol");
    private static final List<String> SINGLE_PREFIXES = List.of("x-amz-", "x-amzn-", "x-ses-");
    /** The list members botocore's models bind to a header, and the headers CloudFront and X-Ray add on the way. */
    private static final Set<String> LISTS = Set.of("x-amz-object-attributes", "x-amz-optional-object-attributes",
            "x-amzn-lexiconnames", "x-amz-cf-id", "x-amzn-trace-id");
    private static final List<String> LIST_PREFIXES =
            List.of("x-amz-meta-", "x-amz-grant-", "x-amzn-dataexchange-header-");

    private final ProtocolClaimer claimer;
    private final ResolvedServiceCatalog catalog;

    @Inject
    public RepeatedHeaderFilter(ProtocolClaimer claimer, ResolvedServiceCatalog catalog) {
        this.claimer = claimer;
        this.catalog = catalog;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        for (Map.Entry<String, List<String>> header : ctx.getHeaders().entrySet()) {
            String name = header.getKey().toLowerCase(Locale.ROOT);
            boolean signature = AUTHORIZATION.equals(name);
            if (header.getValue().size() > 1 && takesOneValue(name)
                    && !(signature && header.getValue().stream().distinct().count() == 1)) {
                LOG.infov("Refused {0} {1}: {2} is sent {3} times", ctx.getMethod(), ctx.getUriInfo().getPath(),
                        header.getKey(), header.getValue().size());
                ctx.abortWith(refusal(ctx, signature, "The header " + header.getKey() + " must be sent once."));
                return;
            }
        }
    }

    /**
     * The refusal in the form the caller reads: S3's, S3 Control's and EC2's own for a request signed for them, the
     * Query one for a request signed for another REST-XML service, as {@link IamEnforcementFilter} answers it, and
     * otherwise that of the protocol the request is claimed for. One that repeats what names its protocol is answered
     * in JSON.
     */
    private Response refusal(ContainerRequestContext ctx, boolean signature, String message) {
        ClaimSignals signals = ClaimSignals.from(ctx);
        String service = SigV4CredentialScope.serviceName(IamEnforcementFilter.requestAuthorization(
                signals.authorization(), signals.queryParameters())).orElse(null);
        if (service != null && AccountContextFilter.S3_SIGNING_NAMES.contains(service)) {
            String s3Code = signature ? "AuthorizationHeaderMalformed" : "InvalidRequest";
            return IamActionRegistry.isS3ControlRequest(service, ctx)
                    ? IamEnforcementFilter.s3ControlXmlError(s3Code, message, 400)
                    : ProtocolErrorResponses.s3Xml(s3Code, message, null, 400);
        }
        String xmlCode = signature ? "IncompleteSignature" : "InvalidRequest";
        if ("ec2".equals(service)) {
            return Ec2ErrorResponses.of(xmlCode, message, 400);
        }
        WireProtocol protocol = claimer.claim(signals).map(ProtocolClaim::protocol).orElse(null);
        if (protocol == WireProtocol.AWS_QUERY || catalog.servesRestXml(service)) {
            return ProtocolErrorResponses.queryXml(xmlCode, message, 400);
        }
        String code = signature ? "IncompleteSignatureException" : "InvalidRequest";
        return ProtocolErrorResponses.isCbor(protocol) ? ProtocolErrorResponses.cbor(ctx, code, message, 400)
                : AwsProtocolClaimFilter.errorResponse(400, code, message);
    }

    static boolean takesOneValue(String name) {
        return SINGLE.contains(name) || SINGLE_PREFIXES.stream().anyMatch(name::startsWith)
                && !LISTS.contains(name) && LIST_PREFIXES.stream().noneMatch(name::startsWith);
    }
}
