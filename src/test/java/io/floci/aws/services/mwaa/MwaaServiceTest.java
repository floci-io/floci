package io.floci.aws.services.mwaa;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.mwaa.model.CreateEnvironmentRequest;
import io.floci.aws.services.mwaa.model.DagFile;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.EnvironmentRuntime;
import io.floci.aws.services.mwaa.model.EnvironmentStatus;
import io.floci.aws.services.mwaa.model.IdentityCenterConfiguration;
import io.floci.aws.services.mwaa.model.InvokeRestApiRequest;
import io.floci.aws.services.mwaa.model.LoggingConfiguration;
import io.floci.aws.services.mwaa.model.ModuleLoggingConfiguration;
import io.floci.aws.services.mwaa.model.NetworkConfiguration;
import io.floci.aws.services.mwaa.model.TeamConfig;
import io.floci.aws.services.mwaa.model.UpdateEnvironmentRequest;
import io.floci.aws.services.mwaa.model.UpdateTeamsInput;
import io.floci.aws.services.mwaa.proxy.AirflowRestResponse;
import io.floci.aws.services.mwaa.proxy.AirflowUser;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn;
import io.floci.aws.services.mwaa.proxy.MwaaProxyManager;
import io.floci.aws.services.mwaa.proxy.MwaaWebProxy;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MwaaServiceTest {

    private MwaaService mwaaService;
    private final MwaaEventPublisher events = Mockito.mock(MwaaEventPublisher.class);
    private final MwaaKmsKey kmsKeys = Mockito.mock(MwaaKmsKey.class);
    private final MwaaVpcEndpoints vpcEndpoints = Mockito.mock(MwaaVpcEndpoints.class);
    private final MwaaIdentityCenter identityCenter = Mockito.mock(MwaaIdentityCenter.class);
    private final List<EnvironmentStatus> sentStatuses = new CopyOnWriteArrayList<>();
    private MutableClock clock;
    private AccountAwareStorageBackend<Environment> environmentStorage;
    private String currentAccount;
    private String currentRegion;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                if (!"mwaa-environments.json".equals(fileName)) {
                    return AccountAwareStorageBackend.inMemory("000000000000");
                }
                environmentStorage = AccountAwareStorageBackend.<Environment>inMemory("000000000000");
                return (AccountAwareStorageBackend<V>) (AccountAwareStorageBackend<?>) environmentStorage;
            }
        };

        EmulatorConfig config = testConfig();
        currentAccount = "000000000000";
        currentRegion = "us-east-1";
        RegionResolver regionResolver = Mockito.spy(new RegionResolver("us-east-1", "000000000000"));
        Mockito.doAnswer(invocation -> currentAccount).when(regionResolver).getAccountId();
        Mockito.doAnswer(invocation -> currentRegion).when(regionResolver).getRegion();
        S3Service s3Service = Mockito.mock(S3Service.class);
        clock = new MutableClock();
        Mockito.doAnswer(call -> sentStatuses.add(call.getArgument(1))).when(events)
                .statusChanged(any(), any(), any(), any());
        mwaaService = new MwaaService(storageFactory, config, regionResolver, null, null, null, s3Service,
                Mockito.mock(MwaaLogShipper.class), events, kmsKeys, vpcEndpoints, identityCenter, Runnable::run,
                clock);
    }

    @Test
    void sameNameEnvironmentsAreIsolatedByAccountAndRegion() {
        currentAccount = "111111111111";
        currentRegion = "us-east-1";
        Environment eastEnvironment = mwaaService.createEnvironment("shared-name",
                createRequest("arn:aws:s3:::east-bucket", "dags"));

        currentAccount = "222222222222";
        currentRegion = "eu-west-1";
        Environment westEnvironment = mwaaService.createEnvironment("shared-name",
                createRequest("arn:aws:s3:::west-bucket", "dags"));

        assertNotEquals(eastEnvironment.getArn(), westEnvironment.getArn());
        assertEquals(westEnvironment.getArn(), mwaaService.getEnvironment("shared-name").getArn());
        assertEquals(List.of("shared-name"), mwaaService.listEnvironments());

        currentAccount = "111111111111";
        currentRegion = "us-east-1";
        assertEquals(eastEnvironment.getArn(), mwaaService.getEnvironment("shared-name").getArn());
        assertEquals(List.of("shared-name"), mwaaService.listEnvironments());
    }

    @Test
    void deletingOneScopedEnvironmentDoesNotDeleteAnotherWithTheSameName() {
        currentAccount = "111111111111";
        currentRegion = "us-east-1";
        Environment eastEnvironment = mwaaService.createEnvironment("shared-name",
                createRequest("arn:aws:s3:::east-bucket", "dags"));

        currentAccount = "222222222222";
        currentRegion = "eu-west-1";
        mwaaService.createEnvironment("shared-name", createRequest("arn:aws:s3:::west-bucket", "dags"));
        mwaaService.deleteEnvironment("shared-name");

        currentAccount = "111111111111";
        currentRegion = "us-east-1";
        assertEquals(eastEnvironment.getArn(), mwaaService.getEnvironment("shared-name").getArn());
    }

    @Test
    void storedTagsAreReadOnlyAtTheArnMwaaMadeTheEnvironmentAt() {
        currentAccount = "111111111111";
        currentRegion = "us-east-1";
        CreateEnvironmentRequest request = createRequest("arn:aws:s3:::east-bucket", "dags");
        request.setTags(Map.of("team", "data"));
        String arn = mwaaService.createEnvironment("tagged", request).getArn();

        assertEquals(Map.of("team", "data"), mwaaService.storedTags(arn));
        assertEquals(Map.of(), mwaaService.storedTags(arn.replace("arn:aws:", "arn:aws-cn:")));
        assertEquals(Map.of(), mwaaService.storedTags(arn.replace(":us-east-1:", ":eu-west-1:")));
        assertEquals(Map.of(), mwaaService.storedTags(arn.replace(":111111111111:", ":222222222222:")));
    }

    @Test
    void cliTokensAreIsolatedForSameNameEnvironments() {
        currentAccount = "111111111111";
        currentRegion = "us-east-1";
        Environment eastEnvironment = mwaaService.createEnvironment("shared-name",
                createRequest("arn:aws:s3:::east-bucket", "dags"));
        String eastToken = (String) mwaaService.createCliToken("shared-name").get("CliToken");

        currentAccount = "222222222222";
        currentRegion = "eu-west-1";
        Environment westEnvironment = mwaaService.createEnvironment("shared-name",
                createRequest("arn:aws:s3:::west-bucket", "dags"));
        String westToken = (String) mwaaService.createCliToken("shared-name").get("CliToken");

        assertTrue(mwaaService.isValidCliToken(mwaaService.environmentIdentity(westEnvironment), westToken));
        assertFalse(mwaaService.isValidCliToken(mwaaService.environmentIdentity(westEnvironment), eastToken));
        assertTrue(mwaaService.isValidCliToken(mwaaService.environmentIdentity(eastEnvironment), eastToken));
        assertFalse(mwaaService.isValidCliToken(mwaaService.environmentIdentity(eastEnvironment), westToken));
    }

    @Test
    void legacyEnvironmentIsMigratedOnlyWhenItsAccountAndRegionMatch() {
        Environment legacy = new Environment();
        legacy.setName("legacy-env");
        legacy.setArn("arn:aws:airflow:us-east-1:111111111111:environment/legacy-env");
        environmentStorage.putForAccount("111111111111", "legacy-env", legacy);

        currentAccount = "111111111111";
        currentRegion = "us-east-1";
        assertEquals(legacy, mwaaService.getEnvironment("legacy-env"));

        Environment wrongRegion = new Environment();
        wrongRegion.setName("foreign-env");
        wrongRegion.setArn("arn:aws:airflow:eu-west-1:222222222222:environment/foreign-env");
        environmentStorage.putForAccount("222222222222", "foreign-env", wrongRegion);

        currentAccount = "222222222222";
        currentRegion = "us-east-1";
        assertThrows(AwsException.class, () -> mwaaService.getEnvironment("foreign-env"));
    }

    @Test
    void listMigratesMatchingLegacyEnvironmentAndRemovesTheOldKey() {
        Environment legacy = new Environment();
        legacy.setName("legacy-list-env");
        legacy.setArn("arn:aws:airflow:us-east-1:111111111111:environment/legacy-list-env");
        environmentStorage.putForAccount("111111111111", "legacy-list-env", legacy);

        currentAccount = "111111111111";
        currentRegion = "us-east-1";

        assertEquals(List.of("legacy-list-env"), mwaaService.listEnvironments());
        assertTrue(environmentStorage.getForAccount("111111111111", "legacy-list-env").isEmpty());
        assertTrue(environmentStorage.getForAccount("111111111111", "us-east-1/legacy-list-env").isPresent());
    }

    @Test
    void promotionDoesNotLeaveASecondLegacyEnvironmentEntry() {
        Environment legacy = new Environment();
        legacy.setName("promoted-env");
        legacy.setArn("arn:aws:airflow:us-east-1:111111111111:environment/promoted-env");
        legacy.setStatus(EnvironmentStatus.CREATING);
        environmentStorage.putForAccount("111111111111", "promoted-env", legacy);

        currentAccount = "111111111111";
        currentRegion = "us-east-1";
        legacy.setStatus(EnvironmentStatus.AVAILABLE);
        mwaaService.putEnvironment(legacy);

        assertEquals(List.of("promoted-env"), mwaaService.listEnvironments());
        assertTrue(environmentStorage.getForAccount("111111111111", "promoted-env").isEmpty());
    }

    private EmulatorConfig testConfig() {
        return testConfig(List.of("2.10.5", "2.9.3", "2.8.4"));
    }

    private EmulatorConfig testConfig(List<String> supportedVersions) {
        EmulatorConfig.MwaaServiceConfig mwaaConfig = proxy(EmulatorConfig.MwaaServiceConfig.class,
                (proxy, method, args) -> switch (method.getName()) {
                    case "enabled", "mock" -> true;
                    case "supportedVersions" -> supportedVersions;
                    case "defaultVersion" -> "2.10.5";
                    case "proxyBasePort" -> 8700;
                    case "proxyMaxPort" -> 8799;
                    case "dagSyncIntervalSeconds" -> 30;
                    default -> defaultValue(method);
                });
        EmulatorConfig.ServicesConfig servicesConfig = proxy(EmulatorConfig.ServicesConfig.class,
                (proxy, method, args) -> switch (method.getName()) {
                    case "mwaa" -> mwaaConfig;
                    default -> defaultValue(method);
                });
        EmulatorConfig.TlsConfig tlsConfig = proxy(EmulatorConfig.TlsConfig.class,
                (proxy, method, args) -> defaultValue(method));
        return proxy(EmulatorConfig.class, (proxy, method, args) -> switch (method.getName()) {
            case "services" -> servicesConfig;
            case "tls" -> tlsConfig;
            case "defaultRegion" -> "us-east-1";
            case "defaultAccountId" -> "000000000000";
            case "hostname" -> Optional.empty();
            default -> defaultValue(method);
        });
    }

    @SuppressWarnings("unchecked")
    private <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "toString" -> type.getSimpleName() + "TestProxy";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> method.invoke(this, args);
                };
            }
            return handler.invoke(proxy, method, args);
        });
    }

    private Object defaultValue(Method method) {
        Class<?> returnType = method.getReturnType();
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        if (returnType == Optional.class) {
            return Optional.empty();
        }
        if (returnType == String.class) {
            return "";
        }
        if (returnType == List.class) {
            return List.of();
        }
        return null;
    }

    private CreateEnvironmentRequest createRequest(String bucketArn, String dagPath) {
        CreateEnvironmentRequest request = new CreateEnvironmentRequest();
        request.setExecutionRoleArn("arn:aws:iam::000000000000:role/mwaa-execution-role");
        request.setSourceBucketArn(bucketArn);
        request.setDagS3Path(dagPath);
        NetworkConfiguration network = new NetworkConfiguration();
        network.setSubnetIds(List.of("subnet-1", "subnet-2"));
        network.setSecurityGroupIds(List.of("sg-1"));
        request.setNetworkConfiguration(network);
        return request;
    }

    private CreateEnvironmentRequest identityCenterRequest(String airflowVersion, String webserverAccessMode) {
        CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
        request.setAirflowVersion(airflowVersion);
        request.setWebserverAccessMode(webserverAccessMode);
        request.setIdentityCenterConfiguration(
                new IdentityCenterConfiguration("https://example.awsapps.com/start", "d-1234567890"));
        return request;
    }

    @Test
    void identityCenterNeedsAirflow331AndAWebServerThatIsNotPrivate() {
        MwaaService service = serviceSupporting(List.of("3.2.2", "3.3.0", "3.3.1", "3.10.0"));
        for (String version : List.of("3.2.2", "3.3.0")) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.createEnvironment("sso-old", identityCenterRequest(version, null)));
            assertEquals("ValidationException", error.getErrorCode());
            assertTrue(error.getMessage().contains("3.3.1"), error.getMessage());
        }
        AwsException refusedPrivate = assertThrows(AwsException.class,
                () -> service.createEnvironment("sso-private", identityCenterRequest("3.3.1", "PRIVATE_ONLY")));
        assertEquals("ValidationException", refusedPrivate.getErrorCode());
        assertTrue(service.listEnvironments().isEmpty());

        service.createEnvironment("sso-later", identityCenterRequest("3.10.0", "PUBLIC_AND_PRIVATE"));
        assertEquals("d-1234567890",
                service.getEnvironment("sso-later").getIdentityCenterConfiguration().identityStoreId());
    }

    private CreateEnvironmentRequest teamsRequest(Map<String, TeamConfig> teams) {
        CreateEnvironmentRequest request = identityCenterRequest("3.3.1", null);
        request.setTeams(teams);
        return request;
    }

    private static UpdateEnvironmentRequest teamsUpdate(Map<String, TeamConfig> addOrUpdate, List<String> remove) {
        UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
        request.setTeams(new UpdateTeamsInput(addOrUpdate, remove));
        return request;
    }

    @Test
    void teamsNeedIdentityCenterAndFoldersThatDoNotOverlap() {
        MwaaService service = serviceSupporting(List.of("3.3.1"));
        CreateEnvironmentRequest withoutIdentityCenter = teamsRequest(
                Map.of("team-a", new TeamConfig("arn:aws:s3:::my-bucket", "teams/team-a/")));
        withoutIdentityCenter.setIdentityCenterConfiguration(null);
        assertEquals("Teams require Identity Center to be configured.", assertThrows(AwsException.class,
                () -> service.createEnvironment("teams-env", withoutIdentityCenter)).getMessage());

        // The environment's own folder is "dags", whose prefix the trailing slash of the guide's example would end.
        for (String path : List.of("dags/team-a/", "dags", "dags-team-a/", "", "teams/team-b/a/", "teams/")) {
            CreateEnvironmentRequest overlapping = teamsRequest(Map.of(
                    "team-a", new TeamConfig("arn:aws:s3:::my-bucket", path),
                    "team-b", new TeamConfig("arn:aws:s3:::my-bucket", "teams/team-b/")));
            assertEquals("ValidationException", assertThrows(AwsException.class,
                    () -> service.createEnvironment("teams-env", overlapping), path).getErrorCode());
        }
        assertTrue(service.listEnvironments().isEmpty());

        CreateEnvironmentRequest apart = teamsRequest(Map.of(
                "team-a", new TeamConfig("arn:aws:s3:::my-bucket", "dags-team-a/"),
                "team-b", new TeamConfig("arn:aws:s3:::other-bucket", "dags/")));
        apart.setDagS3Path("dags/");
        assertEquals(2, service.createEnvironment("teams-env", apart).getTeams().size());
    }

    @Test
    void anUpdateAddsChangesAndRemovesTheTeamsItNames() {
        MwaaService service = serviceSupporting(List.of("3.3.1"));
        TeamConfig folder = new TeamConfig("arn:aws:s3:::my-bucket", "teams/a/");
        TeamConfig other = new TeamConfig("arn:aws:s3:::my-bucket", "teams/b/");
        service.createEnvironment("teams-env", teamsRequest(Map.of("kept", folder, "gone", other)));

        service.updateEnvironment("teams-env", teamsUpdate(Map.of("new", other), List.of("gone")));
        assertEquals(Map.of("kept", folder, "new", other), service.getEnvironment("teams-env").getTeams());

        assertThrows(AwsException.class, () -> service.updateEnvironment("teams-env",
                teamsUpdate(Map.of("kept", folder), List.of("kept"))));
        UpdateEnvironmentRequest intoATeam = new UpdateEnvironmentRequest();
        intoATeam.setDagS3Path("teams/a/shared/");
        assertThrows(AwsException.class, () -> service.updateEnvironment("teams-env", intoATeam));
        Map<String, TeamConfig> nineteen = new HashMap<>();
        for (int i = 10; i < 29; i++) {
            nineteen.put("team-" + i, new TeamConfig("arn:aws:s3:::my-bucket", "more/" + i + "/"));
        }
        assertThrows(AwsException.class, () -> service.updateEnvironment("teams-env", teamsUpdate(nineteen, null)));
        assertEquals(Map.of("kept", folder, "new", other), service.getEnvironment("teams-env").getTeams());

        service.updateEnvironment("teams-env", teamsUpdate(null, List.of("kept", "new")));
        assertNull(service.getEnvironment("teams-env").getTeams());
    }

    @Test
    void identityCenterNeedsBothItsValues() {
        MwaaService service = serviceSupporting(List.of("3.3.1"));
        CreateEnvironmentRequest withoutBoth = identityCenterRequest("3.3.1", null);
        withoutBoth.setIdentityCenterConfiguration(null);
        service.createEnvironment("sso-later", withoutBoth);
        for (IdentityCenterConfiguration incomplete : List.of(new IdentityCenterConfiguration(null, null),
                new IdentityCenterConfiguration("https://example.awsapps.com/start", null),
                new IdentityCenterConfiguration(null, "d-1234567890"))) {
            CreateEnvironmentRequest create = identityCenterRequest("3.3.1", null);
            create.setIdentityCenterConfiguration(incomplete);
            UpdateEnvironmentRequest update = new UpdateEnvironmentRequest();
            update.setIdentityCenterConfiguration(incomplete);

            assertEquals("ValidationException", assertThrows(AwsException.class,
                    () -> service.createEnvironment("sso-incomplete", create)).getErrorCode());
            assertEquals("ValidationException", assertThrows(AwsException.class,
                    () -> service.updateEnvironment("sso-later", update)).getErrorCode());
        }
        assertEquals(List.of("sso-later"), service.listEnvironments());
        assertNull(service.getEnvironment("sso-later").getIdentityCenterConfiguration());
    }

    @Test
    void anUpdateCorrectsIdentityCenterButNeverTurnsItOff() {
        MwaaService service = serviceSupporting(List.of("3.2.2", "3.3.1"));
        service.createEnvironment("sso-env", identityCenterRequest("3.3.1", null));

        UpdateEnvironmentRequest otherStore = new UpdateEnvironmentRequest();
        otherStore.setIdentityCenterConfiguration(new IdentityCenterConfiguration(null, "d-0987654321"));
        service.updateEnvironment("sso-env", otherStore);
        UpdateEnvironmentRequest nothing = new UpdateEnvironmentRequest();
        nothing.setIdentityCenterConfiguration(new IdentityCenterConfiguration(null, null));
        service.updateEnvironment("sso-env", nothing);
        UpdateEnvironmentRequest older = new UpdateEnvironmentRequest();
        older.setAirflowVersion("3.2.2");
        UpdateEnvironmentRequest privateOnly = new UpdateEnvironmentRequest();
        privateOnly.setWebserverAccessMode("PRIVATE_ONLY");

        assertThrows(AwsException.class, () -> service.updateEnvironment("sso-env", older));
        assertThrows(AwsException.class, () -> service.updateEnvironment("sso-env", privateOnly));
        Environment kept = service.getEnvironment("sso-env");
        assertEquals(new IdentityCenterConfiguration("https://example.awsapps.com/start", "d-0987654321"),
                kept.getIdentityCenterConfiguration());
        assertEquals("3.3.1", kept.getAirflowVersion());
        assertEquals("PUBLIC_ONLY", kept.getWebserverAccessMode());
    }

    private CreateEnvironmentRequest customerEndpointsRequest(String webserverAccessMode) {
        CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
        request.setEndpointManagement("CUSTOMER");
        request.setWebserverAccessMode(webserverAccessMode);
        return request;
    }

    @Test
    void anEnvironmentIsPendingUntilItsCustomerCreatesItsEndpoints() {
        Environment environment = mwaaService.createEnvironment("endpoints-env", customerEndpointsRequest(null));
        assertEquals("CUSTOMER", environment.getEndpointManagement());
        assertNotNull(environment.getDatabaseVpcEndpointService());
        String url = environment.getWebserverUrl();
        assertNotNull(url);

        mwaaService.checkReadiness(environment);
        assertEquals(EnvironmentStatus.PENDING, mwaaService.getEnvironment("endpoints-env").getStatus());

        when(vpcEndpoints.areCreated(environment, "us-east-1")).thenReturn(true);
        mwaaService.checkReadiness(environment);

        assertEquals(EnvironmentStatus.AVAILABLE, mwaaService.getEnvironment("endpoints-env").getStatus());
        assertEquals(url, environment.getWebserverUrl());
        assertEquals(List.of(EnvironmentStatus.CREATING, EnvironmentStatus.PENDING, EnvironmentStatus.CREATING,
                EnvironmentStatus.AVAILABLE), sentStatuses);
    }

    @Test
    void anEnvironmentAmazonMwaaCreatesTheEndpointsOfIsNotPending() {
        Environment environment = mwaaService.createEnvironment("service-env",
                createRequest("arn:aws:s3:::my-bucket", "dags"));

        assertEquals("SERVICE", environment.getEndpointManagement());
        assertNull(environment.getDatabaseVpcEndpointService());
        assertEquals(EnvironmentStatus.AVAILABLE, environment.getStatus());
    }

    @Test
    void anEnvironmentWithoutItsEndpointsFailsAfter72Hours() {
        when(kmsKeys.attachGrants(any())).thenReturn(List.of("grant-1"));
        Environment environment = mwaaService.createEnvironment("late-env", customerEndpointsRequest(null));

        clock.advance(Duration.ofHours(71));
        mwaaService.checkReadiness(environment);
        assertEquals(EnvironmentStatus.PENDING, environment.getStatus());

        // Created too late, before the poller has looked again.
        when(vpcEndpoints.areCreated(any(), any())).thenReturn(true);
        clock.advance(Duration.ofHours(1));
        mwaaService.checkReadiness(environment);
        assertEquals(EnvironmentStatus.CREATE_FAILED, mwaaService.getEnvironment("late-env").getStatus());
        verify(kmsKeys).retireGrants(environment, List.of("grant-1"));
    }

    @Test
    void anEnvironmentThatCannotBeCheckedHoldsUpNoOther() {
        Environment first = mwaaService.createEnvironment("a-first-env", customerEndpointsRequest(null));
        Environment other = mwaaService.createEnvironment("b-other-env", customerEndpointsRequest(null));
        Environment last = mwaaService.createEnvironment("c-last-env", customerEndpointsRequest(null));
        when(vpcEndpoints.areCreated(any(), any())).thenReturn(true);
        when(vpcEndpoints.areCreated(eq(other), any())).thenThrow(new IllegalStateException("no answer"));

        mwaaService.checkReadinessOfAll();

        assertEquals(EnvironmentStatus.AVAILABLE, first.getStatus());
        assertEquals(EnvironmentStatus.PENDING, other.getStatus());
        assertEquals(EnvironmentStatus.AVAILABLE, last.getStatus());
    }

    @Test
    void anUpdateToAPrivateWebServerGivesItAnEndpointService() {
        Environment environment = mwaaService.createEnvironment("private-env", customerEndpointsRequest(null));
        assertNull(environment.getWebserverVpcEndpointService());
        UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
        request.setWebserverAccessMode("PRIVATE_ONLY");

        assertNotNull(mwaaService.updateEnvironment("private-env", request).getWebserverVpcEndpointService());

        request.setWebserverAccessMode("PUBLIC_ONLY");
        assertNull(mwaaService.updateEnvironment("private-env", request).getWebserverVpcEndpointService());
    }

    @Test
    void anUpdateChangesAnEnvironmentsSecurityGroupsButNotItsSubnets() {
        mwaaService.createEnvironment("network-env", createRequest("arn:aws:s3:::my-bucket", "dags"));
        NetworkConfiguration requested = new NetworkConfiguration();
        requested.setSubnetIds(List.of("subnet-9"));
        requested.setSecurityGroupIds(List.of("sg-2"));
        UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
        request.setNetworkConfiguration(requested);

        Environment updated = mwaaService.updateEnvironment("network-env", request);

        assertEquals(List.of("subnet-1", "subnet-2"), updated.getNetworkConfiguration().getSubnetIds());
        assertEquals(List.of("sg-2"), updated.getNetworkConfiguration().getSecurityGroupIds());
    }

    @Test
    void aSubnetAnEnvironmentUsesCannotBeDeletedUntilTheEnvironmentIsGone() {
        mwaaService.createEnvironment("subnet-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

        assertTrue(mwaaService.hasSubnetDependency("us-east-1", "subnet-2"));
        assertFalse(mwaaService.hasSubnetDependency("us-east-1", "subnet-3"));
        assertFalse(mwaaService.hasSubnetDependency("eu-west-1", "subnet-2"));
        mwaaService.deleteEnvironment("subnet-env");
        assertFalse(mwaaService.hasSubnetDependency("us-east-1", "subnet-2"));
    }

    @Test
    void createEnvironment() {
        Environment environment = mwaaService.createEnvironment("test-env",
                createRequest("arn:aws:s3:::my-bucket", "dags"));

        assertNotNull(environment);
        assertEquals("test-env", environment.getName());
        assertEquals(EnvironmentStatus.AVAILABLE, environment.getStatus());
        assertTrue(environment.getArn().contains("airflow"));
        assertTrue(environment.getArn().contains("environment/test-env"));
        assertEquals("2.10.5", environment.getAirflowVersion());
        assertNotNull(environment.getWebserverUrl());
        assertNotNull(environment.getCreatedAt());
    }

    @Test
    void createEnvironmentDuplicateFails() {
        mwaaService.createEnvironment("dup-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

        AwsException ex = assertThrows(AwsException.class,
                () -> mwaaService.createEnvironment("dup-env", createRequest("arn:aws:s3:::my-bucket", "dags")));
        assertEquals(400, ex.getHttpStatus());
        // CreateEnvironment's botocore model declares no "already exists" shape.
        assertEquals("ValidationException", ex.getErrorCode());
    }

    @Test
    void createEnvironmentWithUnsupportedVersionFails() {
        CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
        request.setAirflowVersion("1.10.15");

        AwsException ex = assertThrows(AwsException.class,
                () -> mwaaService.createEnvironment("bad-version-env", request));
        assertEquals(400, ex.getHttpStatus());
        assertEquals("ValidationException", ex.getErrorCode());
    }

    @Test
    void aDefaultVersionTheConfiguredListLeavesOutGivesWayToTheLatestListed() {
        // The default is 2.10.5; "latest" is no version, and 2.10.3 is later than 2.9.3 by number, not by text.
        MwaaService service = serviceSupporting(List.of("2.9.3", "2.10.3", "2.8.4", "latest"));

        assertEquals("2.10.3", service.createEnvironment("default-version-env",
                createRequest("arn:aws:s3:::my-bucket", "dags")).getAirflowVersion());
    }

    @Test
    void createEnvironmentRejectsAMalformedConfiguredVersionInsteadOfCrashing() {
        // supported-versions is operator-configurable, so a stray non-numeric entry like "latest"
        // must be rejected as a clean ValidationException here, not reach
        // MwaaEnvironmentManager.pythonTagFor and surface as an internal NumberFormatException
        // well after Postgres has already been created for the environment.
        MwaaService misconfiguredService = serviceSupporting(List.of("2.10.5", "latest"));

        CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
        request.setAirflowVersion("latest");

        AwsException ex = assertThrows(AwsException.class,
                () -> misconfiguredService.createEnvironment("latest-version-env", request));
        assertEquals(400, ex.getHttpStatus());
        assertEquals("ValidationException", ex.getErrorCode());
    }

    private MwaaService serviceSupporting(List<String> supportedVersions) {
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public synchronized <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return AccountAwareStorageBackend.inMemory("000000000000");
            }
        };
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        S3Service s3Service = Mockito.mock(S3Service.class);
        return new MwaaService(storageFactory, testConfig(supportedVersions), regionResolver, null, null, null,
                s3Service, Mockito.mock(MwaaLogShipper.class), events, kmsKeys, vpcEndpoints, identityCenter);
    }

    @Test
    void createEnvironmentWithSupportedVersionRoundTrips() {
        CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
        request.setAirflowVersion("2.9.3");

        Environment environment = mwaaService.createEnvironment("versioned-env", request);
        assertEquals("2.9.3", environment.getAirflowVersion());
    }

    @Test
    void createEnvironmentWithValidAirflowConfigurationOptionsRoundTrips() {
        CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
        request.setAirflowConfigurationOptions(Map.of("core.dags_are_paused_at_creation", "false"));

        Environment environment = mwaaService.createEnvironment("config-options-env", request);
        assertEquals(Map.of("core.dags_are_paused_at_creation", "false"),
                environment.getAirflowConfigurationOptions());
    }

    @Test
    void aMicroEnvironmentDefaultsToOneSchedulerAndWebServerAndAnyOtherToTwo() {
        CreateEnvironmentRequest micro = createRequest("arn:aws:s3:::my-bucket", "dags");
        micro.setEnvironmentClass("mw1.micro");

        Environment one = mwaaService.createEnvironment("micro-env", micro);
        Environment two = mwaaService.createEnvironment("small-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

        assertEquals(List.of(1, 1, 1), serverCounts(one));
        assertEquals(List.of(2, 2, 2), serverCounts(two));
    }

    private static List<Integer> serverCounts(Environment environment) {
        return List.of(environment.getSchedulers(), environment.getMinWebservers(), environment.getMaxWebservers());
    }

    @Test
    void aChangeToOrFromMicroGivesTheCountsTheRequestOmitsTheNewClassDefaults() {
        CreateEnvironmentRequest micro = createRequest("arn:aws:s3:::my-bucket", "dags");
        micro.setEnvironmentClass("mw1.micro");
        mwaaService.createEnvironment("resized-env", micro);

        UpdateEnvironmentRequest toSmall = new UpdateEnvironmentRequest();
        toSmall.setEnvironmentClass("mw1.small");
        toSmall.setMaxWebservers(4);
        assertEquals(List.of(2, 2, 4), serverCounts(mwaaService.updateEnvironment("resized-env", toSmall)));

        UpdateEnvironmentRequest toMedium = new UpdateEnvironmentRequest();
        toMedium.setEnvironmentClass("mw1.medium");
        assertEquals(List.of(2, 2, 4), serverCounts(mwaaService.updateEnvironment("resized-env", toMedium)));

        UpdateEnvironmentRequest toMicro = new UpdateEnvironmentRequest();
        toMicro.setEnvironmentClass("mw1.micro");
        assertEquals(List.of(1, 1, 1), serverCounts(mwaaService.updateEnvironment("resized-env", toMicro)));
    }

    @Test
    void aMinimumOfWebServersAboveTheMaximumIsRefused() {
        CreateEnvironmentRequest crossed = createRequest("arn:aws:s3:::my-bucket", "dags");
        crossed.setMinWebservers(5);
        crossed.setMaxWebservers(2);
        AwsException create = assertThrows(AwsException.class,
                () -> mwaaService.createEnvironment("crossed-env", crossed));
        mwaaService.createEnvironment("uncrossed-env", createRequest("arn:aws:s3:::my-bucket", "dags"));
        UpdateEnvironmentRequest aboveStored = new UpdateEnvironmentRequest();
        aboveStored.setMinWebservers(3);
        AwsException update = assertThrows(AwsException.class,
                () -> mwaaService.updateEnvironment("uncrossed-env", aboveStored));

        assertEquals("ValidationException", create.getErrorCode());
        assertEquals("ValidationException", update.getErrorCode());
        assertEquals(List.of(2, 2, 2), serverCounts(mwaaService.getEnvironment("uncrossed-env")));
    }

    @Test
    void anEnvironmentStoredWithoutWebServerCountsHasTheDefaults() {
        Environment stored = mwaaService.createEnvironment("older-env",
                createRequest("arn:aws:s3:::my-bucket", "dags"));
        stored.setSchedulers(4);
        stored.setMinWebservers(null);
        stored.setMaxWebservers(null);

        assertEquals(List.of(4, 2, 2), serverCounts(mwaaService.getEnvironment("older-env")));
    }

    @Test
    void aServerCountOutsideTwoToFiveIsRefusedAndChangesNothing() {
        CreateEnvironmentRequest tooMany = createRequest("arn:aws:s3:::my-bucket", "dags");
        tooMany.setMaxWebservers(6);
        AwsException create = assertThrows(AwsException.class,
                () -> mwaaService.createEnvironment("too-many-env", tooMany));
        mwaaService.createEnvironment("counts-env", createRequest("arn:aws:s3:::my-bucket", "dags"));
        UpdateEnvironmentRequest tooFew = new UpdateEnvironmentRequest();
        tooFew.setMaxWorkers(7);
        tooFew.setMinWebservers(1);
        AwsException update = assertThrows(AwsException.class,
                () -> mwaaService.updateEnvironment("counts-env", tooFew));

        assertEquals("ValidationException", create.getErrorCode());
        assertTrue(create.getMessage().startsWith("MaxWebservers "), create.getMessage());
        assertTrue(update.getMessage().startsWith("MinWebservers "), update.getMessage());
        assertEquals(10, mwaaService.getEnvironment("counts-env").getMaxWorkers());
    }

    @Test
    void theOptionsAmazonMwaaDoesNotSupportAreRefused() {
        for (String option : List.of("core.multi_team", "triggerer.queues_enabled")) {
            CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
            request.setAirflowVersion("3.3.1");
            request.setAirflowConfigurationOptions(Map.of(option, "True"));

            AwsException refused = assertThrows(AwsException.class,
                    () -> serviceSupporting(List.of("3.3.1")).createEnvironment("unsupported-option-env", request));
            assertEquals("ValidationException", refused.getErrorCode());
            assertTrue(refused.getMessage().contains(option), refused.getMessage());
        }
    }

    @Test
    void getEnvironment() {
        mwaaService.createEnvironment("my-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

        Environment described = mwaaService.getEnvironment("my-env");
        assertEquals("my-env", described.getName());
    }

    @Test
    void getEnvironmentNotFound() {
        AwsException ex = assertThrows(AwsException.class, () -> mwaaService.getEnvironment("nonexistent"));
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void listEnvironments() {
        mwaaService.createEnvironment("env-a", createRequest("arn:aws:s3:::my-bucket", "dags"));
        mwaaService.createEnvironment("env-b", createRequest("arn:aws:s3:::my-bucket", "dags"));

        List<String> names = mwaaService.listEnvironments();
        assertEquals(2, names.size());
        assertTrue(names.contains("env-a"));
        assertTrue(names.contains("env-b"));
    }

    @Test
    void listEnvironmentsIsPagedInNameOrder() {
        for (int i = 26; i >= 1; i--) {
            mwaaService.createEnvironment("env-%02d".formatted(i), createRequest("arn:aws:s3:::my-bucket", "dags"));
        }

        PaginatedResult<String> first = mwaaService.listEnvironments(null, null);
        PaginatedResult<String> last = mwaaService.listEnvironments(null, first.nextToken());
        AwsException badToken = assertThrows(AwsException.class,
                () -> mwaaService.listEnvironments(null, "not-a-token"));

        assertEquals(25, first.items().size());
        assertEquals("env-01", first.items().getFirst());
        assertEquals(List.of("env-26"), last.items());
        assertNull(last.nextToken());
        assertEquals(List.of("env-01", "env-02"), mwaaService.listEnvironments(2, null).items());
        assertEquals("ValidationException", badToken.getErrorCode());
    }

    @Test
    void aListTokenIsRefusedInAnotherAccountOrRegion() {
        mwaaService.createEnvironment("env-a", createRequest("arn:aws:s3:::my-bucket", "dags"));
        mwaaService.createEnvironment("env-b", createRequest("arn:aws:s3:::my-bucket", "dags"));
        String token = mwaaService.listEnvironments(1, null).nextToken();

        currentRegion = "eu-west-1";
        AwsException otherRegion = assertThrows(AwsException.class, () -> mwaaService.listEnvironments(1, token));
        currentRegion = "us-east-1";
        currentAccount = "111111111111";
        AwsException otherAccount = assertThrows(AwsException.class, () -> mwaaService.listEnvironments(1, token));
        currentAccount = "000000000000";

        assertEquals("ValidationException", otherRegion.getErrorCode());
        assertEquals("ValidationException", otherAccount.getErrorCode());
        assertEquals(List.of("env-b"), mwaaService.listEnvironments(1, token).items());
    }

    @Test
    void deleteEnvironment() {
        mwaaService.createEnvironment("to-delete", createRequest("arn:aws:s3:::my-bucket", "dags"));

        Environment deleted = mwaaService.deleteEnvironment("to-delete");
        assertEquals(EnvironmentStatus.DELETING, deleted.getStatus());
        assertTrue(mwaaService.listEnvironments().isEmpty());
    }

    @Test
    void updateEnvironmentAppliesMetadataFields() {
        mwaaService.createEnvironment("update-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

        UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
        request.setEnvironmentClass("mw1.large");
        request.setDagS3Path("dags-v2");

        Environment updated = mwaaService.updateEnvironment("update-env", request);
        assertNotNull(updated.getArn());

        Environment described = mwaaService.getEnvironment("update-env");
        assertEquals("mw1.large", described.getEnvironmentClass());
        assertEquals("dags-v2", described.getDagS3Path());
        assertEquals("SUCCESS", described.getLastUpdate().getStatus());
    }

    @Test
    void updateEnvironmentChangesWhatTheContainersStartWith() {
        CreateEnvironmentRequest create = createRequest("arn:aws:s3:::my-bucket", "dags");
        create.setStartupScriptS3Path("startup.sh");
        create.setStartupScriptS3ObjectVersion("v1");
        create.setAirflowConfigurationOptions(Map.of("core.parallelism", "10"));
        mwaaService.createEnvironment("changed-env", create);
        UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
        request.setAirflowVersion("2.9.3");
        request.setAirflowConfigurationOptions(Map.of("core.default_task_retries", "3"));
        request.setRequirementsS3Path("requirements.txt");
        request.setStartupScriptS3Path("startup-v2.sh");
        request.setWorkerReplacementStrategy("GRACEFUL");

        Environment updated = mwaaService.updateEnvironment("changed-env", request);

        assertEquals("2.9.3", updated.getAirflowVersion());
        assertEquals(Map.of("core.default_task_retries", "3"), updated.getAirflowConfigurationOptions());
        assertEquals("requirements.txt", updated.getRequirementsS3Path());
        assertEquals("startup-v2.sh", updated.getStartupScriptS3Path());
        assertNull(updated.getStartupScriptS3ObjectVersion());
        assertEquals("GRACEFUL", updated.getLastUpdate().getWorkerReplacementStrategy());
        assertEquals(EnvironmentStatus.AVAILABLE, updated.getStatus());
    }

    @ParameterizedTest
    @CsvSource({"2.10.5, 3.0.6, false", "2.11.2, 3.0.6, true", "3.0.6, 2.11.2, true", "3.0.6, 2.10.5, false",
            "2.10.5, 2.11.2, true", "2.11.2, 2.10.5, true", "3.0.6, 3.3.1, true", "2.11.2, 2.4.3, false"})
    void theMajorVersionOnlyChangesByWayOfAirflow211(String from, String to, boolean supported) {
        MwaaService service = serviceSupporting(List.of("3.3.1", "3.0.6", "2.11.2", "2.10.5"));
        CreateEnvironmentRequest create = createRequest("arn:aws:s3:::my-bucket", "dags");
        create.setAirflowVersion(from);
        service.createEnvironment("moved-env", create);
        UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
        request.setAirflowVersion(to);
        request.setMaxWorkers(7);

        if (supported) {
            assertEquals(to, service.updateEnvironment("moved-env", request).getAirflowVersion());
        } else {
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.updateEnvironment("moved-env", request));
            assertEquals("ValidationException", refused.getErrorCode());
            assertEquals(from, service.getEnvironment("moved-env").getAirflowVersion());
            assertEquals(10, service.getEnvironment("moved-env").getMaxWorkers());
        }
    }

    @Test
    void taggingOperations() {
        Environment environment = mwaaService.createEnvironment("tagged-env",
                createRequest("arn:aws:s3:::my-bucket", "dags"));
        String arn = environment.getArn();

        mwaaService.tagResource(null, arn, Map.of("env", "test", "team", "data"));
        Map<String, String> tags = mwaaService.listTags(null, arn);
        assertEquals("test", tags.get("env"));
        assertEquals("data", tags.get("team"));

        mwaaService.untagResource(null, arn, List.of("env"));
        tags = mwaaService.listTags(null, arn);
        assertFalse(tags.containsKey("env"));
        assertEquals("data", tags.get("team"));
    }

    @Test
    void taggingRejectsAResourceArnOutsideTheRequestScope() {
        currentAccount = "111111111111";
        currentRegion = "us-east-1";
        Environment first = mwaaService.createEnvironment("shared-name",
                createRequest("arn:aws:s3:::first-bucket", "dags"));

        currentAccount = "222222222222";
        currentRegion = "eu-west-1";
        mwaaService.createEnvironment("shared-name", createRequest("arn:aws:s3:::second-bucket", "dags"));

        AwsException exception = assertThrows(AwsException.class,
                () -> mwaaService.tagResource(null, first.getArn(), Map.of("owner", "first")));
        assertEquals("ResourceNotFoundException", exception.getErrorCode());
    }

    @Test
    void tagHandlerServiceKeyIsAirflow() {
        assertEquals("airflow", mwaaService.serviceKey());
        assertEquals("Tags", mwaaService.tagsBodyKey());
    }

    @Test
    void createWebLoginTokenReturnsTokenAndHostname() {
        mwaaService.createEnvironment("web-token-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

        Map<String, Object> response = mwaaService.createWebLoginToken("web-token-env", "root", AirflowUser.ADMIN);
        assertNotNull(response.get("WebToken"));
        assertNotNull(response.get("WebServerHostname"));
        assertEquals("root", response.get("IamIdentity"));
        assertEquals("admin", response.get("AirflowIdentity"));
    }

    @Test
    void webLoginTokenIsValidForSixtySecondsAndOnlyForItsEnvironment() {
        mwaaService.createEnvironment("web-login-env", createRequest("arn:aws:s3:::my-bucket", "dags"));
        String identity = mwaaService.environmentIdentity(mwaaService.getEnvironment("web-login-env"));
        String token = (String) mwaaService.createWebLoginToken("web-login-env", "root", AirflowUser.ADMIN)
                .get("WebToken");

        assertTrue(mwaaService.isValidWebToken(identity, token));
        assertFalse(mwaaService.isValidWebToken("other-env", token));
        assertFalse(mwaaService.isValidWebToken(identity, "not-a-real-token"));

        clock.advance(Duration.ofSeconds(60));

        assertFalse(mwaaService.isValidWebToken(identity, token));
    }

    @Test
    void cliTokensAndWebLoginTokensAreNotInterchangeable() {
        mwaaService.createEnvironment("two-tokens-env", createRequest("arn:aws:s3:::my-bucket", "dags"));
        String identity = mwaaService.environmentIdentity(mwaaService.getEnvironment("two-tokens-env"));
        String cliToken = (String) mwaaService.createCliToken("two-tokens-env").get("CliToken");
        String webToken = (String) mwaaService.createWebLoginToken("two-tokens-env", "root", AirflowUser.ADMIN)
                .get("WebToken");

        assertFalse(mwaaService.isValidWebToken(identity, cliToken));
        assertFalse(mwaaService.isValidCliToken(identity, webToken));
    }

    @Test
    void deletingAnEnvironmentDropsItsWebLoginTokens() {
        mwaaService.createEnvironment("deleted-web-env", createRequest("arn:aws:s3:::my-bucket", "dags"));
        String identity = mwaaService.environmentIdentity(mwaaService.getEnvironment("deleted-web-env"));
        String token = (String) mwaaService.createWebLoginToken("deleted-web-env", "root", AirflowUser.ADMIN)
                .get("WebToken");

        mwaaService.deleteEnvironment("deleted-web-env");

        assertFalse(mwaaService.isValidWebToken(identity, token));
    }

    @Test
    void createCliTokenIsValidatedByIsValidCliToken() {
        mwaaService.createEnvironment("cli-token-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

        Map<String, Object> response = mwaaService.createCliToken("cli-token-env");
        String token = (String) response.get("CliToken");
        assertNotNull(token);
        assertTrue(mwaaService.isValidCliToken(mwaaService.environmentIdentity(
                mwaaService.getEnvironment("cli-token-env")), token));
        assertFalse(mwaaService.isValidCliToken(mwaaService.environmentIdentity(
                mwaaService.getEnvironment("cli-token-env")), "not-a-real-token"));
        assertFalse(mwaaService.isValidCliToken("other-env", token));

        clock.advance(Duration.ofSeconds(60));

        assertFalse(mwaaService.isValidCliToken(mwaaService.environmentIdentity(
                mwaaService.getEnvironment("cli-token-env")), token));
    }

    @Test
    void aPluginsPathAnUpdateChangesDropsTheVersionOfTheFileBefore() {
        CreateEnvironmentRequest create = createRequest("arn:aws:s3:::my-bucket", "dags");
        create.setPluginsS3Path("plugins.zip");
        create.setPluginsS3ObjectVersion("v1");
        mwaaService.createEnvironment("moved-plugins-env", create);
        UpdateEnvironmentRequest samePath = new UpdateEnvironmentRequest();
        samePath.setPluginsS3Path("plugins.zip");
        assertEquals("v1", mwaaService.updateEnvironment("moved-plugins-env", samePath)
                .getPluginsS3ObjectVersion());

        UpdateEnvironmentRequest newPath = new UpdateEnvironmentRequest();
        newPath.setPluginsS3Path("plugins-2.zip");
        assertNull(mwaaService.updateEnvironment("moved-plugins-env", newPath).getPluginsS3ObjectVersion());
    }

    @Test
    void aSourceBucketAnUpdateChangesDropsTheVersionsItDoesNotName() {
        CreateEnvironmentRequest create = createRequest("arn:aws:s3:::my-bucket", "dags");
        create.setPluginsS3Path("plugins.zip");
        create.setPluginsS3ObjectVersion("v1");
        create.setRequirementsS3Path("requirements.txt");
        create.setRequirementsS3ObjectVersion("v2");
        create.setStartupScriptS3Path("startup.sh");
        create.setStartupScriptS3ObjectVersion("v3");
        mwaaService.createEnvironment("moved-bucket-env", create);
        UpdateEnvironmentRequest sameBucket = new UpdateEnvironmentRequest();
        sameBucket.setSourceBucketArn("arn:aws:s3:::my-bucket");
        assertEquals("v1", mwaaService.updateEnvironment("moved-bucket-env", sameBucket)
                .getPluginsS3ObjectVersion());

        UpdateEnvironmentRequest newBucket = new UpdateEnvironmentRequest();
        newBucket.setSourceBucketArn("arn:aws:s3:::my-other-bucket");
        newBucket.setRequirementsS3ObjectVersion("v4");
        Environment updated = mwaaService.updateEnvironment("moved-bucket-env", newBucket);

        assertNull(updated.getPluginsS3ObjectVersion());
        assertEquals("v4", updated.getRequirementsS3ObjectVersion());
        assertNull(updated.getStartupScriptS3ObjectVersion());
    }

    /** Exercises the real (non-mock) create/delete path — the outer class's {@code mwaaService}
     *  always runs with {@code mock=true}, which never touches {@code PortAllocator} at all. */
    @Nested
    class RealModeLifecycle {

        private PortAllocator portAllocator;
        private MwaaEnvironmentManager environmentManager;
        private MwaaProxyManager proxyManager;
        private MwaaService realModeService;
        private S3Service s3Service;
        private final List<Runnable> queuedInstalls = new ArrayList<>();
        private boolean keepRunningOnShutdown;
        private String storageMode = "memory";
        private AccountAwareStorageBackend<Environment> environmentStore;
        private AccountAwareStorageBackend<EnvironmentRuntime> runtimeStore;

        @BeforeEach
        @SuppressWarnings("unchecked")
        void setUpRealMode() {
            StorageFactory storageFactory = new StorageFactory(null, null) {
                @Override
                public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                        TypeReference<Map<String, V>> typeReference) {
                    AccountAwareStorageBackend<V> store = AccountAwareStorageBackend.inMemory("000000000000");
                    if ("mwaa-environments.json".equals(fileName)) {
                        // A spy, so a test can tell a write to storage from a change to the instance it holds.
                        store = Mockito.spy(store);
                        environmentStore = (AccountAwareStorageBackend<Environment>) store;
                    } else {
                        runtimeStore = (AccountAwareStorageBackend<EnvironmentRuntime>) store;
                    }
                    return store;
                }
            };

            EmulatorConfig.MwaaServiceConfig mwaaConfig = proxy(EmulatorConfig.MwaaServiceConfig.class,
                    (proxy, method, args) -> switch (method.getName()) {
                        case "enabled" -> true;
                        case "mock" -> false;
                        case "supportedVersions" -> List.of("2.10.5", "2.9.3", "2.8.4", "3.3.1");
                        case "defaultVersion" -> "2.10.5";
                        case "proxyBasePort" -> 8700;
                        case "proxyMaxPort" -> 8799;
                        case "dagSyncIntervalSeconds" -> 30;
                        case "keepRunningOnShutdown" -> keepRunningOnShutdown;
                        case "installRequirements" -> true;
                        default -> defaultValue(method);
                    });
            EmulatorConfig.ServicesConfig servicesConfig = proxy(EmulatorConfig.ServicesConfig.class,
                    (proxy, method, args) -> switch (method.getName()) {
                        case "mwaa" -> mwaaConfig;
                        default -> defaultValue(method);
                    });
            EmulatorConfig.TlsConfig tlsConfig = proxy(EmulatorConfig.TlsConfig.class,
                    (proxy, method, args) -> defaultValue(method));
            EmulatorConfig.StorageConfig storageConfig = proxy(EmulatorConfig.StorageConfig.class,
                    (proxy, method, args) -> "mode".equals(method.getName()) ? storageMode : defaultValue(method));
            EmulatorConfig config = proxy(EmulatorConfig.class, (proxy, method, args) -> switch (method.getName()) {
                case "services" -> servicesConfig;
                case "tls" -> tlsConfig;
                case "storage" -> storageConfig;
                case "defaultRegion" -> "us-east-1";
                case "defaultAccountId" -> "000000000000";
                case "hostname" -> Optional.of("floci.test");
                default -> defaultValue(method);
            });

            RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
            s3Service = Mockito.mock(S3Service.class);
            environmentManager = Mockito.mock(MwaaEnvironmentManager.class);
            proxyManager = Mockito.mock(MwaaProxyManager.class);
            portAllocator = Mockito.mock(PortAllocator.class);
            when(portAllocator.allocateForInProcessListener(8700, 8799)).thenReturn(8701);
            when(s3Service.listObjectsWithPrefixes(any(), any(), any(), anyInt(), any(), any()))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));

            realModeService = new MwaaService(storageFactory, config, regionResolver,
                    environmentManager, proxyManager, portAllocator, s3Service, Mockito.mock(MwaaLogShipper.class),
                    events, kmsKeys, vpcEndpoints, identityCenter, queuedInstalls::add, clock);
        }

        private Environment availableEnvironment(String name) {
            Environment environment = realModeService.createEnvironment(name,
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            environment.setStatus(EnvironmentStatus.AVAILABLE);
            realModeService.putEnvironment(environment);
            return environment;
        }

        private static final AirflowUser ANA = new AirflowUser("user/ana", List.of("Viewer"),
                List.of("Admin", "Viewer"));

        private static JsonNode json(String text) {
            return new ObjectMapper().readTree(text);
        }

        @Test
        void invokeRestApiReturnsAirflowsAnswer() throws Exception {
            Environment environment = availableEnvironment("rest-env");
            InvokeRestApiRequest request = new InvokeRestApiRequest("/dags", "GET", null, null);
            when(proxyManager.callRestApi(realModeService.environmentIdentity(environment), request, ANA))
                    .thenReturn(new AirflowRestResponse(200, json("{\"dags\":[]}")), new AirflowRestResponse(204, null));

            assertEquals(Map.of("RestApiStatusCode", 200, "RestApiResponse", json("{\"dags\":[]}")),
                    realModeService.invokeRestApi("rest-env", request, ANA));
            assertEquals(Map.of("RestApiStatusCode", 204), realModeService.invokeRestApi("rest-env", request, ANA));
        }

        @Test
        void invokeRestApiReportsAirflowsErrorsAsItsOwnWithTheAnswer() throws Exception {
            availableEnvironment("rest-env");
            InvokeRestApiRequest request = new InvokeRestApiRequest("/dags/x", "GET", null, null);
            when(proxyManager.callRestApi(any(), any(), any()))
                    .thenReturn(new AirflowRestResponse(404, json("{\"detail\":\"none\"}")),
                            new AirflowRestResponse(503, json("{}")))
                    .thenThrow(new IOException("did not answer"));

            AwsException client = assertThrows(AwsException.class,
                    () -> realModeService.invokeRestApi("rest-env", request, AirflowUser.ADMIN));
            AwsException server = assertThrows(AwsException.class,
                    () -> realModeService.invokeRestApi("rest-env", request, AirflowUser.ADMIN));
            AwsException unanswered = assertThrows(AwsException.class,
                    () -> realModeService.invokeRestApi("rest-env", request, AirflowUser.ADMIN));

            assertEquals("RestApiClientException", client.getErrorCode());
            assertEquals(400, client.getHttpStatus());
            assertEquals(Map.of("RestApiStatusCode", 404, "RestApiResponse", json("{\"detail\":\"none\"}")),
                    client.getExtendedData());
            assertEquals("RestApiServerException", server.getErrorCode());
            assertEquals(400, server.getHttpStatus());
            assertEquals("RestApiServerException", unanswered.getErrorCode());
            assertNull(unanswered.getExtendedData());
        }

        @Test
        void invokeRestApiNeedsAnAvailableEnvironment() throws Exception {
            realModeService.createEnvironment("starting-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

            AwsException error = assertThrows(AwsException.class, () -> realModeService.invokeRestApi("starting-env",
                    new InvokeRestApiRequest("/dags", "GET", null, null), AirflowUser.ADMIN));

            assertEquals("ResourceNotFoundException", error.getErrorCode());
            assertTrue(error.getMessage().contains("CREATING"), error.getMessage());
            verify(proxyManager, Mockito.never()).callRestApi(any(), any(), any());
        }

        @Test
        void identityCenterUsersSignInThroughTheProxyAndInvokeRestApiIsRefused() throws Exception {
            IdentityCenterSignIn signIn = Mockito.mock(IdentityCenterSignIn.class);
            when(identityCenter.signInTo(any(), eq("us-east-1"))).thenReturn(signIn);
            Environment environment = realModeService.createEnvironment("sso-env",
                    identityCenterRequest("3.3.1", null));
            environment.setStatus(EnvironmentStatus.AVAILABLE);
            realModeService.putEnvironment(environment);

            AwsException error = assertThrows(AwsException.class, () -> realModeService.invokeRestApi("sso-env",
                    new InvokeRestApiRequest("/dags", "GET", null, null), AirflowUser.ADMIN));

            assertEquals("ValidationException", error.getErrorCode());
            verify(proxyManager, Mockito.never()).callRestApi(any(), any(), any());
            verify(proxyManager).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), any(), any(), eq(signIn));
        }

        @Test
        void otherIdentityCenterValuesReplaceTheContainers() {
            Environment environment = realModeService.createEnvironment("sso-env",
                    identityCenterRequest("3.3.1", null));
            environment.setStatus(EnvironmentStatus.AVAILABLE);
            realModeService.putEnvironment(environment);
            UpdateEnvironmentRequest same = new UpdateEnvironmentRequest();
            same.setIdentityCenterConfiguration(environment.getIdentityCenterConfiguration());
            UpdateEnvironmentRequest other = new UpdateEnvironmentRequest();
            other.setIdentityCenterConfiguration(new IdentityCenterConfiguration(null, "d-0987654321"));

            assertEquals("SUCCESS", realModeService.updateEnvironment("sso-env", same).getLastUpdate().getStatus());
            assertEquals("PENDING", realModeService.updateEnvironment("sso-env", other).getLastUpdate().getStatus());
            verify(environmentManager, Mockito.timeout(10_000)).restartEnvironment(any(), eq("3.3.1"), any(), any(),
                    any());
        }

        @Test
        void anotherTeamReplacesTheContainersAndAnotherFolderOfOneDoesNot() {
            Environment environment = realModeService.createEnvironment("teams-env", teamsRequest(
                    Map.of("ml-ops", new TeamConfig("arn:aws:s3:::my-bucket", "teams/ml-ops/"))));
            environment.setStatus(EnvironmentStatus.AVAILABLE);
            realModeService.putEnvironment(environment);

            assertEquals("SUCCESS", realModeService.updateEnvironment("teams-env", teamsUpdate(Map.of("ml-ops",
                    new TeamConfig("arn:aws:s3:::my-bucket", "ml/")), null)).getLastUpdate().getStatus());
            assertEquals("PENDING", realModeService.updateEnvironment("teams-env",
                    teamsUpdate(null, List.of("ml-ops"))).getLastUpdate().getStatus());
            verify(environmentManager, Mockito.timeout(10_000)).restartEnvironment(any(), eq("3.3.1"), any(), any(),
                    any());
        }

        @Test
        void theProxySignsWebLoginsInAsTheEnvironmentsAdminAfterCheckingTheToken() {
            Mockito.doAnswer(invocation -> {
                invocation.getArgument(0, Environment.class).setAirflowAdminPassword("generated-pw");
                return null;
            }).when(environmentManager).startEnvironment(any(), any(), any(), any(), any());

            Environment environment = realModeService.createEnvironment("login-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            String token = (String) realModeService.createWebLoginToken("login-env", "root", AirflowUser.ADMIN)
                    .get("WebToken");

            ArgumentCaptor<MwaaWebProxy.WebLogins> webTokenValidator =
                    ArgumentCaptor.forClass(MwaaWebProxy.WebLogins.class);
            ArgumentCaptor<MwaaWebProxy.AirflowAccount> account = ArgumentCaptor.forClass(MwaaWebProxy.AirflowAccount.class);
            verify(proxyManager).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), webTokenValidator.capture(),
                    account.capture(), any());
            assertEquals(new MwaaWebProxy.AirflowAccount("admin", "generated-pw", "2.10.5"), account.getValue());
            String identity = realModeService.environmentIdentity(environment);
            assertEquals(Optional.of(AirflowUser.ADMIN), webTokenValidator.getValue().userOf(identity, token));
            assertEquals(Optional.empty(), webTokenValidator.getValue().userOf(identity, "not-a-real-token"));
        }

        @Test
        void aCallersWebLoginTokenSignsInTheirOwnAirflowUser() {
            Environment environment = realModeService.createEnvironment("roles-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            Map<String, Object> response = realModeService.createWebLoginToken("roles-env", "user/ana", ANA);

            ArgumentCaptor<MwaaWebProxy.WebLogins> webLogins = ArgumentCaptor.forClass(MwaaWebProxy.WebLogins.class);
            verify(proxyManager).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), webLogins.capture(), any(),
                    any());
            assertEquals("user:ana", response.get("AirflowIdentity"));
            assertEquals(Optional.of(ANA), webLogins.getValue().userOf(realModeService.environmentIdentity(environment),
                    (String) response.get("WebToken")));
        }

        @Test
        void eachProxyAcceptsOnlyTheTokensOfItsOwnEnvironmentNotOfALaterOneOfTheSameName() {
            ArgumentCaptor<MwaaWebProxy.WebLogins> validators =
                    ArgumentCaptor.forClass(MwaaWebProxy.WebLogins.class);
            Environment first = realModeService.createEnvironment("reused-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            String identity = realModeService.environmentIdentity(first);
            String firstToken = (String) realModeService.createWebLoginToken("reused-env", "root", AirflowUser.ADMIN)
                    .get("WebToken");
            realModeService.deleteEnvironment("reused-env");
            realModeService.createEnvironment("reused-env", createRequest("arn:aws:s3:::my-bucket", "dags"));
            String secondToken = (String) realModeService.createWebLoginToken("reused-env", "root", AirflowUser.ADMIN)
                    .get("WebToken");

            verify(proxyManager, Mockito.times(2)).startProxy(any(), anyInt(), any(), anyInt(), any(), any(),
                    validators.capture(), any(), any());
            MwaaWebProxy.WebLogins firstProxy = validators.getAllValues().get(0);
            MwaaWebProxy.WebLogins secondProxy = validators.getAllValues().get(1);
            assertEquals(Optional.of(AirflowUser.ADMIN), secondProxy.userOf(identity, secondToken));
            assertEquals(Optional.empty(), secondProxy.userOf(identity, firstToken));
            assertEquals(Optional.empty(), firstProxy.userOf(identity, secondToken));
        }

        @Test
        void deletingAnEnvironmentReleasesItsProxyPort() {
            Environment environment = realModeService.createEnvironment("real-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            assertEquals(8701, environment.getProxyPort());

            realModeService.deleteEnvironment("real-env");

            verify(portAllocator).release(8701);
        }

        @Test
        void shutdownLeavesEnvironmentContainersRunningWhenRetentionIsEnabled() {
            keepRunningOnShutdown = true;
            realModeService.createEnvironment("kept-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

            realModeService.shutdown();

            verify(environmentManager, Mockito.never()).stopEnvironment(any());
        }

        @Test
        void proxyStartupFailureRollsBackTheAllocatedPortAndAnyStartedContainers() {
            // Containers start fine; only the proxy bind fails (e.g. the port got taken out from
            // under us between allocate() and bind()). The port must not leak, and whatever
            // startEnvironment() already started must get torn down, not orphaned.
            Mockito.doThrow(new RuntimeException("bind failed"))
                    .when(proxyManager).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), any(), any(), any());

            Environment environment = realModeService.createEnvironment("failed-proxy-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));

            assertEquals(EnvironmentStatus.CREATE_FAILED, environment.getStatus());
            verify(portAllocator).release(8701);
            verify(environmentManager).stopEnvironment(environment);
            verify(proxyManager).stopProxy(mwaaService.environmentIdentity(environment));
        }

        /** The grants are kept beside the environment while its runtime record is rewritten, and go with it. */
        @Test
        void aDeletedEnvironmentTakesTheGrantsItsCreateMade() {
            when(kmsKeys.attachGrants(any())).thenReturn(List.of("grant-1", "grant-2"));
            Environment environment = availableEnvironment("kms-env");
            assertEquals(List.of("grant-1", "grant-2"), runtimeStore.getForAccount("000000000000",
                    "us-east-1/kms-env").orElseThrow().getKmsGrantIds());

            realModeService.deleteEnvironment("kms-env");

            verify(kmsKeys).retireGrants(environment, List.of("grant-1", "grant-2"));
        }

        @Test
        void anEnvironmentThatCannotBeCreatedLeavesNoGrants() {
            when(kmsKeys.attachGrants(any())).thenReturn(List.of("grant-1"));
            Mockito.doThrow(new IllegalStateException("no database")).when(environmentManager)
                    .startEnvironment(any(), any(), any(), any(), any());

            Environment environment = realModeService.createEnvironment("failed-kms-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));

            assertEquals(EnvironmentStatus.CREATE_FAILED, environment.getStatus());
            verify(kmsKeys).retireGrants(environment, List.of("grant-1"));
            assertTrue(runtimeStore.getForAccount("000000000000", "us-east-1/failed-kms-env").isEmpty());
        }

        @Test
        void anEnvironmentThatFailsAfterItsImagesArePulledLeavesNoGrants() {
            when(kmsKeys.attachGrants(any())).thenReturn(List.of("grant-1"));
            when(environmentManager.needsImagePull(any())).thenReturn(true);
            Mockito.doThrow(new IllegalStateException("no image")).when(environmentManager)
                    .restartEnvironment(any(), any(), any(), any(), any());

            Environment environment = realModeService.createEnvironment("unpulled-kms-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertTrue(runtimeStore.getForAccount("000000000000", "us-east-1/unpulled-kms-env").isEmpty()));
            assertEquals(EnvironmentStatus.CREATE_FAILED, stored("unpulled-kms-env").getStatus());
            verify(kmsKeys).retireGrants(environment, List.of("grant-1"));
        }

        @Test
        void nothingRunsForAPendingEnvironmentUntilItsEndpointsAreCreated() {
            when(kmsKeys.attachGrants(any())).thenReturn(List.of("grant-1"));
            Environment environment = realModeService.createEnvironment("endpoints-env",
                    customerEndpointsRequest(null));
            assertEquals(EnvironmentStatus.PENDING, stored("endpoints-env").getStatus());
            String url = environment.getWebserverUrl();
            assertTrue(url.endsWith(":8701"), url);
            realModeService.checkReadiness(environment);
            verify(environmentManager, Mockito.never()).prepareNewEnvironment(any());

            when(vpcEndpoints.areCreated(environment, "us-east-1")).thenReturn(true);
            realModeService.checkReadiness(environment);

            assertEquals(EnvironmentStatus.CREATING, stored("endpoints-env").getStatus());
            verify(proxyManager, Mockito.timeout(10_000)).startProxy(any(), eq(8701), any(), anyInt(), any(), any(),
                    any(), any(), any());
            verify(environmentManager).restartEnvironment(eq(environment), eq("2.10.5"), any(), any(), any());
            verify(environmentManager, Mockito.never()).startEnvironment(any(), any(), any(), any(), any());
            assertEquals(url, environment.getWebserverUrl());
            verify(portAllocator).allocateForInProcessListener(8700, 8799);
            assertEquals(List.of("grant-1"), runtimeStore.getForAccount("000000000000",
                    "us-east-1/endpoints-env").orElseThrow().getKmsGrantIds());
        }

        @Test
        void aPendingEnvironmentStaysPendingWhenFlociStartsAgain() {
            Environment environment = realModeService.createEnvironment("endpoints-env",
                    customerEndpointsRequest(null));
            environment.setProxyPort(0);

            realModeService.restorePersistedRuntime().join();

            assertEquals(EnvironmentStatus.PENDING, stored("endpoints-env").getStatus());
            assertEquals(8701, stored("endpoints-env").getProxyPort());
            verify(portAllocator).markReserved(8701);
            verify(environmentManager, Mockito.never()).restartEnvironment(any(), any(), any(), any(), any());
        }

        @Test
        void aPendingEnvironmentThatGetsNoPortFails() {
            when(kmsKeys.attachGrants(any())).thenReturn(List.of("grant-1"));
            when(portAllocator.allocateForInProcessListener(8700, 8799))
                    .thenThrow(new IllegalStateException("no free port"));

            Environment environment = realModeService.createEnvironment("endpoints-env",
                    customerEndpointsRequest(null));

            assertEquals(EnvironmentStatus.CREATE_FAILED, stored("endpoints-env").getStatus());
            verify(kmsKeys).retireGrants(environment, List.of("grant-1"));
        }

        @Test
        void aPendingEnvironmentThatFailsGivesItsPortBackOnce() {
            Environment environment = realModeService.createEnvironment("endpoints-env",
                    customerEndpointsRequest(null));
            environment.setCreatedAt(Instant.EPOCH);

            realModeService.checkReadiness(environment);

            assertEquals(EnvironmentStatus.CREATE_FAILED, stored("endpoints-env").getStatus());
            realModeService.deleteEnvironment("endpoints-env");
            verify(portAllocator).release(8701);
        }

        @Test
        void aPendingEnvironmentWhoseStartFailsGivesItsPortBack() {
            Environment unprepared = realModeService.createEnvironment("endpoints-env",
                    customerEndpointsRequest(null));
            when(vpcEndpoints.areCreated(any(), any())).thenReturn(true);
            Mockito.doThrow(new IllegalStateException("Docker is gone")).doNothing()
                    .when(environmentManager).prepareNewEnvironment(any());

            realModeService.checkReadiness(unprepared);

            assertEquals(EnvironmentStatus.CREATE_FAILED, stored("endpoints-env").getStatus());
            verify(portAllocator).release(8701);

            Environment unstarted = realModeService.createEnvironment("other-env", customerEndpointsRequest(null));
            Mockito.doThrow(new IllegalStateException("Docker is gone"))
                    .when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            realModeService.checkReadiness(unstarted);

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertEquals(EnvironmentStatus.CREATE_FAILED, stored("other-env").getStatus());
                verify(portAllocator, Mockito.times(2)).release(8701);
            });
        }

        @Test
        void anEnvironmentDeletedWhileItIsPendingIsNotCreated() {
            Environment environment = realModeService.createEnvironment("endpoints-env",
                    customerEndpointsRequest(null));
            when(vpcEndpoints.areCreated(any(), any())).thenReturn(true);
            realModeService.deleteEnvironment("endpoints-env");
            verify(portAllocator).release(8701);
            // As the poller read it before the delete.
            environment.setStatus(EnvironmentStatus.PENDING);

            realModeService.checkReadiness(environment);

            assertTrue(environmentStore.getForAccount("000000000000", "us-east-1/endpoints-env").isEmpty());
            verify(environmentManager, Mockito.never()).prepareNewEnvironment(any());
        }

        @Test
        void aPendingEnvironmentTakesNoUpdateThatReplacesItsContainers() {
            realModeService.createEnvironment("endpoints-env", customerEndpointsRequest(null));
            UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
            request.setAirflowConfigurationOptions(Map.of("core.parallelism", "8"));

            AwsException refused = assertThrows(AwsException.class,
                    () -> realModeService.updateEnvironment("endpoints-env", request));

            assertEquals("ValidationException", refused.getErrorCode());
        }

        private Environment createWithRequirements(String name, byte[] requirements) {
            return createWithRequirements(name, requirements, 0);
        }

        private Environment createWithRequirements(String name, byte[] requirements, int bootstrapExitCode) {
            when(s3Service.getObject("my-bucket", "requirements.txt"))
                    .thenReturn(new S3Object("my-bucket", "requirements.txt", requirements, "text/plain"));
            when(environmentManager.lastRequirementsInstallExitCode(any())).thenReturn(bootstrapExitCode);
            CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
            request.setRequirementsS3Path("requirements.txt");
            Environment environment = realModeService.createEnvironment(name, request);
            when(environmentManager.isReady(environment)).thenReturn(true);
            realModeService.checkReadiness(environment);
            return environment;
        }

        @Test
        void filesAreReadAtTheVersionTheRequestNames() {
            byte[] plugins = {1};
            byte[] startup = {2};
            byte[] requirements = {3};
            when(s3Service.getObject("my-bucket", "plugins.zip", "v1"))
                    .thenReturn(new S3Object("my-bucket", "plugins.zip", plugins, "application/zip"));
            when(s3Service.getObject("my-bucket", "startup.sh", "v2"))
                    .thenReturn(new S3Object("my-bucket", "startup.sh", startup, "text/plain"));
            when(s3Service.getObject("my-bucket", "requirements.txt", "v3"))
                    .thenReturn(new S3Object("my-bucket", "requirements.txt", requirements, "text/plain"));
            CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
            request.setPluginsS3Path("plugins.zip");
            request.setPluginsS3ObjectVersion("v1");
            request.setStartupScriptS3Path("startup.sh");
            request.setStartupScriptS3ObjectVersion("v2");
            request.setRequirementsS3Path("requirements.txt");
            request.setRequirementsS3ObjectVersion("v3");

            Environment environment = realModeService.createEnvironment("pinned-env", request);

            verify(environmentManager).startEnvironment(environment, "2.10.5", startup, requirements, plugins);
        }

        @Test
        void aPluginsFileThatIsNotInS3FailsTheCreate() {
            when(s3Service.getObject("my-bucket", "plugins.zip"))
                    .thenThrow(new AwsException("NoSuchKey", "The specified key does not exist.", 404));
            CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
            request.setPluginsS3Path("plugins.zip");

            assertEquals(EnvironmentStatus.CREATE_FAILED,
                    realModeService.createEnvironment("no-plugins-env", request).getStatus());
        }

        @Test
        void requirementsReachTheContainerBeforeAirflowStartsAndTheFirstSyncDoesNotReinstall() {
            byte[] requirements = "boto3==1.35.0\n".getBytes(StandardCharsets.UTF_8);

            Environment environment = createWithRequirements("req-env", requirements);
            realModeService.syncDags(environment);

            verify(environmentManager).startEnvironment(environment, "2.10.5", null, requirements, null);
            assertTrue(queuedInstalls.isEmpty());
        }

        @Test
        void aFailedBootstrapInstallIsInstalledAgainByTheFirstSync() {
            byte[] requirements = "boto3==1.35.0\n".getBytes(StandardCharsets.UTF_8);
            Environment environment = createWithRequirements("req-failed-env", requirements, 1);

            realModeService.syncDags(environment);
            queuedInstalls.forEach(Runnable::run);

            verify(environmentManager).installRequirements(environment, requirements);
        }

        @Test
        void aReinstallStillRunningIsNotStartedAgain() {
            Environment environment = createWithRequirements("req-slow-env",
                    "boto3==1.35.0\n".getBytes(StandardCharsets.UTF_8));
            when(s3Service.getObject("my-bucket", "requirements.txt")).thenReturn(new S3Object("my-bucket",
                    "requirements.txt", "boto3==1.36.0\n".getBytes(StandardCharsets.UTF_8), "text/plain"));

            realModeService.syncDags(environment);
            realModeService.syncDags(environment);

            assertEquals(1, queuedInstalls.size());
        }

        @Test
        void changedRequirementsAreReinstalledByTheNextSync() {
            Environment environment = createWithRequirements("req-change-env",
                    "boto3==1.35.0\n".getBytes(StandardCharsets.UTF_8));
            byte[] changed = "boto3==1.36.0\n".getBytes(StandardCharsets.UTF_8);
            when(s3Service.getObject("my-bucket", "requirements.txt"))
                    .thenReturn(new S3Object("my-bucket", "requirements.txt", changed, "text/plain"));

            realModeService.syncDags(environment);
            queuedInstalls.forEach(Runnable::run);
            realModeService.syncDags(environment);

            verify(environmentManager).installRequirements(environment, changed);
            assertEquals(1, queuedInstalls.size());
        }

        @Test
        void anInstallInAContainerReplacedMeanwhileIsRepeatedInTheNewOne() {
            Environment environment = createWithRequirements("req-replaced-env",
                    "boto3==1.35.0\n".getBytes(StandardCharsets.UTF_8));
            environment.setAirflowContainerId("old-container");
            byte[] changed = "boto3==1.36.0\n".getBytes(StandardCharsets.UTF_8);
            when(s3Service.getObject("my-bucket", "requirements.txt"))
                    .thenReturn(new S3Object("my-bucket", "requirements.txt", changed, "text/plain"));
            Mockito.doAnswer(invocation -> {
                environment.setAirflowContainerId("new-container");
                return null;
            }).when(environmentManager).installRequirements(environment, changed);

            realModeService.syncDags(environment);
            queuedInstalls.removeFirst().run();
            realModeService.syncDags(environment);

            assertEquals(1, queuedInstalls.size());
        }

        @Test
        void anS3FaultReadingRequirementsFailsTheEnvironment() {
            when(s3Service.getObject("my-bucket", "requirements.txt")).thenThrow(new AwsException("InternalError",
                    "We encountered an internal error. Please try again.", 500));
            CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
            request.setRequirementsS3Path("requirements.txt");

            Environment environment = realModeService.createEnvironment("faulty-req-env", request);

            assertEquals(EnvironmentStatus.CREATE_FAILED, environment.getStatus());
            verify(environmentManager, Mockito.never()).startEnvironment(any(), any(), any(), any(), any());
        }

        @Test
        void aMissingRequirementsObjectDoesNotFailTheEnvironment() {
            when(s3Service.getObject("my-bucket", "requirements.txt")).thenThrow(new AwsException("NoSuchKey",
                    "The specified key does not exist.", 404));
            CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
            request.setRequirementsS3Path("requirements.txt");

            Environment environment = realModeService.createEnvironment("missing-req-env", request);

            assertEquals(EnvironmentStatus.CREATING, environment.getStatus());
            verify(environmentManager).startEnvironment(environment, "2.10.5", null, null, null);
        }

        @Test
        void checkReadinessMarksEnvironmentAvailableOnceReady() {
            Environment environment = realModeService.createEnvironment("ready-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            when(environmentManager.isReady(environment)).thenReturn(true);

            realModeService.checkReadiness(environment);

            assertEquals(EnvironmentStatus.AVAILABLE, environment.getStatus());
        }

        @Test
        void checkReadinessLeavesEnvironmentCreatingWhileContainerIsStillStartingUp() {
            Environment environment = realModeService.createEnvironment("starting-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            when(environmentManager.isReady(environment)).thenReturn(false);
            when(environmentManager.hasAnyContainerExited(environment)).thenReturn(false);

            realModeService.checkReadiness(environment);

            assertEquals(EnvironmentStatus.CREATING, environment.getStatus());
        }

        @Test
        void checkReadinessMarksCreateFailedWhenAContainerHasExited() {
            // e.g. a startup script or `airflow db migrate` failed after docker start returned, or
            // the sibling Postgres container died; without this, the environment would poll dead
            // containers forever and never leave CREATING.
            Environment environment = realModeService.createEnvironment("crashed-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            when(environmentManager.isReady(environment)).thenReturn(false);
            when(environmentManager.hasAnyContainerExited(environment)).thenReturn(true);

            realModeService.checkReadiness(environment);

            assertEquals(EnvironmentStatus.CREATE_FAILED, environment.getStatus());
        }

        @Test
        void checkReadinessLeavesAnAvailableEnvironmentWhoseContainersRunAlone() {
            Environment environment = realModeService.createEnvironment("available-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            environment.setStatus(EnvironmentStatus.AVAILABLE);

            realModeService.checkReadiness(environment);

            assertEquals(EnvironmentStatus.AVAILABLE, environment.getStatus());
            verify(environmentManager, Mockito.never()).isReady(any());
            verify(environmentManager, Mockito.never()).restartEnvironment(any(), any(), any(), any(), any());
        }

        @Test
        void anAvailableEnvironmentWhoseContainerExitedComesBackOnItsOwnProxyPort() {
            Environment stored = storedEnvironment("killed-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            String token = (String) realModeService.createWebLoginToken("killed-env", "root", AirflowUser.ADMIN)
                    .get("WebToken");
            when(environmentManager.hasAnyContainerExited(any())).thenReturn(true);

            realModeService.checkReadiness(stored);

            assertEquals(EnvironmentStatus.MAINTENANCE, stored("killed-env").getStatus());
            verify(proxyManager).stopProxy(realModeService.environmentIdentity(stored));
            verify(environmentManager, Mockito.timeout(10_000)).restartEnvironment(any(), eq("2.10.5"), isNull(),
                    isNull(), isNull());
            ArgumentCaptor<MwaaWebProxy.WebLogins> webTokens =
                    ArgumentCaptor.forClass(MwaaWebProxy.WebLogins.class);
            verify(proxyManager, Mockito.timeout(10_000)).startProxy(any(), eq(8705), any(), anyInt(), any(), any(),
                    webTokens.capture(), any(), any());
            assertEquals(Optional.of(AirflowUser.ADMIN),
                    webTokens.getValue().userOf(realModeService.environmentIdentity(stored), token));
        }

        @Test
        void createAnswersWhileTheImagesAreDownloaded() throws Exception {
            CountDownLatch downloaded = new CountDownLatch(1);
            when(environmentManager.needsImagePull("2.10.5")).thenReturn(true);
            Mockito.doAnswer(invocation -> {
                assertTrue(downloaded.await(10, TimeUnit.SECONDS), "the download was never released");
                return null;
            }).when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            Environment created = realModeService.createEnvironment("pulled-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));

            assertEquals(EnvironmentStatus.CREATING, created.getStatus());
            assertThrows(AwsException.class, () -> realModeService.createEnvironment("pulled-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags")));
            downloaded.countDown();
            verify(proxyManager, Mockito.timeout(10_000)).startProxy(any(), anyInt(), any(), anyInt(), any(), any(),
                    any(), any(), any());
            verify(environmentManager).prepareNewEnvironment(any());
        }

        @Test
        void createWhoseImageCannotBeDownloadedFails() {
            when(environmentManager.needsImagePull("2.10.5")).thenReturn(true);
            Mockito.doThrow(new IllegalStateException("no such image"))
                    .when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            realModeService.createEnvironment("unpulled-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

            await().atMost(10, TimeUnit.SECONDS)
                    .until(() -> stored("unpulled-env").getStatus() == EnvironmentStatus.CREATE_FAILED);
            verify(environmentManager, Mockito.timeout(10_000)).stopEnvironment(any());
        }

        @Test
        void aPluginsFileThatIsNotInS3FailsACreateThatDownloadsItsImages() {
            when(environmentManager.needsImagePull("2.10.5")).thenReturn(true);
            when(s3Service.getObject("my-bucket", "plugins.zip"))
                    .thenThrow(new AwsException("NoSuchKey", "The specified key does not exist.", 404));
            CreateEnvironmentRequest request = createRequest("arn:aws:s3:::my-bucket", "dags");
            request.setPluginsS3Path("plugins.zip");

            realModeService.createEnvironment("pulled-no-plugins-env", request);

            await().atMost(10, TimeUnit.SECONDS)
                    .until(() -> stored("pulled-no-plugins-env").getStatus() == EnvironmentStatus.CREATE_FAILED);
            verify(environmentManager, Mockito.never()).restartEnvironment(any(), any(), any(), any(), any());
        }

        @Test
        void createWhoseLeftoversCannotBeRemovedFailsBeforeTheImagesAreDownloaded() {
            when(environmentManager.needsImagePull("2.10.5")).thenReturn(true);
            Mockito.doThrow(new IllegalStateException("volume in use"))
                    .when(environmentManager).prepareNewEnvironment(any());

            Environment created = realModeService.createEnvironment("leftover-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));

            assertEquals(EnvironmentStatus.CREATE_FAILED, created.getStatus());
            assertEquals(EnvironmentStatus.CREATE_FAILED, stored("leftover-env").getStatus());
            verify(environmentManager).stopEnvironment(any());
            verify(environmentManager, Mockito.never()).restartEnvironment(any(), any(), any(), any(), any());
        }

        @Test
        void anAvailableEnvironmentWhoseContainersDoNotComeBackIsUnavailable() {
            Environment stored = storedEnvironment("lost-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            when(environmentManager.hasAnyContainerExited(any())).thenReturn(true);
            Mockito.doThrow(new IllegalStateException("no such image"))
                    .when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            realModeService.checkReadiness(stored);

            await().atMost(10, TimeUnit.SECONDS)
                    .until(() -> stored("lost-env").getStatus() == EnvironmentStatus.UNAVAILABLE);
        }

        @Test
        void aFirstSyncOverlappingARecoveryCopiesNothingAndLeavesItsDagsToTheNextSync() {
            Environment stored = storedEnvironment("overlap-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            byte[] content = "dag".getBytes(StandardCharsets.UTF_8);
            S3Object dag = new S3Object("my-bucket", "dags/dag.py", content, "text/x-python");
            when(s3Service.listObjectsWithPrefixes("my-bucket", "dags/", null, 1000, null, null))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(dag), List.of(), false, null));
            when(s3Service.getObject("my-bucket", "dags/dag.py")).thenReturn(dag);
            when(environmentManager.hasAnyContainerExited(any())).thenReturn(true);
            CountDownLatch release = new CountDownLatch(1);
            Mockito.doAnswer(invocation -> release.await(10, TimeUnit.SECONDS))
                    .when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());
            when(environmentManager.listDagFiles(stored)).thenAnswer(invocation -> {
                realModeService.checkReadiness(stored);
                return List.of();
            }).thenReturn(List.of());

            realModeService.syncDags(stored);

            verify(environmentManager, Mockito.never()).copyDagFile(any(), any(), any());
            release.countDown();
            verify(proxyManager, Mockito.timeout(10_000)).startProxy(any(), anyInt(), any(), anyInt(), any(), any(),
                    any(), any(), any());
            await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
                realModeService.syncDags(stored);
                verify(environmentManager).copyDagFile(stored, new DagFile(null, "dag.py"), content);
            });
        }

        @Test
        void anEnvironmentDeletedWhileItsContainersAreCheckedIsNotStartedAgain() {
            Environment stored = storedEnvironment("deleted-env", EnvironmentStatus.AVAILABLE);
            when(environmentManager.hasAnyContainerExited(any())).thenAnswer(invocation -> {
                environmentStore.deleteForAccount("000000000000", "us-east-1/deleted-env");
                return true;
            });

            realModeService.checkReadiness(stored);

            verify(proxyManager, Mockito.never()).stopProxy(any());
            verify(environmentManager, Mockito.never()).restartEnvironment(any(), any(), any(), any(), any());
        }

        @Test
        void checkReadinessDoesNotOverwriteAStatusChangedConcurrentlyWhileWaitingOnIsReady() {
            // isReady() is a blocking HTTP call; simulate a concurrent DeleteEnvironment moving the
            // same Environment instance to DELETING while that call is in flight.
            Environment environment = realModeService.createEnvironment("deleted-mid-check-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            when(environmentManager.isReady(environment)).thenAnswer(invocation -> {
                environment.setStatus(EnvironmentStatus.DELETING);
                return true;
            });

            realModeService.checkReadiness(environment);

            assertEquals(EnvironmentStatus.DELETING, environment.getStatus());
        }

        @Test
        void checkReadinessDoesNotOverwriteAStatusChangedConcurrentlyWhileWaitingOnContainerExitCheck() {
            // Same race, on the hasAnyContainerExited() branch: without the re-check, this would
            // resurrect a just-deleted environment into storage as CREATE_FAILED.
            Environment environment = realModeService.createEnvironment("deleted-mid-crash-check-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            when(environmentManager.isReady(environment)).thenReturn(false);
            when(environmentManager.hasAnyContainerExited(environment)).thenAnswer(invocation -> {
                environment.setStatus(EnvironmentStatus.DELETING);
                return true;
            });

            realModeService.checkReadiness(environment);

            assertEquals(EnvironmentStatus.DELETING, environment.getStatus());
        }

        @Test
        void createKeepsTheSecretsOfTheEnvironmentsDatabaseForARestartAndDeleteDropsThem() {
            Mockito.doAnswer(invocation -> {
                Environment started = invocation.getArgument(0, Environment.class);
                started.setDbPassword("db-pw");
                started.setFernetKey("fernet-key");
                started.setAirflowAdminPassword("admin-pw");
                return null;
            }).when(environmentManager).startEnvironment(any(), any(), any(), any(), any());

            Environment environment = realModeService.createEnvironment("secret-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));

            EnvironmentRuntime runtime = runtimeStore.getForAccount("000000000000", "us-east-1/secret-env")
                    .orElseThrow();
            assertEquals(environment.getCreatedAt(), runtime.getEnvironmentCreatedAt());
            assertEquals("db-pw", runtime.getDbPassword());
            assertEquals("fernet-key", runtime.getFernetKey());
            assertEquals("admin-pw", runtime.getAirflowAdminPassword());

            realModeService.deleteEnvironment("secret-env");

            assertTrue(runtimeStore.getForAccount("000000000000", "us-east-1/secret-env").isEmpty());
        }

        @Test
        void shutdownKeepsTheVolumesOfEnvironmentsStoredForTheNextStart() {
            storageMode = "persistent";
            Environment environment = realModeService.createEnvironment("persisted-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));

            realModeService.shutdown();

            InOrder inOrder = Mockito.inOrder(environmentManager);
            inOrder.verify(environmentManager).markShuttingDown();
            inOrder.verify(environmentManager).stopContainers(environment);
            verify(environmentManager, Mockito.never()).stopEnvironment(any());
            verify(proxyManager).stopProxy(realModeService.environmentIdentity(environment));
        }

        @Test
        void shutdownRemovesTheVolumesOfEnvironmentsKeptInMemoryOnly() {
            Environment environment = realModeService.createEnvironment("memory-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));

            realModeService.shutdown();

            verify(environmentManager).stopEnvironment(environment);
            verify(environmentManager, Mockito.never()).stopContainers(any());
        }

        @Test
        void shutdownStopsRestoresEvenWhenTheContainersAreKeptRunning() {
            keepRunningOnShutdown = true;
            storageMode = "persistent";
            realModeService.createEnvironment("kept-running-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

            realModeService.shutdown();

            verify(environmentManager).markShuttingDown();
            verify(environmentManager, Mockito.never()).stopContainers(any());
        }

        @Test
        void restoreStartsAnAvailableEnvironmentsContainersAgainWithTheSecretsItKept() {
            Environment stored = storedEnvironment("kept-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            Mockito.doAnswer(invocation -> {
                Environment environment = invocation.getArgument(0, Environment.class);
                assertEquals("saved-db-pw", environment.getDbPassword());
                assertEquals("saved-fernet-key", environment.getFernetKey());
                return null;
            }).when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            realModeService.restorePersistedRuntime().join();

            verify(environmentManager).restartEnvironment(any(), eq("2.10.5"), isNull(), isNull(), isNull());
            verify(environmentManager, Mockito.never()).startEnvironment(any(), any(), any(), any(), any());
            verify(environmentManager, Mockito.never()).recoverSecrets(any());
            verify(environmentManager, Mockito.never()).giveNewSecrets(any());
            verify(portAllocator).markReserved(8705);
            ArgumentCaptor<MwaaWebProxy.AirflowAccount> account = ArgumentCaptor.forClass(MwaaWebProxy.AirflowAccount.class);
            verify(proxyManager).startProxy(eq("000000000000/us-east-1/kept-env"), eq(8705), any(), anyInt(), any(),
                    any(), any(), account.capture(), any());
            assertEquals(new MwaaWebProxy.AirflowAccount("admin", "saved-admin-pw", "2.10.5"), account.getValue());
            Environment restored = stored("kept-env");
            assertEquals(EnvironmentStatus.MAINTENANCE, restored.getStatus());
            assertEquals("http://floci.test:8705", restored.getWebserverUrl());
            assertEquals("saved-db-pw", runtimeStore.getForAccount("000000000000", "us-east-1/kept-env")
                    .orElseThrow().getDbPassword());
        }

        @Test
        void theVpcAddressesAreReclaimedOnTheStartingThreadBeforeTheRestoreGoesOn() {
            Environment first = storedEnvironment("reclaim-a-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(first);
            Environment second = storedEnvironment("reclaim-b-env", EnvironmentStatus.CREATE_FAILED);
            Thread starting = Thread.currentThread();
            List<Thread> reclaimedOn = new ArrayList<>();
            Mockito.doAnswer(invocation -> {
                reclaimedOn.add(Thread.currentThread());
                return null;
            }).when(environmentManager).reclaimVpcAddress(any());

            realModeService.restorePersistedRuntime().join();

            assertEquals(List.of(starting, starting), reclaimedOn);
            verify(environmentManager).reclaimVpcAddress(first);
            verify(environmentManager).reclaimVpcAddress(second);
        }

        @Test
        void aReclaimThatFailedAtStartupIsTriedAgainBeforeTheTakeover() {
            Environment stored = storedEnvironment("reclaim-retried-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            Mockito.doThrow(new IllegalStateException("daemon unreachable")).doNothing()
                    .when(environmentManager).reclaimVpcAddress(stored);

            realModeService.restorePersistedRuntime().join();

            InOrder inOrder = Mockito.inOrder(environmentManager);
            inOrder.verify(environmentManager, Mockito.times(2)).reclaimVpcAddress(stored);
            inOrder.verify(environmentManager).adoptRunningEnvironment(stored);
            assertEquals(EnvironmentStatus.MAINTENANCE, stored("reclaim-retried-env").getStatus());
        }

        @Test
        void anEnvironmentWhoseAddressCannotBeReclaimedIsUnavailableAndTheOthersRestore() {
            Environment unreclaimable = storedEnvironment("unreclaimable-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(unreclaimable);
            Environment other = storedEnvironment("reclaimable-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(other);
            Mockito.doThrow(new IllegalStateException("daemon unreachable"))
                    .when(environmentManager).reclaimVpcAddress(unreclaimable);

            assertThrows(CompletionException.class, () -> realModeService.restorePersistedRuntime().join());

            assertEquals(EnvironmentStatus.UNAVAILABLE, stored("unreclaimable-env").getStatus());
            verify(environmentManager, Mockito.never()).adoptRunningEnvironment(unreclaimable);
            verify(environmentManager).restartEnvironment(eq(other), any(), any(), any(), any());
            assertEquals(EnvironmentStatus.MAINTENANCE, stored("reclaimable-env").getStatus());
        }

        @Test
        void startingTheServiceAsksNothingOfDocker() {
            storedEnvironment("untouched-env", EnvironmentStatus.AVAILABLE);

            when(environmentManager.executionRoleRenewalSeconds()).thenReturn(30L);
            realModeService.init();
            try {
                verify(environmentManager, Mockito.never()).reclaimVpcAddress(any());
            } finally {
                realModeService.shutdown();
            }
        }

        @Test
        void anEnvironmentIsRestoredWithoutPluginsThatAreGoneFromS3() {
            when(s3Service.getObject("my-bucket", "plugins.zip", "v1"))
                    .thenThrow(new AwsException("NoSuchVersion", "The specified version does not exist.", 404));
            Environment stored = storedEnvironment("plugins-restore-env", EnvironmentStatus.AVAILABLE);
            stored.setPluginsS3Path("plugins.zip");
            stored.setPluginsS3ObjectVersion("v1");
            storedSecrets(stored);

            realModeService.restorePersistedRuntime().join();

            verify(environmentManager).restartEnvironment(any(), eq("2.10.5"), isNull(), isNull(), isNull());
        }

        @Test
        void restoreInstallsTheRequirementsInTheNewContainerAsCreateDoesAndTheFirstSyncDoesNotAgain() {
            byte[] requirements = "boto3==1.35.0\n".getBytes(StandardCharsets.UTF_8);
            when(s3Service.getObject("my-bucket", "requirements.txt"))
                    .thenReturn(new S3Object("my-bucket", "requirements.txt", requirements, "text/plain"));
            when(environmentManager.lastRequirementsInstallExitCode(any())).thenReturn(0);
            Environment stored = storedEnvironment("req-restore-env", EnvironmentStatus.AVAILABLE);
            stored.setRequirementsS3Path("requirements.txt");
            storedSecrets(stored);

            realModeService.restorePersistedRuntime().join();
            stored.setStatus(EnvironmentStatus.AVAILABLE);
            realModeService.syncDags(stored);

            verify(environmentManager).restartEnvironment(any(), eq("2.10.5"), isNull(), eq(requirements), isNull());
            assertTrue(queuedInstalls.isEmpty());
        }

        @Test
        void requirementsMissingFromTheBucketDuringARecoveryAreInstalledOnceTheyReturnUnchanged() {
            S3Object requirements = new S3Object("my-bucket", "requirements.txt",
                    "boto3==1.35.0\n".getBytes(StandardCharsets.UTF_8), "text/plain");
            when(s3Service.getObject("my-bucket", "requirements.txt")).thenReturn(requirements);
            when(environmentManager.lastRequirementsInstallExitCode(any())).thenReturn(0);
            Environment stored = storedEnvironment("req-gone-env", EnvironmentStatus.AVAILABLE);
            stored.setRequirementsS3Path("requirements.txt");
            storedSecrets(stored);
            realModeService.restorePersistedRuntime().join();
            stored.setStatus(EnvironmentStatus.AVAILABLE);
            Mockito.doThrow(new AwsException("NoSuchKey", "The specified key does not exist.", 404))
                    .when(s3Service).getObject("my-bucket", "requirements.txt");
            when(environmentManager.hasAnyContainerExited(any())).thenReturn(true);

            realModeService.checkReadiness(stored);
            verify(proxyManager, Mockito.timeout(10_000).times(2)).startProxy(any(), anyInt(), any(), anyInt(), any(),
                    any(), any(), any(), any());
            Mockito.doReturn(requirements).when(s3Service).getObject("my-bucket", "requirements.txt");

            await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
                stored.setStatus(EnvironmentStatus.AVAILABLE);
                realModeService.syncDags(stored);
                assertEquals(1, queuedInstalls.size());
            });
        }

        @Test
        void theFirstSyncAfterARestoreRemovesDagsTheBucketNoLongerHasFromTheVolumeItKept() {
            Environment stored = storedEnvironment("pruned-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            byte[] kept = "kept".getBytes(StandardCharsets.UTF_8);
            S3Object keptDag = new S3Object("my-bucket", "dags/kept.py", kept, "text/x-python");
            when(s3Service.listObjectsWithPrefixes("my-bucket", "dags/", null, 1000, null, null))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(keptDag), List.of(), false, null));
            when(s3Service.getObject("my-bucket", "dags/kept.py")).thenReturn(keptDag);
            when(environmentManager.listDagFiles(stored)).thenReturn(
                    List.of(new DagFile(null, "kept.py"), new DagFile(null, "deleted.py")));
            realModeService.restorePersistedRuntime().join();
            stored.setStatus(EnvironmentStatus.AVAILABLE);

            realModeService.syncDags(stored);
            realModeService.syncDags(stored);

            verify(environmentManager).removeDagFile(stored, new DagFile(null, "deleted.py"));
            verify(environmentManager).copyDagFile(stored, new DagFile(null, "kept.py"), kept);
            verify(environmentManager).listDagFiles(stored);
        }

        @Test
        void aDagPastTheFirstPageOfTheBucketListingIsNotRemoved() {
            Environment environment = realModeService.createEnvironment("paged-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            environment.setStatus(EnvironmentStatus.AVAILABLE);
            S3Object first = new S3Object("my-bucket", "dags/a.py", "a".getBytes(StandardCharsets.UTF_8), "text/plain");
            S3Object second = new S3Object("my-bucket", "dags/b.py", "b".getBytes(StandardCharsets.UTF_8), "text/plain");
            when(s3Service.listObjectsWithPrefixes("my-bucket", "dags/", null, 1000, null, null))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(first), List.of(), true, "dags/a.py"));
            when(s3Service.listObjectsWithPrefixes("my-bucket", "dags/", null, 1000, "dags/a.py", null))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(second), List.of(), false, null));
            when(s3Service.getObject("my-bucket", "dags/a.py")).thenReturn(first);
            when(s3Service.getObject("my-bucket", "dags/b.py")).thenReturn(second);
            when(environmentManager.listDagFiles(environment)).thenReturn(
                    List.of(new DagFile(null, "a.py"), new DagFile(null, "b.py")));

            realModeService.syncDags(environment);

            verify(environmentManager, Mockito.never()).removeDagFile(any(), any());
            verify(environmentManager).copyDagFile(environment, new DagFile(null, "b.py"), second.getData());
        }

        @Test
        void eachTeamsDagsAreSyncedFromItsOwnFolderAndOneWhoseBucketFailsHoldsUpNoOther() {
            Environment environment = realModeService.createEnvironment("teams-env", teamsRequest(Map.of(
                    "analytics", new TeamConfig("arn:aws:s3:::gone-bucket", "dags/"),
                    "ml-ops", new TeamConfig("arn:aws:s3:::ml-bucket", "dags"))));
            environment.setStatus(EnvironmentStatus.AVAILABLE);
            byte[] content = "dag".getBytes(StandardCharsets.UTF_8);
            S3Object shared = new S3Object("my-bucket", "dags/dag.py", content, "text/plain");
            S3Object ofTeam = new S3Object("ml-bucket", "dags/dag.py", content, "text/plain");
            when(s3Service.listObjectsWithPrefixes("my-bucket", "dags/", null, 1000, null, null))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(shared), List.of(), false, null));
            when(s3Service.listObjectsWithPrefixes("ml-bucket", "dags/", null, 1000, null, null))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(ofTeam), List.of(), false, null))
                    .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
            when(s3Service.listObjectsWithPrefixes("gone-bucket", "dags/", null, 1000, null, null))
                    .thenThrow(new AwsException("NoSuchBucket", "gone", 404));
            when(s3Service.getObject("my-bucket", "dags/dag.py")).thenReturn(shared);
            when(s3Service.getObject("ml-bucket", "dags/dag.py")).thenReturn(ofTeam);
            when(environmentManager.listDagFiles(environment)).thenReturn(List.of(new DagFile("analytics", "a.py")));

            realModeService.syncDags(environment);
            verify(environmentManager).copyDagFile(environment, new DagFile(null, "dag.py"), content);
            verify(environmentManager).copyDagFile(environment, new DagFile("ml-ops", "dag.py"), content);
            verify(environmentManager, Mockito.never()).removeDagFile(any(), any());

            realModeService.syncDags(environment);
            verify(environmentManager).removeDagFile(environment, new DagFile("ml-ops", "dag.py"));
            verify(environmentManager, Mockito.times(1)).removeDagFile(any(), any());
            verify(environmentManager, Mockito.times(2)).copyDagFile(any(), any(), any());
        }

        @Test
        void aRestoreForgetsTheDagsSyncedBeforeItSoItsFirstSyncReadsTheVolumeAgain() {
            Environment environment = realModeService.createEnvironment("resynced-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            environment.setStatus(EnvironmentStatus.AVAILABLE);
            realModeService.syncDags(environment);

            realModeService.restorePersistedRuntime().join();
            environment.setStatus(EnvironmentStatus.AVAILABLE);
            realModeService.syncDags(environment);

            verify(environmentManager, Mockito.times(2)).listDagFiles(environment);
        }

        @Test
        void anEnvironmentIsUnderMaintenanceAndLeftToItsRestoreUntilItsContainersAreBack() throws Exception {
            Environment stored = storedEnvironment("maintained-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Mockito.doAnswer(invocation -> {
                started.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                return null;
            }).when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            CompletableFuture<Void> restore = realModeService.restorePersistedRuntime();
            assertEquals(EnvironmentStatus.MAINTENANCE, stored("maintained-env").getStatus());
            assertTrue(started.await(10, TimeUnit.SECONDS));
            realModeService.checkReadiness(stored);
            verify(environmentManager, Mockito.never()).isReady(any());
            release.countDown();
            restore.get(10, TimeUnit.SECONDS);

            when(environmentManager.isReady(stored)).thenReturn(true);
            realModeService.checkReadiness(stored);
            assertEquals(EnvironmentStatus.AVAILABLE, stored("maintained-env").getStatus());
        }

        @Test
        void checkReadinessMarksARestoredEnvironmentUnavailableWhenAContainerHasExited() {
            Environment environment = realModeService.createEnvironment("restored-crash-env",
                    createRequest("arn:aws:s3:::my-bucket", "dags"));
            environment.setStatus(EnvironmentStatus.MAINTENANCE);
            when(environmentManager.isReady(environment)).thenReturn(false);
            when(environmentManager.hasAnyContainerExited(environment)).thenReturn(true);

            realModeService.checkReadiness(environment);

            assertEquals(EnvironmentStatus.UNAVAILABLE, environment.getStatus());
        }

        @Test
        void restoreTakesOverContainersThatOutlivedFloci() {
            Environment stored = storedEnvironment("survivor-env", EnvironmentStatus.AVAILABLE);
            when(environmentManager.adoptRunningEnvironment(any())).thenAnswer(invocation -> {
                invocation.getArgument(0, Environment.class).setAirflowAdminPassword("running-admin-pw");
                return true;
            });

            realModeService.restorePersistedRuntime().join();

            verify(environmentManager, Mockito.never()).restartEnvironment(any(), any(), any(), any(), any());
            verify(environmentManager, Mockito.never()).startEnvironment(any(), any(), any(), any(), any());
            Mockito.verifyNoInteractions(s3Service);
            verify(proxyManager).startProxy(eq("000000000000/us-east-1/survivor-env"), eq(8705), any(), anyInt(),
                    any(), any(), any(), eq(new MwaaWebProxy.AirflowAccount("admin", "running-admin-pw", "2.10.5")),
                    any());
            assertEquals(EnvironmentStatus.MAINTENANCE, stored.getStatus());
        }

        @Test
        void anEnvironmentStoredBeforeFlociKeptItsSecretsStartsAnewAndKeepsItsNewOnes() {
            storedEnvironment("legacy-secrets-env", EnvironmentStatus.AVAILABLE);
            Mockito.doAnswer(invocation -> {
                Environment started = invocation.getArgument(0, Environment.class);
                started.setDbPassword("new-db-pw");
                started.setFernetKey("new-fernet-key");
                started.setAirflowAdminPassword("new-admin-pw");
                return null;
            }).when(environmentManager).giveNewSecrets(any());

            realModeService.restorePersistedRuntime().join();

            InOrder inOrder = Mockito.inOrder(environmentManager);
            inOrder.verify(environmentManager).giveNewSecrets(any());
            inOrder.verify(environmentManager).restartEnvironment(any(), eq("2.10.5"), isNull(), isNull(), isNull());
            EnvironmentRuntime runtime = runtimeStore.getForAccount("000000000000", "us-east-1/legacy-secrets-env")
                    .orElseThrow();
            assertEquals("new-db-pw", runtime.getDbPassword());
            assertEquals("new-fernet-key", runtime.getFernetKey());
        }

        @Test
        void anEnvironmentStoredBeforeFlociKeptItsSecretsGetsThemBackFromAContainerLeftUnderItsName() {
            storedEnvironment("recovered-env", EnvironmentStatus.AVAILABLE);
            when(environmentManager.recoverSecrets(any())).thenAnswer(invocation -> {
                Environment environment = invocation.getArgument(0, Environment.class);
                environment.setDbPassword("left-db-pw");
                environment.setFernetKey("left-fernet-key");
                environment.setAirflowAdminPassword("left-admin-pw");
                return true;
            });

            realModeService.restorePersistedRuntime().join();

            verify(environmentManager).restartEnvironment(any(), eq("2.10.5"), isNull(), isNull(), isNull());
            verify(environmentManager, Mockito.never()).giveNewSecrets(any());
            assertEquals("left-fernet-key", runtimeStore.getForAccount("000000000000", "us-east-1/recovered-env")
                    .orElseThrow().getFernetKey());
        }

        @Test
        void aDockerThatCannotSayWhatIsLeftLeavesTheEnvironmentUnavailableWithNothingRemoved() {
            Environment stored = storedEnvironment("unanswered-env", EnvironmentStatus.AVAILABLE);
            when(environmentManager.adoptRunningEnvironment(any()))
                    .thenThrow(new IllegalStateException("daemon unreachable"));

            assertThrows(CompletionException.class, () -> realModeService.restorePersistedRuntime().join());

            assertEquals(EnvironmentStatus.UNAVAILABLE, stored("unanswered-env").getStatus());
            verify(environmentManager, Mockito.never()).giveNewSecrets(any());
            verify(environmentManager, Mockito.never()).restartEnvironment(any(), any(), any(), any(), any());
            verify(environmentManager, Mockito.never()).startEnvironment(any(), any(), any(), any(), any());
            verify(environmentManager, Mockito.never()).stopEnvironment(any());
        }

        @Test
        void secretsFoundOrGivenAreKeptBeforeTheStartSoAStartThatFailsIsTriedAgainWithThem() {
            storedEnvironment("retried-with-new-env", EnvironmentStatus.AVAILABLE);
            Mockito.doAnswer(invocation -> {
                Environment environment = invocation.getArgument(0, Environment.class);
                environment.setDbPassword("new-db-pw");
                environment.setFernetKey("new-fernet-key");
                environment.setAirflowAdminPassword("new-admin-pw");
                return null;
            }).when(environmentManager).giveNewSecrets(any());
            Mockito.doThrow(new IllegalStateException("Postgres did not start"))
                    .when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            assertThrows(CompletionException.class, () -> realModeService.restorePersistedRuntime().join());

            assertEquals(EnvironmentStatus.UNAVAILABLE, stored("retried-with-new-env").getStatus());
            assertEquals("new-db-pw", runtimeStore.getForAccount("000000000000", "us-east-1/retried-with-new-env")
                    .orElseThrow().getDbPassword());
        }

        @Test
        void secretsFoundForAnEnvironmentWhoseRecordWentMeanwhileAreNotKept() {
            storedEnvironment("went-while-recovering-env", EnvironmentStatus.AVAILABLE);
            when(environmentManager.recoverSecrets(any())).thenAnswer(invocation -> {
                environmentStore.deleteForAccount("000000000000", "us-east-1/went-while-recovering-env");
                invocation.getArgument(0, Environment.class).setDbPassword("left-db-pw");
                return true;
            });

            realModeService.restorePersistedRuntime().join();

            assertTrue(runtimeStore.getForAccount("000000000000", "us-east-1/went-while-recovering-env").isEmpty());
        }

        @Test
        void theSecretsOfContainersTakenOverAreKeptEvenWhenTheRestoreThenFails() {
            storedEnvironment("taken-over-env", EnvironmentStatus.AVAILABLE);
            when(environmentManager.adoptRunningEnvironment(any())).thenAnswer(invocation -> {
                Environment environment = invocation.getArgument(0, Environment.class);
                environment.setDbPassword("running-db-pw");
                environment.setFernetKey("running-fernet-key");
                environment.setAirflowAdminPassword("running-admin-pw");
                return true;
            });
            Mockito.doThrow(new RuntimeException("Address already in use"))
                    .when(proxyManager).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), any(), any(), any());

            assertThrows(CompletionException.class, () -> realModeService.restorePersistedRuntime().join());

            assertEquals(EnvironmentStatus.UNAVAILABLE, stored("taken-over-env").getStatus());
            assertEquals("running-fernet-key", runtimeStore.getForAccount("000000000000", "us-east-1/taken-over-env")
                    .orElseThrow().getFernetKey());
        }

        @Test
        void anEnvironmentGoneBeforeItsRestoreIsLeftAloneAndOneCreatedAfterIsTreatedAsAnyOther() throws Exception {
            storedSecrets(storedEnvironment("gone-early-env", EnvironmentStatus.AVAILABLE));
            CountDownLatch reached = new CountDownLatch(1);
            CountDownLatch proceed = new CountDownLatch(1);
            when(environmentManager.isShuttingDown()).thenAnswer(invocation -> {
                reached.countDown();
                assertTrue(proceed.await(10, TimeUnit.SECONDS));
                return false;
            });

            CompletableFuture<Void> restore = realModeService.restorePersistedRuntime();
            assertTrue(reached.await(10, TimeUnit.SECONDS));
            environmentStore.deleteForAccount("000000000000", "us-east-1/gone-early-env");
            proceed.countDown();
            restore.get(10, TimeUnit.SECONDS);

            verify(environmentManager, Mockito.never()).adoptRunningEnvironment(any());
            verify(environmentManager, Mockito.never()).restartEnvironment(any(), any(), any(), any(), any());
            verify(portAllocator).release(8705);
            Environment recreated = storedEnvironment("gone-early-env", EnvironmentStatus.CREATING);
            recreated.setCreatedAt(Instant.parse("2026-11-20T00:00:00Z"));
            realModeService.checkReadiness(recreated);
            verify(environmentManager).isReady(recreated);
        }

        @Test
        void anEnvironmentDeletedDuringARestoreThatFailsIsRemoved() throws Exception {
            Environment stored = storedEnvironment("deleted-failing-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Mockito.doAnswer(invocation -> {
                started.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                throw new IllegalStateException("Airflow did not start");
            }).when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            CompletableFuture<Void> restore = realModeService.restorePersistedRuntime();
            assertTrue(started.await(10, TimeUnit.SECONDS));
            realModeService.deleteEnvironment("deleted-failing-env");
            release.countDown();

            assertThrows(CompletionException.class, restore::join);
            verify(environmentManager).stopEnvironment(stored);
            assertTrue(environmentStore.getForAccount("000000000000", "us-east-1/deleted-failing-env").isEmpty());
            assertTrue(runtimeStore.getForAccount("000000000000", "us-east-1/deleted-failing-env").isEmpty());
        }

        @Test
        void theSecretsOfAnEarlierEnvironmentOfTheSameNameAreNotUsed() {
            Environment stored = storedEnvironment("renewed-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            runtimeStore.getForAccount("000000000000", "us-east-1/renewed-env").orElseThrow()
                    .setEnvironmentCreatedAt(Instant.parse("2026-10-01T00:00:00Z"));

            realModeService.restorePersistedRuntime().join();

            verify(environmentManager).recoverSecrets(any());
            verify(environmentManager).giveNewSecrets(any());
        }

        @Test
        void anEnvironmentStoredUnderALegacyKeyIsRestoredUnderItsKey() {
            Environment legacy = storedEnvironment("legacy-key-env", EnvironmentStatus.AVAILABLE);
            environmentStore.deleteForAccount("000000000000", "us-east-1/legacy-key-env");
            environmentStore.putForAccount("000000000000", "legacy-key-env", legacy);

            realModeService.restorePersistedRuntime().join();

            assertEquals(EnvironmentStatus.MAINTENANCE, stored("legacy-key-env").getStatus());
            assertTrue(environmentStore.getForAccount("000000000000", "legacy-key-env").isEmpty());
            verify(environmentManager).giveNewSecrets(any());
        }

        @Test
        void anEnvironmentWhoseContainersDoNotStartIsUnavailableAndKeepsItsVolumes() {
            Environment stored = storedEnvironment("unstartable-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            Mockito.doThrow(new IllegalStateException("Postgres did not start"))
                    .when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            CompletionException failure = assertThrows(CompletionException.class,
                    () -> realModeService.restorePersistedRuntime().join());

            assertTrue(failure.getCause().getMessage().contains("unstartable-env"), failure.getCause().getMessage());
            assertEquals(EnvironmentStatus.UNAVAILABLE, stored("unstartable-env").getStatus());
            verify(environmentManager).stopOwnContainers(stored);
            verify(environmentManager, Mockito.never()).stopEnvironment(any());
            verify(proxyManager, Mockito.never()).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), any(),
                    any(), any());
        }

        @Test
        void everyEnvironmentIsTriedAndTheFailuresAreReportedTogether() {
            storedSecrets(storedEnvironment("first-failing-env", EnvironmentStatus.AVAILABLE));
            storedSecrets(storedEnvironment("second-failing-env", EnvironmentStatus.AVAILABLE));
            Mockito.doThrow(new IllegalStateException("no Docker"))
                    .when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            CompletionException failure = assertThrows(CompletionException.class,
                    () -> realModeService.restorePersistedRuntime().join());

            verify(environmentManager, Mockito.times(2)).restartEnvironment(any(), any(), any(), any(), any());
            assertEquals(1, failure.getCause().getSuppressed().length);
        }

        @Test
        void anUnavailableEnvironmentIsTriedAgain() {
            storedSecrets(storedEnvironment("retried-env", EnvironmentStatus.UNAVAILABLE));

            realModeService.restorePersistedRuntime().join();

            verify(environmentManager).restartEnvironment(any(), any(), any(), any(), any());
            assertEquals(EnvironmentStatus.MAINTENANCE, stored("retried-env").getStatus());
        }

        @Test
        void anEnvironmentStillBeingCreatedStaysCreatingAndFailsAsACreate() {
            storedSecrets(storedEnvironment("creating-env", EnvironmentStatus.CREATING));
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Mockito.doAnswer(invocation -> {
                started.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                throw new IllegalStateException("Airflow did not start");
            }).when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            CompletableFuture<Void> restore = realModeService.restorePersistedRuntime();
            assertEquals(EnvironmentStatus.CREATING, stored("creating-env").getStatus());
            release.countDown();

            assertThrows(CompletionException.class, restore::join);
            assertEquals(EnvironmentStatus.CREATE_FAILED, stored("creating-env").getStatus());
        }

        @Test
        void anEnvironmentThatFailedToCreateIsLeftAsItIs() {
            storedSecrets(storedEnvironment("create-failed-env", EnvironmentStatus.CREATE_FAILED));

            realModeService.restorePersistedRuntime().join();

            verify(environmentManager, Mockito.never()).adoptRunningEnvironment(any());
            verify(environmentManager, Mockito.never()).restartEnvironment(any(), any(), any(), any(), any());
            verify(portAllocator, Mockito.never()).markReserved(anyInt());
            assertEquals(EnvironmentStatus.CREATE_FAILED, stored("create-failed-env").getStatus());
        }

        @Test
        void anEnvironmentStillDeletingAtStartIsRemoved() {
            Environment stored = storedEnvironment("still-deleting-env", EnvironmentStatus.DELETING);
            storedSecrets(stored);

            realModeService.restorePersistedRuntime().join();

            verify(environmentManager).stopEnvironment(stored);
            verify(environmentManager, Mockito.never()).adoptRunningEnvironment(any());
            verify(environmentManager, Mockito.never()).restartEnvironment(any(), any(), any(), any(), any());
            assertTrue(environmentStore.getForAccount("000000000000", "us-east-1/still-deleting-env").isEmpty());
            assertTrue(runtimeStore.getForAccount("000000000000", "us-east-1/still-deleting-env").isEmpty());
        }

        @Test
        void anEnvironmentDeletedDuringItsRestoreIsDeletingUntilItsContainersHaveStartedAndBeenRemoved()
                throws Exception {
            Environment stored = storedEnvironment("deleted-mid-restore-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = blockRestart(started);

            CompletableFuture<Void> restore = realModeService.restorePersistedRuntime();
            assertTrue(started.await(10, TimeUnit.SECONDS));
            long writesBefore = writesOf("deleted-mid-restore-env");
            Environment deleting = realModeService.deleteEnvironment("deleted-mid-restore-env");

            assertEquals(writesBefore + 1, writesOf("deleted-mid-restore-env"));
            assertEquals(EnvironmentStatus.DELETING, deleting.getStatus());
            assertEquals(EnvironmentStatus.DELETING, stored("deleted-mid-restore-env").getStatus());
            verify(environmentManager, Mockito.never()).stopEnvironment(any());
            release.countDown();
            restore.get(10, TimeUnit.SECONDS);

            verify(environmentManager).stopEnvironment(stored);
            verify(proxyManager, Mockito.never()).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), any(),
                    any(), any());
            assertTrue(environmentStore.getForAccount("000000000000", "us-east-1/deleted-mid-restore-env").isEmpty());
            assertTrue(runtimeStore.getForAccount("000000000000", "us-east-1/deleted-mid-restore-env").isEmpty());
        }

        @Test
        void aDeleteBeforeTheRestoreReachesTheEnvironmentIsFinishedWithoutStartingIt() throws Exception {
            Environment stored = storedEnvironment("deleted-early-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            CountDownLatch reached = new CountDownLatch(1);
            CountDownLatch proceed = new CountDownLatch(1);
            when(environmentManager.isShuttingDown()).thenAnswer(invocation -> {
                reached.countDown();
                assertTrue(proceed.await(10, TimeUnit.SECONDS));
                return false;
            });

            CompletableFuture<Void> restore = realModeService.restorePersistedRuntime();
            assertTrue(reached.await(10, TimeUnit.SECONDS));
            realModeService.deleteEnvironment("deleted-early-env");
            proceed.countDown();
            restore.get(10, TimeUnit.SECONDS);

            verify(environmentManager, Mockito.never()).adoptRunningEnvironment(any());
            verify(environmentManager, Mockito.never()).restartEnvironment(any(), any(), any(), any(), any());
            verify(environmentManager).stopEnvironment(stored);
            assertTrue(environmentStore.getForAccount("000000000000", "us-east-1/deleted-early-env").isEmpty());
        }

        @Test
        void aDeleteAfterTheRestoreRemovesTheEnvironmentAtOnce() {
            storedSecrets(storedEnvironment("deleted-after-restore-env", EnvironmentStatus.AVAILABLE));
            realModeService.restorePersistedRuntime().join();

            realModeService.deleteEnvironment("deleted-after-restore-env");

            verify(environmentManager).stopEnvironment(any());
            assertTrue(environmentStore.getForAccount("000000000000", "us-east-1/deleted-after-restore-env")
                    .isEmpty());
        }

        @Test
        void anEnvironmentWhoseRecordWentDuringItsRestoreIsNotBroughtBack() throws Exception {
            Environment stored = storedEnvironment("wiped-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = blockRestart(started);

            CompletableFuture<Void> restore = realModeService.restorePersistedRuntime();
            assertTrue(started.await(10, TimeUnit.SECONDS));
            environmentStore.deleteForAccount("000000000000", "us-east-1/wiped-env");
            release.countDown();
            restore.get(10, TimeUnit.SECONDS);

            assertTrue(environmentStore.getForAccount("000000000000", "us-east-1/wiped-env").isEmpty());
            verify(environmentManager).stopOwnContainers(stored);
            verify(environmentManager, Mockito.never()).stopEnvironment(any());
            verify(portAllocator).release(8705);
            verify(proxyManager, Mockito.never()).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), any(),
                    any(), any());
        }

        @Test
        void anEnvironmentCreatedAgainDuringTheRestoreKeepsItsOwnRecord() throws Exception {
            Environment stored = storedEnvironment("renamed-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = blockRestart(started);

            CompletableFuture<Void> restore = realModeService.restorePersistedRuntime();
            assertTrue(started.await(10, TimeUnit.SECONDS));
            Environment recreated = storedEnvironment("renamed-env", EnvironmentStatus.CREATING);
            recreated.setCreatedAt(Instant.parse("2026-11-20T00:00:00Z"));
            release.countDown();
            restore.get(10, TimeUnit.SECONDS);

            assertEquals(EnvironmentStatus.CREATING, stored("renamed-env").getStatus());
            assertEquals(Instant.parse("2026-11-20T00:00:00Z"), stored("renamed-env").getCreatedAt());
            verify(environmentManager).stopOwnContainers(stored);
            verify(environmentManager, Mockito.never()).stopEnvironment(any());
        }

        @Test
        void aShutdownDuringTheRestoreLeavesTheRemainingEnvironmentsForTheNextStart() {
            storedSecrets(storedEnvironment("overtaken-env", EnvironmentStatus.AVAILABLE));
            storedSecrets(storedEnvironment("not-reached-env", EnvironmentStatus.AVAILABLE));
            when(environmentManager.isShuttingDown()).thenReturn(false, true);
            Mockito.doThrow(new MwaaEnvironmentManager.ShuttingDownException("Floci is shutting down"))
                    .when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            realModeService.restorePersistedRuntime().join();

            verify(environmentManager).restartEnvironment(any(), any(), any(), any(), any());
            assertEquals(EnvironmentStatus.MAINTENANCE, stored("overtaken-env").getStatus());
            assertEquals(EnvironmentStatus.MAINTENANCE, stored("not-reached-env").getStatus());
            verify(environmentManager, Mockito.never()).stopOwnContainers(any());
        }

        @Test
        void aRestoredEnvironmentWhosePortIsTakenGetsANewWebserverUrl() {
            storedSecrets(storedEnvironment("moved-env", EnvironmentStatus.AVAILABLE));
            Mockito.doThrow(new RuntimeException("Address already in use"))
                    .when(proxyManager).startProxy(any(), eq(8705), any(), anyInt(), any(), any(), any(), any(), any());

            realModeService.restorePersistedRuntime().join();

            verify(portAllocator).release(8705);
            verify(proxyManager).startProxy(any(), eq(8701), any(), anyInt(), any(), any(), any(), any(), any());
            assertEquals("http://floci.test:8701", stored("moved-env").getWebserverUrl());
        }

        @Test
        void aRestoredEnvironmentWithNoProxyIsUnavailable() {
            Environment stored = storedEnvironment("no-proxy-env", EnvironmentStatus.AVAILABLE);
            storedSecrets(stored);
            Mockito.doThrow(new RuntimeException("Address already in use"))
                    .when(proxyManager).startProxy(any(), anyInt(), any(), anyInt(), any(), any(), any(), any(), any());

            assertThrows(CompletionException.class, () -> realModeService.restorePersistedRuntime().join());

            verify(portAllocator).release(8701);
            assertEquals(EnvironmentStatus.UNAVAILABLE, stored("no-proxy-env").getStatus());
            verify(environmentManager).stopOwnContainers(stored);
        }

        // Flags, as the mock must not be stubbed again while an update's thread calls it.
        private final AtomicBoolean ready = new AtomicBoolean();
        private final AtomicBoolean exited = new AtomicBoolean();

        private Environment updatable(String name) {
            Environment environment = storedEnvironment(name, EnvironmentStatus.AVAILABLE);
            when(environmentManager.isReady(environment)).thenAnswer(call -> ready.get());
            when(environmentManager.hasAnyContainerExited(environment)).thenAnswer(call -> exited.get());
            storedSecrets(environment);
            environment.setDbPassword("saved-db-pw");
            environment.setFernetKey("saved-fernet-key");
            environment.setAirflowAdminPassword("saved-admin-pw");
            environment.setProxyPort(8705);
            environment.setAirflowConfigurationOptions(Map.of("core.parallelism", "10"));
            return environment;
        }

        private static UpdateEnvironmentRequest toVersion(String version) {
            UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
            request.setAirflowVersion(version);
            return request;
        }

        private static UpdateEnvironmentRequest withOptions(Map<String, String> options) {
            UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
            request.setAirflowConfigurationOptions(options);
            return request;
        }

        /** Waits for the update's containers to have been started {@code times} times, and its proxy with them. */
        private void awaitStarts(int times) {
            verify(proxyManager, Mockito.timeout(10_000).times(times)).startProxy(any(), eq(8705), any(), anyInt(),
                    any(), any(), any(), any(), any());
        }

        private EnvironmentStatus polled(Environment environment) {
            realModeService.checkReadiness(environment);
            return environment.getStatus();
        }

        private void assertUpdateFailed(Environment environment, String errorCode) {
            ready.set(true);
            await().atMost(10, TimeUnit.SECONDS)
                    .until(() -> polled(environment) == EnvironmentStatus.UPDATE_FAILED);
            Environment stored = stored(environment.getName());
            assertEquals("2.10.5", stored.getAirflowVersion());
            assertEquals(Map.of("core.parallelism", "10"), stored.getAirflowConfigurationOptions());
            assertEquals("FAILED", stored.getLastUpdate().getStatus());
            assertEquals(errorCode, stored.getLastUpdate().getError().errorCode());
            assertNull(runtimeStore.getForAccount("000000000000", "us-east-1/" + environment.getName())
                    .orElseThrow().getUpdatingFrom());
        }

        @Test
        void anUpdateReplacesTheContainersAndIsUpdatingUntilAirflowAnswers() throws Exception {
            Environment environment = updatable("options-env");
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = blockRestart(started);

            realModeService.updateEnvironment("options-env", withOptions(Map.of("core.parallelism", "32")));

            assertTrue(started.await(10, TimeUnit.SECONDS));
            assertEquals(EnvironmentStatus.UPDATING, stored("options-env").getStatus());
            assertEquals("PENDING", stored("options-env").getLastUpdate().getStatus());
            assertThrows(AwsException.class, () -> realModeService.updateEnvironment("options-env",
                    withOptions(Map.of("core.parallelism", "64"))));
            UpdateEnvironmentRequest metadata = new UpdateEnvironmentRequest();
            metadata.setMaxWorkers(3);
            assertThrows(AwsException.class, () -> realModeService.updateEnvironment("options-env", metadata));
            release.countDown();
            awaitStarts(1);
            ready.set(true);
            await().atMost(10, TimeUnit.SECONDS).until(() -> polled(environment) == EnvironmentStatus.AVAILABLE);

            assertEquals("SUCCESS", stored("options-env").getLastUpdate().getStatus());
            assertEquals(Map.of("core.parallelism", "32"), stored("options-env").getAirflowConfigurationOptions());
            verify(proxyManager).stopProxy(realModeService.environmentIdentity(environment));
            verify(environmentManager, Mockito.never()).adoptRunningEnvironment(any());
            verify(environmentManager, Mockito.never()).snapshotDatabase(any(), any());
        }

        @Test
        void anUpdateThatChangesNothingTheContainersStartWithLeavesThemRunning() {
            Environment environment = updatable("same-env");
            environment.setStartupScriptS3Path("startup.sh");
            UpdateEnvironmentRequest request = withOptions(Map.of("core.parallelism", "10"));
            request.setAirflowVersion("2.10.5");
            request.setStartupScriptS3Path("startup.sh");
            request.setMaxWorkers(7);

            assertEquals(EnvironmentStatus.AVAILABLE,
                    realModeService.updateEnvironment("same-env", request).getStatus());

            assertEquals(7, stored("same-env").getMaxWorkers());
            verify(proxyManager, Mockito.never()).stopProxy(any());
        }

        @Test
        void aVersionChangeCopiesTheDatabaseAndTakesItDownForAnOlderVersion() {
            Environment environment = updatable("older-env");
            List<EnvironmentStatus> statuses = new ArrayList<>();
            Mockito.doAnswer(call -> statuses.add(stored("older-env").getStatus()))
                    .when(environmentManager).snapshotDatabase(any(), any());
            Mockito.doAnswer(call -> statuses.add(stored("older-env").getStatus()))
                    .when(environmentManager).downgradeDatabase(any(), any(), any());

            realModeService.updateEnvironment("older-env", toVersion("2.9.3"));
            awaitStarts(1);

            InOrder order = Mockito.inOrder(environmentManager);
            order.verify(environmentManager).pullAirflowImage("2.9.3");
            order.verify(environmentManager).ensureDatabase(environment);
            order.verify(environmentManager).snapshotDatabase(eq(environment), startsWith("airflow_before_"));
            order.verify(environmentManager).downgradeDatabase(environment, "2.10.5", "2.9.3");
            order.verify(environmentManager).restartEnvironment(eq(environment), eq("2.9.3"), any(), any(), any());
            assertEquals(List.of(EnvironmentStatus.CREATING_SNAPSHOT, EnvironmentStatus.UPDATING), statuses);
            ready.set(true);
            await().atMost(10, TimeUnit.SECONDS).until(() -> polled(environment) == EnvironmentStatus.AVAILABLE);
            verify(environmentManager).dropSnapshots(environment);
        }

        /** So what a rule starts on an event can read the environment it is about. */
        @Test
        void anEventIsSentOnceItsStatusIsStored() {
            List<EnvironmentStatus> storedStatuses = new ArrayList<>();
            Mockito.doAnswer(call -> storedStatuses.add(call.getArgument(1) == EnvironmentStatus.DELETED
                    ? EnvironmentStatus.DELETED : stored("seen-env").getStatus()))
                    .when(events).statusChanged(any(), any(), any(), any());

            realModeService.createEnvironment("seen-env", createRequest("arn:aws:s3:::my-bucket", "dags"));
            realModeService.deleteEnvironment("seen-env");

            assertEquals(List.of(EnvironmentStatus.CREATING, EnvironmentStatus.DELETING, EnvironmentStatus.DELETED),
                    storedStatuses);
        }

        @Test
        void eachStatusOfAnUpdateIsSentOnceInOrder() {
            Environment environment = updatable("events-env");

            realModeService.updateEnvironment("events-env", toVersion("2.9.3"));
            awaitStarts(1);
            ready.set(true);
            await().atMost(10, TimeUnit.SECONDS).until(() -> polled(environment) == EnvironmentStatus.AVAILABLE);
            UpdateEnvironmentRequest metadata = new UpdateEnvironmentRequest();
            metadata.setMaxWorkers(3);
            realModeService.updateEnvironment("events-env", metadata);
            realModeService.deleteEnvironment("events-env");

            assertEquals(List.of(EnvironmentStatus.UPDATING, EnvironmentStatus.CREATING_SNAPSHOT,
                    EnvironmentStatus.UPDATING, EnvironmentStatus.AVAILABLE, EnvironmentStatus.DELETING,
                    EnvironmentStatus.DELETED), sentStatuses);
        }

        @Test
        void aNewerVersionBringsTheDatabaseUpItself() {
            Environment environment = updatable("newer-env");
            environment.setAirflowVersion("2.8.4");

            realModeService.updateEnvironment("newer-env", toVersion("2.10.5"));
            awaitStarts(1);

            verify(environmentManager).snapshotDatabase(eq(environment), any());
            verify(environmentManager, Mockito.never()).downgradeDatabase(any(), any(), any());
        }

        @Test
        void anUpdateWhoseContainersDoNotStartGoesBackToTheSettingsBefore() {
            Environment environment = updatable("unstarted-env");
            List<String> snapshots = new ArrayList<>();
            Mockito.doThrow(new IllegalStateException("no such image")).doAnswer(call -> {
                assertEquals(EnvironmentStatus.ROLLING_BACK, stored("unstarted-env").getStatus());
                snapshots.add(environment.getDatabaseSnapshot());
                return null;
            }).when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            realModeService.updateEnvironment("unstarted-env", toVersion("2.9.3"));
            awaitStarts(1);

            assertUpdateFailed(environment, "AIRFLOW_COMPONENT_FAILURE");
            assertEquals(1, snapshots.size());
            assertTrue(snapshots.getFirst().startsWith("airflow_before_"));
            assertNull(environment.getDatabaseSnapshot());
        }

        @Test
        void anUpdateToAStartupScriptThatIsNotInS3GoesBack() {
            Environment environment = updatable("missing-script-env");
            when(s3Service.getObject("my-bucket", "missing.sh"))
                    .thenThrow(new AwsException("NoSuchKey", "The specified key does not exist.", 404));
            UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
            request.setStartupScriptS3Path("missing.sh");

            realModeService.updateEnvironment("missing-script-env", request);
            awaitStarts(1);

            assertUpdateFailed(environment, "INCORRECT_CONFIGURATION");
            assertNull(stored("missing-script-env").getStartupScriptS3Path());
        }

        @Test
        void anUpdateWhoseContainersExitGoesBackAndCanBeUpdatedAgain() {
            Environment environment = updatable("exited-env");
            realModeService.updateEnvironment("exited-env", withOptions(Map.of("core.executor", "None")));
            awaitStarts(1);
            exited.set(true);
            await().atMost(10, TimeUnit.SECONDS)
                    .until(() -> polled(environment) == EnvironmentStatus.ROLLING_BACK);
            exited.set(false);
            awaitStarts(2);

            assertUpdateFailed(environment, "AIRFLOW_COMPONENT_FAILURE");
            UpdateEnvironmentRequest metadata = new UpdateEnvironmentRequest();
            metadata.setMaxWorkers(3);
            assertEquals(EnvironmentStatus.AVAILABLE,
                    realModeService.updateEnvironment("exited-env", metadata).getStatus());
        }

        @Test
        void anEnvironmentThatCannotGoBackIsUnavailableAndGoesBackAtTheNextStart() {
            Environment environment = updatable("stuck-env");
            Mockito.doThrow(new IllegalStateException("Docker is gone"))
                    .when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());

            realModeService.updateEnvironment("stuck-env", toVersion("2.9.3"));

            await().atMost(10, TimeUnit.SECONDS)
                    .until(() -> stored("stuck-env").getStatus() == EnvironmentStatus.UNAVAILABLE);
            assertEquals("FAILED", stored("stuck-env").getLastUpdate().getStatus());
            Mockito.doNothing().when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());
            realModeService.restorePersistedRuntime().join();

            assertUpdateFailed(environment, "AIRFLOW_COMPONENT_FAILURE");
        }

        @Test
        void theCopyARollbackCouldNotPutBackIsStillTheOneToRestoreAfterAnotherUpdate() {
            Environment environment = updatable("twice-stuck-env");
            Mockito.doThrow(new IllegalStateException("Docker is gone"))
                    .when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());
            Mockito.doNothing().doThrow(new IllegalStateException("Docker is still gone"))
                    .when(environmentManager).ensureDatabase(any());
            realModeService.updateEnvironment("twice-stuck-env", toVersion("2.9.3"));
            await().atMost(10, TimeUnit.SECONDS)
                    .until(() -> stored("twice-stuck-env").getStatus() == EnvironmentStatus.UNAVAILABLE);
            String copy = environment.getDatabaseSnapshot();
            assertNotNull(copy);

            await().atMost(10, TimeUnit.SECONDS).ignoreExceptionsInstanceOf(AwsException.class).until(() ->
                    realModeService.updateEnvironment("twice-stuck-env", toVersion("2.8.4")) != null);
            verify(environmentManager, Mockito.timeout(10_000).times(3))
                    .restartEnvironment(any(), any(), any(), any(), any());

            assertEquals(copy, runtimeStore.getForAccount("000000000000", "us-east-1/twice-stuck-env")
                    .orElseThrow().getDatabaseSnapshot());
        }

        @Test
        void anUpdateWhoseAirflowNeverBecomesHealthyGoesBackAndThenIsUnavailable() {
            Environment environment = updatable("hung-env");
            realModeService.updateEnvironment("hung-env", withOptions(Map.of("core.parallelism", "32")));
            awaitStarts(1);
            await().atMost(10, TimeUnit.SECONDS).until(() -> {
                clock.advance(Duration.ofSeconds(1101));
                return polled(environment) == EnvironmentStatus.ROLLING_BACK;
            });
            awaitStarts(2);
            assertEquals(Map.of("core.parallelism", "10"), stored("hung-env").getAirflowConfigurationOptions());

            await().atMost(10, TimeUnit.SECONDS).until(() -> {
                clock.advance(Duration.ofSeconds(1101));
                return polled(environment) == EnvironmentStatus.UNAVAILABLE;
            });

            assertEquals("FAILED", stored("hung-env").getLastUpdate().getStatus());
            assertEquals("Airflow was not healthy in time", stored("hung-env").getLastUpdate().getError().errorMessage());
        }

        @Test
        void anUpdateHasTheWholeTimeToBecomeHealthy() {
            Environment environment = updatable("slow-env");
            realModeService.updateEnvironment("slow-env", withOptions(Map.of("core.parallelism", "32")));
            awaitStarts(1);
            clock.advance(Duration.ofSeconds(1090));

            assertEquals(EnvironmentStatus.UPDATING, polled(environment));
        }

        @Test
        void noOtherUpdateIsTakenWhileTheLastOnesDatabaseCopyIsRemoved() {
            Environment environment = updatable("ending-env");
            List<String> refused = new CopyOnWriteArrayList<>();
            Mockito.doAnswer(call -> {
                refused.add(assertThrows(AwsException.class, () -> realModeService.updateEnvironment("ending-env",
                        toVersion("2.8.4"))).getErrorCode());
                return null;
            }).when(environmentManager).dropSnapshots(any());
            realModeService.updateEnvironment("ending-env", toVersion("2.9.3"));
            awaitStarts(1);
            ready.set(true);

            await().atMost(10, TimeUnit.SECONDS).until(() -> polled(environment) == EnvironmentStatus.AVAILABLE);

            assertEquals(List.of("ValidationException"), refused);
            assertEquals("2.9.3", stored("ending-env").getAirflowVersion());
            assertEquals("SUCCESS", stored("ending-env").getLastUpdate().getStatus());
        }

        @Test
        void anUpdateFlociStoppedBeforeRecordingChangesNothing() {
            Environment environment = updatable("unrecorded-env");
            Environment before = new Environment();
            before.copySettingsFrom(environment);
            runtimeStore.getForAccount("000000000000", "us-east-1/unrecorded-env").orElseThrow()
                    .setUpdatingFrom(before);

            realModeService.restorePersistedRuntime().join();
            ready.set(true);

            assertEquals(EnvironmentStatus.AVAILABLE, polled(environment));
            assertEquals("2.10.5", stored("unrecorded-env").getAirflowVersion());
            assertNull(stored("unrecorded-env").getLastUpdate());
        }

        @Test
        void anotherExecutionRoleReplacesTheContainers() {
            updatable("role-env");
            UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
            request.setExecutionRoleArn("arn:aws:iam::000000000000:role/other");

            realModeService.updateEnvironment("role-env", request);

            awaitStarts(1);
            assertEquals("arn:aws:iam::000000000000:role/other", stored("role-env").getExecutionRoleArn());
            assertEquals(EnvironmentStatus.UPDATING, stored("role-env").getStatus());
        }

        @ParameterizedTest
        @EnumSource(EnvironmentStatus.class)
        void theSessionIsRenewedWhileTheEnvironmentHasContainers(EnvironmentStatus status) {
            Environment environment = storedEnvironment("renew-env", status);
            boolean gone = Set.of(EnvironmentStatus.PENDING, EnvironmentStatus.CREATE_FAILED,
                    EnvironmentStatus.UNAVAILABLE, EnvironmentStatus.DELETING, EnvironmentStatus.DELETED)
                    .contains(status);

            realModeService.renewExecutionRoleSessions();

            verify(environmentManager, Mockito.times(gone ? 0 : 1)).renewExecutionRoleSession(environment);
        }

        @Test
        void aSessionThatCannotBeRenewedDoesNotKeepTheOthersFromIt() {
            Environment first = updatable("renew-a");
            Environment second = updatable("renew-b");
            Mockito.doThrow(new IllegalStateException("Docker is gone"))
                    .when(environmentManager).renewExecutionRoleSession(any());

            realModeService.renewExecutionRoleSessions();

            verify(environmentManager).renewExecutionRoleSession(first);
            verify(environmentManager).renewExecutionRoleSession(second);
        }

        @Test
        void aLogTypeSetToDebugReplacesTheContainers() {
            Environment environment = updatable("debug-env");
            ModuleLoggingConfiguration tasks = new ModuleLoggingConfiguration();
            tasks.setEnabled(true);
            tasks.setLogLevel("DEBUG");
            UpdateEnvironmentRequest request = new UpdateEnvironmentRequest();
            request.setLoggingConfiguration(new LoggingConfiguration());
            request.getLoggingConfiguration().setTaskLogs(tasks);

            realModeService.updateEnvironment("debug-env", request);

            awaitStarts(1);
            assertEquals(EnvironmentStatus.UPDATING, stored("debug-env").getStatus());
        }

        @Test
        void anEnvironmentWhoseUpdateFailedIsStillUpdateFailedAfterARestart() {
            Environment environment = updatable("failed-before-env");
            environment.setStatus(EnvironmentStatus.UPDATE_FAILED);
            environment.setLastUpdate(new Environment.LastUpdate("FAILED", Instant.parse("2026-12-01T00:00:00Z"),
                    "FORCED"));
            environment.getLastUpdate().setError(
                    new Environment.UpdateError("AIRFLOW_COMPONENT_FAILURE", "A container exited"));

            realModeService.restorePersistedRuntime().join();

            assertEquals(EnvironmentStatus.MAINTENANCE, stored("failed-before-env").getStatus());
            assertUpdateFailed(environment, "AIRFLOW_COMPONENT_FAILURE");
        }

        @Test
        void aRollbackFlociStoppedAtTheEndOfIsStillAFailedUpdate() {
            Environment environment = updatable("almost-back-env");
            environment.setStatus(EnvironmentStatus.ROLLING_BACK);
            environment.setLastUpdate(new Environment.LastUpdate("PENDING", Instant.parse("2026-12-01T00:00:00Z"),
                    "FORCED"));
            environment.getLastUpdate().setError(
                    new Environment.UpdateError("AIRFLOW_COMPONENT_FAILURE", "A container exited"));

            realModeService.restorePersistedRuntime().join();

            assertUpdateFailed(environment, "AIRFLOW_COMPONENT_FAILURE");
        }

        @Test
        void aStartThatEndsLateLeavesTheOneAfterItToItself() throws Exception {
            Environment environment = updatable("late-env");
            CountDownLatch ending = new CountDownLatch(1);
            CountDownLatch retrying = new CountDownLatch(1);
            CountDownLatch retry = new CountDownLatch(1);
            Mockito.doThrow(new IllegalStateException("Docker is gone")).doThrow(new IllegalStateException("still"))
                    .doAnswer(call -> {
                        retrying.countDown();
                        assertTrue(retry.await(10, TimeUnit.SECONDS));
                        return null;
                    }).when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());
            // The record's write as UNAVAILABLE is the last thing the failed rollback does before it ends.
            Mockito.doAnswer(call -> {
                call.callRealMethod();
                if (environment.getStatus() == EnvironmentStatus.UNAVAILABLE && ending.getCount() > 0) {
                    ending.countDown();
                    realModeService.updateEnvironment("late-env", withOptions(Map.of("core.parallelism", "64")));
                }
                return null;
            }).when(environmentStore).putForAccount(any(), eq("us-east-1/late-env"), any());

            realModeService.updateEnvironment("late-env", withOptions(Map.of("core.parallelism", "32")));
            assertTrue(ending.await(10, TimeUnit.SECONDS));
            assertTrue(retrying.await(10, TimeUnit.SECONDS));
            ready.set(true);

            await().during(Duration.ofMillis(300)).atMost(10, TimeUnit.SECONDS)
                    .until(() -> polled(environment) == EnvironmentStatus.UPDATING);
            retry.countDown();
            awaitStarts(1);
            await().atMost(10, TimeUnit.SECONDS).until(() -> polled(environment) == EnvironmentStatus.AVAILABLE);
        }

        @Test
        void anUpdateFlociStoppedDuringGoesBackAtTheNextStart() {
            Environment environment = storedEnvironment("interrupted-env", EnvironmentStatus.CREATING_SNAPSHOT);
            environment.setAirflowConfigurationOptions(Map.of("core.parallelism", "10"));
            Environment before = new Environment();
            before.copySettingsFrom(environment);
            environment.setAirflowVersion("2.9.3");
            environment.setLastUpdate(new Environment.LastUpdate("PENDING", Instant.parse("2026-12-01T00:00:00Z"),
                    "FORCED"));
            storedSecrets(environment);
            runtimeStore.getForAccount("000000000000", "us-east-1/interrupted-env").orElseThrow()
                    .setUpdatingFrom(before);

            realModeService.restorePersistedRuntime().join();

            assertEquals(EnvironmentStatus.ROLLING_BACK, stored("interrupted-env").getStatus());
            assertEquals("airflow_before_" + Instant.parse("2026-12-01T00:00:00Z").toEpochMilli(),
                    environment.getDatabaseSnapshot());
            verify(environmentManager, Mockito.never()).adoptRunningEnvironment(any());
            verify(environmentManager).restartEnvironment(eq(environment), eq("2.10.5"), any(), any(), any());
            when(environmentManager.isReady(environment)).thenReturn(true);
            assertUpdateFailed(environment, "AIRFLOW_COMPONENT_FAILURE");
        }

        @Test
        void anEnvironmentDeletedDuringItsUpdateIsRemoved() throws Exception {
            updatable("deleted-update-env");
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = blockRestart(started);
            realModeService.updateEnvironment("deleted-update-env", toVersion("2.9.3"));
            assertTrue(started.await(10, TimeUnit.SECONDS));

            assertEquals(EnvironmentStatus.DELETING,
                    realModeService.deleteEnvironment("deleted-update-env").getStatus());
            release.countDown();

            await().atMost(10, TimeUnit.SECONDS).until(() -> environmentStore
                    .getForAccount("000000000000", "us-east-1/deleted-update-env").isEmpty());
            verify(environmentManager).stopEnvironment(any());
        }

        /** Holds the restore's restart, once it has begun, until the returned latch is released. */
        private CountDownLatch blockRestart(CountDownLatch started) {
            CountDownLatch release = new CountDownLatch(1);
            Mockito.doAnswer(invocation -> {
                started.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                return null;
            }).when(environmentManager).restartEnvironment(any(), any(), any(), any(), any());
            return release;
        }

        /** An environment as Floci reads it back after a restart: what storage keeps, none of what it holds in memory. */
        private Environment storedEnvironment(String name, EnvironmentStatus status) {
            Environment environment = new Environment();
            environment.setName(name);
            environment.setArn("arn:aws:airflow:us-east-1:000000000000:environment/" + name);
            environment.setCreatedAt(Instant.parse("2026-11-01T00:00:00Z"));
            environment.setStatus(status);
            environment.setAirflowVersion("2.10.5");
            environment.setSourceBucketArn("arn:aws:s3:::my-bucket");
            environment.setDagS3Path("dags");
            environment.setWebserverUrl("http://floci.test:8705");
            environmentStore.putForAccount("000000000000", "us-east-1/" + name, environment);
            return environment;
        }

        private void storedSecrets(Environment environment) {
            EnvironmentRuntime runtime = new EnvironmentRuntime();
            runtime.setEnvironmentCreatedAt(environment.getCreatedAt());
            runtime.setDbPassword("saved-db-pw");
            runtime.setFernetKey("saved-fernet-key");
            runtime.setAirflowAdminPassword("saved-admin-pw");
            runtimeStore.putForAccount("000000000000", "us-east-1/" + environment.getName(), runtime);
        }

        /** How many times the environment's record has been written to storage. */
        private long writesOf(String name) {
            return Mockito.mockingDetails(environmentStore).getInvocations().stream()
                    .filter(invocation -> "putForAccount".equals(invocation.getMethod().getName())
                            && ("us-east-1/" + name).equals(invocation.getArgument(1)))
                    .count();
        }

        private Environment stored(String name) {
            return environmentStore.getForAccount("000000000000", "us-east-1/" + name).orElseThrow();
        }
    }

    @Test
    void restoreLeavesMockEnvironmentsAlone() {
        mwaaService.createEnvironment("mock-env", createRequest("arn:aws:s3:::my-bucket", "dags"));

        assertTrue(mwaaService.restorePersistedRuntime().isDone());
        assertEquals(EnvironmentStatus.AVAILABLE, mwaaService.getEnvironment("mock-env").getStatus());
    }

    @Test
    void theSecretsAnEnvironmentRunsWithAreNeverInTheEnvironmentAsReturned() throws Exception {
        Environment environment = new Environment();
        environment.setName("secret-env");
        environment.setDbPassword("db-secret");
        environment.setFernetKey("fernet-secret");
        environment.setAirflowAdminPassword("admin-secret");

        String json = JacksonConfig.jsonMapper().writeValueAsString(environment);

        assertFalse(json.contains("db-secret"), json);
        assertFalse(json.contains("fernet-secret"), json);
        assertFalse(json.contains("admin-secret"), json);
    }
}
