package io.floci.aws.core.common;

import io.floci.aws.core.common.auth.LocalAwsSigningSession;
import io.floci.aws.services.iam.IamService;
import io.quarkus.vertx.http.HttpServer;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Calls any AWS SDK action on Floci itself as a role, for a universal target or a Step Functions task
 * ({@code aws-sdk:<service>:<action>}). The request is written in the service's wire protocol from {@link SdkModels}
 * and sent to Floci's own listener, signed by a session of the role, so it is routed, checked and authorized as a
 * client's call is.
 */
@ApplicationScoped
public class SdkActionCaller {

    /** A role session a call is made as. */
    public record Caller(String roleArn, String sessionName) {
    }

    /** The error a service answered. */
    public static final class ServiceException extends AwsException {

        private final String service;
        private final String requestId;
        private final String extendedRequestId;

        public ServiceException(String service, String errorCode, String message, int httpStatus, String requestId,
                                String extendedRequestId) {
            super(errorCode, message, httpStatus);
            this.service = service;
            this.requestId = requestId;
            this.extendedRequestId = extendedRequestId;
        }

        public String requestId() {
            return requestId;
        }

        /** Whether the AWS SDK for Java takes the error for a throttled call. */
        public boolean isThrottling() {
            return getHttpStatus() == 429 || AwsSdkActions.isThrottling(getErrorCode());
        }

        /** The exception the AWS SDK for Java throws for the error, after its service: {@code Kms.NotFoundException}. */
        public String exceptionName() {
            String sdkName = AwsSdkActions.sdkName(service);
            return sdkName + "." + SdkModels.service(service)
                    .map(model -> model.path("errors").path(getErrorCode()).stringValue(null))
                    .orElse(sdkName + "Exception");
        }

        /** The message of the exception the AWS SDK for Java throws for the error. */
        public String sdkMessage() {
            String message = getMessage().isEmpty() ? "Service returned error code " + getErrorCode() : getMessage();
            String extended = extendedRequestId != null && AwsSdkActions.hasExtendedRequestId(service)
                    ? ", Extended Request ID: " + extendedRequestId : "";
            return message + " (Service: " + AwsSdkActions.sdkName(service) + ", Status Code: " + getHttpStatus()
                    + ", Request ID: " + requestId + extended + ") (SDK Attempt Count: 1)";
        }
    }

    /** A call that was not answered in time. */
    public static final class TimedOutException extends AwsException {

        public TimedOutException(String message) {
            super("ServiceUnavailable", message, 503);
        }
    }

    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();

    private final IamService iam;
    private final HttpServer httpServer;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    @Inject
    public SdkActionCaller(IamService iam, HttpServer httpServer, ObjectMapper mapper) {
        this.iam = iam;
        this.httpServer = httpServer;
        this.mapper = mapper;
    }

    @PreDestroy
    void close() {
        http.close();
    }

    /** Whether {@link #call} can write a request to {@code action} of {@code service}. */
    public static boolean supports(String service, String action) {
        return written(service, action).isPresent();
    }

    /** Whether {@link #call} gives the response of {@code action} of {@code service}. */
    public static boolean answers(String service, String action) {
        return written(service, action).filter(model -> model.has("errors")
                && !model.path("operations").path(action).has("eventStream")).isPresent();
    }

    private static Optional<JsonNode> written(String service, String action) {
        return SdkModels.service(service).filter(model -> SdkJsonRequest.writes(model, action)
                || SdkRestRequest.writes(model, action) || SdkQueryRequest.writes(model, action)
                || SdkCborRequest.writes(model, action));
    }

    /**
     * Calls {@code action} of {@code service} with {@code request}, whose members are named as the AWS SDK for Java
     * names them.
     *
     * @return the response as {@link SdkResponseReader} reads it, empty for an action {@link #answers} does not take
     * @throws ServiceException the error the service answered
     */
    public JsonNode call(String service, String action, JsonNode request, String region, Caller caller) {
        return call(service, action, request, region, caller, LocalAwsSigningSession.TIMEOUT);
    }

