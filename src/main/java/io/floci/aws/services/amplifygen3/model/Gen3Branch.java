package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * A branch of an environment, which has a database of its own.
 *
 * @param id        what the container and the data of its database are named after, unlike that of any other branch
 * @param gitBranch the Git branch it was made for, or null
 * @param createdAt in seconds since the epoch
 * @param database  the database settings that the deployments applied, or null before the first has
 * @param keys      its publishable keys in the order they were made. The last one is that of new deployments.
 * @param auth      the sign-in settings of the live deployment, a JSON document, or null when none has sent any
 * @param emailTemplates the templates of the emails of the sign-in by their names, empty when none has sent any
 * @param authSecrets the values of the secret variables that the providers of {@code auth} name, by their keys
 * @param deployedAt when the first deployment to it succeeded, in seconds since the epoch, or null before that
 */
@RegisterForReflection
public record Gen3Branch(String accountId, String region, String appName, String environmentName, String name,
                         String arn, String id, String gitBranch, double createdAt, String status, JsonNode database,
                         List<Key> keys, String auth, Map<String, String> emailTemplates,
                         Map<String, String> authSecrets, Double deployedAt) {

    public static final String CREATING = "CREATING";
    public static final String READY = "READY";
    public static final String FAILED_TO_CREATE = "FAILED_TO_CREATE";

    /** A publishable key. The times are in seconds since the epoch. */
    @RegisterForReflection
    public record Key(String id, String value, String status, double createdAt, double updatedAt) {

        public static final String ACTIVE = "ACTIVE";
        public static final String INACTIVE = "INACTIVE";

        public boolean active() {
            return ACTIVE.equals(status);
        }

        public Key revoked(double now) {
            return new Key(id, value, INACTIVE, createdAt, now);
        }
    }

    public Gen3Branch {
        // One that an earlier version stored has none.
        keys = keys == null ? List.of() : List.copyOf(keys);
        emailTemplates = emailTemplates == null ? Map.of() : Map.copyOf(emailTemplates);
        authSecrets = authSecrets == null ? Map.of() : Map.copyOf(authSecrets);
    }

    public Gen3Branch as(String changed) {
        return new Gen3Branch(accountId, region, appName, environmentName, name, arn, id, gitBranch, createdAt, changed,
                database, keys, auth, emailTemplates, authSecrets, deployedAt);
    }

    public Gen3Branch withDatabase(JsonNode changed) {
        return new Gen3Branch(accountId, region, appName, environmentName, name, arn, id, gitBranch, createdAt, status,
                changed, keys, auth, emailTemplates, authSecrets, deployedAt);
    }

    public Gen3Branch withKeys(List<Key> changed) {
        return new Gen3Branch(accountId, region, appName, environmentName, name, arn, id, gitBranch, createdAt, status,
                database, changed, auth, emailTemplates, authSecrets, deployedAt);
    }

    public Gen3Branch withEmailTemplates(Map<String, String> changed) {
        return new Gen3Branch(accountId, region, appName, environmentName, name, arn, id, gitBranch, createdAt, status,
                database, keys, auth, changed, authSecrets, deployedAt);
    }

    public Gen3Branch withAuth(String changed, Map<String, String> secrets) {
        return new Gen3Branch(accountId, region, appName, environmentName, name, arn, id, gitBranch, createdAt, status,
                database, keys, changed, emailTemplates, secrets, deployedAt);
    }

    public Gen3Branch deployed(double now) {
        return new Gen3Branch(accountId, region, appName, environmentName, name, arn, id, gitBranch, createdAt, status,
                database, keys, auth, emailTemplates, authSecrets, now);
    }

    /** This one, whose creation was interrupted, with a new ID, so that it starts with a new database. */
    public Gen3Branch interrupted(String newId) {
        return new Gen3Branch(accountId, region, appName, environmentName, name, arn, newId, gitBranch, createdAt,
                FAILED_TO_CREATE, database, keys, auth, emailTemplates, authSecrets, deployedAt);
    }

    /** A new branch, named after {@code time}, for the data of this one, with its settings and without its keys. */
    public Gen3Branch restored(long time, String newId, double now) {
        return new Gen3Branch(accountId, region, appName, environmentName, name + "-" + time, arn + "-" + time, newId,
                null, now, CREATING, database, List.of(), auth, emailTemplates, authSecrets, null);
    }
}
