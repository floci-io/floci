package io.floci.aws.services.kms;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.testing.NitroAttestation;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/** An API request verifies an attestation document once, for its IAM check and its operation alike. */
@QuarkusTest
class KmsAttestationReadIntegrationTest {

    private static final NitroAttestation NITRO = NitroAttestation.create();

    private final KmsAttestationDocuments documents =
            new KmsAttestationDocuments(List.of(NITRO.root()), Map.of(), Clock.systemUTC());

    @Inject
    RequestContext requestContext;

    @Test
    @ActivateRequestContext
    void anApiRequestVerifiesADocumentOnceAndOtherWorkEachTime() {
        byte[] signed = signed(1);

        requestContext.setApiRequest(false);
        assertNotSame(documents.verify(signed), documents.verify(signed));
        requestContext.setApiRequest(true);
        KmsAttestationDocuments.Verified verified = documents.verify(signed);
        assertSame(verified, documents.verify(signed.clone()));
        assertNotSame(verified, documents.verify(signed(2)));
    }

    private static byte[] signed(int fill) {
        return NITRO.sign(NitroAttestation.document("pcrs", Map.of(0, NitroAttestation.register(fill)), Instant.now(),
                null));
    }
}
