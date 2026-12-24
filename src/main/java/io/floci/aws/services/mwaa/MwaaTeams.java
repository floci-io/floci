package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.TeamConfig;
import io.floci.aws.services.mwaa.model.UpdateTeamsInput;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The teams of a multi-team environment, each with a DAG folder of its own beside the one all users share, and what
 * Amazon MWAA asks of them (user guide, "Multi-team environments").
 */
final class MwaaTeams {

    private static final int MAX_TEAMS = 20;

    private MwaaTeams() {
    }

    /** The environment's teams by name; none for one that is not a multi-team environment. */
    static Map<String, TeamConfig> of(Environment environment) {
        return environment.getTeams() != null ? environment.getTeams() : Map.of();
    }

    /** {@code held} with the teams {@code change} adds and without the ones it removes; {@code null} for none. */
    static Map<String, TeamConfig> with(Map<String, TeamConfig> held, UpdateTeamsInput change) {
        Map<String, TeamConfig> added = change.addOrUpdate() != null ? change.addOrUpdate() : Map.of();
        List<String> removed = change.remove() != null ? change.remove() : List.of();
        if (!Collections.disjoint(added.keySet(), removed)) {
            throw new AwsException("ValidationException", "A team cannot be removed and added in the same update.",
                    400);
        }
        Map<String, TeamConfig> teams = new TreeMap<>(held);
        teams.putAll(added);
        removed.forEach(teams::remove);
        return teams.isEmpty() ? null : teams;
    }

    /** Refuses teams without IAM Identity Center, more than Amazon MWAA allows, or DAG folders that overlap. */
    static void check(Environment environment) {
        Map<String, TeamConfig> teams = of(environment);
        if (teams.isEmpty()) {
            return;
        }
        if (!MwaaIdentityCenter.isEnabled(environment)) {
            throw new AwsException("ValidationException", "Teams require Identity Center to be configured.", 400);
        }
        if (teams.size() > MAX_TEAMS) {
            throw new AwsException("ValidationException", "An environment can have up to " + MAX_TEAMS + " teams.",
                    400);
        }
        List<String> folders = new ArrayList<>();
        folders.add(folder(environment.getSourceBucketArn(), environment.getDagS3Path()));
        teams.values().forEach(team -> folders.add(folder(team.sourceBucketArn(), team.dagS3Path())));
        Collections.sort(folders);
        // Sorted, a folder comes right before the first of the ones inside it.
        for (int i = 1; i < folders.size(); i++) {
            if (folders.get(i).startsWith(folders.get(i - 1))) {
                throw new AwsException("ValidationException", "DAG folders cannot overlap: " + folders.get(i)
                        + " is inside " + folders.get(i - 1) + ".", 400);
            }
        }
    }

    /** A DAG folder as the S3 prefix it is, which is how Amazon MWAA compares them. */
    private static String folder(String bucketArn, String path) {
        return "s3://" + MwaaService.bucketNameFromArn(bucketArn) + "/" + path;
    }
}
