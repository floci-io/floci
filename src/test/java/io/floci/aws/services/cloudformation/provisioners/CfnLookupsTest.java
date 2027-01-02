package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CfnLookupsTest {

    @Test
    void answersWhatTheLookUpFinds() {
        assertEquals("found", CfnLookups.findOrNull("queue", "q1", () -> "found", "QueueDoesNotExist"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"StateMachineDoesNotExist", "InvalidArn"})
    void answersNullForEachNamedCode(String code) {
        assertNull(CfnLookups.findOrNull("state machine", "orders", failing(new AwsException(code, "gone", 400)),
                "StateMachineDoesNotExist", "InvalidArn"));
    }

    /** A caller that took a refused look-up for an absent resource would create a second one. */
    @Test
    void propagatesAnyOtherFailure() {
        AwsException refused = new AwsException("AccessDeniedException", "not authorized", 403);
        IllegalStateException broken = new IllegalStateException("not found");

        AwsRefusals.assertRefused("AccessDeniedException", 403, "not authorized",
                () -> CfnLookups.findOrNull("key", "k1", failing(refused), "NotFoundException"));
        assertSame(broken, assertThrows(IllegalStateException.class,
                () -> CfnLookups.findOrNull("key", "k1", failing(broken), "NotFoundException")));
    }

    @Test
    void toleratesNothingWhenNoCodesAreGiven() {
        AwsException gone = new AwsException("NotFoundException", "gone", 404);

        AwsRefusals.assertRefused("NotFoundException", 404, "gone",
                () -> CfnLookups.findOrNull("key", "k1", failing(gone)));
    }

    private static Supplier<String> failing(RuntimeException failure) {
        return () -> {
            throw failure;
        };
    }
}
