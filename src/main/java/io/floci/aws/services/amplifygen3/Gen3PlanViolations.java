package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.amplifygen3.model.Gen3App;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What of an account does not fit a plan, by the quotas and features the AWS Amplify User Guide gives for each. The
 * messages are Floci's own.
 */
final class Gen3PlanViolations {

    /** {@code current} and {@code target} are for a limit; {@code arn} is null for one of a Region. */
    record Limit(String arn, String region, int current, int target) {
    }

    /** One of the three lists has entries. */
    record Violation(String code, String message, List<Limit> regions, List<Limit> apps, List<String> resources) {
    }

    private enum Plan {
        BASIC(25, 2, 1, 0, false),
        PRO(50, 5, 4, 7, true);

        private final int apps;
        private final int environments;
        private final int capacityUnits;
        private final int backupDays;
        private final boolean everyFeature;

        Plan(int apps, int environments, int capacityUnits, int backupDays, boolean everyFeature) {
            this.apps = apps;
            this.environments = environments;
            this.capacityUnits = capacityUnits;
            this.backupDays = backupDays;
            this.everyFeature = everyFeature;
        }
    }

    private Gen3PlanViolations() {
    }

    static List<Violation> of(String planName, List<Gen3App> apps) {
        Plan plan = Plan.valueOf(planName);
        Map<String, Integer> appsByRegion = new TreeMap<>();
        List<Limit> environments = new ArrayList<>();
        List<String> gradual = new ArrayList<>();
        List<String> network = new ArrayList<>();
        List<String> capacity = new ArrayList<>();
        List<String> retention = new ArrayList<>();
        for (Gen3App app : apps) {
            String region = AwsArnUtils.parse(app.arn()).region();
            appsByRegion.merge(region, 1, Integer::sum);
            if (app.environments().size() > plan.environments) {
                environments.add(new Limit(app.arn(), region, app.environments().size(), plan.environments));
            }
            for (Gen3Environment environment : app.environments().values()) {
                ObjectNode settings = environment.settings();
                if (!plan.everyFeature && !"ALL_AT_ONCE".equals(settings.path("GradualRolloutConfig")
                        .path("PresetConfig").path("Preset").stringValue("ALL_AT_ONCE"))) {
                    gradual.add(environment.arn());
                }
                if (!plan.everyFeature && !settings.path("NetworkConfig").isEmpty()) {
                    network.add(environment.arn());
                }
                if (settings.path("Backend").path("Database").path("MaxBackendCapacityUnits").asInt(0)
                        > plan.capacityUnits) {
                    capacity.add(environment.arn());
                }
                if (settings.path("Backend").path("Database").path("BackupRetentionDays").asInt(0)
                        > plan.backupDays) {
                    retention.add(environment.arn());
                }
            }
        }
        List<Limit> regions = new ArrayList<>();
        appsByRegion.forEach((region, count) -> {
            if (count > plan.apps) {
                regions.add(new Limit(null, region, count, plan.apps));
            }
        });
        List<Violation> found = new ArrayList<>();
        if (!regions.isEmpty()) {
            found.add(new Violation("APP_LIMIT", "More apps in a Region than the plan allows.", regions, List.of(),
                    List.of()));
        }
        if (!environments.isEmpty()) {
            found.add(new Violation("ENVIRONMENT_LIMIT", "More environments in an app than the plan allows.",
                    List.of(), environments, List.of()));
        }
        unsupported(found, "GRADUAL_DEPLOY", "The plan has no gradual deployment.", gradual);
        unsupported(found, "VPC_BINDING", "The plan has no VPC connectivity.", network);
        unsupported(found, "DATABASE_MAX_CAPACITY_LIMIT", "A database can scale further than the plan allows.",
                capacity);
        unsupported(found, "DATABASE_BACKUP_RETENTION_LIMIT", "Backups are kept longer than the plan allows.",
                retention);
        return found;
    }

    private static void unsupported(List<Violation> found, String code, String message, List<String> resources) {
        if (!resources.isEmpty()) {
            found.add(new Violation(code, message, List.of(), List.of(), resources));
        }
    }
}
