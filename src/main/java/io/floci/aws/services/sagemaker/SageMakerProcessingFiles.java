package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.docker.ContainerFiles;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.sagemaker.model.SageMakerProcessingJob;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * The files of a processing job: its configuration and S3 inputs, put in the container before it starts, and its S3
 * outputs and exit message, read from it once it has stopped. S3 is read and written in the job's account and Region.
 */
@ApplicationScoped
public class SageMakerProcessingFiles {

    private static final Logger LOG = Logger.getLogger(SageMakerProcessingFiles.class);
    private static final String MESSAGE_FILE = "/opt/ml/output/message";
    private static final int MAX_MESSAGE_BYTES = 1024;
    private static final int FILE_MODE = 0644;
    /** An image that runs as another user than root writes its outputs here too. */
    private static final int OUTPUT_DIRECTORY_MODE = 0777;
    private static final int INPUT_DIRECTORY_MODE = 0755;
    private static final String DEFAULT_CONTENT_TYPE = "binary/octet-stream";

    private final ContainerLifecycleManager lifecycleManager;
    private final S3Service s3Service;
    private final ObjectMapper mapper;

    @Inject
    public SageMakerProcessingFiles(ContainerLifecycleManager lifecycleManager, S3Service s3Service,
                                    ObjectMapper mapper) {
        this.lifecycleManager = lifecycleManager;
        this.s3Service = s3Service;
        this.mapper = mapper;
    }

    /** An S3 object and where it goes in the container: a path without its leading slash, as a tar entry has it. */
    private record Input(String bucket, String key, String path, boolean folder) {
    }

