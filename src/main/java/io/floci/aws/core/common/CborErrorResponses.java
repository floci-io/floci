package io.floci.aws.core.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Handler;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The one shape a CBOR error takes: a CBOR-encoded {@link AwsErrorResponse}, the
 * {@code smithy-protocol} header, and the query-error header AWS sends alongside it. Shared so the
 * rpcv2 controller and {@link IamEnforcementFilter} cannot drift into answering the same failure
 * two different ways, which is how a CBOR client ends up unable to decode a rejection.
 * EventBridge V2 sends no query-error header, and writes its modeled errors with {@code Message} and
 * their full shape id.
 */
public final class CborErrorResponses {

    public static final String AWS_CBOR_1_1_MEDIA_TYPE = "application/x-amz-cbor-1.1";
    public static final String GENERIC_CBOR_MEDIA_TYPE = "application/cbor";

    // AWS sends no member for an error without a message.
    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapperBuilder()
            .changeDefaultPropertyInclusion(incl -> incl.withContentInclusion(JsonInclude.Include.NON_NULL).withValueInclusion(JsonInclude.Include.NON_NULL))
            .build();

    private CborErrorResponses() {
    }

    /** The CBOR media type matching what the request sent, defaulting to the generic one. */
    public static String mediaTypeFor(String requestContentType) {
        return requestContentType != null && requestContentType.contains("x-amz-cbor")
                ? AWS_CBOR_1_1_MEDIA_TYPE
                : GENERIC_CBOR_MEDIA_TYPE;
    }

    public static Response of(AwsException e, String mediaType) {
        return of(e, mediaType, null);
    }

    /** As {@link #of(AwsException, String)}, in the envelope the given service writes, null for the generic one. */
    public static Response of(AwsException e, String mediaType, ServiceDescriptor service) {
        try {
            boolean eventBridgeV2 = service != null && "eventsv2".equals(service.externalKey());
            Object entity = eventBridgeV2 && EventBridgeV2Handler.MODELED_ERRORS.contains(e.jsonType())
                    ? modeledBody(e)
                    : genericBody(e);
            byte[] body = CBOR_MAPPER.writeValueAsBytes(entity);
            String fault = e.getHttpStatus() < 500 ? "Sender" : "Receiver";
            Response.ResponseBuilder response = Response.status(e.getHttpStatus())
                    .header("smithy-protocol", "rpc-v2-cbor");
            if (!eventBridgeV2) {
                response.header("x-amzn-query-error", e.getErrorCode() + ";" + fault);
            }
            return response.type(mediaType).entity(body).build();
        } catch (Exception ex) {
            return Response.status(e.getHttpStatus()).build();
        }
    }

    /** The body the JSON protocols write for the error, with the members an exception adds to it. */
    private static Object genericBody(AwsException e) {
        if (e.getExtendedData() == null) {
            return AwsErrorResponse.omittingNullMessage(e.jsonType(), e.getMessage());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("__type", e.jsonType());
        body.put("message", e.getMessage());
        body.putAll(e.getExtendedData());
        return body;
    }

    private static Map<String, String> modeledBody(AwsException e) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("__type", EventBridgeV2Handler.ERROR_NAMESPACE + e.jsonType());
        if (e.getMessage() != null) {
            body.put("Message", e.getMessage());
        }
        return body;
    }
}
