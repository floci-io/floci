package io.floci.aws.services.resourceexplorer2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What one account does with Resource Explorer leaves every other account's indexes and views as they are. */
@QuarkusTest
class ResourceExplorer2AccountsIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    ResourceExplorer2Service explorer;

    @Test
    void deletingTheLastIndexOfAnAccountLeavesTheDefaultViewsOfOthers() {
        String other = callIn("639485271611", () -> explorer.getDefaultView(REGION));
        assertNotNull(other);
        String own = callIn("639485271612", () -> explorer.getDefaultView(REGION));

        callIn("639485271612", () -> explorer.deleteIndex(explorer.getIndex(REGION).arn()));

        assertThrows(AwsException.class, () -> callIn("639485271612", () -> explorer.getView(own)));
        assertEquals(other, callIn("639485271611", () -> explorer.getDefaultView(REGION)));
    }

    private static <T> T callIn(String account, Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call::get);
    }
}
