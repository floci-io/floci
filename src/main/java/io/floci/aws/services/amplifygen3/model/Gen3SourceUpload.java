package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** A zip a deployment can be made of, and the presigned URL it is uploaded to. S3 knows whether it arrived. */
@RegisterForReflection
public record Gen3SourceUpload(String id, String digest, String url, double createdAt, double expiresAt) {
}
