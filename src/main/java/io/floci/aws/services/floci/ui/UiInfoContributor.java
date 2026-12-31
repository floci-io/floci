package io.floci.aws.services.floci.ui;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.InfoContributor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reports the Floci UI sidecar in {@code /_floci/info} as {@code ui}: whether it is enabled and the
 * port it listens on. Written whether or not the UI is enabled, so a console can tell the two apart.
 */
@ApplicationScoped
public class UiInfoContributor implements InfoContributor {

    private final EmulatorConfig config;

    @Inject
    public UiInfoContributor(EmulatorConfig config) {
        this.config = config;
    }

    @Override
    public Section section() {
        return Section.TRAILING;
    }

    @Override
    public void contribute(Map<String, Object> body) {
        Map<String, Object> ui = new LinkedHashMap<>();
        ui.put("enabled", config.services().ui().enabled());
        ui.put("port", config.services().ui().port());
        body.put("ui", ui);
    }
}
