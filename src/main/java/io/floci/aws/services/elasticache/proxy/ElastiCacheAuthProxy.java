package io.floci.aws.services.elasticache.proxy;

import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.TransitEncryption;
import org.jboss.logging.Logger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.Socket;
import java.util.List;
import java.util.function.Supplier;

/**
 * TCP auth proxy for a single ElastiCache replication group.
 * Validates credentials (IAM or password) against the group's configured {@link AuthMode}.
 * See {@link AbstractRedisAuthProxy} for the shared AUTH-handling and relay logic.
 */
public class ElastiCacheAuthProxy extends AbstractRedisAuthProxy {

    private static final Logger LOG = Logger.getLogger(ElastiCacheAuthProxy.class);
    /** The content type of a TLS handshake record, the first byte of every ClientHello. */
    private static final int TLS_HANDSHAKE_RECORD = 0x16;

    private final String groupId;
    private final AuthMode authMode;
    private final PasswordValidator passwordValidator;
    private final SigV4Validator sigV4Validator;
    private final Supplier<SSLContext> tlsContext;
    private final ElastiCacheBackendAcl backendAcl;

    public ElastiCacheAuthProxy(String groupId, AuthMode authMode,
                                String backendHost, int backendPort,
                                PasswordValidator passwordValidator,
                                SigV4Validator sigV4Validator) {
        this(groupId, authMode, backendHost, backendPort, passwordValidator, sigV4Validator, null);
    }

    public ElastiCacheAuthProxy(String groupId, AuthMode authMode,
                                String backendHost, int backendPort,
                                PasswordValidator passwordValidator, SigV4Validator sigV4Validator,
                                Supplier<SSLContext> tlsContext) {
        super(LOG, "ElastiCache", "ec", groupId, backendHost, backendPort);
        this.groupId = groupId;
        this.authMode = authMode;
        this.passwordValidator = passwordValidator;
        this.sigV4Validator = sigV4Validator;
        this.tlsContext = tlsContext;
        this.backendAcl = new ElastiCacheBackendAcl(passwordValidator::clusterMode);
    }

    @Override
    protected ClientTransport clientTransport(Socket client) throws IOException {
        TransitEncryption encryption = tlsContext == null ? TransitEncryption.NONE : passwordValidator.transitEncryption();
        return switch (encryption) {
            case NONE -> ClientTransport.unencrypted(client);
            case REQUIRED -> ClientTransport.encrypted(handshake(tlsContext.get().getSocketFactory()
                    .createSocket(client, client.getInetAddress().getHostAddress(), client.getPort(), true), client));
            case PREFERRED -> eitherTransport(client);
        };
    }

    /** Both kinds are taken: a client that does not open with a TLS handshake is speaking RESP in the clear. */
    private ClientTransport eitherTransport(Socket client) throws IOException {
        int first = client.getInputStream().read();
        if (first == -1) {
            throw new EOFException("client closed the connection before sending anything");
        }
        InputStream consumed = new ByteArrayInputStream(new byte[]{(byte) first});
        if (first != TLS_HANDSHAKE_RECORD) {
            return new ClientTransport(client, new SequenceInputStream(consumed, client.getInputStream()), false);
        }
        return ClientTransport.encrypted(handshake(tlsContext.get().getSocketFactory()
                .createSocket(client, consumed, true), client));
    }

    private static SSLSocket handshake(Socket layered, Socket client) throws IOException {
        SSLSocket encrypted = (SSLSocket) layered;
        encrypted.setUseClientMode(false);
        encrypted.setSoTimeout(client.getSoTimeout());
        encrypted.startHandshake();
        return encrypted;
    }

    @Override
    protected void initializeBackend(Socket backend, String username) throws IOException {
        if (!controlsBackendAccess()) {
            return;
        }
        String name = userOrDefault(username);
        backendAcl.authenticate(backend, name, accessString(name));
    }

    @Override
    protected List<String> backendCredentials(String username) throws IOException {
        if (!controlsBackendAccess()) {
            return super.backendCredentials(username);
        }
        String name = userOrDefault(username);
        return backendAcl.credentials(backendHost(), backendPort(), name, accessString(name));
    }

    /**
     * Whether sessions run as private backend users: once the cache has users, and for as long as the
     * backend keeps its default user off. Readies a cluster's replication before its first such session.
     */
    private boolean controlsBackendAccess() throws IOException {
        if (!passwordValidator.hasMembers() && !backendAcl.initialized()) {
            return false;
        }
        if (!backendAcl.initialized() && passwordValidator.clusterMode()) {
            try {
                passwordValidator.prepareClusterReplication();
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not give the nodes of {0} their replication credentials", groupId);
                throw new IOException("Cluster replication is not ready for access strings", e);
            }
        }
        return true;
    }

    private Supplier<String> accessString(String name) {
        return () -> passwordValidator.hasMembers() ? passwordValidator.accessString(name) : "on ~* &* +@all";
    }

    /** As {@link ElastiCacheBackendAcl#administrator}, for the backend this proxy relays to. */
    List<String> backendAdministrator() {
        return backendAcl.administrator();
    }

