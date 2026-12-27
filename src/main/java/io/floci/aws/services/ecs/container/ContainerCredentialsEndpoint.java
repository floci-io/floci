package io.floci.aws.services.ecs.container;

import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.services.iam.model.SessionCredential;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Readies the container credentials endpoint for one container outside ECS, as a CodeBuild build's and an AMP scraper's
 * collector use it: the credentials server, the proxy holding {@code 169.254.170.2} on the container's network, and the
 * container's own link-local address, without which it has no route to the proxy. The container reads its session at
 * the relative URI {@link EcsTaskRoleCredentials} published it under, which stays the same as the session rotates.
 */
@ApplicationScoped
public class ContainerCredentialsEndpoint {

    /** The variable naming the session's path on the endpoint, which the AWS SDKs read. */
    public static final String RELATIVE_URI = "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI";
    /** The variable naming the endpoint in full, for one a container serves itself on its loopback address. */
    public static final String FULL_URI = "AWS_CONTAINER_CREDENTIALS_FULL_URI";
    private static final long SERVER_START_SECONDS = 30;

    private final EcsTaskRoleCredentialsServer server;
    private final EcsCredentialsProxy proxy;
    private final EcsTaskLinkLocalAddresses addresses;

    @Inject
    public ContainerCredentialsEndpoint(EcsTaskRoleCredentialsServer server, EcsCredentialsProxy proxy,
                                        EcsTaskLinkLocalAddresses addresses) {
        this.server = server;
        this.proxy = proxy;
        this.addresses = addresses;
    }

    /**
     * Serves the endpoint on {@code network} for a container of {@code owner}, and gives the address the container
     * takes there, held for {@code owner} until {@link #release}. Empty, readying nothing, on a network no container
     * can hold a link-local address on, as Docker's default bridge.
     *
     * @param network the Docker network the container joins, empty for the default bridge
     * @throws IllegalStateException when the endpoint cannot be served on the network
     */
    public Optional<String> serve(Optional<String> network, String owner) {
        Optional<String> endpointNetwork = network.filter(ContainerSpec::acceptsLinkLocalIps);
        if (endpointNetwork.isEmpty()) {
            return Optional.empty();
        }
        startServer();
        proxy.ensureProxyOn(endpointNetwork.get());
        return Optional.of(addresses.allocate(endpointNetwork.get(), owner));
    }

    /** Gives back the addresses {@code owner}'s containers held, once they are gone. */
    public void release(String owner) {
        addresses.releaseAll(owner);
    }

    /**
     * The session as the variables the AWS SDKs read keys from, for a container the endpoint cannot be served to: they
     * hold until the session ends, and the SDK cannot renew them.
     */
    public static Map<String, String> asKeys(SessionCredential session) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("AWS_ACCESS_KEY_ID", session.getAccessKeyId());
        env.put("AWS_SECRET_ACCESS_KEY", session.getSecretAccessKey());
        env.put("AWS_SESSION_TOKEN", session.getSessionToken());
        return env;
    }

    /** The session as the endpoint answers it, for a container that serves it itself. */
    public static String asJson(SessionCredential session) {
        return EcsTaskRoleCredentialsServer.asJson(session);
    }

    private void startServer() {
        try {
            server.start().get(SERVER_START_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while starting the container credentials server", e);
        } catch (ExecutionException | TimeoutException e) {
            Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException("The container credentials server did not start: " + cause.getMessage(), e);
        }
    }
}
