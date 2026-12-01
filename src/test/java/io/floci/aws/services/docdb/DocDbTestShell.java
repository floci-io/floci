package io.floci.aws.services.docdb;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerExec;

final class DocDbTestShell {
    private DocDbTestShell() {}

    /** Runs a script as the cluster's master user with the credentials from its MongoDB container. */
    static ContainerExec.Result mongosh(DockerClient docker, String containerId, String script) {
        return ContainerExec.run(docker, containerId, new String[]{
                "bash", "-c", "exec mongosh --quiet --host 127.0.0.1 --port 27017 "
                + "--username \"$MONGO_INITDB_ROOT_USERNAME\" --password \"$MONGO_INITDB_ROOT_PASSWORD\" "
                + "--authenticationDatabase admin --eval \"$1\"", "mongosh", script}, 60);
    }
}
