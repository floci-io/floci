package io.floci.aws.services.resourceexplorer2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** An index that is deleted takes the views of its account and Region with it, and no others. */
@QuarkusTest
class ResourceExplorer2AccountsIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";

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

    @Test
    void deletingAnIndexDeletesTheViewsOfItsRegionAlone() {
        String account = "639485271613";
        String kept = callIn(account, () -> explorer.getDefaultView(REGION));
        String index = callIn(account, () -> explorer.createIndex(OTHER_REGION, Map.of()).arn());
        String first = createView(account, "first");
        String second = createView(account, "second");
        callIn(account, () -> {
            explorer.associateDefaultView(OTHER_REGION, first);
            return null;
        });

        callIn(account, () -> explorer.deleteIndex(index));

        assertThrows(AwsException.class, () -> callIn(account, () -> explorer.getView(first)));
        assertThrows(AwsException.class, () -> callIn(account, () -> explorer.getView(second)));
        assertNull(callIn(account, () -> explorer.getDefaultView(OTHER_REGION)));
        assertEquals(kept, callIn(account, () -> explorer.getDefaultView(REGION)));
        assertEquals(kept, callIn(account, () -> explorer.getView(kept)).viewArn());
    }

    @Test
    void anIndexIsDeletedOnlyOnceSoTheViewsOfTheNextOneStay() {
        String account = "639485271614";
        String index = callIn(account, () -> explorer.createIndex(OTHER_REGION, Map.of()).arn());
        callIn(account, () -> explorer.deleteIndex(index));
        callIn(account, () -> explorer.createIndex(OTHER_REGION, Map.of()));
        String view = createView(account, "next");

        AwsException refused = assertThrows(AwsException.class,
                () -> callIn(account, () -> explorer.deleteIndex(index)));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(view, callIn(account, () -> explorer.getView(view)).viewArn());
    }

    private String createView(String account, String name) {
        return callIn(account, () -> explorer.createView(OTHER_REGION, name, null, null, List.of(), Map.of()).viewArn());
    }

    private static <T> T callIn(String account, Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call::get);
    }
}