    /** Puts the configuration, the output directories and the inputs in the created container. */
    void stage(SageMakerProcessingJob job, String containerId, BooleanSupplier stopped) {
        JsonNode definition = mapper.valueToTree(job.definition);
        List<Input> inputs = inputs(job, definition);
        byte[] jobConfig = mapper.writeValueAsBytes(jobConfig(job, definition));
        byte[] resourceConfig = mapper.writeValueAsBytes(Map.of("current_host", SageMakerProcessingRunner.HOST,
                "hosts", List.of(SageMakerProcessingRunner.HOST)));
        RetryingTarCopier.copyStreamed(lifecycleManager.getDockerClient(), containerId, "/",
                "sagemaker-processing-input", out -> {
            try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
                RetryingTarCopier.putEntry(tar, "opt/ml/config/processingjobconfig.json", jobConfig, FILE_MODE);
                RetryingTarCopier.putEntry(tar, "opt/ml/config/resourceconfig.json", resourceConfig, FILE_MODE);
                putDirectory(tar, "opt/ml/output", OUTPUT_DIRECTORY_MODE);
                for (JsonNode output : outputs(definition)) {
                    putDirectory(tar, entryPath(output.path("S3Output")), OUTPUT_DIRECTORY_MODE);
                }
                for (Input input : inputs) {
                    if (input.folder()) {
                        putDirectory(tar, input.path(), INPUT_DIRECTORY_MODE);
                    } else {
                        putObject(tar, job, input, stopped);
                    }
                }
            }
        });
    }

    /** Uploads each output directory of the stopped container. A symbolic link is left out, as SageMaker does. */
    void upload(SageMakerProcessingJob job, String containerId, BooleanSupplier stopped) throws IOException {
        for (JsonNode output : outputs(mapper.valueToTree(job.definition))) {
            String location = SageMakerService.text(output.path("S3Output"), "S3Uri");
            String path = "/" + entryPath(output.path("S3Output"));
            try {
                uploadDirectory(job, containerId, path, S3Uri.parse(location), stopped);
            } catch (AwsException e) {
                throw new IllegalArgumentException("Could not upload the output "
                        + SageMakerService.text(output, "OutputName") + " to " + location + ": " + e.getMessage(), e);
            }
        }
    }

    /**
     * The first 1 KB the container wrote to {@code /opt/ml/output/message}, if any. A character the limit cuts in
     * two is left out, rather than taken for malformed text.
     *
     * @throws IllegalArgumentException when that is not UTF-8 text
     */
    Optional<String> exitMessage(String containerId) {
        byte[] bytes = ContainerFiles.read(lifecycleManager.getDockerClient(), containerId, MESSAGE_FILE,
                MAX_MESSAGE_BYTES + 1).orElse(new byte[0]);
        boolean whole = bytes.length <= MAX_MESSAGE_BYTES;
        ByteBuffer head = ByteBuffer.wrap(bytes, 0, Math.min(bytes.length, MAX_MESSAGE_BYTES));
        CharBuffer text = CharBuffer.allocate(MAX_MESSAGE_BYTES);
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
        CoderResult result = decoder.decode(head, text, whole);
        if (result.isError()) {
            throw new IllegalArgumentException("ClientError: " + MESSAGE_FILE + " is not UTF-8 encoded.");
        }
        return Optional.of(text.flip().toString()).filter(message -> !message.isEmpty());
    }

    /**
     * What to copy. The S3 console's marker of a folder, an empty object whose key ends with a slash, gives way to a
     * file of the same name.
     */
    private List<Input> inputs(SageMakerProcessingJob job, JsonNode definition) {
        List<Input> inputs = new ArrayList<>();
        Set<String> files = new HashSet<>();
        for (JsonNode input : definition.path("ProcessingInputs")) {
            if (SageMakerProcessingService.appManaged(input)) {
                continue;
            }
            JsonNode s3 = input.path("S3Input");
            S3Uri uri = S3Uri.parse(SageMakerService.text(s3, "S3Uri"));
            String directory = entryPath(s3);
            inputs.add(new Input(uri.bucket(), uri.key(), directory, true));
            List<S3Object> objects = RequestScopes.callAsService(job.accountId, job.region,
                    () -> s3Service.listObjects(uri.bucket(), uri.key(), null, Integer.MAX_VALUE));
            for (S3Object object : objects) {
                String relative = SageMakerTrainingRunner.safeRelativePath(
                        SageMakerTrainingRunner.relativeToPrefix(uri.key(), object.getKey()));
                if (relative == null) {
                    throw new IllegalArgumentException("The key of s3://" + uri.bucket() + "/" + object.getKey()
                            + " is no path under /" + directory);
                }
                if (relative.isEmpty()) {
                    continue;
                }
                String path = directory + "/" + relative;
                boolean folder = object.getKey().endsWith("/");
                if (!folder && !files.add(path)) {
                    throw new IllegalArgumentException("More than one S3 object maps to /" + path);
                }
                inputs.add(new Input(uri.bucket(), object.getKey(), path, folder));
            }
        }
        requireFoldersWhereFilesNeedThem(inputs, files, definition);
        inputs.removeIf(input -> input.folder() && fileAtOrAbove(Path.of(input.path()), files) != null);
        return inputs;
    }

    private static void requireFoldersWhereFilesNeedThem(List<Input> inputs, Set<String> files, JsonNode definition) {
        List<Path> folders = new ArrayList<>();
        inputs.stream().filter(input -> !input.folder()).forEach(input ->
                folders.add(Path.of(input.path()).getParent()));
        outputs(definition).forEach(output -> folders.add(Path.of(entryPath(output.path("S3Output")))));
        for (Path folder : folders) {
            Path file = fileAtOrAbove(folder, files);
            if (file != null) {
                throw new IllegalArgumentException("An S3 object maps to /" + file
                        + ", which is also a folder that the job needs");
            }
        }
    }

    /** The first of {@code path} and the folders it is in that an input already takes as a file, or null. */
    private static Path fileAtOrAbove(Path path, Set<String> files) {
        for (Path candidate = path; candidate != null; candidate = candidate.getParent()) {
            if (files.contains(candidate.toString())) {
                return candidate;
            }
        }
        return null;
    }

    private static List<JsonNode> outputs(JsonNode definition) {
        List<JsonNode> outputs = new ArrayList<>();
        for (JsonNode output : definition.path("ProcessingOutputConfig").path("Outputs")) {
            if (!SageMakerProcessingService.appManaged(output)) {
                outputs.add(output);
            }
        }
        return outputs;
    }

    private static String entryPath(JsonNode s3) {
        return Path.of(SageMakerService.text(s3, "LocalPath")).normalize().toString().substring(1);
    }

    private static void putDirectory(TarArchiveOutputStream tar, String path, int mode) throws IOException {
        TarArchiveEntry directory = new TarArchiveEntry(path + "/");
        directory.setMode(mode);
        tar.putArchiveEntry(directory);
        tar.closeArchiveEntry();
    }

    private void putObject(TarArchiveOutputStream tar, SageMakerProcessingJob job, Input input,
                           BooleanSupplier stopped) throws IOException {
        try (S3Service.ObjectRead read = RequestScopes.callAsService(job.accountId, job.region,
                () -> s3Service.openObject(input.bucket(), input.key(), null))) {
            TarArchiveEntry entry = new TarArchiveEntry(input.path());
            entry.setSize(read.object().getSize());
            entry.setMode(FILE_MODE);
            tar.putArchiveEntry(entry);
            new Transfer(read.body(), stopped).transferTo(tar);
            tar.closeArchiveEntry();
        }
    }

    /**
     * Docker names each entry from the directory itself on, as in {@code output/part/0.csv}, and holds a file with
     * several names once: each other name is a hard link, which gives its content when asked for alone.
     */
    private void uploadDirectory(SageMakerProcessingJob job, String containerId, String path, S3Uri destination,
                                 BooleanSupplier stopped) throws IOException {
        List<String> hardLinks = new ArrayList<>();
        try (TarArchiveInputStream tar = archive(containerId, path)) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                String relative = entry.getName().substring(entry.getName().indexOf('/') + 1);
                if (entry.isLink()) {
                    hardLinks.add(relative);
                } else if (isRegularFile(entry)) {
                    uploadFile(job, destination, relative, tar, stopped);
                }
            }
        } catch (NotFoundException expected) {
            LOG.debugv("Processing job {0} left no {1} to upload", job.processingJobName, path);
        }
        for (String relative : hardLinks) {
            try (TarArchiveInputStream tar = archive(containerId, path + "/" + relative)) {
                tar.getNextEntry();
                uploadFile(job, destination, relative, tar, stopped);
            }
        }
    }

    private TarArchiveInputStream archive(String containerId, String path) {
        return new TarArchiveInputStream(
                lifecycleManager.getDockerClient().copyArchiveFromContainerCmd(containerId, path).exec());
    }

    private static boolean isRegularFile(TarArchiveEntry entry) {
        return entry.isFile() && !entry.isSymbolicLink() && !entry.isFIFO() && !entry.isCharacterDevice()
                && !entry.isBlockDevice();
    }

    private void uploadFile(SageMakerProcessingJob job, S3Uri destination, String relative, InputStream content,
                            BooleanSupplier stopped) throws IOException {
        if (stopped.getAsBoolean()) {
            throw new IOException("The processing job was stopped.");
        }
        String prefix = destination.key().isEmpty() || destination.key().endsWith("/")
                ? destination.key() : destination.key() + "/";
        RequestScopes.callAsService(job.accountId, job.region,
                () -> s3Service.putObjectFromStream(destination.bucket(), prefix + relative,
                        new Transfer(content, stopped), DEFAULT_CONTENT_TYPE, Map.of()));
    }

    /** The document of {@code /opt/ml/config/processingjobconfig.json}, which spells out what the request left out. */
    private ObjectNode jobConfig(SageMakerProcessingJob job, JsonNode definition) {
        ObjectNode config = mapper.createObjectNode();
        config.put("ProcessingJobArn", job.processingJobArn);
        config.put("ProcessingJobName", job.processingJobName);
        config.setAll((ObjectNode) definition.deepCopy());
        ObjectNode application = (ObjectNode) config.path("AppSpecification");
        nullUnlessGiven(application, "ContainerEntrypoint");
        nullUnlessGiven(application, "ContainerArguments");
        if (!config.has("Environment")) {
            config.putObject("Environment");
        }
        for (JsonNode input : config.withArray("ProcessingInputs")) {
            ObjectNode s3 = (ObjectNode) input.path("S3Input");
            defaultTo(s3, "S3DataDistributionType", "FullyReplicated");
            defaultTo(s3, "S3InputMode", "File");
            defaultTo(s3, "S3CompressionType", "None");
            defaultTo(s3, "S3DownloadMode", "StartOfJob");
        }
        if (!config.has("ProcessingOutputConfig")) {
            config.putObject("ProcessingOutputConfig").putArray("Outputs");
        }
        nullUnlessGiven((ObjectNode) config.path("ProcessingOutputConfig"), "KmsKeyId");
        nullUnlessGiven((ObjectNode) config.at("/ProcessingResources/ClusterConfig"), "VolumeKmsKeyId");
        return config;
    }

    private static void nullUnlessGiven(ObjectNode node, String member) {
        if (!node.has(member)) {
            node.putNull(member);
        }
    }

    private static void defaultTo(ObjectNode node, String member, String value) {
        if (!node.has(member)) {
            node.put(member, value);
        }
    }

    /** Content that ends with an error once the job is stopped, and that its reader does not close. */
    private static final class Transfer extends FilterInputStream {
        private final BooleanSupplier stopped;

        Transfer(InputStream content, BooleanSupplier stopped) {
            super(content);
            this.stopped = stopped;
        }

        @Override
        public int read() throws IOException {
            requireRunning();
            return super.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            requireRunning();
            return super.read(buffer, offset, length);
        }

        /** Leaves the content open: an archive goes on after this file, and whoever opened it closes it. */
        @Override
        public void close() {
        }

        private void requireRunning() throws IOException {
            if (stopped.getAsBoolean()) {
                throw new IOException("The processing job was stopped.");
            }
        }
    }
}
