package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Mints, rotates, and revokes the IAM sessions vended through the container credentials endpoint
 * ({@code AWS_CONTAINER_CREDENTIALS_RELATIVE_URI}), for an ECS task's role and for a CodeBuild
 * build's service role alike. Modeled on {@code Ec2InstanceCredentials}: unlike a persisted STS
 * session, such a credential is owned by one exact workload, a task or a build, keyed by its ARN,
 * and cannot outlive it or a Floci restart.
 *
 * <p>A workload issued its sessions with a renewal check has each session after its first minted only while the check
 * holds, as a service that assumes the role again for each session is refused the next one once the role's trust no
 * longer lets it: the IAM user guide says "Temporary security credentials are valid until they expire", and has a
 * role's users "reauthenticate and request new credentials". A session already issued keeps working until it ends.
 */
@ApplicationScoped
public class EcsTaskRoleCredentials {

    private static final String UPPER_ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    /**
     * A session is rotated once less than this much of its lifetime remains, so an in-flight SDK
     * request never races a credential that expires mid-call. AWS rotates task credentials well
     * ahead of their advertised expiry for the same reason.
     */
    private static final long ROTATE_WITHIN_SECONDS = 300;

    private final IamService iamService;
    private final long ttlSeconds;

    /** workload ARN -> the workload's current issued session and the relative URI it was published at. */
    private final Map<String, Issued> byWorkloadArn = new ConcurrentHashMap<>();
    /** relative URI path -> the session it resolves to, for the credentials endpoint's lookup. */
    private final Map<String, Issued> byPath = new ConcurrentHashMap<>();

    @Inject
    public EcsTaskRoleCredentials(IamService iamService, EmulatorConfig config) {
        this.iamService = iamService;
        this.ttlSeconds = config.services().ecs().taskRoleCredentials().ttlSeconds();
    }

    /**
     * Issues a session for the task's role, or returns its current one if it has not entered its
     * rotation window. Returns empty, minting nothing, for a role that does not exist under the
     * task's account: real ECS would fail the task launch outright on an unassumable role, but
     * this provider fails closed on the credential surface instead, since RunTask has already
     * created the task by the time containers are started.
     */
    public synchronized Optional<String> issue(String taskArn, String roleArn, String accountId, Instant now) {
        String taskSessionName = taskArn == null || !taskArn.contains("/")
                ? taskArn : taskArn.substring(taskArn.lastIndexOf('/') + 1);
        return issue(taskArn, roleArn, accountId, taskSessionName, now);
    }

    /**
     * Issues a session for a container workload's role, named {@code sessionName}, or returns its
     * current one if it has not entered its rotation window, as {@link #issue(String, String, String,
     * Instant)} does for a task. Returns empty, minting nothing, for a role that does not exist under
     * the workload's account.
     *
     * @param workloadArn the ARN of the one task or build the session belongs to, which revokes it
     * @param sessionName the role session name {@code GetCallerIdentity} answers the session under
     */
    public synchronized Optional<String> issue(String workloadArn, String roleArn, String accountId,
                                               String sessionName, Instant now) {
        return issue(workloadArn, roleArn, accountId, sessionName, false, null, null, now);
    }

    /**
     * As {@link #issue(String, String, String, String, Instant)}, with each session limited to what
     * {@code sessionPolicy} allows too, or only by the role when it is null.
     */
    public synchronized Optional<String> issueLimited(String workloadArn, String roleArn, String accountId,
                                                      String sessionName, String sessionPolicy, Instant now) {
        return issue(workloadArn, roleArn, accountId, sessionName, false, null, sessionPolicy, now);
    }

    /**
     * As {@link #issue(String, String, String, String, Instant)}, minting each session after the workload's first only
     * while {@code renewable} holds, where it is asked each time the workload's session enters its rotation window, the
     * credentials endpoint's lookups included. While it does not, the session the workload has is still its current
     * one until it ends, and then it has none.
     */
    public synchronized Optional<String> issue(String workloadArn, String roleArn, String accountId,
                                               String sessionName, BooleanSupplier renewable, Instant now) {
        return issue(workloadArn, roleArn, accountId, sessionName, false, renewable, null, now);
    }

    /**
     * As {@link #issue(String, String, String, String, Instant)}, for a workload whose containers can run on while
     * Floci restarts: the session it had from the previous process is still its current one.
     */
    public synchronized Optional<String> issueAcrossRestarts(String workloadArn, String roleArn, String accountId,
                                                             String sessionName, Instant now) {
        takeOver(workloadArn, accountId);
        return issue(workloadArn, roleArn, accountId, sessionName, true, null, null, now);
    }

