package io.floci.aws.testing;

import io.floci.aws.testutil.AwsRequestSigner;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * REST requests signed as a caller and sent to the test's Floci, and the answer IAM gives one whose caller lacks the
 * permission, for the IAM tests of a REST service, whose requests are checked on the routes its model gives.
 */
public final class SignedRestRequests {

    private SignedRestRequests() {
    }

    /**
     * Sends a Query request for {@code action} of the API {@code version}, with {@code parameters} as its form, signed
     * by {@code signer} for its service, to {@code endpoint}.
     */
    public static Response query(URI endpoint, AwsRequestSigner signer, String action, String version,
                                 Map<String, String> parameters) throws Exception {
        String body = "Action=" + action + "&Version=" + version + parameters.entrySet().stream()
                .map(entry -> "&" + URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining());
        return given().headers(signer.headersFor("POST", endpoint, Map.of(), body.getBytes(StandardCharsets.UTF_8)))
                .contentType("application/x-www-form-urlencoded; charset=UTF-8").body(body).post(endpoint);
    }

    /** Sends {@code body}, none when null, as {@code contentType} to {@code path} under {@code endpoint}. */
    public static Response send(URI endpoint, AwsRequestSigner signer, String method, String path, String body,
                                String contentType) throws Exception {
        return send(endpoint, signer, method, path, body, contentType, Map.of());
    }

    /** As above; with {@code headers} signed and sent beside the signer's own. */
    public static Response send(URI endpoint, AwsRequestSigner signer, String method, String path, String body,
                                String contentType, Map<String, String> headers) throws Exception {
        URI uri = endpoint.resolve(path);
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        // The signer signs the extra headers but returns only its own, so the request carries both.
        RequestSpecification request = given().urlEncodingEnabled(false).headers(headers)
                .headers(signer.headersFor(method, uri, headers, bytes));
        if (body != null) {
            request = request.contentType(contentType).body(bytes);
        }
        return request.request(method, uri);
    }

    /** IAM refused the request with a 403 naming the action the caller lacks. */
    public static void denied(Response response, String action) {
        response.then().statusCode(403).body(containsString("not authorized to perform: " + action));
    }
}
