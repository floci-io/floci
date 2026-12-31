package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.bedrock.model.ModelInvocationJob;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Where a batch inference job reads its input and writes its output in Amazon S3. Whether the job's service role may
 * make these requests is not checked. A bucket has to belong to the account its {@code s3BucketOwner} names, where the
 * job names one.
 *
 * <p>Runs in the request scope of the job's account and Region.
 */
@ApplicationScoped
class BatchInferenceStorage {

    static final String INPUT_SUFFIX = ".jsonl";
    private static final String SCHEME = "s3://";

    private final S3Service s3Service;

    @Inject
    BatchInferenceStorage(S3Service s3Service) {
        this.s3Service = s3Service;
    }

    /** An input file: its key below the job's input location, and its bytes. */
    record InputFile(String name, byte[] content) {
    }

    /** An S3 URI's bucket and its key, which is empty for one naming the bucket alone. */
    record Location(String bucket, String key) {

        static Location of(JsonNode s3DataConfig) {
            String path = JsonNodes.asText(s3DataConfig.path("s3Uri")).substring(SCHEME.length());
            int slash = path.indexOf('/');
            return slash < 0 ? new Location(path, "") : new Location(path.substring(0, slash), path.substring(slash + 1));
        }

        /** The location read as a folder: the bucket's root, or a prefix ending in a slash. */
        String folder() {
            return key.isEmpty() || key.endsWith("/") ? key : key + "/";
        }
    }

    /** Refuses a job whose output bucket does not exist, or is not the account's it names. */
    void validate(ModelInvocationJob job) {
        requireBucket(output(job), "output");
    }

    /** The job's input files: the one its input location names, or every one below the folder it names. */
    List<InputFile> read(ModelInvocationJob job) {
        JsonNode config = job.getInputDataConfig().path("s3InputDataConfig");
        Location input = Location.of(config);
        requireBucket(config, "input");
        if (input.key().endsWith(INPUT_SUFFIX)) {
            String name = input.key().substring(input.key().lastIndexOf('/') + 1);
            return List.of(new InputFile(name, get(input.bucket(), input.key())));
        }
        String folder = input.folder();
        List<InputFile> files = new ArrayList<>();
        for (S3Object object : s3Service.listObjects(input.bucket(), folder, null, Integer.MAX_VALUE)) {
            if (object.getKey().endsWith(INPUT_SUFFIX)) {
                files.add(new InputFile(object.getKey().substring(folder.length()),
                        get(input.bucket(), object.getKey())));
            }
        }
        if (files.isEmpty()) {
            throw new BatchInferenceFailure("No " + INPUT_SUFFIX + " files were found in the input location "
                    + JsonNodes.asText(config.path("s3Uri")) + ".");
        }
        return files;
    }

    /** Writes {@code content} as {@code name} in the folder of the job's id below its output location. */
    void write(ModelInvocationJob job, String name, byte[] content, String contentType) {
        requireBucket(output(job), "output");
        String bucket = Location.of(output(job)).bucket();
        String key = outputKey(job, name);
        PutObjectOptions options = new PutObjectOptions();
        String kmsKeyId = kmsKeyId(job);
        if (kmsKeyId != null) {
            options.withServerSideEncryption("aws:kms").withSseKmsKeyId(kmsKeyId);
        }
        try {
            s3Service.putObject(bucket, key, content, contentType, Map.of(), options);
        } catch (AwsException e) {
            throw new BatchInferenceFailure("Could not write " + SCHEME + bucket + "/" + key + ": " + e.getMessage());
        }
    }

    private byte[] get(String bucket, String key) {
        try (S3Service.ObjectRead read = s3Service.openObject(bucket, key, null)) {
            S3Object object = read.object();
            s3Service.requireArchivedObjectReadable(object);
            if (object.getSseCustomerAlgorithm() != null) {
                throw new BatchInferenceFailure("The input file " + SCHEME + bucket + "/" + key
                        + " is encrypted with a customer-provided key.");
            }
            return read.body().readAllBytes();
        } catch (AwsException | IOException e) {
            throw new BatchInferenceFailure("Could not read " + SCHEME + bucket + "/" + key + ": " + e.getMessage());
        }
    }

    private void requireBucket(JsonNode s3DataConfig, String use) {
        String bucket = Location.of(s3DataConfig).bucket();
        String owner;
        try {
            owner = s3Service.getBucketOwnerAccountId(bucket);
        } catch (AwsException e) {
            throw new BatchInferenceFailure("The " + use + " bucket " + bucket + " does not exist.");
        }
        String expected = JsonNodes.asText(s3DataConfig.path("s3BucketOwner"), null);
        if (expected != null && !expected.equals(owner)) {
            throw new BatchInferenceFailure("The " + use + " bucket " + bucket + " does not belong to the account "
                    + expected + ".");
        }
    }

    private static JsonNode output(ModelInvocationJob job) {
        return job.getOutputDataConfig().path("s3OutputDataConfig");
    }

    private static String outputKey(ModelInvocationJob job, String name) {
        return Location.of(output(job)).folder() + ModelInvocationJobStore.jobId(job) + "/" + name;
    }

    private static String kmsKeyId(ModelInvocationJob job) {
        return JsonNodes.asText(output(job).path("s3EncryptionKeyId"), null);
    }
}
