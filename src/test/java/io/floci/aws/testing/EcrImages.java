package io.floci.aws.testing;

import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.ecr.EcrClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Puts an image with an empty layer list into a repository, through the ECR API, so the repository is not empty. */
public final class EcrImages {

    private EcrImages() {
    }

    public static void push(EcrClient ecr, String repositoryName, String tag) {
        byte[] config = "{\"architecture\":\"amd64\",\"os\":\"linux\"}".getBytes(StandardCharsets.UTF_8);
        String configDigest = "sha256:" + HexFormat.of().formatHex(sha256(config));
        String manifest = "{\"schemaVersion\": 2, \"mediaType\": \"application/vnd.docker.distribution.manifest.v2+json\","
                + " \"config\": {\"mediaType\": \"application/vnd.docker.container.image.v1+json\", \"size\": "
                + config.length + ", \"digest\": \"" + configDigest + "\"}, \"layers\": []}";
        String upload = ecr.initiateLayerUpload(request -> request.repositoryName(repositoryName)).uploadId();
        ecr.uploadLayerPart(request -> request.repositoryName(repositoryName).uploadId(upload)
                .partFirstByte(0L).partLastByte((long) config.length - 1).layerPartBlob(SdkBytes.fromByteArray(config)));
        ecr.completeLayerUpload(request -> request.repositoryName(repositoryName).uploadId(upload)
                .layerDigests(configDigest));
        ecr.putImage(request -> request.repositoryName(repositoryName).imageManifest(manifest).imageTag(tag));
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every JRE", e);
        }
    }
}
