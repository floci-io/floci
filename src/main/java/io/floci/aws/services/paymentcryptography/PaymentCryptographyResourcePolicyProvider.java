package io.floci.aws.services.paymentcryptography;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * Supplies the resource policy Payment Cryptography holds on a key to IAM policy evaluation, owned by the account
 * its ARN names, so a call on another account's key is judged by that policy beside the caller's own, as AWS judges
 * it.
 */
@ApplicationScoped
public class PaymentCryptographyResourcePolicyProvider implements ResourcePolicyProvider {

    private final PaymentCryptographyService paymentCryptography;
    private final ObjectMapper objectMapper;

    @Inject
    public PaymentCryptographyResourcePolicyProvider(PaymentCryptographyService paymentCryptography,
                                                     ObjectMapper objectMapper) {
        this.paymentCryptography = paymentCryptography;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, "payment-cryptography").isEmpty() ? List.of()
                : ResourcePolicyProvider.attached(objectMapper, resourceArn,
                        paymentCryptography.storedResourcePolicy(resourceArn).orElse(null));
    }
}
