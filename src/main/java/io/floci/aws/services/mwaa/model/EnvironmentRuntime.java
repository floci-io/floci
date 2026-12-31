package io.floci.aws.services.mwaa.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/**
 * Floci's own record of the secrets an environment's metadata database was set up with, and of the grants on its KMS
 * key, never sent on the wire.
 * Floci starts the containers again with them after a restart, on the volumes they kept, so the database accepts its
 * password, the connections and variables Airflow encrypted still decrypt, and the admin still signs in. Stored beside
 * the environment, under its key, for the environment created at {@link #getEnvironmentCreatedAt()}.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class EnvironmentRuntime {

    @JsonFormat(shape = JsonFormat.Shape.NUMBER)
    private Instant environmentCreatedAt;
    private String dbPassword;
    private String fernetKey;
    private String airflowAdminPassword;
    /** The settings the update in progress goes back to, also when Floci stops before it is over. */
    private Environment updatingFrom;
    /** The copy of the metadata database a rollback has not put back yet. */
    private String databaseSnapshot;
    /** The grants the environment has on its KMS key, by ID; null without any. */
    private List<String> kmsGrantIds;

    public EnvironmentRuntime() {}

    /** The secrets the environment's containers run with now. */
    public static EnvironmentRuntime of(Environment environment) {
        EnvironmentRuntime runtime = new EnvironmentRuntime();
        runtime.setEnvironmentCreatedAt(environment.getCreatedAt());
        runtime.setDbPassword(environment.getDbPassword());
        runtime.setFernetKey(environment.getFernetKey());
        runtime.setAirflowAdminPassword(environment.getAirflowAdminPassword());
        runtime.setUpdatingFrom(environment.getUpdatingFrom());
        runtime.setDatabaseSnapshot(environment.getDatabaseSnapshot());
        return runtime;
    }

    public Instant getEnvironmentCreatedAt() { return environmentCreatedAt; }
    public void setEnvironmentCreatedAt(Instant environmentCreatedAt) { this.environmentCreatedAt = environmentCreatedAt; }

    public String getDbPassword() { return dbPassword; }
    public void setDbPassword(String dbPassword) { this.dbPassword = dbPassword; }

    public String getFernetKey() { return fernetKey; }
    public void setFernetKey(String fernetKey) { this.fernetKey = fernetKey; }

    public String getDatabaseSnapshot() { return databaseSnapshot; }
    public void setDatabaseSnapshot(String databaseSnapshot) { this.databaseSnapshot = databaseSnapshot; }

    public List<String> getKmsGrantIds() { return kmsGrantIds; }
    public void setKmsGrantIds(List<String> kmsGrantIds) { this.kmsGrantIds = kmsGrantIds; }

    public Environment getUpdatingFrom() { return updatingFrom; }
    public void setUpdatingFrom(Environment updatingFrom) { this.updatingFrom = updatingFrom; }

    public String getAirflowAdminPassword() { return airflowAdminPassword; }
    public void setAirflowAdminPassword(String airflowAdminPassword) { this.airflowAdminPassword = airflowAdminPassword; }
}
