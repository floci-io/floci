package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.Secret.CrossAccountPrimary;
import io.floci.aws.services.secretsmanager.model.Secret.CrossAccountReplica;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Replicates a secret to a replica another account created for it. The two are linked from both sides: the replica
 * names its primary from its creation, the primary its replica once associated. Every write to either side of a link is
 * made under the primary's lock, a replica refusing any other write of what is replicated.
 *
 * <p>AWS copies in the background and answers {@code InProgress}; Floci copies before it answers, so the status it
 * stores is already the outcome.
 */
final class CrossAccountReplicator {

    private static final Logger LOG = Logger.getLogger(CrossAccountReplicator.class);

    static final String PENDING = "Pending";
    static final String IN_PROGRESS = "InProgress";
    static final String IN_SYNC = "InSync";
    static final String FAILED = "Failed";
    static final String DETACHED = "Detached";
    static final String NO_RESTRICTION = "NoRestriction";

    /** The credential of the request being served, whose caller replicates a change where no role does. */
    private static final ScopedValue<String> CALLER = ScopedValue.newInstance();

    private final SecretsManagerService secrets;
    private final KmsService kms;
    private final ReplicationAccess access;

    /** @param access who may replicate: a service built without it can't associate a replica */
    CrossAccountReplicator(SecretsManagerService secrets, KmsService kms, ReplicationAccess access) {
        this.secrets = secrets;
        this.kms = kms;
        this.access = access;
    }

    /** Serves a request of the caller {@code authorization} names, null for one that names none. */
    static <T> T servedFor(String authorization, Supplier<T> served) {
        return authorization == null ? served.get() : ScopedValue.where(CALLER, authorization).call(served::get);
    }

    private static String caller() {
        return CALLER.isBound() ? CALLER.get() : null;
    }

    /** What an association asks for: a null {@code restriction} is {@code SameOrg}, a null role the callers' own. */
    record Association(String secretId, String replicaArn, String restriction, String roleArn) {
    }

    /**
     * Checks the primary a new replica in {@code account} names: it is not looked up, as the account creating the
     * replica may not read it.
     */
    static CrossAccountPrimary pendingFrom(String primaryArn, String account, String region, String partition) {
        AwsArnUtils.Arn primary = secretArn(primaryArn, "CrossAccountPrimaryARN");
        requireOtherAccount(primary, account, region, partition, "CrossAccountPrimaryARN");
        return new CrossAccountPrimary(primaryArn, PENDING, null);
    }

    /** Links the primary to its replica and copies it, or repairs an existing link. */
    Secret associate(Association asked, String account, String region) {
        Secret found = secrets.resolveSecret(asked.secretId(), region);
        AwsArnUtils.Arn own = AwsArnUtils.parse(found.getArn());
        if (!own.accountId().equals(account)) {
            throw invalidRequest("You must associate a replica from the account that owns the primary secret.");
        }
        requireOtherAccount(secretArn(asked.replicaArn(), "CrossAccountReplicaARN"), account, own.region(),
                own.partition(), "CrossAccountReplicaARN");
        synchronized (secrets.lockFor(found.getArn())) {
            Secret primary = secrets.resolveSecret(found.getArn(), region);
            secrets.throwIfNotReplicable(primary);
            CrossAccountReplica held = primary.getCrossAccountReplica();
            if (held != null && !held.replicaSecretArn().equals(asked.replicaArn())) {
                throw new AwsException("LimitExceededException",
                        "A primary secret can have at most one cross-account replica.", 400);
            }
            requireRole(asked.roleArn(), primary, account);
            Secret replica = secrets.storedByArn(asked.replicaArn()).orElseThrow(() -> new AwsException(
                    "ResourceNotFoundException", "Secrets Manager can't find the specified replica secret.", 400));
            if (!isReplicaOf(replica, primary.getArn())) {
                throw invalidRequest("The specified secret isn't a cross-account replica of this primary secret.");
            }
            // "Secrets Manager enforces the replica restriction only during the initial association."
            if (held == null && !NO_RESTRICTION.equals(asked.restriction())) {
                access.requireSameOrganization(caller(), primary.getArn(), replica.getArn());
            }
            access.authorizeAssociation(caller(), members(asked, primary), primary, replica);
            primary.setCrossAccountReplica(
                    new CrossAccountReplica(replica.getArn(), asked.roleArn(), IN_PROGRESS, null));
            replicate(primary, replica);
            LOG.infov("Associated cross-account replica {0} with secret {1}", replica.getArn(), primary.getArn());
            return primary;
        }
    }

