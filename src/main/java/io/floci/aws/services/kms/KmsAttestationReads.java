package io.floci.aws.services.kms;

import io.floci.aws.core.common.RequestScopes;
import io.quarkus.arc.Unremovable;
import jakarta.enterprise.context.RequestScoped;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Keeps an attestation document verified between IAM evaluation and the operation in the same API request, so its chain
 * and signature are verified once, and a document IAM read within its age does not expire before the operation. Looked
 * up rather than injected, as {@link KmsAliasReads} is.
 */
@RequestScoped
@Unremovable
public class KmsAttestationReads {

    private final Map<ByteBuffer, KmsAttestationDocuments.Verified> reads = new ConcurrentHashMap<>();

    /**
     * The document {@code signed} holds, as {@code verifier} verifies it the first time the API request being served
     * reads those bytes, or each time outside one. One the verifier refuses is not kept.
     */
    static KmsAttestationDocuments.Verified verified(byte[] signed,
                                                     Supplier<KmsAttestationDocuments.Verified> verifier) {
        Optional<KmsAttestationReads> served = RequestScopes.inScope(KmsAttestationReads.class, true);
        return served.isEmpty() ? verifier.get() : served.get().read(ByteBuffer.wrap(signed), verifier);
    }

    // Called on the bean's client proxy, which hands a method call, never a field, to the request's own instance.
    KmsAttestationDocuments.Verified read(ByteBuffer signed, Supplier<KmsAttestationDocuments.Verified> verifier) {
        return reads.computeIfAbsent(signed, ignored -> verifier.get());
    }
}
