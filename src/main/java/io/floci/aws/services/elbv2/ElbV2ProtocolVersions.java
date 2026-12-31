package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.GrpcContentType;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;

/**
 * What the {@code ProtocolVersion} of an Application Load Balancer's target group decides: the protocol its targets
 * get requests in, and the client requests that can be sent to them. See "Protocol version" in the
 * <a href="https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-target-groups.html">
 * user guide</a>.
 */
final class ElbV2ProtocolVersions {

    /** The status of a request whose protocol the target group's protocol version does not take. */
    static final int INCOMPATIBLE_PROTOCOL = 464;

    private static final String HTTP2 = "HTTP2";
    private static final String GRPC = "GRPC";

    private ElbV2ProtocolVersions() {
    }

    /** Whether the group's targets get requests and health checks over HTTP/2. */
    static boolean sendsHttp2(TargetGroup group) {
        return ElbV2Service.isHttpProtocol(group.getProtocol())
                && (HTTP2.equals(group.getProtocolVersion()) || GRPC.equals(group.getProtocolVersion()));
    }

    /** Whether the group's targets serve gRPC, whose health checks and matcher are gRPC's. */
    static boolean servesGrpc(TargetGroup group) {
        return ElbV2Service.isHttpProtocol(group.getProtocol()) && GRPC.equals(group.getProtocolVersion());
    }

    static boolean accepts(TargetGroup group, HttpServerRequest request) {
        return accepts(group, request.version(), request.method(), request.getHeader("Content-Type"));
    }

    /**
     * HTTP/1.1 requests go to HTTP/1.1 targets only, gRPC requests to every target but those, and other HTTP/2
     * requests to every target, but to gRPC ones only as a POST.
     */
    static boolean accepts(TargetGroup group, HttpVersion version, HttpMethod method, String contentType) {
        boolean http2 = version == HttpVersion.HTTP_2;
        if (servesGrpc(group)) {
            return http2 && HttpMethod.POST.equals(method);
        }
        if (sendsHttp2(group)) {
            return http2;
        }
        return !http2 || !GrpcContentType.matches(contentType);
    }
}