    private static Map<String, String> members(Association asked, Secret primary) {
        Map<String, String> members = new HashMap<>();
        members.put("SecretId", primary.getArn());
        members.put("CrossAccountReplicaARN", asked.replicaArn());
        members.put("ReplicaRestriction", asked.restriction());
        members.put("ReplicationRoleARN", asked.roleArn());
        return members;
    }

    /** Forgets the replica on the primary's side, and leaves it a detached replica on its own. */
    Secret disassociate(String secretId, String replicaArn, String region) {
        Secret found = secrets.resolveSecret(secretId, region);
        synchronized (secrets.lockFor(found.getArn())) {
            Secret primary = secrets.resolveSecret(found.getArn(), region);
            CrossAccountReplica held = primary.getCrossAccountReplica();
            if (held == null || !held.replicaSecretArn().equals(replicaArn)) {
                throw invalidRequest("The specified secret isn't a cross-account replica of this primary secret.");
            }
            primary.setCrossAccountReplica(null);
            store(primary);
            secrets.storedByArn(replicaArn).filter(replica -> isReplicaOf(replica, primary.getArn()))
                    .ifPresent(replica -> {
                        replica.setCrossAccountPrimary(replica.getCrossAccountPrimary().withStatus(DETACHED, null));
                        store(replica);
                    });
            LOG.infov("Disassociated cross-account replica {0} from secret {1}", replicaArn, primary.getArn());
            return primary;
        }
    }

    /** Makes a replica a secret of its own, its primary reporting it detached until it disassociates it. */
    Secret stop(Secret found) {
        String primaryArn = found.getCrossAccountPrimary().primarySecretArn();
        synchronized (secrets.lockFor(primaryArn)) {
            Secret replica = secrets.storedByArn(found.getArn())
                    .filter(stored -> isReplicaOf(stored, primaryArn))
                    .orElseThrow(() -> invalidRequest("The secret is no longer a replica of the original primary."));
            replica.setCrossAccountPrimary(null);
            replica.setLastChangedDate(Instant.now());
            store(replica);
            secrets.storedByArn(primaryArn).ifPresent(primary -> {
                CrossAccountReplica held = primary.getCrossAccountReplica();
                if (held != null && held.replicaSecretArn().equals(replica.getArn())) {
                    primary.setCrossAccountReplica(held.withStatus(DETACHED, null));
                    store(primary);
                }
            });
            LOG.infov("Stopped replication to cross-account replica {0}", replica.getArn());
            return replica;
        }
    }

    /**
     * Copies a primary just written to its replica, where a change to what is replicated, or a copy that failed, leaves
     * the replica behind. A copy that fails does not fail the write: both secrets report it.
     */
    void propagate(Secret primary) {
        CrossAccountReplica held = primary.getCrossAccountReplica();
        if (held == null || DETACHED.equals(held.replicationStatus())) {
            return;
        }
        Secret replica = secrets.storedByArn(held.replicaSecretArn())
                .filter(stored -> isReplicaOf(stored, primary.getArn())).orElse(null);
        if (replica != null && !(IN_SYNC.equals(held.replicationStatus()) && holdsSameValue(primary, replica))) {
            replicate(primary, replica);
        }
    }

    private void replicate(Secret primary, Secret replica) {
        CrossAccountReplica held = primary.getCrossAccountReplica();
        Optional<String> failure = access.keyRefusal(caller(), held.replicationRoleArn(), primary, replica)
                .or(() -> keysOfValues(primary).stream()
                        .flatMap(key -> unusableKey(primary, key).stream()).findFirst())
                .or(() -> unusableKey(replica, replica.getKmsKeyId()))
                .map(reason -> "Replication failed: " + reason);
        String status = failure.isPresent() ? FAILED : IN_SYNC;
        if (failure.isEmpty()) {
            copy(primary, replica);
        } else {
            LOG.warnv("Secret {0} was not replicated to {1}: {2}", primary.getArn(), replica.getArn(), failure.get());
        }
        primary.setCrossAccountReplica(held.withStatus(status, failure.orElse(null)));
        replica.setCrossAccountPrimary(replica.getCrossAccountPrimary().withStatus(status, failure.orElse(null)));
        store(replica);
        store(primary);
    }

    /**
     * The keys a copy of the secret decrypts under: the one each version was encrypted with, which an alias pointed
     * elsewhere since, or another KmsKeyId, does not change; the secret's KmsKeyId for a version recording none.
     */
    static Set<String> keysOfValues(Secret secret) {
        Set<String> keys = new LinkedHashSet<>();
        if (secret.getVersions() != null) {
            secret.getVersions().values().forEach(version -> keys.add(version.getEncryptionKeyArn() == null
                    ? secret.getKmsKeyId() : version.getEncryptionKeyArn()));
        }
        if (keys.isEmpty()) {
            keys.add(secret.getKmsKeyId());
        }
        return keys;
    }

