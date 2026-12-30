package io.floci.aws.services.emr;

import java.util.List;

/**
 * An application's server that Floci runs beside a {@code docker} cluster's primary node, in a container of its own
 * that shares the node's network, as the application runs on that node on EMR: Hue ({@link EmrHue}) and JupyterHub
 * ({@link EmrJupyterHub}). What it writes goes in a volume of the cluster's, which goes with the cluster. Nothing waits
 * for it, as no step uses it: clients outside the cluster reach it through Floci on a host of the cluster's own. The
 * application's {@code application} name, as messages give it, the {@code component} label of its container, the
 * {@code hostLabel} under Floci's host name of the hosts clients reach it at, the {@code suffix} that ends its
 * container's name, its volume's ending {@code -data} after it, and where its container mounts that volume, {@code
 * data}.
 */
record EmrSidecar(String application, String component, String hostLabel, String suffix, String data) {

    /**
     * Every application Floci runs beside primary nodes: the containers of each that the sweep of what an earlier
     * process left looks for.
     */
    static List<EmrSidecar> all() {
        return List.of(EmrHue.SIDECAR, EmrJupyterHub.SIDECAR);
    }
}
