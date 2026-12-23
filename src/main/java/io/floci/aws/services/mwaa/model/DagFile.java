package io.floci.aws.services.mwaa.model;

/**
 * A file of one of an environment's DAG folders, by its path in the folder. {@code team} is {@code null} for the folder
 * all of the environment's users share.
 */
public record DagFile(String team, String path) {

    @Override
    public String toString() {
        return team == null ? path : path + " of team " + team;
    }
}
