package io.floci.aws.core.common;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Whether a server in a container answers HTTP yet: EMR on EKS's Jupyter gateways and an EMR cluster's Livy server. A
 * port Docker publishes takes a connection before the server in the container listens, so a connection alone says
 * nothing; any HTTP answer, whatever its status, says the server runs.
 */
public final class HttpProbes {

    private HttpProbes() {
    }

    /**
     * Why no server answers a GET of {@code uri} with {@code client} within {@code timeout}, or null once one does,
     * with any status.
     */
    public static String unanswered(HttpClient client, URI uri, Duration timeout) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .GET()
                .build();
        try {
            client.send(request, HttpResponse.BodyHandlers.discarding());
            return null;
        } catch (IOException e) {
            return e.toString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }
}
