package io.floci.aws.services.xray;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import io.floci.aws.services.xray.model.XrayEncryption;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/** The key an account has X-Ray encrypt its traces with in each Region. Floci's own store is not encrypted with it. */
@ApplicationScoped
public class XrayEncryptionService {

    private static final String KMS = "KMS";
    private static final XrayEncryption DEFAULT = new XrayEncryption("NONE", null);

    private final AccountAwareStorageBackend<XrayEncryption> settings;
    private final KmsService kmsService;
    private final RegionResolver regionResolver;

    @Inject
    public XrayEncryptionService(StorageFactory storageFactory, KmsService kmsService, RegionResolver regionResolver) {
        this.settings = storageFactory.create(XrayService.SERVICE, "xray-encryption.json",
                new TypeReference<Map<String, XrayEncryption>>() {});
        this.kmsService = kmsService;
        this.regionResolver = regionResolver;
    }

    XrayEncryption get(String region) {
        return settings.get(region).orElse(DEFAULT);
    }

    XrayEncryption put(JsonNode request, String region) {
        XrayRequestShapes.check("PutEncryptionConfig", request);
        String keyId = JsonNodes.asText(request.path("KeyId"), null);
        boolean kms = KMS.equals(JsonNodes.asText(request.path("Type")));
        if (kms != (keyId != null)) {
            throw XrayService.validation(kms ? "Key ID is required for type KMS"
                    : "KeyId must be omitted when Type is NONE");
        }
        XrayEncryption changed = kms ? new XrayEncryption(KMS, usableKey(keyId, region)) : DEFAULT;
        settings.put(region, changed);
        return changed;
    }

    private String usableKey(String keyId, String region) {
        // An ARN may name a key of another account.
        String account = AwsArnUtils.isArnFor(keyId, "kms") ? AwsArnUtils.parse(keyId).accountId()
                : regionResolver.getAccountId();
        KmsKey key;
        try {
            key = RequestScopes.callAs(account, region, () -> kmsService.describeKey(keyId, region));
        } catch (AwsException e) {
            throw XrayService.validation("The KMS key " + keyId + " cannot be used: " + e.getMessage());
        }
        if (key.getKeySpec() != KmsKeySpec.SYMMETRIC_DEFAULT) {
            throw XrayService.validation("The KMS key " + keyId
                    + " cannot be used: it is not a symmetric encryption key");
        }
        if (!key.isEnabled()) {
            throw XrayService.validation("The KMS key " + keyId + " cannot be used: it is not enabled");
        }
        return key.getArn();
    }
}
