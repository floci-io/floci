package io.floci.aws.core.common.auth;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Temporary signing credentials for an authorized request to Floci's runtime-owned listener. */
public final class LocalAwsSigningSession implements AutoCloseable {

    public static final Duration TIMEOUT = Duration.ofSeconds(60);

    private static final SecureRandom RANDOM = new SecureRandom();
    private final IamService iam;
    private final String accountId;
    private final String accessKey = accessKey();
    private final String secret = randomToken(32);
    private final String token = randomToken(48);
    private final Instant expiration = Instant.now().plusSeconds(120);

    private LocalAwsSigningSession(IamService iam, String accountId) {
        this.iam = iam;
        this.accountId = accountId;
    }

    public static LocalAwsSigningSession forAccount(IamService iam, String accountId, String roleArn) {
        return open(iam, accountId, session -> iam.registerSessionForAccount(accountId, session.accessKey,
                session.secret, session.token, roleArn, session.expiration, null));
    }

    /** The caller's request scope must be the role's account, as for IAM's assumed-role registration. */
    public static LocalAwsSigningSession assumedRole(IamService iam, String accountId, String roleArn,
                                                      String sessionName, String assumedRoleId) {
        return open(iam, accountId, session -> iam.registerSession(session.accessKey, session.secret, session.token,
                roleArn, session.expiration, null, accountId, sessionName, assumedRoleId));
    }

    /**
     * Posts {@code payload} to {@code uri} on Floci's own listener, signed for {@code service} by a session
     * {@code sessionName} of the role. The caller's request scope must be the role's account.
     */
    public static HttpResponse<byte[]> postAsRole(HttpClient http, IamService iam, String roleArn, String sessionName,
                                                  URI uri, byte[] payload, String region, String service,
                                                  Map<String, List<String>> headers) throws Exception {
        return sendAsRole(http, iam, roleArn, sessionName, "POST", uri, payload, region, service, headers, TIMEOUT);
    }

    /** As {@link #postAsRole}, with any method and the time the answer may take. */
    public static HttpResponse<byte[]> sendAsRole(HttpClient http, IamService iam, String roleArn, String sessionName,
                                                  String method, URI uri, byte[] payload, String region,
                                                  String service, Map<String, List<String>> headers,
                                                  Duration timeout) throws Exception {
        AwsArnUtils.Arn role = AwsArnUtils.parse(roleArn);
        String roleName = AwsArnShapes.roleName(role).orElse(role.resourceId());
        String roleId = iam.findRole(role.accountId(), roleName).map(IamRole::getRoleId).orElse(roleName);
        try (LocalAwsSigningSession session = assumedRole(iam, role.accountId(), roleArn, sessionName,
                roleId + ":" + sessionName)) {
            HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(timeout)
                    .method(method, payload.length == 0 ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofByteArray(payload));
            session.sign(method, uri, payload, region, service, headers).forEach((name, values) -> {
                if (!"host".equals(name)) {
                    values.forEach(value -> request.header(name, value));
                }
            });
            return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    private static LocalAwsSigningSession open(IamService iam, String accountId, Consumer<LocalAwsSigningSession> register) {
        LocalAwsSigningSession session = new LocalAwsSigningSession(iam, accountId);
        try {
            register.accept(session);
            iam.recordOwnRequest(accountId, session.accessKey);
            return session;
        } catch (RuntimeException | Error failure) {
            try {
                session.close();
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** Input header names are already lowercase and validated by the invoking service. */
    public Map<String, List<String>> sign(String method, URI uri, byte[] payload, String region, String service,
                                          Map<String, List<String>> inputHeaders) throws Exception {
        return SigV4Signer.sign(method, uri, payload, region, service, accessKey, secret, token, inputHeaders,
                Instant.now());
    }

    @Override
    public void close() {
        iam.unregisterSession(accountId, accessKey);
    }

    private static String accessKey() {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        StringBuilder key = new StringBuilder("ASIA");
        for (int i = 0; i < 16; i++) {
            key.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
        }
        return key.toString();
    }

    private static String randomToken(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
