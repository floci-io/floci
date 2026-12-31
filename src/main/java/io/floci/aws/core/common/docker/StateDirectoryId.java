package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.core.storage.StorageSettings;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The ID of this Floci's data directory, which everything Floci creates in Docker carries as
 * {@link ContainerStorageHelper#STATE_LABEL}. What removes the leftovers of earlier runs finds them by the API port and
 * asks here whether another data directory has the records of them ({@link #keptByAnotherState}).
 *
 * <p>The ID is a random one in a file of the directory, which a state reset leaves. A copy of the directory has the
 * same one. A Floci that keeps the records of {@link #SERVICES} in memory, or cannot write the file, has none.
 */
@ApplicationScoped
public class StateDirectoryId {

    static final String FILE = "docker-state-id";

    private static final Logger LOG = Logger.getLogger(StateDirectoryId.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    /** The services that remove leftovers which can hold data, by storage key. */
    private static final List<String> SERVICES = List.of("ec2", "ecr", "emr", "emrserverless");
    /** By {@code floci.storage.persistent-path}; one entry, but for tests that run side by side. */
    private static final Map<String, String> IDS = new ConcurrentHashMap<>();
    /** The other data directories the log has named. */
    private static final Set<String> LEFT_ALONE = ConcurrentHashMap.newKeySet();

    private final EmulatorConfig config;
    private final ServiceConfigAccess serviceConfigAccess;

    @Inject
    public StateDirectoryId(EmulatorConfig config, ServiceConfigAccess serviceConfigAccess) {
        this.config = config;
        this.serviceConfigAccess = serviceConfigAccess;
    }

    /** Before any bean looks for what an earlier run left. */
    void onStart(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE + 1) StartupEvent ignored) {
        load();
    }

    void load() {
        String directory = config.storage().persistentPath();
        IDS.remove(directory);
        if (SERVICES.stream().map(serviceConfigAccess::storageMode).allMatch(StorageSettings.MEMORY::equals)) {
            return;
        }
        Path file = Path.of(directory, FILE);
        try {
            IDS.put(directory, readOrCreate(file));
        } catch (IOException e) {
            LOG.warnv("Could not keep the ID of the data directory in {0}: {1}. A Floci started on this API port with"
                    + " another data directory can remove what Floci creates in Docker now.", file, e.getMessage());
        }
    }

    private static String readOrCreate(Path file) throws IOException {
        if (Files.exists(file)) {
            String id = read(file);
            if (ID.matcher(id).matches()) {
                return id;
            }
            LOG.warnv("{0} holds no ID, so the data directory gets a new one. Floci leaves alone what it created in"
                    + " Docker under the old one, unless a record names it.", file);
        }
        String id = UUID.randomUUID().toString().replace("-", "");
        Path written = file.resolveSibling(FILE + ".tmp");
        Files.createDirectories(written.getParent());
        Files.write(written, MAPPER.writeValueAsBytes(Map.of("id", id)));
        Files.move(written, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return id;
    }

    private static String read(Path file) throws IOException {
        try {
            return MAPPER.readTree(Files.readAllBytes(file)).path("id").asString("");
        } catch (JacksonException e) {
            LOG.debugv("{0} is no JSON: {1}", file, e.getMessage());
            return "";
        }
    }

    /** The ID of the data directory of the Floci {@code config} configures, empty without one. */
    public static Optional<String> of(EmulatorConfig config) {
        return IDS.isEmpty() || config == null || config.storage() == null || config.storage().persistentPath() == null
                ? Optional.empty() : Optional.ofNullable(IDS.get(config.storage().persistentPath()));
    }

    /**
     * Whether what carries {@code labels}, which no record of this Floci names, was created on another data directory:
     * a Floci started on that one again has the record. So what removes leftovers leaves it alone, though its owner
     * label has this Floci's port: a container can be an instance with its root disk, a volume the data of a cluster.
     * The log says so once for each data directory.
     */
    public static boolean keptByAnotherState(EmulatorConfig config, Map<String, String> labels) {
        if (!ofAnotherState(config, labels)) {
            return false;
        }
        String state = labels.get(ContainerStorageHelper.STATE_LABEL);
        if (LEFT_ALONE.add(state)) {
            LOG.warnv("Floci leaves alone the containers, volumes, networks and images of the data directory whose {0}"
                    + " file has the ID {1}: they are of this API port, but no record of this Floci names them, and a"
                    + " Floci started on that directory uses them again. To see them, give docker ps -a, docker volume"
                    + " ls, docker network ls and docker images the option --filter label={2}={1}. Remove them yourself"
                    + " if that directory is gone.", FILE, state, ContainerStorageHelper.STATE_LABEL);
        }
        return true;
    }

    /**
     * Whether {@code labels} name another data directory than this Floci's, or this one under a former ID: this Floci's
     * records can still name what carries them.
     */
    public static boolean ofAnotherState(EmulatorConfig config, Map<String, String> labels) {
        String state = labels == null ? null : labels.get(ContainerStorageHelper.STATE_LABEL);
        return state != null && !state.equals(of(config).orElse(null));
    }
}
