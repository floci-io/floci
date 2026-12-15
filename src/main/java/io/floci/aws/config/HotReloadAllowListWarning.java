package io.floci.aws.config;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * Warns at startup when Lambda hot-reload is enabled with no allow-list, because every hot-reload
 * path is then refused: {@code CreateFunction} and {@code UpdateFunctionCode} answer with an error,
 * and a hot-reload function stored earlier fails to start. Only a warning, since the rest of Floci
 * is unaffected.
 *
 * <p>Startup rather than first use: the operator who most needs the message is the one who has not
 * touched Lambda yet.
 */
@ApplicationScoped
public class HotReloadAllowListWarning {

    private static final Logger LOG = Logger.getLogger(HotReloadAllowListWarning.class);

    private final EmulatorConfig config;

    @Inject
    public HotReloadAllowListWarning(EmulatorConfig config) {
        this.config = config;
    }

    void onStart(@Observes StartupEvent ignored) {
        if (hotReloadRefusesEveryPath(config)) {
            LOG.warn("Lambda hot-reload is enabled without FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS, so "
                    + "every hot-reload function is refused: set it to the directories functions may mount");
        }
    }

    static boolean hotReloadRefusesEveryPath(EmulatorConfig config) {
        EmulatorConfig.LambdaServiceConfig.HotReload hotReload = config.services().lambda().hotReload();
        return hotReload.enabled() && hotReload.allowedPaths().map(List::isEmpty).orElse(true);
    }
}
