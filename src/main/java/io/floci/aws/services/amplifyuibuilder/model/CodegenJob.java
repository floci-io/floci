package io.floci.aws.services.amplifyuibuilder.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/**
 * A code generation job of an app's environment.
 *
 * @param order         counts up with each start, the order of the lists
 * @param content       the members its start sent, but for the tags
 * @param statusMessage why it failed, or the schemas that a job which succeeded could not render, else null
 * @param manifestUrl   the URL of the list of its files, signed with those of the files so that all expire together,
 *                      else null
 * @param dependencies  the packages the rendered code needs, else null
 * @param createdAt     a date-time text, as is {@code modifiedAt}
 */
@RegisterForReflection
public record CodegenJob(String accountId, String region, String appId, String environmentName, String id, long order,
                         JsonNode content, Map<String, String> tags, String status, String statusMessage,
                         String manifestUrl, JsonNode dependencies, String createdAt, String modifiedAt) {

    public static final String IN_PROGRESS = "in_progress";
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";

    public CodegenJob failed(String reason, String now) {
        return new CodegenJob(accountId, region, appId, environmentName, id, order, content, tags, FAILED, reason,
                null, null, createdAt, now);
    }

    public CodegenJob succeeded(String message, String url, JsonNode packages, String now) {
        return new CodegenJob(accountId, region, appId, environmentName, id, order, content, tags, SUCCEEDED, message,
                url, packages, createdAt, now);
    }
}
