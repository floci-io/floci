package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.LinkSigner;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrPersistentAppUi;
import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.aws.services.emrserverless.SparkJobRunner;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.floci.aws.services.emr.EmrServiceFixture.ACCOUNT;
import static io.floci.aws.services.emr.EmrServiceFixture.REGION;
import static io.floci.aws.services.emr.EmrServiceFixture.cluster;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * On-cluster application UI links in the docker runner mode ({@link EmrAppUiService}): an interface of the cluster's
 * primary node opens on a host of its own, which routes to the node's port, its pages' links to the node's other
 * interfaces made the browser's; until the node runs, the link starts it and is not ready.
 */
@ResourceLock(ParallelLocks.PORTS)
class EmrOnClusterAppUiTest {

    private static final int RESOURCE_MANAGER = EmrClusterStorage.RESOURCE_MANAGER_WEB_PORT;
    private static final int JOB_HISTORY = EmrServerlessSparkRunner.JOB_HISTORY_WEB_PORT;
    private static final ContainerLifecycleManager.EndpointInfo RESOURCE_MANAGER_ON_HOST =
            new ContainerLifecycleManager.EndpointInfo("localhost", 32801);

    private final RecordingRunner runner = new RecordingRunner();
    private final EmrServiceFixture fixture = EmrServiceFixture.docker(runner, mock(IamService.class));
    private final EmrAppUiService appUis = new EmrAppUiService(
            AccountAwareStorageBackend.<EmrPersistentAppUi>inMemory(ACCOUNT), fixture.service,
            new RegionResolver(REGION, ACCOUNT), fixture.clock, "http://localhost:4566", LinkSigner.withNewKey());

