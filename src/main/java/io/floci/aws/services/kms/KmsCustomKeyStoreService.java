package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRequestIds;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.model.KmsCustomKeyStore;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The management plane of KMS external key stores: custom key stores of type {@code EXTERNAL_KEY_STORE} with
 * {@code PUBLIC_ENDPOINT} connectivity. {@code AWS_CLOUDHSM} key stores and {@code VPC_ENDPOINT_SERVICE} connectivity
 * are refused as unsupported.
 *
 * <p>{@link #connect} answers at once and leaves the store {@code CONNECTING}; the proxy's {@code GetHealthStatus},
 * run on {@code connector}, then makes it {@code CONNECTED}, or {@code FAILED} with the {@code ConnectionErrorCode} of
 * the outcome. A disconnect while the check runs wins: the attempt finds another attempt, or none, recorded on the
 * store and records nothing. An attempt that did not finish, as when Floci stopped while it ran, is started again the
 * next time the store is read.
 */
@ApplicationScoped
public class KmsCustomKeyStoreService implements Resettable {

    private static final Logger LOG = Logger.getLogger(KmsCustomKeyStoreService.class);

    static final String EXTERNAL_KEY_STORE = "EXTERNAL_KEY_STORE";
    static final String AWS_CLOUDHSM = "AWS_CLOUDHSM";
    static final String PUBLIC_ENDPOINT = "PUBLIC_ENDPOINT";
    static final String CONNECTED = "CONNECTED";
    static final String CONNECTING = "CONNECTING";
    static final String DISCONNECTED = "DISCONNECTED";
    static final String DISCONNECTING = "DISCONNECTING";
    static final String FAILED = "FAILED";
    private static final String INTERNAL_ERROR = "INTERNAL_ERROR";
    private static final int ID_HEX_DIGITS = 17;

    /** A CreateCustomKeyStore request, its members already checked against the model. */
    public record CreateRequest(String name, String type, String connectivity, String uriEndpoint, String uriPath,
                                XksProxyClient.Credential credential) {
    }

    /** An UpdateCustomKeyStore request; a member the request does not give is null. */
    public record UpdateRequest(String id, String newName, String connectivity, String uriEndpoint, String uriPath,
                                XksProxyClient.Credential credential) {
    }

    private final AccountAwareStorageBackend<KmsCustomKeyStore> stores;
    private final RegionResolver regionResolver;
    private final KmsService kmsService;
    private final XksCredentialCipher cipher;
    private final XksProxyClient proxyClient;
    private final Executor connector;
    private final ExecutorService ownedConnector;
    private final SecureRandom random = new SecureRandom();
    /** The connection attempts this process is running, so a read can tell one in flight from one cut short. */
    private final Set<String> attemptsInFlight = ConcurrentHashMap.newKeySet();

    @Inject
    public KmsCustomKeyStoreService(StorageFactory storageFactory, RegionResolver regionResolver,
                                    KmsService kmsService, XksCredentialCipher cipher, XksProxyClient proxyClient) {
        this(storageFactory.create("kms", "kms-custom-key-stores.json",
                        new TypeReference<Map<String, KmsCustomKeyStore>>() {}),
                regionResolver, kmsService, cipher, proxyClient, Executors.newFixedThreadPool(4, runnable -> {
                    Thread thread = new Thread(runnable, "kms-xks-connect");
                    thread.setDaemon(true);
                    return thread;
                }));
    }

    KmsCustomKeyStoreService(AccountAwareStorageBackend<KmsCustomKeyStore> stores, RegionResolver regionResolver,
                             KmsService kmsService, XksCredentialCipher cipher, XksProxyClient proxyClient,
                             Executor connector) {
        this.stores = stores;
        this.regionResolver = regionResolver;
        this.kmsService = kmsService;
        this.cipher = cipher;
        this.proxyClient = proxyClient;
        this.connector = connector;
        this.ownedConnector = connector instanceof ExecutorService service ? service : null;
    }

    @PreDestroy
    void close() {
        if (ownedConnector != null) {
            ownedConnector.shutdownNow();
        }
    }

    @Override
    public synchronized void clear() {
        stores.clear();
    }

    public synchronized String create(CreateRequest request, String region) {
        String type = request.type() == null ? AWS_CLOUDHSM : request.type();
        if (!EXTERNAL_KEY_STORE.equals(type)) {
            throw unsupported("CustomKeyStoreType " + type + " is not supported.");
        }
        requireGiven(request.connectivity(), "xksProxyConnectivity");
        requireGiven(request.uriEndpoint(), "xksProxyUriEndpoint");
        requireGiven(request.uriPath(), "xksProxyUriPath");
        requireGiven(request.credential(), "xksProxyAuthenticationCredential");
        requirePublicEndpoint(request.connectivity());
        String account = regionResolver.getAccountId();
        List<KmsCustomKeyStore> existing = all(account, region);
        requireUniqueName(existing, null, request.name());
        requireUniqueUri(existing, null, request.uriEndpoint(), request.uriPath());
        if (existing.size() >= KmsRequestShapes.quota("CreateCustomKeyStore").value()) {
            throw KmsService.quotaExceeded();
        }

        String id = "cks-" + HexFormat.of().formatHex(randomBytes()).substring(0, ID_HEX_DIGITS);
        KmsCustomKeyStore store = new KmsCustomKeyStore(id, request.name(), EXTERNAL_KEY_STORE,
                Instant.now().getEpochSecond(), DISCONNECTED, null, request.connectivity(), request.uriEndpoint(),
                request.uriPath(), request.credential().accessKeyId(),
                cipher.seal(id, request.credential().secretAccessKey()), null);
        stores.putForAccount(account, key(region, id), store);
        LOG.infov("Created external key store {0} in {1}", id, region);
        return id;
    }

    public synchronized void update(UpdateRequest request, String region) {
        String account = regionResolver.getAccountId();
        KmsCustomKeyStore store = find(account, region, request.id());
        String state = store.connectionState();
        boolean needsDisconnected = request.uriEndpoint() != null || request.connectivity() != null;
        boolean changesConnection = needsDisconnected || request.uriPath() != null || request.credential() != null;
        if (needsDisconnected && !DISCONNECTED.equals(state)) {
            throw invalidState("You can change the XksProxyUriEndpoint and XksProxyConnectivity of custom key store "
                    + store.customKeyStoreId() + " only while it is DISCONNECTED. Its ConnectionState is " + state
                    + ".");
        }
        if ((changesConnection || request.newName() != null) && !DISCONNECTED.equals(state)
                && !CONNECTED.equals(state)) {
            throw invalidState("You can update custom key store " + store.customKeyStoreId()
                    + " only while it is CONNECTED or DISCONNECTED. Its ConnectionState is " + state + ".");
        }
        if (request.connectivity() != null) {
            requirePublicEndpoint(request.connectivity());
        }
        List<KmsCustomKeyStore> existing = all(account, region);
        KmsCustomKeyStore updated = store;
        if (request.newName() != null) {
            requireUniqueName(existing, store.customKeyStoreId(), request.newName());
            updated = updated.withName(request.newName());
        }
        if (changesConnection) {
            String endpoint = request.uriEndpoint() != null ? request.uriEndpoint() : store.uriEndpoint();
            String path = request.uriPath() != null ? request.uriPath() : store.uriPath();
            requireUniqueUri(existing, store.customKeyStoreId(), endpoint, path);
            String accessKeyId = store.accessKeyId();
            String sealed = store.sealedSecretAccessKey();
            if (request.credential() != null) {
                accessKeyId = request.credential().accessKeyId();
                sealed = cipher.seal(store.customKeyStoreId(), request.credential().secretAccessKey());
            }
            String connectivity = request.connectivity() != null ? request.connectivity() : store.connectivity();
            updated = updated.withProxy(connectivity, endpoint, path, accessKeyId, sealed);
        }
        stores.putForAccount(account, key(region, store.customKeyStoreId()), updated);
    }

    /** Starts connecting the store; a store already connected or connecting is left as it is. */
    public void connect(String id, String region) {
        String account = regionResolver.getAccountId();
        KmsCustomKeyStore connecting;
        synchronized (this) {
            KmsCustomKeyStore store = find(account, region, id);
            switch (store.connectionState()) {
                case DISCONNECTING, FAILED -> throw invalidState("You can connect custom key store " + id
                        + " only when its ConnectionState is not DISCONNECTING or FAILED. Its ConnectionState is "
                        + store.connectionState() + ". To reconnect a FAILED custom key store, disconnect it first.");
                case CONNECTED -> {
                    return;
                }
                case CONNECTING -> {
                    resumeIfCutShort(account, region, store);
                    return;
                }
                default -> {
                    connecting = store.withConnection(CONNECTING, null, UUID.randomUUID().toString());
                    stores.putForAccount(account, key(region, id), connecting);
                }
            }
        }
        startAttempt(account, region, connecting, AwsRequestIds.current());
    }

    public synchronized void disconnect(String id, String region) {
        String account = regionResolver.getAccountId();
        KmsCustomKeyStore store = find(account, region, id);
        String state = store.connectionState();
        if (DISCONNECTING.equals(state) || DISCONNECTED.equals(state)) {
            throw invalidState("You can disconnect custom key store " + id
                    + " only when its ConnectionState is not DISCONNECTING or DISCONNECTED. Its ConnectionState is "
                    + state + ".");
        }
        stores.putForAccount(account, key(region, id), store.withConnection(DISCONNECTED, null, null));
    }

    public synchronized void delete(String id, String region) {
        String account = regionResolver.getAccountId();
        KmsCustomKeyStore store = find(account, region, id);
        if (!DISCONNECTED.equals(store.connectionState())) {
            throw invalidState("You can delete custom key store " + id + " only while it is DISCONNECTED. Its "
                    + "ConnectionState is " + store.connectionState() + ".");
        }
        stores.deleteForAccount(account, key(region, id));
        LOG.infov("Deleted external key store {0} in {1}", id, region);
    }

    /** The stores in the region, narrowed to the one {@code id} and {@code name} name when either is given. */
    public KmsService.Page<KmsCustomKeyStore> describe(String id, String name, String region, String marker,
                                                       Integer limit) {
        String account = regionResolver.getAccountId();
        List<KmsCustomKeyStore> matching = all(account, region).stream()
                .filter(store -> id == null || id.equals(store.customKeyStoreId()))
                .filter(store -> name == null || name.equals(store.customKeyStoreName()))
                .toList();
        if ((id != null || name != null) && matching.isEmpty()) {
            throw notFound();
        }
        matching.forEach(store -> resumeIfCutShort(account, region, store));
        int max = Math.toIntExact(KmsRequestShapes.range("DescribeCustomKeyStores", "Limit").max());
        return kmsService.page(matching, KmsCustomKeyStore::customKeyStoreId,
                "DescribeCustomKeyStores\n" + account + "\n" + region + "\n" + (id == null ? "" : id) + "\n"
                        + (name == null ? "" : name), marker, limit, max);
    }

    private void resumeIfCutShort(String account, String region, KmsCustomKeyStore store) {
        if (CONNECTING.equals(store.connectionState()) && store.connectAttempt() != null
                && !attemptsInFlight.contains(store.connectAttempt())) {
            LOG.infov("Resuming the connection of external key store {0}", store.customKeyStoreId());
            startAttempt(account, region, store, AwsRequestIds.mint());
        }
    }

    private void startAttempt(String account, String region, KmsCustomKeyStore store, String requestId) {
        String attempt = store.connectAttempt();
        if (!attemptsInFlight.add(attempt)) {
            return;
        }
        try {
            connector.execute(() -> {
                try {
                    finishAttempt(account, region, store.customKeyStoreId(), attempt, check(store, region, requestId));
                } finally {
                    attemptsInFlight.remove(attempt);
                }
            });
        } catch (RuntimeException e) {
            attemptsInFlight.remove(attempt);
            throw e;
        }
    }

    /** The {@code ConnectionErrorCode} the proxy's health gives, null when it answers healthy. */
    private String check(KmsCustomKeyStore store, String region, String requestId) {
        String secret;
        try {
            secret = cipher.open(store.customKeyStoreId(), store.sealedSecretAccessKey());
        } catch (IllegalStateException e) {
            LOG.warnv(e, "Cannot connect external key store {0}", store.customKeyStoreId());
            return INTERNAL_ERROR;
        }
        try {
            return proxyClient.checkHealth(store.uriEndpoint(), store.uriPath(), region,
                    new XksProxyClient.Credential(store.accessKeyId(), secret), requestId, "ConnectCustomKeyStore");
        } catch (RuntimeException e) {
            LOG.warnv(e, "Connecting external key store {0} failed", store.customKeyStoreId());
            return INTERNAL_ERROR;
        }
    }

    private synchronized void finishAttempt(String account, String region, String id, String attempt,
                                            String errorCode) {
        Optional<KmsCustomKeyStore> current = stores.getForAccount(account, key(region, id));
        if (current.isEmpty() || !CONNECTING.equals(current.get().connectionState())
                || !attempt.equals(current.get().connectAttempt())) {
            return;
        }
        KmsCustomKeyStore finished = errorCode == null
                ? current.get().withConnection(CONNECTED, null, null)
                : current.get().withConnection(FAILED, errorCode, null);
        stores.putForAccount(account, key(region, id), finished);
        LOG.infov("External key store {0} is {1}{2}", id, finished.connectionState(),
                errorCode == null ? "" : " (" + errorCode + ")");
    }

    private KmsCustomKeyStore find(String account, String region, String id) {
        return stores.getForAccount(account, key(region, id)).orElseThrow(KmsCustomKeyStoreService::notFound);
    }

    private List<KmsCustomKeyStore> all(String account, String region) {
        String prefix = region + "::";
        return stores.scanForAccount(account, key -> key.startsWith(prefix));
    }

    private static void requireUniqueName(List<KmsCustomKeyStore> existing, String self, String name) {
        for (KmsCustomKeyStore store : existing) {
            if (!store.customKeyStoreId().equals(self) && store.customKeyStoreName().equals(name)) {
                throw new AwsException("CustomKeyStoreNameInUseException", "The specified custom key store name "
                        + "is already assigned to another custom key store in the account.", 400);
            }
        }
    }

    private static void requireUniqueUri(List<KmsCustomKeyStore> existing, String self, String endpoint, String path) {
        for (KmsCustomKeyStore store : existing) {
            if (!store.customKeyStoreId().equals(self) && endpoint.equals(store.uriEndpoint())
                    && path.equals(store.uriPath())) {
                throw new AwsException("XksProxyUriInUseException", "The concatenation of the XksProxyUriEndpoint "
                        + "and XksProxyUriPath is already associated with external key store "
                        + store.customKeyStoreId() + " in this Region.", 400);
            }
        }
        for (KmsCustomKeyStore store : existing) {
            if (!store.customKeyStoreId().equals(self) && endpoint.equals(store.uriEndpoint())) {
                throw new AwsException("XksProxyUriEndpointInUseException", "The XksProxyUriEndpoint is already "
                        + "associated with external key store " + store.customKeyStoreId() + " in this Region.", 400);
            }
        }
    }

    private static void requirePublicEndpoint(String connectivity) {
        if (!PUBLIC_ENDPOINT.equals(connectivity)) {
            throw unsupported("XksProxyConnectivity " + connectivity + " is not supported.");
        }
    }

    /** Refuses a member an EXTERNAL_KEY_STORE needs, named as on the wire, that the request leaves out. */
    private static void requireGiven(Object value, String member) {
        if (value == null) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull(member));
        }
    }

    private byte[] randomBytes() {
        byte[] bytes = new byte[(ID_HEX_DIGITS + 1) / 2];
        random.nextBytes(bytes);
        return bytes;
    }

    private static String key(String region, String id) {
        return region + "::" + id;
    }

    private static AwsException notFound() {
        return new AwsException("CustomKeyStoreNotFoundException", "The request was rejected because KMS cannot "
                + "find a custom key store with the specified key store name or ID.", 400);
    }

    private static AwsException invalidState(String message) {
        return new AwsException("CustomKeyStoreInvalidStateException", message, 400);
    }

    private static AwsException unsupported(String message) {
        return new AwsException("UnsupportedOperationException", message, 400);
    }
}
