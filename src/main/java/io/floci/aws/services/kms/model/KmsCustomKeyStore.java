package io.floci.aws.services.kms.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A custom key store of type {@code EXTERNAL_KEY_STORE}. {@code sealedSecretAccessKey} is the proxy credential's
 * secret as {@code XksCredentialCipher} stores it, and {@code connectAttempt} names the connection attempt in flight
 * while the store is {@code CONNECTING}, so an attempt that a disconnect overtook records nothing.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record KmsCustomKeyStore(
        String customKeyStoreId,
        String customKeyStoreName,
        String customKeyStoreType,
        long creationDate,
        String connectionState,
        String connectionErrorCode,
        String connectivity,
        String uriEndpoint,
        String uriPath,
        String accessKeyId,
        String sealedSecretAccessKey,
        String connectAttempt) {

    public KmsCustomKeyStore withName(String name) {
        return new KmsCustomKeyStore(customKeyStoreId, name, customKeyStoreType, creationDate, connectionState,
                connectionErrorCode, connectivity, uriEndpoint, uriPath, accessKeyId, sealedSecretAccessKey,
                connectAttempt);
    }

    public KmsCustomKeyStore withProxy(String connectivity, String uriEndpoint, String uriPath, String accessKeyId,
                                       String sealedSecretAccessKey) {
        return new KmsCustomKeyStore(customKeyStoreId, customKeyStoreName, customKeyStoreType, creationDate,
                connectionState, connectionErrorCode, connectivity, uriEndpoint, uriPath, accessKeyId,
                sealedSecretAccessKey, connectAttempt);
    }

    public KmsCustomKeyStore withConnection(String state, String errorCode, String attempt) {
        return new KmsCustomKeyStore(customKeyStoreId, customKeyStoreName, customKeyStoreType, creationDate, state,
                errorCode, connectivity, uriEndpoint, uriPath, accessKeyId, sealedSecretAccessKey, attempt);
    }
}
