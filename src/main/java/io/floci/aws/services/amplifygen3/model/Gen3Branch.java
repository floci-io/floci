package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

/**
 * A branch of an environment, which has a database of its own.
 *
 * @param id        what the container and the data of its database are named after, unlike that of any other branch
 * @param gitBranch the Git branch it was made for, or null
 * @param createdAt in seconds since the epoch
 * @param database  the database settings that the deployments applied, or null before the first has
 */
@RegisterForReflection
public record Gen3Branch(String accountId, String region, String appName, String environmentName, String name,
                         String arn, String id, String gitBranch, double createdAt, String status, JsonNode database) {

    public static final String CREATING = "CREATING";
    public static final String READY = "READY";
    public static final String FAILED_TO_CREATE = "FAILED_TO_CREATE";

    public Gen3Branch as(String changed) {
        return new Gen3Branch(accountId, region, appName, environmentName, name, arn, id, gitBranch, createdAt, changed,
                database);
    }

    public Gen3Branch withDatabase(JsonNode changed) {
        return new Gen3Branch(accountId, region, appName, environmentName, name, arn, id, gitBranch, createdAt, status,
                changed);
    }
}
