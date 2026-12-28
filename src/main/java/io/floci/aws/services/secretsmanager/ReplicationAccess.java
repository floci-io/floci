package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.CrossAccountReplication;
import io.floci.aws.services.iam.IamAuthorizedActions.ReplicaAccept;
import io.floci.aws.services.iam.IamAuthorizedActions.ReplicaKeyUse;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.PrincipalOrganization;
import io.floci.aws.services.iam.PrincipalOrganization.OrganizationContext;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.TokenCreator;
import io.floci.aws.services.secretsmanager.model.Secret;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decides who may replicate a secret to another account: the caller associating the replica, and the identity each
 * copy uses the two secrets' KMS keys as, a replication role or the caller whose change is copied. The actions, the
 * condition keys they carry and the policy of the replica come from the generated table
 * ({@link IamAuthorizedActions#crossAccountReplication}).
 */
@ApplicationScoped
public class ReplicationAccess {

    static final String SERVICE = "secretsmanager";

    private final IamEnforcementFilter iam;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final ServiceRoleAuthorizer serviceRoles;
    private final Instance<PrincipalOrganization> organizations;

    @Inject
    public ReplicationAccess(IamEnforcementFilter iam, RoleResourceAccessAuthorizer roleAccess,
                             ServiceRoleAuthorizer serviceRoles, Instance<PrincipalOrganization> organizations) {
        this.iam = iam;
        this.roleAccess = roleAccess;
        this.serviceRoles = serviceRoles;
        this.organizations = organizations;
    }

    /**
     * Refuses a replica outside the primary account's organization ("This safeguard helps prevent a secret from being
     * replicated to an unexpected account"), in the words AWS answers the accept it makes on the replica with.
     */
    void requireSameOrganization(String authorization, String primaryArn, String replicaArn) {
        AwsArnUtils.Arn primary = AwsArnUtils.parse(primaryArn);
        Optional<String> own = organizationOf(primary.accountId());
        if (own.isPresent() && own.equals(organizationOf(AwsArnUtils.parse(replicaArn).accountId()))) {
            return;
        }
        String caller = Optional.ofNullable(authorization).flatMap(iam::signedCaller).map(TokenCreator::caller)
                .map(CallerArns::callerArn)
                .orElseGet(() -> AwsArnUtils.Arn.global(primary.partition(), "iam", primary.accountId(), "root")
                        .toString());
        throw accessDenied(AccessDeniedMessages.notAuthorized(caller, replication().accept().use().action(), replicaArn,
                PolicyType.RESOURCE_BASED_POLICY.explicitDeny()));
    }

    private Optional<String> organizationOf(String accountId) {
        return organizations.isResolvable()
                ? organizations.get().organizationContextOf(accountId).map(OrganizationContext::organizationId)
                : Optional.empty();
    }

    /**
     * Checks the caller for accepting the replication on the replica, against the replica's own policies, and for the
     * dry run of each key's use, as the association does before it changes either secret. The caller needs the use of
     * both keys also where a role replicates: the user guide lists them for "the identity that associates the
     * replica", the accept making its check "using the identity of the AssociateCrossAccountReplica caller".
     *
     * @param request the members of the association, the primary secret by its full ARN
     */
    void authorizeAssociation(String authorization, Map<String, String> request, Secret primary, Secret replica) {
        ReplicaAccept accept = replication().accept();
        Map<String, List<String>> keys = new LinkedHashMap<>();
        accept.keys().forEach((key, given) -> {
            List<String> values = given.valuesFor(
                    member -> request.get(member) == null ? List.of() : List.of(request.get(member)), null);
            if (!values.isEmpty()) {
                keys.put(key, values);
            }
        });
        AwsArnUtils.Arn arn = AwsArnUtils.parse(replica.getArn());
        iam.forwardedRefusalWith(authorization, accept.use(), replica.getArn(), arn.accountId(), arn.region(), keys)
                .ifPresent(refusal -> {
                    throw accessDenied(refusal);
                });
        keyRefusal(authorization, null, primary, replica).ifPresent(refusal -> {
            throw accessDenied(refusal);
        });
    }

    /**
     * Why a value may not be copied from {@code primary} to {@code replica}, or empty when it may: decrypting under
     * the keys of the primary's versions and encrypting under the replica's key, each as {@code roleArn} where the
     * association gives a role, else as the caller {@code authorization} names. Nothing is checked for a change no
     * caller signed.
     */
    Optional<String> keyRefusal(String authorization, String roleArn, Secret primary, Secret replica) {
        if (roleArn != null) {
            String account = AwsArnUtils.parse(primary.getArn()).accountId();
            if (serviceRoles.refusal(roleArn, account, ServicePrincipals.of(SERVICE), primary.getArn(), List.of())
                    .isPresent()) {
                return Optional.of("Secrets Manager failed to assume role " + roleArn);
            }
            if (!serviceRoles.enforces()) {
                return Optional.empty();
            }
        }
        for (ReplicaKeyUse use : replication().keyUses()) {
            boolean ofReplica = use.of().equals(replication().accept().on());
            Secret secret = ofReplica ? replica : primary;
            // A value is read under the key it was written with, and written under the replica's own.
            Set<String> keys = ofReplica ? Collections.singleton(replica.getKmsKeyId())
                    : CrossAccountReplicator.keysOfValues(primary);
            Optional<String> refusal = keys.stream()
                    .flatMap(key -> useRefusal(authorization, roleArn, use, secret, key).stream()).findFirst();
            if (refusal.isPresent()) {
                return refusal;
            }
        }
        return Optional.empty();
    }

    private Optional<String> useRefusal(String authorization, String roleArn, ReplicaKeyUse use, Secret secret,
                                        String keyId) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(secret.getArn());
        String key = keyId == null || keyId.isBlank() ? "alias/aws/" + SERVICE : keyId;
        JsonNode request = use.use().context().request(secret.getArn());
        return roleArn != null
                ? roleAccess.forwardedRefusal(roleArn, use.use(), key, arn.accountId(), arn.region(), request)
                : iam.forwardedRefusal(authorization, use.use(), key, arn.accountId(), arn.region(), request);
    }

    static CrossAccountReplication replication() {
        return IamAuthorizedActions.crossAccountReplication(SERVICE);
    }

    private static AwsException accessDenied(String message) {
        return new AwsException("AccessDeniedException", message, 400);
    }
}