    // renewable null keeps the workload's check, or none for a workload issued its first session, and so does
    // sessionPolicy its policy.
    private Optional<String> issue(String workloadArn, String roleArn, String accountId, String sessionName,
                                   boolean outlivesFloci, BooleanSupplier renewable, String sessionPolicy,
                                   Instant now) {
        Issued current = workloadArn == null ? null : byWorkloadArn.get(workloadArn);
        if (current != null && (!current.session.getRoleArn().equals(roleArn)
                || !current.session.getOriginAccountId().equals(accountId))) {
            revoke(current);
            current = null;
        }
        if (workloadArn == null || workloadArn.isBlank() || roleArn == null || roleArn.isBlank()
                || accountId == null || accountId.isBlank() || sessionName == null) {
            return Optional.empty();
        }
        Optional<IamRole> role = resolveRole(roleArn, accountId);
        if (role.isEmpty() || (current != null && !Objects.equals(current.roleId, role.get().getRoleId()))) {
            if (current != null) {
                revoke(current);
            }
            return Optional.empty();
        }
        if (current != null) {
            current.previous.removeIf(session -> {
                if (!session.getExpiration().isAfter(now)) {
                    iamService.unregisterSession(accountId, session.getAccessKeyId());
                    return true;
                }
                return false;
            });
            if (current.session.getExpiration().isAfter(now.plusSeconds(rotationWindowSeconds()))) {
                return Optional.of(current.path);
            }
            BooleanSupplier check = renewable != null ? renewable : current.renewable;
            if (check != null && !check.getAsBoolean()) {
                if (current.session.getExpiration().isAfter(now)) {
                    return Optional.of(current.path);
                }
                // Ended unrenewed: its key goes, and the workload keeps its path for the session a renewal mints.
                iamService.unregisterSession(accountId, current.session.getAccessKeyId());
                return Optional.empty();
            }
        }

        SessionCredential session = new SessionCredential(
                "ASIA" + random(UPPER_ALPHANUMERIC, 16), randomBase64(30), randomBase64(48),
                roleArn, now.plusSeconds(ttlSeconds), sessionPolicy != null || current == null ? sessionPolicy
                        : current.session.getSessionPolicyDocument(), accountId);
        session.setEcsTaskArn(workloadArn);
        session.setWorkloadOutlivesFloci(outlivesFloci);
        session.setRoleSessionName(sessionName);
        if (role.get().getRoleId() != null) {
            session.setAssumedRoleId(role.get().getRoleId() + ":" + sessionName);
        }
        iamService.registerEcsTaskRoleSession(session);

        String path = current == null ? "/v2/credentials/" + UUID.randomUUID() : current.path;
        List<SessionCredential> previous = current == null ? new ArrayList<>() : current.previous;
        if (current != null) {
            if (current.session.getExpiration().isAfter(now)) {
                previous.add(current.session);
            } else {
                iamService.unregisterSession(accountId, current.session.getAccessKeyId());
            }
        }
        Issued issued = new Issued(session, path, role.get().getRoleId(), previous,
                renewable != null || current == null ? renewable : current.renewable);
        byPath.put(path, issued);
        byWorkloadArn.put(workloadArn, issued);
        return Optional.of(path);
    }

    /** How long before a session ends the next one is minted, which a workload handed its sessions must ask within. */
    public long rotationWindowSeconds() {
        return Math.min(ROTATE_WITHIN_SECONDS, ttlSeconds / 10);
    }

    /** Resolves the active session addressed by its relative URI path, for the endpoint handler. */
    public synchronized Optional<SessionCredential> resolveByPath(String path, Instant now) {
        Issued issued = path == null ? null : byPath.get(path);
        if (issued == null) {
            return Optional.empty();
        }
        return issue(issued.session.getEcsTaskArn(), issued.session.getRoleArn(),
                issued.session.getOriginAccountId(), issued.session.getRoleSessionName(),
                issued.session.isWorkloadOutlivesFloci(), null, null, now)
                .map(renewedPath -> byPath.get(renewedPath).session);
    }

    /**
     * Revokes a workload's credentials, every generation of them: on a task's stop, exit, or a
     * launch that failed part way through, and on a build's end, however it ends.
     */
    public synchronized void revoke(String workloadArn) {
        Issued issued = workloadArn == null ? null : byWorkloadArn.get(workloadArn);
        if (issued != null) {
            revoke(issued);
        }
    }

    /** {@link #revoke(String)} for a workload of {@link #issueAcrossRestarts}, a previous process's sessions included. */
    public synchronized void revokeAcrossRestarts(String workloadArn, String accountId) {
        takeOver(workloadArn, accountId);
        revoke(workloadArn);
    }

    /** Holds the workload's stored sessions as its own, when this process has issued it none. */
    private void takeOver(String workloadArn, String accountId) {
        if (workloadArn == null || accountId == null || byWorkloadArn.containsKey(workloadArn)) {
            return;
        }
        List<SessionCredential> stored = iamService.containerWorkloadSessions(accountId, workloadArn);
        if (stored.isEmpty()) {
            return;
        }
        SessionCredential session = stored.getLast();
        String roleId = session.getAssumedRoleId() == null ? null : session.getAssumedRoleId().split(":", 2)[0];
        Issued issued = new Issued(session, "/v2/credentials/" + UUID.randomUUID(), roleId,
                new ArrayList<>(stored.subList(0, stored.size() - 1)), null);
        byPath.put(issued.path, issued);
        byWorkloadArn.put(workloadArn, issued);
    }

    private void revoke(Issued issued) {
        byWorkloadArn.remove(issued.session.getEcsTaskArn(), issued);
        byPath.remove(issued.path, issued);
        iamService.unregisterSession(issued.session.getOriginAccountId(), issued.session.getAccessKeyId());
        for (SessionCredential previous : issued.previous) {
            iamService.unregisterSession(previous.getOriginAccountId(), previous.getAccessKeyId());
        }
    }

    private Optional<IamRole> resolveRole(String roleArn, String accountId) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(roleArn);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!"iam".equals(parsed.service()) || !parsed.accountId().equals(accountId)
                || !parsed.resource().startsWith("role/")) {
            return Optional.empty();
        }
        String roleName = parsed.resource().substring(parsed.resource().lastIndexOf('/') + 1);
        if (roleName.isBlank()) {
            return Optional.empty();
        }
        return iamService.findRole(accountId, roleName).filter(role -> roleArn.equals(role.getArn()));
    }

    private static String random(String characters, int length) {
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(characters.charAt(SECURE_RANDOM.nextInt(characters.length())));
        }
        return value.toString();
    }

    private static String randomBase64(int byteLength) {
        byte[] bytes = new byte[byteLength];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    // renewable is null for a workload whose sessions are renewed without a check.
    private record Issued(SessionCredential session, String path, String roleId, List<SessionCredential> previous,
                          BooleanSupplier renewable) {}
}
