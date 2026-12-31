package io.floci.aws.services.account;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.account.model.MpaConfiguration;
import io.floci.aws.services.account.model.MpaConfigurationRequest;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Multi-party approval of a management account's protected actions. Floci has no approval teams, so nobody can vote:
 * every approval session a request starts is approved at once, and any team of the calling account is taken as an
 * active one.
 */
@ApplicationScoped
public class MpaConfigurationService implements Resettable {
    private static final String CONFIGURATION_KEY = "mpa";
    private static final String PUT = "PutMpaConfiguration";
    private static final String DELETE = "DeleteMpaConfiguration";
    private static final String TEAM_RESOURCE = "approval-team/";

    private final AccountAwareStorageBackend<MpaConfiguration> configurations;
    private final OrganizationsService organizationsService;
    private final Clock clock;

    @Inject
    public MpaConfigurationService(StorageFactory storageFactory, OrganizationsService organizationsService,
                                   Clock clock) {
        this.configurations = storageFactory.create("account", "account-mpa-configurations.json",
                new TypeReference<Map<String, MpaConfiguration>>() {});
        this.organizationsService = organizationsService;
        this.clock = clock;
    }

    /** Enables multi-party approval, or changes its team, and returns the request that did. */
    public synchronized MpaConfigurationRequest put(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check(PUT, request);
        requireManagementAccount(callerAccountId);
        String teamArn = AccountService.text(request, "MpaApprovalTeamArn");
        String version = AccountService.text(request, "ProtectedActionsVersion");
        MpaConfiguration current = configurationOf(callerAccountId);
        Optional<MpaConfigurationRequest> original = originalOf(current, PUT, request, teamArn, version);
        if (original.isPresent()) {
            return original.get();
        }
        if (!callerAccountId.equals(AwsArnUtils.parse(teamArn).accountId())) {
            throw AccountService.validation("MpaApprovalTeamArn must name an approval team in the calling account.");
        }
        if (teamArn.equals(current.teamArn())) {
            throw AccountService.validation("MpaApprovalTeamArn must be different from the approval team currently "
                    + "associated with the account.");
        }
        Instant now = clock.instant();
        MpaConfigurationRequest started = new MpaConfigurationRequest(PUT,
                AccountService.text(request, "ClientToken"), AccountService.text(request, "RequesterComment"),
                current.teamArn() == null ? null : newSessionArn(current.teamArn()), newSessionArn(teamArn), teamArn,
                version, now, now);
        configurations.putForAccount(callerAccountId, CONFIGURATION_KEY,
                new MpaConfiguration(current.organizationId(), teamArn, version, started));
        return started;
    }

    public MpaConfiguration get(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check("GetMpaConfiguration", request);
        requireManagementAccount(callerAccountId);
        return configurationOf(callerAccountId);
    }

    /** Removes multi-party approval, and returns the request that did. */
    public synchronized MpaConfigurationRequest delete(String callerAccountId, JsonNode request) {
        AccountRequestShapes.check(DELETE, request);
        requireManagementAccount(callerAccountId);
        MpaConfiguration current = configurationOf(callerAccountId);
        Optional<MpaConfigurationRequest> original = originalOf(current, DELETE, request, null, null);
        if (original.isPresent()) {
            return original.get();
        }
        if (current.teamArn() == null) {
            throw conflict("Multi-party approval isn't enabled for the account, so there is no approval team to "
                    + "remove.");
        }
        Instant now = clock.instant();
        MpaConfigurationRequest started = new MpaConfigurationRequest(DELETE,
                AccountService.text(request, "ClientToken"), AccountService.text(request, "RequesterComment"),
                newSessionArn(current.teamArn()), null, null, null, now, now);
        configurations.putForAccount(callerAccountId, CONFIGURATION_KEY,
                new MpaConfiguration(current.organizationId(), null, null, started));
        return started;
    }

    /** A new approval session of the team protecting {@code accountId}, or empty when it is not protected. */
    Optional<String> startSession(String accountId) {
        return Optional.ofNullable(configurationOf(accountId).teamArn()).map(MpaConfigurationService::newSessionArn);
    }

    /** Refuses a primary email request on the caller itself, which only a protected management account can make. */
    void requireProtected(String callerAccountId) {
        if (configurationOf(callerAccountId).teamArn() == null) {
            throw accessDenied("Omitting AccountId is supported only for the management account of an organization "
                    + "that has multi-party approval enabled.");
        }
    }

    /**
     * The last request when {@code request} repeats it, "with the same client token and the same parameters", and
     * empty when it is a new one.
     */
    private static Optional<MpaConfigurationRequest> originalOf(MpaConfiguration current, String operation,
                                                                JsonNode request, String teamArn, String version) {
        MpaConfigurationRequest last = current.request();
        String clientToken = AccountService.text(request, "ClientToken");
        if (last == null || clientToken == null || !clientToken.equals(last.clientToken())) {
            return Optional.empty();
        }
        if (!operation.equals(last.operation()) || !Objects.equals(teamArn, last.requestedTeamArn())
                || !Objects.equals(version, last.requestedVersion())
                || !Objects.equals(AccountService.text(request, "RequesterComment"), last.requesterComment())) {
            throw conflict("The ClientToken was already used with different parameters.");
        }
        return Optional.of(last);
    }

    /** The configuration of the organization {@code accountId} manages, or an empty one. */
    private MpaConfiguration configurationOf(String accountId) {
        return managedOrganization(accountId).map(Organization::getId)
                .map(organizationId -> configurations.getForAccount(accountId, CONFIGURATION_KEY)
                        .filter(configuration -> organizationId.equals(configuration.organizationId()))
                        .orElseGet(() -> new MpaConfiguration(organizationId, null, null, null)))
                .orElseGet(() -> new MpaConfiguration(null, null, null, null));
    }

    private static String newSessionArn(String teamArn) {
        AwsArnUtils.Arn team = AwsArnUtils.parse(teamArn);
        return new AwsArnUtils.Arn(team.partition(), team.service(), team.region(), team.accountId(),
                "session/" + team.resource().substring(TEAM_RESOURCE.length()) + "/" + UUID.randomUUID()).toString();
    }

    private void requireManagementAccount(String callerAccountId) {
        if (managedOrganization(callerAccountId).isEmpty()) {
            throw accessDenied("The calling account is not the management account of an organization.");
        }
    }

    private Optional<Organization> managedOrganization(String accountId) {
        return organizationsService.findOrganization(accountId)
                .filter(organization -> accountId.equals(organization.getMasterAccountId()));
    }

    private static AwsException accessDenied(String message) {
        return new AwsException("AccessDeniedException", message, 403);
    }

    private static AwsException conflict(String message) {
        return new AwsException("ConflictException", message, 409);
    }

    @Override
    public void clear() {
        configurations.clear();
    }
}
