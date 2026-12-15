package io.floci.aws.services.floci.ui;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.InfoContributor;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UiInfoContributorTest {

    // Catches: the ui field disappearing while the UI is disabled; a console reads enabled=false from it.
    @Test
    void reportsTheUiEvenWhenItIsDisabled() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ui().enabled()).thenReturn(false);
        when(config.services().ui().port()).thenReturn(4500);
        UiInfoContributor contributor = new UiInfoContributor(config);
        Map<String, Object> body = new LinkedHashMap<>();

        contributor.contribute(body);

        Map<?, ?> ui = (Map<?, ?>) body.get("ui");
        assertEquals(Map.of("enabled", false, "port", 4500), ui);
        assertEquals(List.of("enabled", "port"), List.copyOf(ui.keySet()));
        assertEquals(InfoContributor.Section.TRAILING, contributor.section());
    }
}
