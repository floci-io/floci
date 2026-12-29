package io.floci.aws.services.apigateway.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * A certificate API Gateway generated to present to HTTP backends. The private key never leaves the service.
 *
 * @param createdDate    in epoch seconds
 * @param expirationDate in epoch seconds
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ClientCertificate(String id, String description, String certificatePem, String privateKeyPem,
                                long createdDate, long expirationDate, Map<String, String> tags) {

    public ClientCertificate {
        tags = tags == null ? Map.of() : Map.copyOf(tags);
    }

    public ClientCertificate withDescription(String newDescription) {
        return new ClientCertificate(id, newDescription, certificatePem, privateKeyPem, createdDate, expirationDate,
                tags);
    }

    public ClientCertificate withTags(Map<String, String> newTags) {
        return new ClientCertificate(id, description, certificatePem, privateKeyPem, createdDate, expirationDate,
                newTags);
    }
}
