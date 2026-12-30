package io.floci.aws.services.elasticache.proxy;

import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry of all active ElastiCache auth proxies.
 * One proxy instance per replication group.
 */
@ApplicationScoped
public class ElastiCacheProxyManager implements ShutdownHook {

    private static final Logger LOG = Logger.getLogger(ElastiCacheProxyManager.class);

    private final SigV4Validator sigV4Validator;
    private final ElastiCacheTlsCertificates tlsCertificates;
    private final ConcurrentHashMap<String, ElastiCacheAuthProxy> proxies = new ConcurrentHashMap<>();

    @Inject
    public ElastiCacheProxyManager(SigV4Validator sigV4Validator, ElastiCacheTlsCertificates tlsCertificates) {
        this.sigV4Validator = sigV4Validator;
        this.tlsCertificates = tlsCertificates;
    }

    public void startProxy(String groupId, AuthMode authMode, int proxyPort,
                           String backendHost, int backendPort,
                           ElastiCacheAuthProxy.PasswordValidator passwordValidator) {
        startProxy(groupId, authMode, proxyPort, backendHost, backendPort, passwordValidator, groupId);
    }

    public void startProxy(String groupId, AuthMode authMode, int proxyPort,
                           String backendHost, int backendPort,
                           ElastiCacheAuthProxy.PasswordValidator passwordValidator, String authIdentity) {
        ElastiCacheAuthProxy proxy = new ElastiCacheAuthProxy(
                authIdentity, authMode, backendHost, backendPort,
                passwordValidator, sigV4Validator, tlsCertificates::sslContext);
        try {
            proxy.start(proxyPort);
            proxies.put(groupId, proxy);
        } catch (IOException e) {
            throw new RuntimeException("Failed to start proxy for group " + groupId
                    + " on port " + proxyPort, e);
        }
    }

    public void stopProxy(String groupId) {
        ElastiCacheAuthProxy proxy = proxies.remove(groupId);
        if (proxy != null) {
            proxy.stop();
            LOG.infov("Stopped proxy for group {0}", groupId);
        }
    }

    /** Closes the proxy's unencrypted connections; its encrypted ones carry on. */
    public void dropUnencryptedConnections(String groupId) {
        ElastiCacheAuthProxy proxy = proxies.get(groupId);
        if (proxy != null) {
            proxy.dropUnencryptedConnections();
        }
    }

    /**
     * The credentials that sign a connection to the backend of {@code proxyKey}'s proxy in as its administrator, once
     * the proxy has turned the backend's default user off; empty before that, and without a proxy.
     */
    public List<String> backendAdministrator(String proxyKey) {
        ElastiCacheAuthProxy proxy = proxies.get(proxyKey);
        return proxy == null ? List.of() : proxy.backendAdministrator();
    }

    /** Applies a changed access string of {@code username} to the open sessions of the group's proxy. */
    public void refreshUser(String groupId, String username) {
        ElastiCacheAuthProxy proxy = proxies.get(groupId);
        if (proxy != null) {
            proxy.refreshUser(username);
        }
    }

    @Override
    public String shutdownHookName() {
        return "ElastiCache proxy";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SIDECAR_PROXIES + 10;
    }

    @Override
    public void onShutdown() {
        stopAll();
    }

    public void stopAllForReset() {
        ContainerTeardowns.stopForReset(List.copyOf(proxies.entrySet()), entry -> {
            entry.getValue().stopForReset();
            proxies.remove(entry.getKey(), entry.getValue());
        });
    }

    public void stopAll() {
        proxies.values().forEach(ElastiCacheAuthProxy::stop);
        proxies.clear();
        LOG.info("Stopped all ElastiCache proxies");
    }
}
