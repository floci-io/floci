package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import io.floci.aws.services.mwaa.model.Environment;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The customer managed KMS key of an environment, and the four grants Amazon MWAA attaches to it, as the user guide's
 * "Customer-managed keys for data encryption" lists them.
 */
@ApplicationScoped
public class MwaaKmsKey {

    private static final Logger LOG = Logger.getLogger(MwaaKmsKey.class);
    private static final String KEY = "key/";

    /** What every grant allows: the guide's {@code ReEncrypt*} and {@code GenerateDataKey*}, by the names KMS takes. */
    private static final List<String> USE = List.of("Encrypt", "Decrypt", "ReEncryptFrom", "ReEncryptTo",
            "GenerateDataKey", "GenerateDataKeyWithoutPlaintext", "GenerateDataKeyPair",
            "GenerateDataKeyPairWithoutPlaintext", "DescribeKey");

    /** The grants, each by what its name starts with, before the environment's, and what it allows beside the use. */
    private enum Grant {
        DATA_PLANE("mwaa-grant-for-env-mgmt-role-", "CreateGrant", "RetireGrant"),
        CONTROLLER("mwaa-grant-for-lambda-exec-", "RetireGrant"),
        CLOUDFORMATION("mwaa-grant-for-cfn-mgmt-"),
        FARGATE("mwaa-fargate-access-for-", "RetireGrant");

        private final String prefix;
        private final List<String> operations;

        Grant(String prefix, String... further) {
            this.prefix = prefix;
            this.operations = Stream.concat(USE.stream(), Stream.of(further)).toList();
        }
    }

    private final KmsService kmsService;
    private final RegionResolver regionResolver;

    @Inject
    public MwaaKmsKey(KmsService kmsService, RegionResolver regionResolver) {
        this.kmsService = kmsService;
        this.regionResolver = regionResolver;
    }

    /**
     * Refuses a key Amazon MWAA cannot encrypt an environment with: an alias, which the model lets through and the
     * guide does not support, and one that is not a customer's enabled symmetric key in {@code region}. The model
     * refuses a multi-Region key's id itself.
     */
    void check(String kmsKey, String region) {
        if (kmsKey == null) {
            return;
        }
        String id = keyOf(kmsKey);
        String resource = AwsArnUtils.isArn(id) ? AwsArnUtils.parse(id).resource() : id;
        if (resource.startsWith("alias/")) {
            throw invalid(kmsKey, "is an alias, which Amazon MWAA does not support: name the key by its ID or ARN");
        }
        KmsKey key;
        try {
            key = kmsService.describeKey(id, region);
        } catch (AwsException e) {
            throw invalid(kmsKey, "cannot be used: " + e.getMessage());
        }
        if (AwsArnUtils.isArn(id) && !id.equals(key.getArn())) {
            throw invalid(kmsKey, "cannot be used: the key's ARN is " + key.getArn());
        }
        if (!"CUSTOMER".equals(key.getKeyManager())) {
            throw invalid(kmsKey, "is not a customer managed key");
        }
        if (key.getKeySpec() != KmsKeySpec.SYMMETRIC_DEFAULT) {
            throw invalid(kmsKey, "is not a symmetric encryption key");
        }
        if (!"Enabled".equals(key.getKeyState())) {
            throw invalid(kmsKey, "is not enabled: it is " + key.getKeyState());
        }
    }

    /**
     * Attaches the environment's grants to its key, if it has one, and returns their IDs: KMS lets another grant have
     * the same name. When one cannot be made, the ones before it are taken off again.
     */
    List<String> attachGrants(Environment environment) {
        String kmsKey = environment.getKmsKey();
        if (kmsKey == null) {
            return List.of();
        }
        String region = regionResolver.regionOf(environment.getArn());
        // The guide's grants name the service with its Region, airflow.us-east-1.amazonaws.com.
        String principal = ServicePrincipals.of("airflow." + region);
        List<String> grantIds = new ArrayList<>();
        try {
            asService(environment, region, () -> {
                for (Grant grant : Grant.values()) {
                    grantIds.add(kmsService.createGrant(keyOf(kmsKey), principal, grant.operations, principal,
                            grant.prefix + environment.getName(), null, region).getGrantId());
                }
            });
        } catch (RuntimeException e) {
            retireGrants(environment, grantIds);
            throw e;
        }
        return grantIds;
    }

    /** Takes the environment's grants, {@code grantIds}, off its key. A key that is gone took them with it. */
    void retireGrants(Environment environment, List<String> grantIds) {
        if (grantIds.isEmpty()) {
            return;
        }
        String region = regionResolver.regionOf(environment.getArn());
        asService(environment, region, () -> {
            for (KmsGrant grant : kmsService.findKeyGrants(arnOf(environment))) {
                if (!grantIds.contains(grant.getGrantId())) {
                    continue;
                }
                try {
                    kmsService.retireGrant(grant.getGrantToken(), null, null, region);
                } catch (AwsException e) {
                    LOG.warnv(e, "Could not retire grant {0} of MWAA environment {1}", grant.getName(),
                            environment.getName());
                }
            }
        });
    }

    /** The ARN of the environment's key, which it can name by its ID alone, or null when it has none. */
    static String arnOf(Environment environment) {
        String kmsKey = environment.getKmsKey();
        if (kmsKey == null || AwsArnUtils.isArn(kmsKey)) {
            return kmsKey;
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(environment.getArn());
        return AwsArnUtils.Arn.of("kms", owner.region(), owner.accountId(), KEY + keyOf(kmsKey)).toString();
    }

    /** The key as KMS takes it: the model also lets {@code key/<id>} through. */
    private static String keyOf(String kmsKey) {
        return kmsKey.startsWith(KEY) ? kmsKey.substring(KEY.length()) : kmsKey;
    }

    /** A delete can finish on a thread that serves no request. */
    private static void asService(Environment environment, String region, Runnable body) {
        RequestScopes.callAsService(MwaaEnvironmentManager.environmentAccount(environment), region, () -> {
            body.run();
            return null;
        });
    }

    private static AwsException invalid(String kmsKey, String reason) {
        return new AwsException("ValidationException", "KmsKey " + kmsKey + " " + reason, 400);
    }
}
