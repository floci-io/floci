package io.floci.aws.core.common;

import io.netty.handler.ssl.util.InsecureTrustManagerFactory;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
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
     * A client for probes, connecting within {@code connectTimeout}, that takes the certificate of a server answering
     * HTTPS as it is, whoever issued it and whatever names it holds: a probe asks only whether the server answers, and
     * a cluster's own certificate need not name the address Floci reaches its node at.
     */
    public static HttpClient client(Duration connectTimeout) {
        return HttpClient.newBuilder().connectTimeout(connectTimeout).sslContext(anyCertificate()).build();
    }

    /**
     * A TLS context that takes the certificate of a server as it is, whoever issued it and whatever names it holds, for
     * a probe that asks only whether a server answers, Floci's or one that AWS runs without checking the certificate.
     */
    public static SSLContext anyCertificate() {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, InsecureTrustManagerFactory.INSTANCE.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot set up a TLS context that takes any certificate", e);
        }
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