    @Test
    void theResourceManagersLinkOpensItOnAHostOfItsOwnWhoseLinksToTheNodesOtherInterfacesAreTheBrowsers() {
        fixture.clusterStorage.webInterfaces.put(RESOURCE_MANAGER, RESOURCE_MANAGER_ON_HOST);
        EmrCluster cluster = yarnCluster();

        EmrAppUiService.Presigned link = appUis.onClusterUrl(cluster.getId(), null, null, false);

        assertTrue(link.ready());
        URI url = URI.create(link.url());
        assertEquals("/cluster", url.getPath());
        assertTrue(url.getAuthority().matches("[a-z2-7]{26}-8088\\.emrappui\\.localhost:4566"), link.url());
        String secret = url.getHost().substring(0, 26);
        AppUiRoute route = appUis.route(url.getAuthority(), "http");
        assertNull(route.refusal());
        assertEquals("localhost", route.host());
        assertEquals(32801, route.port());
        String primary = EmrService.masterPrivateDnsName(cluster);
        assertEquals("http://" + secret + "-" + JOB_HISTORY + ".emrappui.localhost:4566",
                route.rewrites().get("http://" + primary + ":" + JOB_HISTORY));
        assertEquals("http://" + secret + "-" + RESOURCE_MANAGER + ".emrappui.localhost:4566",
                route.rewrites().get("http://" + primary + ":" + RESOURCE_MANAGER));
        // The NodeManager of a primary node that works, as on a cluster of one node.
        assertTrue(route.rewrites().containsKey("http://" + primary + ":" + EmrClusterStorage.NODE_MANAGER_WEB_PORT));
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void eachInterfaceLandsOnTheApplicationAskedFor() {
        fixture.clusterStorage.webInterfaces.put(RESOURCE_MANAGER, RESOURCE_MANAGER_ON_HOST);
        String clusterId = yarnCluster().getId();
        String application = "application_1763395200000_0002";

        assertEquals("/cluster/app/" + application,
                path(appUis.onClusterUrl(clusterId, "ResourceManager", application, false)));
        assertEquals("/proxy/" + application + "/",
                path(appUis.onClusterUrl(clusterId, "ApplicationMaster", application, false)));
        assertEquals("/jobhistory/job/job_1763395200000_0002",
                path(appUis.onClusterUrl(clusterId, "JobHistoryServer", application, false)));
        assertTrue(appUis.onClusterUrl(clusterId, "JobHistoryServer", null, false).url().contains("-19888."));
        // A cluster with Spark: its Spark History Server, on the primary node.
        EmrAppUiService.Presigned history = appUis.onClusterUrl(clusterId, "SparkHistoryServer", application, false);
        assertTrue(history.url().contains("-18080.emrappui."), history.url());
        assertEquals("/history/" + application + "/", path(history));
        assertEquals("/", path(appUis.onClusterUrl(clusterId, "SparkHistoryServer", null, false)));
        // A cluster with Hadoop: its YARN timeline server's application history.
        EmrAppUiService.Presigned timeline = appUis.onClusterUrl(clusterId, "YarnTimelineService", application, false);
        assertTrue(timeline.url().contains("-8188.emrappui."), timeline.url());
        assertEquals("/applicationhistory/app/" + application, path(timeline));
    }

    @Test
    void aClusterWithTezOpensItsTezUiOnTheApplicationAskedFor() {
        fixture.clusterStorage.webInterfaces.put(EmrClusterStorage.TEZ_UI_PORT,
                new ContainerLifecycleManager.EndpointInfo("localhost", 32802));
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster cluster = cluster("tez", true);
        cluster.setReleaseLabel("emr-7.5.0");
        cluster.setApplications("[{\"Name\":\"Hadoop\"},{\"Name\":\"Hive\"},{\"Name\":\"Tez\"}]");
        String clusterId = fixture.service.runJobFlow(cluster, REGION).getId();

        URI tez = URI.create(appUis.onClusterUrl(clusterId, "TezUI", "application_1_0001", false).url());

        assertTrue(tez.getAuthority().contains("-8080.emrappui."), tez.toString());
        assertEquals("/tez-ui/", tez.getPath());
        assertEquals("/app/application_1_0001", tez.getFragment());
        // Its page asks the timeline server and the ResourceManager, on their own hosts under the same link.
        String secret = tez.getHost().substring(0, 26);
        AppUiRoute route = appUis.route(tez.getAuthority(), "http");
        String primary = EmrService.masterPrivateDnsName(fixture.service.describeCluster(clusterId));
        assertEquals("http://" + secret + "-8188.emrappui.localhost:4566",
                route.rewrites().get("http://" + primary + ":8188"));
    }

    @Test
    void theYarnInterfacesOfAClusterWithPemCertificatesAreReachedOverHttpsAndTheirHttpsLinksAreTheBrowsers() {
        fixture.clusterStorage.webInterfaces.put(RESOURCE_MANAGER, RESOURCE_MANAGER_ON_HOST);
        fixture.clusterStorage.webInterfaces.put(EmrServerlessSparkRunner.JOB_HISTORY_HTTPS_PORT,
                new ContainerLifecycleManager.EndpointInfo("localhost", 32803));
        fixture.service.createSecurityConfiguration("pem", """
                {"EncryptionConfiguration": {"EnableInTransitEncryption": true, "EnableAtRestEncryption": false,
                  "InTransitEncryptionConfiguration": {"TLSCertificateConfiguration": {
                    "CertificateProviderType": "PEM", "S3Object": "s3://certificates/certs.zip"}}}}""", REGION);
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("tls", true);
        requested.setReleaseLabel("emr-7.5.0");
        requested.setApplications("[{\"Name\":\"Hadoop\"},{\"Name\":\"Spark\"}]");
        requested.setSecurityConfiguration("pem");
        EmrCluster cluster = fixture.service.runJobFlow(requested, REGION);

        URI url = URI.create(appUis.onClusterUrl(cluster.getId(), null, null, false).url());
        AppUiRoute route = appUis.route(url.getAuthority(), "http");

        // The ResourceManager serves HTTPS on its own port, which the proxy reaches, its certificate taken as it is.
        assertTrue(route.tls());
        String secret = url.getHost().substring(0, 26);
        String primary = EmrService.masterPrivateDnsName(cluster);
        assertEquals("http://" + secret + "-" + RESOURCE_MANAGER + ".emrappui.localhost:4566",
                route.rewrites().get("https://" + primary + ":" + RESOURCE_MANAGER));
        // Its JobHistory server, the timeline server and the NodeManager of a primary node that works, on their HTTPS
        // ports.
        int jobHistory = EmrServerlessSparkRunner.JOB_HISTORY_HTTPS_PORT;
        assertEquals("http://" + secret + "-" + jobHistory + ".emrappui.localhost:4566",
                route.rewrites().get("https://" + primary + ":" + jobHistory));
        assertTrue(route.rewrites().containsKey("https://" + primary + ":" + EmrClusterStorage.TIMELINE_WEB_PORT));
        assertTrue(route.rewrites().containsKey("https://" + primary + ":"
                + EmrClusterStorage.NODE_MANAGER_HTTPS_PORT));
        assertFalse(route.rewrites().containsKey("http://" + primary + ":" + JOB_HISTORY));
        URI history = URI.create(appUis.onClusterUrl(cluster.getId(), "JobHistoryServer", null, false).url());
        assertTrue(history.getAuthority().contains("-19890."), history.toString());
        assertTrue(appUis.route(history.getAuthority(), "http").tls());
        // Spark's History Server on its own HTTPS port, where its HTTP one, which YARN's links to an ended application
        // name on a release that links over HTTP, sends a browser.
        URI spark = URI.create(appUis.onClusterUrl(cluster.getId(), "SparkHistoryServer", null, false).url());
        assertTrue(spark.getAuthority().contains("-18480."), spark.toString());
        String sparkHistory = "http://" + secret + "-18480.emrappui.localhost:4566";
        assertEquals(sparkHistory, route.rewrites().get("https://" + primary + ":18480"));
        assertEquals(sparkHistory, route.rewrites().get("http://" + primary + ":18080"));
        assertFalse(route.rewrites().containsKey("https://" + primary + ":18080"));
        fixture.clusterStorage.webInterfaces.put(EmrServerlessSparkRunner.SPARK_HISTORY_HTTPS_PORT,
                new ContainerLifecycleManager.EndpointInfo("localhost", 32804));
        assertTrue(appUis.route(spark.getAuthority(), "http").tls());
    }

    @Test
    void aLinkAskedBeforeThePrimaryNodeRunsStartsItOnceAndIsNotReadyUntilThen() {
        String clusterId = yarnCluster().getId();

        EmrAppUiService.Presigned first = appUis.onClusterUrl(clusterId, null, null, false);
        EmrAppUiService.Presigned second = appUis.onClusterUrl(clusterId, null, null, false);

        assertFalse(first.ready());
        assertFalse(second.ready());
        // One start, its command run as a step's on the cluster, its HDFS and YARN started first.
        assertEquals(1, fixture.stepThreadsWaiting());
        AppUiRoute notYet = appUis.route(URI.create(first.url()).getAuthority(), "http");
        assertEquals(503, notYet.status());
        assertEquals(EmrAppUiService.NOT_READY, notYet.refusal());
        fixture.runStepThread();
        assertEquals(List.of("true"), runner.jobs.get(0).command());
        fixture.clusterStorage.webInterfaces.put(RESOURCE_MANAGER, RESOURCE_MANAGER_ON_HOST);
        assertNull(appUis.route(URI.create(first.url()).getAuthority(), "http").refusal());
        assertTrue(appUis.onClusterUrl(clusterId, null, null, false).ready());
    }

    @Test
    void aLinkPastItsHourNotThisProcesssOrForAnotherPortIsRefused() {
        fixture.clusterStorage.webInterfaces.put(RESOURCE_MANAGER, RESOURCE_MANAGER_ON_HOST);
        String authority = URI.create(appUis.onClusterUrl(yarnCluster().getId(), null, null, false).url())
                .getAuthority();
        String secret = authority.substring(0, 26);

        assertEquals(404, appUis.route(secret + "-9870.emrappui.localhost:4566", "http").status());
        assertEquals(403, appUis.route("a".repeat(26) + "-8088.emrappui.localhost:4566", "http").status());
        // Not a link's host at all, which goes on to the rest of Floci.
        assertNull(appUis.route("bucket.emrappui.localhost:4566", "http"));
        fixture.clock.advance(EmrAppUiService.VALIDITY);
        AppUiRoute expired = appUis.route(authority, "http");
        assertEquals(403, expired.status());
        assertEquals(EmrAppUiController.INVALID, expired.refusal());
    }

    @Test
    void aClusterWithTezButNeitherHiveNorPigHasNoTezUiAsItsImageHasNoTez() {
        fixture.clusterStorage.webInterfaces.put(EmrClusterStorage.TEZ_UI_PORT,
                new ContainerLifecycleManager.EndpointInfo("localhost", 32802));
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster cluster = cluster("tez-alone", true);
        cluster.setReleaseLabel("emr-7.5.0");
        cluster.setApplications("[{\"Name\":\"Hadoop\"},{\"Name\":\"Spark\"},{\"Name\":\"Tez\"}]");
        String clusterId = fixture.service.runJobFlow(cluster, REGION).getId();

        EmrAppUiService.Presigned tez = appUis.onClusterUrl(clusterId, "TezUI", null, false);

        assertTrue(tez.url().startsWith("http://localhost:4566" + EmrAppUiService.PATH + "?"), tez.url());
        assertTrue(appUis.onClusterUrl(clusterId, "YarnTimelineService", null, false).url().contains("-8188."));
    }

    @Test
    void aLinkOfAClusterThatHasEndedReachesNothing() {
        fixture.clusterStorage.webInterfaces.put(RESOURCE_MANAGER, RESOURCE_MANAGER_ON_HOST);
        String clusterId = yarnCluster().getId();
        String authority = URI.create(appUis.onClusterUrl(clusterId, null, null, false).url()).getAuthority();
        assertNull(appUis.route(authority, "http").refusal());

        fixture.service.terminateJobFlows(List.of(clusterId));
        AppUiRoute ended = appUis.route(authority, "http");

        // Its node's port, still within the link's hour, may be another container's by then.
        assertEquals(404, ended.status());
        assertEquals(String.format(EmrAppUiService.CLUSTER_ENDED, clusterId), ended.refusal());
    }

    @Test
    void aPortFoundOnThePrimaryNodeIsAskedForAgainAfterAFewSeconds() {
        fixture.clusterStorage.webInterfaces.put(RESOURCE_MANAGER, RESOURCE_MANAGER_ON_HOST);
        String authority = URI.create(appUis.onClusterUrl(yarnCluster().getId(), null, null, false).url())
                .getAuthority();
        assertEquals(32801, appUis.route(authority, "http").port());
        // The node started again, its port published anew.
        fixture.clusterStorage.webInterfaces.put(RESOURCE_MANAGER,
                new ContainerLifecycleManager.EndpointInfo("localhost", 32901));

        assertEquals(32801, appUis.route(authority, "http").port());
        fixture.clock.advance(Duration.ofSeconds(10));
        assertEquals(32901, appUis.route(authority, "http").port());
    }

    @Test
    void anInterfaceFlociDoesNotRunOpensFlocisOwnPage() {
        fixture.clusterStorage.webInterfaces.put(RESOURCE_MANAGER, RESOURCE_MANAGER_ON_HOST);

        EmrAppUiService.Presigned link = appUis.onClusterUrl(yarnCluster().getId(), "TezUI", null, false);

        assertTrue(link.ready());
        assertTrue(link.url().startsWith("http://localhost:4566" + EmrAppUiService.PATH + "?"), link.url());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    /**
     * Each request through a live interface's link keeps its cluster busy for its AutoTerminationPolicy until the next
     * look at its work, a minute on; once they stop, the cluster's idle time counts from that look.
     */
    @Test
    void aLinksRequestsKeepItsClusterBusyForItsAutoTerminationPolicy() {
        fixture.clusterStorage.webInterfaces.put(RESOURCE_MANAGER, RESOURCE_MANAGER_ON_HOST);
        String clusterId = yarnCluster().getId();
        fixture.service.putAutoTerminationPolicy(clusterId,
                EmrService.SNAPSHOT_MAPPER.readTree("{\"IdleTimeout\":60}"));
        String host = URI.create(appUis.onClusterUrl(clusterId, null, null, false).url()).getAuthority();

        for (int minute = 0; minute < 5; minute++) {
            assertNull(appUis.route(host, "http").refusal());
            fixture.pass(Duration.ofMinutes(1));
        }
        fixture.pass(Duration.ofSeconds(30));
        EmrCluster busy = fixture.service.describeCluster(clusterId);
        assertEquals("WAITING", busy.getState());
        Instant busyUntil = Collections.max(busy.getWorkUntil().values());
        fixture.pass(Duration.ofMinutes(1));
        assertEquals("WAITING", fixture.service.describeCluster(clusterId).getState());
        fixture.pass(Duration.ofMinutes(1));

        EmrCluster ended = fixture.service.describeCluster(clusterId);
        assertEquals("TERMINATED", ended.getState());
        assertEquals(busyUntil.plusSeconds(60), ended.getEndDateTime());
    }

    private EmrCluster yarnCluster() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster cluster = cluster("app-uis", true);
        cluster.setReleaseLabel("emr-7.5.0");
        cluster.setApplications("[{\"Name\":\"Hadoop\"},{\"Name\":\"Spark\"}]");
        return fixture.service.runJobFlow(cluster, REGION);
    }

    private static String path(EmrAppUiService.Presigned link) {
        return URI.create(link.url()).getPath();
    }

    /** Runs each command at once, as the Docker runner would. */
    private static final class RecordingRunner implements SparkJobRunner {
        final List<Job> jobs = new CopyOnWriteArrayList<>();

        @Override
        public Outcome run(Job job, Progress progress) {
            jobs.add(job);
            progress.started();
            return Outcome.exitedWith(0);
        }

        @Override
        public void stop(String runId) {
        }

        @Override
        public void removeLeftoverDrivers(String service) {
        }
    }
}
