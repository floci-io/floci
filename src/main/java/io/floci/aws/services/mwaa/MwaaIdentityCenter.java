package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.identitystore.model.Group;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.IdentityCenterConfiguration;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.PermissionSet;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import io.floci.aws.services.ssooidc.SsoOidcException;
import io.floci.aws.services.ssooidc.SsoOidcService;
import io.floci.aws.services.ssooidc.model.DeviceAuthorization;
import io.floci.aws.services.ssooidc.model.RegisteredClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The IAM Identity Center integration of an environment with an {@code IdentityCenterConfiguration}: what Amazon MWAA
 * asks of such an environment, and its users' sign-in through Floci's own IAM Identity Center (user guide, "Using IAM
 * Identity Center with Amazon Managed Workflows for Apache Airflow").
 */
@ApplicationScoped
public class MwaaIdentityCenter {

    private static final Logger LOG = Logger.getLogger(MwaaIdentityCenter.class);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final int[] FIRST_VERSION = {3, 3, 1};
    private static final String DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code";
    private static final String SESSION_OPTION = "aws_mwaa.session_duration_minutes";
    private static final Duration DEFAULT_SESSION = Duration.ofMinutes(720);
    /** What a Permission Set lasts without a duration of its own. */
    private static final Duration DEFAULT_PERMISSION_SET_SESSION = Duration.ofHours(1);

    private final SsoOidcService oidc;
    private final SsoAdminService ssoAdmin;
    private final IdentityStoreService identityStore;
    private final MwaaAuthorizationChecks checks;

    @Inject
    public MwaaIdentityCenter(SsoOidcService oidc, SsoAdminService ssoAdmin, IdentityStoreService identityStore,
                              MwaaAuthorizationChecks checks) {
        this.oidc = oidc;
        this.ssoAdmin = ssoAdmin;
        this.identityStore = identityStore;
        this.checks = checks;
    }

    static boolean isEnabled(Environment environment) {
        return environment.getIdentityCenterConfiguration() != null;
    }

    /**
     * Refuses IAM Identity Center on an Airflow or a web server Amazon MWAA does not offer it on, and without one of
     * its two values, which the CloudFormation schema requires.
     */
    static void check(Environment environment) {
        if (!isEnabled(environment)) {
            return;
        }
        IdentityCenterConfiguration configuration = environment.getIdentityCenterConfiguration();
        if (configuration.startUrl() == null || configuration.identityStoreId() == null) {
            throw new AwsException("ValidationException", "IdentityCenterConfiguration needs both StartUrl and "
                    + "IdentityStoreId.", 400);
        }
        int[] version = Arrays.stream(environment.getAirflowVersion().split("\\."))
                .mapToInt(Integer::parseInt).toArray();
        if (Arrays.compare(version, FIRST_VERSION) < 0) {
            throw new AwsException("ValidationException", "IAM Identity Center integration requires Apache Airflow "
                    + "3.3.1 or later; the environment's version is " + environment.getAirflowVersion() + ".", 400);
        }
        if (MwaaVpcEndpoints.PRIVATE_WEB_SERVER.equals(environment.getWebserverAccessMode())) {
            throw new AwsException("ValidationException", "IAM Identity Center integration is not supported with "
                    + "the WebserverAccessMode " + MwaaVpcEndpoints.PRIVATE_WEB_SERVER + ".", 400);
        }
    }

    /** The sign-in to {@code environment} with the configuration it has now. */
    IdentityCenterSignIn signInTo(Environment environment, String region) {
        return new SignIn(environment.getArn(), environment.getIdentityCenterConfiguration(),
                MwaaEnvironmentManager.environmentAccount(environment), region, sessionOption(environment),
                MwaaTeams.of(environment).keySet());
    }

    private static Duration sessionOption(Environment environment) {
        String minutes = environment.getAirflowConfigurationOptions() == null ? null
                : environment.getAirflowConfigurationOptions().get(SESSION_OPTION);
        if (minutes == null) {
            return DEFAULT_SESSION;
        }
        try {
            long value = Long.parseLong(minutes.strip());
            return value > 0 ? Duration.ofMinutes(value) : DEFAULT_SESSION;
        } catch (NumberFormatException e) {
            LOG.warnv("Ignoring {0} of MWAA environment {1}, which is no number of minutes: {2}", SESSION_OPTION,
                    environment.getName(), minutes);
            return DEFAULT_SESSION;
        }
    }

    private final class SignIn implements IdentityCenterSignIn {

        private final String environmentArn;
        private final IdentityCenterConfiguration configuration;
        private final String accountId;
        private final String region;
        private final Duration longestSession;
        private final Set<String> teams;
        private RegisteredClient client;

        private SignIn(String environmentArn, IdentityCenterConfiguration configuration, String accountId,
                       String region, Duration longestSession, Set<String> teams) {
            this.environmentArn = environmentArn;
            this.configuration = configuration;
            this.accountId = accountId;
            this.region = region;
            this.longestSession = longestSession;
            this.teams = teams;
        }

        @Override
        public DeviceCode start() {
            instance();
            try {
                RegisteredClient registered = client();
                DeviceAuthorization authorization = oidc.startDeviceAuthorization(requestOf(registered)
                        .put("startUrl", configuration.startUrl()));
                return new DeviceCode(authorization.deviceCode(), authorization.userCode(),
                        oidc.verificationUriComplete(authorization),
                        Instant.ofEpochSecond(authorization.expiresAtEpochSeconds()));
            } catch (SsoOidcException e) {
                LOG.warnv(e, "Could not start an IAM Identity Center sign-in: {0}", e.getMessage());
                throw unableToStart();
            }
        }

        @Override
        public Optional<User> user(DeviceCode code) {
            String userId;
            try {
                // Asked first, as a token request for a code that waits makes the next one too early.
                DeviceAuthorization authorization = oidc.requireDeviceAuthorization(code.deviceCode());
                if (!authorization.authorized()) {
                    return Optional.empty();
                }
                RegisteredClient registered = oidc.requireClient(authorization.clientId());
                userId = oidc.createToken(requestOf(registered)
                        .put("grantType", DEVICE_GRANT)
                        .put("deviceCode", code.deviceCode())).principalId();
            } catch (SsoOidcException e) {
                LOG.warnv(e, "An IAM Identity Center sign-in could not go on: {0}", e.getMessage());
                throw new SignInException(400, "An error occurred. Please restart the sign-in process.");
            }
            SsoInstance instance = instance();
            // IAM Identity Center's assignments are kept in the account of its instance.
            User user = RequestScopes.callAsService(instance.ownerAccountId(), region, () -> {
                List<Role> roles = rolesOf(userId, instance);
                Set<String> groups = groupsOf(userId, instance);
                return new User(userId, roles, groups,
                        groups.stream().filter(teams::contains).collect(Collectors.toCollection(TreeSet::new)));
            });
            if (user.roles().isEmpty()) {
                throw new SignInException(403, "Your account does not have access to this Airflow environment. "
                        + "Contact your administrator.");
            }
            return Optional.of(user);
        }

        @Override
        public Optional<String> session(User user, Role role) {
            return RequestScopes.callAsService(instance().ownerAccountId(), region,
                    () -> checks.open(environmentArn, user, role));
        }

        private List<Role> rolesOf(String userId, SsoInstance instance) {
            try {
                if (identityStore.findUser(instance.identityStoreId(), userId).isEmpty()) {
                    throw unknownUser();
                }
                return ssoAdmin.portalAssignmentsForUser(userId).stream()
                        .filter(assignment -> accountId.equals(assignment.accountId()))
                        .map(assignment -> assignment.permissionSetArn())
                        .distinct()
                        .filter(arn -> instance.instanceArn()
                                .equals(ssoAdmin.instanceForPermissionSetForPortal(arn).instanceArn()))
                        .map(ssoAdmin::permissionSetForPortal)
                        .map(permissionSet -> new Role(permissionSet.name(), permissionSet.arn(),
                                sessionOf(permissionSet)))
                        .toList();
            } catch (AwsException e) {
                LOG.warnv(e, "Could not look up an IAM Identity Center user: {0}", e.getMessage());
                throw unknownUser();
            }
        }

        /** The display names of the user's groups. */
        private Set<String> groupsOf(String userId, SsoInstance instance) {
            return identityStore.groupIdsForUser(instance.identityStoreId(), userId).stream()
                    .map(groupId -> identityStore.findGroup(instance.identityStoreId(), groupId))
                    .flatMap(Optional::stream)
                    .map(Group::displayName)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toCollection(TreeSet::new));
        }

        private Duration sessionOf(PermissionSet permissionSet) {
            Duration session = permissionSet.sessionDuration() == null ? DEFAULT_PERMISSION_SET_SESSION
                    : Duration.parse(permissionSet.sessionDuration());
            return session.compareTo(longestSession) < 0 ? session : longestSession;
        }

        /** The organization instance of the configured identity store, in the environment's Region. */
        private SsoInstance instance() {
            SsoInstance instance = ssoAdmin.instanceOfIdentityStore(configuration.identityStoreId())
                    .filter(found -> !found.accountInstance())
                    .orElseThrow(SignIn::unableToStart);
            if (!region.equals(instance.primaryRegion())) {
                throw new SignInException(502, "Could not connect to AWS IAM Identity Center. "
                        + "This is likely a temporary issue. Please try again.");
            }
            return instance;
        }

        /** The environment's client, registered at its first sign-in and again once that one is not valid any more. */
        private synchronized RegisteredClient client() {
            if (client != null) {
                try {
                    return oidc.requireClientCredentials(client.clientId(), client.clientSecret());
                } catch (SsoOidcException e) {
                    LOG.debugv("Registering a new IAM Identity Center client: {0}", e.getMessage());
                }
            }
            client = oidc.registerClient(JSON.valueToTree(Map.of("clientName", "Amazon MWAA", "clientType", "public",
                    "grantTypes", List.of(DEVICE_GRANT))));
            return client;
        }

        private static ObjectNode requestOf(RegisteredClient client) {
            return JSON.createObjectNode().put("clientId", client.clientId())
                    .put("clientSecret", client.clientSecret());
        }

        private static SignInException unableToStart() {
            return new SignInException(502, "Unable to start sign-in");
        }

        private static SignInException unknownUser() {
            return new SignInException(502, "Could not look up your user information from IAM Identity Center.");
        }
    }
}