    /** Why {@code key}, one of the secret's, can't be used, or empty when it can. */
    private Optional<String> unusableKey(Secret secret, String key) {
        if (SecretsManagerService.isAwsManagedKey(key)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(secret.getArn());
        boolean usable = kms.findKeyArnOfAccount(key, arn.accountId(), arn.region())
                .filter(kms::isEnabledKey).isPresent();
        return usable ? Optional.empty()
                : Optional.of("the KMS key " + key + " isn't available and enabled.");
    }

    private static void copy(Secret primary, Secret replica) {
        Map<String, SecretVersion> before = replica.getVersions() == null ? Map.of() : replica.getVersions();
        Map<String, SecretVersion> versions = new HashMap<>();
        if (primary.getVersions() != null) {
            primary.getVersions().forEach((id, version) -> {
                SecretVersion copy = SecretsManagerService.copyVersion(version);
                // The replica's own key encrypts its copy: the one recorded when it was first written, else today's.
                SecretVersion held = before.get(id);
                copy.setEncryptionKeyArn(held == null ? null : held.getEncryptionKeyArn());
                copy.setLastAccessedDate(held == null ? null : held.getLastAccessedDate());
                versions.put(id, copy);
            });
        }
        replica.setVersions(versions);
        replica.setCurrentVersionId(primary.getCurrentVersionId());
        replica.setDescription(primary.getDescription());
        replica.setLastChangedDate(Instant.now());
    }

    private static boolean holdsSameValue(Secret primary, Secret replica) {
        Map<String, SecretVersion> source = primary.getVersions() == null ? Map.of() : primary.getVersions();
        Map<String, SecretVersion> copied = replica.getVersions() == null ? Map.of() : replica.getVersions();
        return Objects.equals(primary.getDescription(), replica.getDescription())
                && source.keySet().equals(copied.keySet())
                && source.entrySet().stream().allMatch(entry -> sameVersion(entry.getValue(),
                        copied.get(entry.getKey())));
    }

    private static boolean sameVersion(SecretVersion one, SecretVersion other) {
        return Objects.equals(one.getSecretString(), other.getSecretString())
                && Objects.equals(one.getSecretBinary(), other.getSecretBinary())
                && Objects.equals(one.getVersionStages(), other.getVersionStages());
    }

    private void store(Secret secret) {
        secrets.putSecret(AwsArnUtils.parse(secret.getArn()).region(), secret);
    }

    private static boolean isReplicaOf(Secret replica, String primaryArn) {
        return replica.getCrossAccountPrimary() != null
                && primaryArn.equals(replica.getCrossAccountPrimary().primarySecretArn());
    }

    /** A role replicates only in the primary's account, and only a value a customer managed key encrypts. */
    private static void requireRole(String roleArn, Secret primary, String account) {
        if (roleArn == null) {
            return;
        }
        AwsArnUtils.Arn role = parsed(roleArn, "ReplicationRoleARN");
        if (!AwsArnShapes.isIamRole(role) || !account.equals(role.accountId())
                || !AwsArnUtils.parse(primary.getArn()).partition().equals(role.partition())) {
            throw invalidParameter(
                    "ReplicationRoleARN must be the ARN of an IAM role in the primary secret's account.");
        }
        if (SecretsManagerService.isAwsManagedKey(primary.getKmsKeyId())) {
            throw invalidRequest("The primary secret must use a customer managed KMS key when you specify a "
                    + "ReplicationRoleARN.");
        }
    }

    private static void requireOtherAccount(AwsArnUtils.Arn other, String account, String region, String partition,
                                            String member) {
        if (other.accountId().equals(account)) {
            throw invalidParameter(member + " must be the ARN of a secret in another AWS account.");
        }
        if (!other.region().equals(region) || !other.partition().equals(partition)) {
            throw invalidParameter(member + " must be in the same AWS Region and partition as the secret.");
        }
    }

    private static AwsArnUtils.Arn secretArn(String arn, String member) {
        AwsArnUtils.Arn parsed = parsed(arn, member);
        if (!ReplicationAccess.SERVICE.equals(parsed.service()) || !parsed.resource().startsWith("secret:")) {
            throw invalidParameter(member + " must be the ARN of a secret.");
        }
        return parsed;
    }

    private static AwsArnUtils.Arn parsed(String arn, String member) {
        try {
            return AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            throw invalidParameter(member + " must be a valid ARN.");
        }
    }

    private static AwsException invalidParameter(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }

    private static AwsException invalidRequest(String message) {
        return new AwsException("InvalidRequestException", message, 400);
    }
}
