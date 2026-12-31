package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.appconfig.model.AccountSettings;
import io.floci.aws.services.appconfig.model.ResourceActivity;
import io.floci.core.storage.StorageBackend;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Refuses to delete an environment or a configuration profile a configuration was read through within the account's
 * protection period. The caller holds {@link AppConfigService}'s lock.
 */
final class DeletionProtection {

    private static final String SETTINGS_KEY = "settings";
    private static final String BYPASS = "BYPASS";
    private static final String APPLY = "APPLY";
    /** The account's own setting leaves out what was created within this time; {@code APPLY} does not. */
    private static final Duration NEWLY_CREATED = Duration.ofHours(1);

    private final StorageBackend<String, AccountSettings> settings;
    private final StorageBackend<String, ResourceActivity> activity;
    private final Clock clock;

    DeletionProtection(StorageBackend<String, AccountSettings> settings,
                       StorageBackend<String, ResourceActivity> activity, Clock clock) {
        this.settings = settings;
        this.activity = activity;
        this.clock = clock;
    }

    AccountSettings settings() {
        return settings.get(SETTINGS_KEY).orElse(AccountSettings.DEFAULT);
    }

    /** Changes the settings {@code request} holds and keeps the others. */
    AccountSettings update(JsonNode request) {
        AccountSettings current = settings();
        JsonNode protection = request.path("DeletionProtection");
        JsonNode metrics = request.path("VendedMetrics");
        AccountSettings updated = new AccountSettings(
                new AccountSettings.DeletionProtection(
                        JsonNodes.asBoolean(protection.path("Enabled"), current.deletionProtection().enabled()),
                        JsonNodes.asInt(protection.path("ProtectionPeriodInMinutes"),
                                current.deletionProtection().protectionPeriodInMinutes())),
                metrics.path("Enabled").isBoolean()
                        ? new AccountSettings.VendedMetrics(metrics.path("Enabled").booleanValue())
                        : current.vendedMetrics());
        settings.put(SETTINGS_KEY, updated);
        return updated;
    }

    void created(String resourceId) {
        activity.put(resourceId, new ResourceActivity(clock.instant().toString(), null));
    }

    void read(String resourceId) {
        String createdAt = activity.get(resourceId).map(ResourceActivity::createdAt).orElse(null);
        activity.put(resourceId, new ResourceActivity(createdAt, clock.instant().toString()));
    }

    void deleted(String resourceId) {
        activity.delete(resourceId);
    }

    /** Refuses the delete of a resource in use. {@code check} is the request's DeletionProtectionCheck, or null. */
    void requireInactive(String resourceId, String description, String check) {
        AccountSettings.DeletionProtection protection = settings().deletionProtection();
        boolean forced = APPLY.equals(check);
        if (BYPASS.equals(check) || !forced && !protection.enabled()) {
            return;
        }
        ResourceActivity seen = activity.get(resourceId).orElse(null);
        if (seen == null || seen.lastReadAt() == null || !forced && within(seen.createdAt(), NEWLY_CREATED)) {
            return;
        }
        if (within(seen.lastReadAt(), Duration.ofMinutes(protection.protectionPeriodInMinutes()))) {
            throw new AwsException("BadRequestException",
                    description + " is actively being used in your application and cannot be deleted.", 400);
        }
    }

    private boolean within(String instant, Duration period) {
        return instant != null && Instant.parse(instant).plus(period).isAfter(clock.instant());
    }
}