    /**
     * {@link #call(String, String, JsonNode, String, Caller)} with the time the answer may take.
     *
     * @throws TimedOutException when it takes longer
     */
    public JsonNode call(String service, String action, JsonNode request, String region, Caller caller,
                         Duration timeout) {
        JsonNode model = written(service, action)
                .orElseThrow(() -> new IllegalArgumentException("No request is written for " + service + ":" + action));
        URI listener = httpServer.getLocalBaseUri();
        if (listener == null) {
            throw new AwsException("ServiceUnavailable", "The listener is not ready.", 503);
        }
        HttpResponse<byte[]> response;
        if (SdkJsonRequest.writes(model, action)) {
            SdkJsonRequest call = SdkJsonRequest.of(model, action, request);
            response = send("POST", listener.resolve("/"), mapper.writeValueAsBytes(call.body()), call.headers(),
                    region, call.signingName(), caller, timeout);
        } else if (SdkQueryRequest.writes(model, action)) {
            SdkQueryRequest call = SdkQueryRequest.of(model, action, request);
            response = send("POST", listener.resolve("/"), call.body(), call.headers(), region, call.signingName(),
                    caller, timeout);
        } else if (SdkCborRequest.writes(model, action)) {
            SdkCborRequest call = SdkCborRequest.of(model, action, request);
            response = send("POST", listener.resolve(call.target()), CBOR_MAPPER.writeValueAsBytes(call.body()),
                    call.headers(), region, call.signingName(), caller, timeout);
        } else {
            SdkRestRequest call = SdkRestRequest.of(model, action, request);
            response = send(call.method(), listener.resolve(call.target()), call.body(), call.headers(), region,
                    call.signingName(), caller, timeout);
        }
        if (response.statusCode() >= 300) {
            throw error(service, response, read(response));
        }
        JsonNode answer = isXml(response.body())
                ? SdkXmlResponse.json(model, action, new String(response.body(), StandardCharsets.UTF_8))
                : read(response);
        return SdkResponseReader.read(model, action, answer);
    }

    /**
     * Reads the XML {@code service} answered {@code action} as {@link #call} does, for a caller that got it without a
     * request.
     *
     * @throws ServiceException the error the service answered
     */
    public static JsonNode readXml(String service, String action, int status, String xml) {
        if (status >= 300) {
            throw new ServiceException(service, XmlParser.extractFirst(xml, "Code", "UnknownError"),
                    XmlParser.extractFirst(xml, "Message", ""), status, XmlParser.extractFirst(xml, "RequestId", null),
                    null);
        }
        JsonNode model = SdkModels.service(service).orElseThrow();
        return SdkResponseReader.read(model, action, SdkXmlResponse.json(model, action, xml));
    }

    private HttpResponse<byte[]> send(String method, URI uri, byte[] payload, Map<String, List<String>> headers,
                                      String region, String signingName, Caller caller, Duration timeout) {
        return RequestScopes.callAs(AwsArnUtils.parse(caller.roleArn()).accountId(), region, () -> {
            try {
                return LocalAwsSigningSession.sendAsRole(http, iam, caller.roleArn(), caller.sessionName(), method,
                        uri, payload, region, signingName, headers, timeout);
            } catch (HttpTimeoutException e) {
                throw new TimedOutException("The call did not complete: " + e.getMessage());
            } catch (IOException e) {
                throw new AwsException("ServiceUnavailable", "The call did not complete: " + e.getMessage(), 503);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AwsException("ServiceUnavailable", "The call was interrupted.", 503);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("The request could not be signed", e);
            }
        });
    }

    private JsonNode read(HttpResponse<byte[]> response) {
        byte[] body = response.body();
        if (body.length == 0) {
            return mapper.createObjectNode();
        }
        if (isXml(body)) {
            return xmlError(body);
        }
        boolean cbor = response.headers().firstValue("content-type")
                .filter(CborErrorResponses.GENERIC_CBOR_MEDIA_TYPE::equals).isPresent();
        try {
            return (cbor ? CBOR_MAPPER : mapper).readTree(body);
        } catch (JacksonException e) {
            return mapper.createObjectNode().put("message", new String(body, StandardCharsets.UTF_8));
        }
    }

    private static boolean isXml(byte[] body) {
        return 0 < body.length && body[0] == '<';
    }

    private JsonNode xmlError(byte[] body) {
        String xml = new String(body, StandardCharsets.UTF_8);
        return mapper.createObjectNode().put("code", XmlParser.extractFirst(xml, "Code", "UnknownError"))
                .put("message", XmlParser.extractFirst(xml, "Message", ""));
    }

    private static ServiceException error(String service, HttpResponse<byte[]> response, JsonNode answer) {
        String header = response.headers().firstValue("x-amzn-errortype").map(type -> type.split(":", 2)[0])
                .orElse("UnknownError");
        String type = answer.path("__type").stringValue(answer.path("code").stringValue(header));
        String code = type.substring(type.indexOf('#') + 1);
        String message = answer.path("message").stringValue(answer.path("Message").stringValue(""));
        return new ServiceException(service, code, message, response.statusCode(),
                header(response, "x-amzn-requestid"), header(response, "x-amz-id-2"));
    }

    private static String header(HttpResponse<byte[]> response, String name) {
        return response.headers().firstValue(name).orElse(null);
    }
}