    /**
     * Applies the user's current access string to the backend user that its open sessions run as. A
     * failure is logged and the sessions keep their old permissions until the user authenticates again.
     */
    public void refreshUser(String username) {
        String name = userOrDefault(username);
        try {
            backendAcl.reapply(backendHost(), backendPort(), name, () -> passwordValidator.accessString(name));
        } catch (IOException e) {
            LOG.warnv(e, "Could not apply the new permissions of user {0} to the open sessions of group {1}",
                    name, groupId);
        }
    }

    @Override
    protected boolean authRequired() {
        if (passwordValidator.hasMembers()) {
            AuthMode defaultMode = passwordValidator.memberAuthMode("default");
            if (defaultMode != null) {
                return defaultMode != AuthMode.NO_AUTH;
            }
            return true;
        }
        return currentAuthMode() != AuthMode.NO_AUTH;
    }

    @Override
    protected boolean checksCredentials() {
        return passwordValidator.hasMembers() || currentAuthMode() != AuthMode.NO_AUTH;
    }

    @Override
    protected boolean signsInWithIam(String username) {
        if (!passwordValidator.hasMembers()) {
            return currentAuthMode() == AuthMode.IAM;
        }
        AuthMode userMode = passwordValidator.memberAuthMode(userOrDefault(username));
        if (userMode == null && username != null) {
            userMode = passwordValidator.memberAuthMode(username);
        }
        return userMode == AuthMode.IAM;
    }

    @Override
    protected boolean authenticate(String username, String password, String sourceIp) {
        String effectiveUser = userOrDefault(username);
        if (passwordValidator.hasMembers()) {
            if ("default".equals(effectiveUser)) {
                if (passwordValidator.validatePassword(username, password)) {
                    return true;
                }
                AuthMode defaultMode = passwordValidator.memberAuthMode("default");
                if (defaultMode == null) {
                    defaultMode = passwordValidator.memberAuthMode(username);
                }
                if (defaultMode == AuthMode.IAM) {
                    return admitsToken(password, "default", sourceIp);
                }
                return false;
            }

            AuthMode userMode = passwordValidator.memberAuthMode(effectiveUser);
            if (userMode == null && username != null) {
                userMode = passwordValidator.memberAuthMode(username);
            }
            if (userMode != null) {
                return switch (userMode) {
                    case IAM -> admitsToken(password, effectiveUser, sourceIp);
                    case PASSWORD, NO_AUTH -> passwordValidator.validatePassword(effectiveUser, password);
                };
            }
            return false;
        }

        return switch (currentAuthMode()) {
            case IAM -> admitsToken(password, effectiveUser, sourceIp);
            case PASSWORD -> passwordValidator.validatePassword(username, password);
            case NO_AUTH -> true;
        };
    }

    /**
     * Whether {@code token} is an IAM authentication token for this cache and {@code username}, signed by a caller
     * whose policies let it connect from {@code sourceIp} to the resources {@link PasswordValidator#connectResources}
     * names.
     */
    private boolean admitsToken(String token, String username, String sourceIp) {
        return sigV4Validator.admits(token, groupId, username, passwordValidator.ownerAccountId(),
                passwordValidator.connectResources(username), sourceIp);
    }

    // read per connection: removing a cache's last user group changes it while the proxy runs
    private AuthMode currentAuthMode() {
        AuthMode current = passwordValidator.authMode();
        return current != null ? current : authMode;
    }

    @Override
    protected void closeQuietly(Socket s) {
        try {
            if (!s.isClosed()) {
                try {
                    s.shutdownOutput();
                } catch (IOException e) {
                    LOG.debugv(e, "Error shutting down socket output for group {0}", groupId);
                }
                s.close();
            }
        } catch (IOException e) {
            LOG.debugv(e, "Error closing socket for group {0}", groupId);
        }
    }

    /**
     * Callback interface for credential checks, provided by ElastiCacheService.
     */
    @FunctionalInterface
    public interface PasswordValidator {
        boolean validatePassword(String username, String password);

        /** Read per connection: a modify can move the cache from preferred to required while the proxy runs. */
        default TransitEncryption transitEncryption() {
            return TransitEncryption.NONE;
        }

        default String accessString(String username) {
            return null;
        }

        default boolean clusterMode() {
            return false;
        }

        /**
         * Readies every node of a cluster-mode cache for replication without the {@code default} user,
         * before a node turns it off for its first session under an access string. Called again by
         * every node's first such session, so it does its work once per cluster.
         */
        default void prepareClusterReplication() {
        }

        default boolean hasMembers() {
            return false;
        }

        default AuthMode memberAuthMode(String username) {
            return null;
        }

        /** The cache's auth mode now, or null to keep the one the proxy started with. */
        default AuthMode authMode() {
            return null;
        }

        /**
         * The account that owns the cache, whose long-term access keys an IAM token may be signed
         * with, or null to look keys up in the default account.
         */
        default String ownerAccountId() {
            return null;
        }

        /**
         * The resources an IAM authentication token signing in as {@code username} connects to, on each of which its
         * signer's policies have to grant the connect action: the cache, and the user where the cache holds one ("The
         * IAM identity needs an associated policy to grant the elasticache:Connect action to the ElastiCache cache and
         * ElastiCache user"). None by default, which lets no token in with IAM enforcement on.
         */
        default List<String> connectResources(String username) {
            return List.of();
        }
    }
}
