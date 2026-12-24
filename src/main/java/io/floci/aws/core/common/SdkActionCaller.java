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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Calls any AWS SDK action on Floci itself as a role, for a universal target ({@code aws-sdk:<service>:<action>}). The
 * request is written in the service's wire protocol from {@link SdkModels} and sent to Floci's own listener, signed by a
 * session of the role, so it is routed, checked and authorized as a client's call is.
 */
@ApplicationScoped
public class SdkActionCaller {

    /** A role session a call is made as. */
    public record Caller(String roleArn, String sessionName) {
    }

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
    public boolean supports(String service, String action) {
        return written(service, action).isPresent();
    }

    private static Optional<JsonNode> written(String service, String action) {
        return SdkModels.service(service).filter(model -> SdkJsonRequest.writes(model, action));
    }

    /**
     * Calls {@code action} of {@code service} with {@code request}, whose members are named as the AWS SDK for Java
     * names them.
     *
     * @return the response body
     * @throws AwsException the error the service answered
     */
    public JsonNode call(String service, String action, JsonNode request, String region, Caller caller) {
        JsonNode model = written(service, action)
                .orElseThrow(() -> new IllegalArgumentException("No request is written for " + service + ":" + action));
        SdkJsonRequest call = SdkJsonRequest.of(model, action, request);
        URI listener = httpServer.getLocalBaseUri();
        if (listener == null) {
            throw new AwsException("ServiceUnavailable", "The listener is not ready.", 503);
        }
        HttpResponse<byte[]> response = send(listener.resolve("/"), mapper.writeValueAsBytes(call.body()),
                call.headers(), region, call.signingName(), caller);
        JsonNode answer = readJson(response.body());
        if (response.statusCode() >= 300) {
            throw error(response.statusCode(), answer);
        }
        return answer;
    }

    private HttpResponse<byte[]> send(URI uri, byte[] payload, Map<String, List<String>> headers, String region,
                                      String signingName, Caller caller) {
        return RequestScopes.callAs(AwsArnUtils.parse(caller.roleArn()).accountId(), region, () -> {
            try {
                return LocalAwsSigningSession.postAsRole(http, iam, caller.roleArn(), caller.sessionName(), uri,
                        payload, region, signingName, headers);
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

    private JsonNode readJson(byte[] body) {
        if (body.length == 0) {
            return mapper.createObjectNode();
        }
        try {
            return mapper.readTree(body);
        } catch (JacksonException e) {
            return mapper.createObjectNode().put("message", new String(body, StandardCharsets.UTF_8));
        }
    }

    private static AwsException error(int status, JsonNode answer) {
        String type = answer.path("__type").stringValue(answer.path("code").stringValue("UnknownError"));
        String code = type.substring(type.indexOf('#') + 1);
        String message = answer.path("message").stringValue(answer.path("Message").stringValue(""));
        return new AwsException(code, message, status);
    }
}
