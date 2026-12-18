package io.floci.aws.services.codeartifact;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.services.codeartifact.CodeArtifactService.AuthorizationTokenScope;
import io.floci.aws.services.codeartifact.ReposiliteSidecarClient.DeployOutcome;
import io.floci.aws.services.codeartifact.ReposiliteSidecarClient.FetchedArtifact;
import io.floci.aws.services.codeartifact.ReposiliteSidecarClient.StreamedArtifact;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link CodeArtifactMavenController#fetch}'s own decision of when to ask {@link
 * CodeArtifactMavenExternalConnectionImporter} to attempt an external-connection import at all,
 * not the importer's or {@link ReposiliteSidecarClient}'s own logic, which each have their own
 * tests, and {@link CodeArtifactMavenController#deploy}'s refusal of a package whose origin
 * configuration blocks publish. Both collaborators are mocked, so no real sidecar or network call
 * ever happens here.
 */
class CodeArtifactMavenControllerTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "123456789012";
    private static final String DOMAIN = "dom";
    private static final String REPOSITORY = "repo";
    private static final String REPO_ID = "repo-id";
    private static final String METADATA_GAV = "com/example/widget/maven-metadata.xml";

    private CodeArtifactService service;
    private ReposiliteSidecarClient reposilite;
    private CodeArtifactMavenExternalConnectionImporter externalConnectionImporter;
    private CodeArtifactMavenUpstreamRepositoryImporter upstreamRepositoryImporter;
    private CodeArtifactMavenController controller;
    private HttpHeaders headers;

    @BeforeEach
    void setUp() {
        service = mock(CodeArtifactService.class);
        reposilite = mock(ReposiliteSidecarClient.class);
        externalConnectionImporter = mock(CodeArtifactMavenExternalConnectionImporter.class);
        upstreamRepositoryImporter = mock(CodeArtifactMavenUpstreamRepositoryImporter.class);
        controller = new CodeArtifactMavenController(service, reposilite, externalConnectionImporter,
                upstreamRepositoryImporter, mock(CodeArtifactPackageAuthorizer.class));
        headers = mock(HttpHeaders.class);
        when(headers.getHeaderString(HttpHeaders.AUTHORIZATION)).thenReturn("Bearer some-token");
        when(service.resolveAuthorizationToken("some-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope(OWNER, REGION)));
        when(service.ensureFormatContainerId("maven", REGION, DOMAIN, OWNER, REPOSITORY)).thenReturn(REPO_ID);
        // service is a mock, so its own real stageAssetBody (which the controller now calls to
        // stream a deploy's body to disk) never runs; stubbed here to actually stage to a real
        // temp file, the same real behavior the controller depends on, so content-length/byte
        // accounting downstream of it reflects what was actually uploaded rather than a null Path.
        when(service.stageAssetBody(any())).thenAnswer(invocation -> {
            InputStream in = invocation.getArgument(0);
            Path staged = Files.createTempFile("maven-controller-test-", ".bin");
            Files.copy(in, staged, StandardCopyOption.REPLACE_EXISTING);
            return staged;
        });
        doAnswer(invocation -> {
            Files.deleteIfExists(invocation.getArgument(0));
            return null;
        }).when(service).deleteStagedAssetBody(any());
    }

    /**
     * Raised by Greptile's review: once a bare group/artifact-level {@code maven-metadata.xml}
     * import ever succeeds, a local copy exists from then on, so the old miss-only gate
     * ({@code artifact.isEmpty()}) would never let a later request try the importer again, and a
     * public release published after that first import would stay invisible to every version
     * range or dynamic version indefinitely. This exact path is now always retried, so a second
     * request still picks up whatever the importer merges in afterward.
     */
    @Test
    void aSecondRequestForBareMetadataStillAttemptsAFreshImportEvenWhenALocalCopyAlreadyExists() {
        StreamedArtifact stale = new StreamedArtifact(
                new ByteArrayInputStream("<metadata/>".getBytes(StandardCharsets.UTF_8)), 11, "application/xml");
        byte[] refreshedBytes = "<metadata><refreshed/></metadata>".getBytes(StandardCharsets.UTF_8);
        StreamedArtifact refreshed = new StreamedArtifact(new ByteArrayInputStream(refreshedBytes),
                refreshedBytes.length, "application/xml");
        when(reposilite.fetchArtifactStreamed(REPO_ID, METADATA_GAV)).thenReturn(Optional.of(stale))
                .thenReturn(Optional.of(refreshed));
        when(externalConnectionImporter.tryImport(REGION, DOMAIN, OWNER, REPOSITORY, REPO_ID, METADATA_GAV))
                .thenReturn(true);

        Response response = controller.fetch(headers, DOMAIN, REPOSITORY, METADATA_GAV);

        assertEquals(200, response.getStatus());
        assertEquals("<metadata><refreshed/></metadata>",
                new String(readEntity(response), StandardCharsets.UTF_8));
        verify(externalConnectionImporter).tryImport(REGION, DOMAIN, OWNER, REPOSITORY, REPO_ID, METADATA_GAV);
    }

    /**
     * The counterpart that keeps the always-retry behavior scoped to bare metadata: a fixed
     * version's own asset never changes once retained, so re-asking the importer for it on every
     * request a local copy already answers would just be wasted external-connection traffic.
     */
    @Test
    void aFixedVersionAssetIsNotReimportedOnceALocalCopyAlreadyExists() {
        String versionGav = "com/example/widget/1.0/widget-1.0.jar";
        byte[] realBytes = "real-bytes".getBytes(StandardCharsets.UTF_8);
        StreamedArtifact existing = new StreamedArtifact(new ByteArrayInputStream(realBytes), realBytes.length,
                "application/java-archive");
        when(reposilite.fetchArtifactStreamed(REPO_ID, versionGav)).thenReturn(Optional.of(existing));

        Response response = controller.fetch(headers, DOMAIN, REPOSITORY, versionGav);

        assertEquals(200, response.getStatus());
        verify(externalConnectionImporter, never()).tryImport(any(), any(), any(), any(), any(), any());
    }

    private static final String LISTED_METADATA = """
            <metadata>
              <groupId>com.example</groupId>
              <artifactId>widget</artifactId>
              <versioning>
                <latest>2.0</latest>
                <release>2.0</release>
                <versions>
                  <version>1.0</version>
                  <version>2.0</version>
                </versions>
              </versioning>
            </metadata>
            """;

    private static StreamedArtifact streamed(String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        return new StreamedArtifact(new ByteArrayInputStream(bytes), bytes.length, "application/xml");
    }

    /**
     * A version a status change hid is left out of the metadata's version list, the one a version range resolves
     * against (the User Guide's packages overview: "not included in the list of versions returned to package
     * managers"); {@code latest} and {@code release} stay, as an npm packument's dist-tags do.
     */
    @Test
    void theMetadataLeavesAVersionAStatusChangeHidOutOfItsVersionList() {
        when(reposilite.fetchArtifactStreamed(REPO_ID, METADATA_GAV))
                .thenReturn(Optional.of(streamed(LISTED_METADATA)));
        when(service.containerBackedVersionsLeftOffPackageLists(OWNER, REGION, DOMAIN, REPOSITORY, "maven",
                "com.example", "widget")).thenReturn(Set.of("2.0"));

        Response response = controller.fetch(headers, DOMAIN, REPOSITORY, METADATA_GAV);

        assertEquals(200, response.getStatus());
        assertEquals(listedOnly("1.0"), new String((byte[]) response.getEntity(), StandardCharsets.UTF_8));
    }

    /** The version list {@code LISTED_METADATA} holds as served with only {@code version} left in it. */
    private static String listedOnly(String version) {
        return "<metadata><groupId>com.example</groupId><artifactId>widget</artifactId><versioning>"
                + "<latest>2.0</latest><release>2.0</release><versions><version>" + version + "</version></versions>"
                + "</versioning></metadata>";
    }

    /**
     * The metadata of an artifact whose name ends in {@code -SNAPSHOT} sits where a snapshot version's would, so its
     * path is read at artifact level too, as the publish check reads it.
     */
    @Test
    void theMetadataOfAnArtifactNamedLikeASnapshotIsFilteredByThatArtifact() {
        String gav = "com/example/widget-SNAPSHOT/maven-metadata.xml";
        when(reposilite.fetchArtifactStreamed(REPO_ID, gav)).thenReturn(Optional.of(streamed(LISTED_METADATA)));
        when(service.containerBackedVersionsLeftOffPackageLists(OWNER, REGION, DOMAIN, REPOSITORY, "maven",
                "com.example", "widget-SNAPSHOT")).thenReturn(Set.of("2.0"));

        Response response = controller.fetch(headers, DOMAIN, REPOSITORY, gav);

        assertEquals(listedOnly("1.0"), new String((byte[]) response.getEntity(), StandardCharsets.UTF_8));
    }

    /** A checksum sibling of the metadata is that of the list as served, so a client verifying it still agrees. */
    @Test
    void theMetadataChecksumIsThatOfTheListAsServed() {
        byte[] stored = LISTED_METADATA.getBytes(StandardCharsets.UTF_8);
        when(reposilite.fetchArtifactStreamed(REPO_ID, METADATA_GAV + ".sha1"))
                .thenReturn(Optional.of(streamed(Digests.sha1Hex(stored))));
        when(reposilite.fetchArtifact(REPO_ID, METADATA_GAV))
                .thenReturn(Optional.of(new FetchedArtifact(stored, "application/xml")));
        when(service.containerBackedVersionsLeftOffPackageLists(OWNER, REGION, DOMAIN, REPOSITORY, "maven",
                "com.example", "widget")).thenReturn(Set.of("1.0"));

        Response response = controller.fetch(headers, DOMAIN, REPOSITORY, METADATA_GAV + ".sha1");

        assertEquals(Digests.sha1Hex(listedOnly("2.0").getBytes(StandardCharsets.UTF_8)),
                new String((byte[]) response.getEntity(), StandardCharsets.UTF_8));
    }

    /** A version is read as XML reads it: by its decoded text, under whatever namespace prefix the file uses. */
    @Test
    void withoutVersionsReadsAnEncodedVersionUnderANamespacePrefix() {
        String prefixed = "<m:metadata xmlns:m=\"http://maven.apache.org/METADATA/1.1.0\"><m:versioning><m:versions>"
                + "<m:version>1.&#48;</m:version><m:version>2.0</m:version></m:versions></m:versioning></m:metadata>";

        assertEquals("<metadata><versioning><versions><version>2.0</version></versions></versioning></metadata>",
                CodeArtifactMavenController.withoutVersions(prefixed, Set.of("1.0")));
    }

    @Test
    void withoutVersionsLeavesAMetadataWithNoVersionListAsItIs() {
        String noList = "<metadata><versioning><latest>1.0</latest></versioning></metadata>";

        assertEquals(noList, CodeArtifactMavenController.withoutVersions(noList, Set.of("1.0")));
    }

    private static byte[] readEntity(Response response) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ((StreamingOutput) response.getEntity()).write(out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    /**
     * Issue #7116: a package whose origin configuration sets publish:BLOCK must refuse a real mvn
     * deploy the way PublishPackageVersion already refuses it for the generic format, before
     * anything reaches Reposilite, so not even a byte-identical redeploy gets through.
     */
    @Test
    void aDeployToAPackageWhoseOriginConfigurationBlocksPublishIsRefusedWithoutReachingReposilite() {
        blockPublish("com.example", "widget");

        Response response = controller.deploy(headers, DOMAIN, REPOSITORY, "com/example/widget/1.0/widget-1.0.jar",
                new ByteArrayInputStream("jar-bytes".getBytes(StandardCharsets.UTF_8)));

        assertEquals(409, response.getStatus());
        verify(reposilite, never()).deployArtifact(any(), any(), any(Path.class));
        verify(service, never()).recordContainerBackedAssetBytes(any(), any(), any(), any(), any(), any(), any(),
                anyLong(), anyLong());
    }

    /**
     * The restriction is per package, not per version, so the bare maven-metadata.xml PUT every
     * mvn deploy also sends (no version segment, so the Archived/Disposed guard skips it) is
     * refused too.
     */
    @Test
    void aBareMetadataDeployToABlockedPackageIsRefusedToo() {
        blockPublish("com.example", "widget");

        Response response = controller.deploy(headers, DOMAIN, REPOSITORY, METADATA_GAV,
                new ByteArrayInputStream("<metadata/>".getBytes(StandardCharsets.UTF_8)));

        assertEquals(409, response.getStatus());
        verify(reposilite, never()).deployArtifact(any(), any(), any(Path.class));
    }

    /**
     * A snapshot's version-level maven-metadata.xml (and each checksum sibling) belongs to the
     * artifact above its version directory, so a block on that artifact refuses it as well. Raised
     * by Greptile and pgermosen's review: this path used to resolve to package {@code 1.0-SNAPSHOT}
     * in namespace {@code com.example.widget}, which no block ever names.
     */
    @Test
    void aSnapshotVersionMetadataDeployToABlockedPackageIsRefusedToo() {
        blockPublish("com.example", "widget");

        for (String gav : List.of("com/example/widget/1.0-SNAPSHOT/maven-metadata.xml",
                "com/example/widget/1.0-SNAPSHOT/maven-metadata.xml.sha1")) {
            Response response = controller.deploy(headers, DOMAIN, REPOSITORY, gav,
                    new ByteArrayInputStream("<metadata/>".getBytes(StandardCharsets.UTF_8)));

            assertEquals(409, response.getStatus(), gav);
        }
        verify(reposilite, never()).deployArtifact(any(), any(), any(Path.class));
    }

    @Test
    void parseNamespaceAndPackageNameResolvesSnapshotVersionMetadataToItsArtifact() {
        String[] snapshot = CodeArtifactMavenController
                .parseNamespaceAndPackageName("com/example/widget/1.0-SNAPSHOT/maven-metadata.xml").orElseThrow();
        String[] bare = CodeArtifactMavenController
                .parseNamespaceAndPackageName("com/example/widget/maven-metadata.xml").orElseThrow();

        assertArrayEquals(new String[] {"com.example", "widget", "1.0-SNAPSHOT"}, snapshot);
        assertArrayEquals(new String[] {"com.example", "widget", null}, bare);
    }

    /** A path of separators alone names no package, rather than failing the request before its token is read. */
    @Test
    void parseNamespaceAndPackageNameNamesNoPackageForAPathOfSeparatorsAlone() {
        assertTrue(CodeArtifactMavenController.parseNamespaceAndPackageName("//").isEmpty());
        assertTrue(CodeArtifactMavenController.publishCheckedPackages("//").isEmpty());
    }

    /**
     * Greptile and pgermosen's review: {@code com/example/widget-SNAPSHOT/maven-metadata.xml} is
     * also the bare metadata of an artifact named {@code widget-SNAPSHOT}, so a block on that
     * artifact refuses it even though the path parses as a snapshot's version metadata.
     */
    @Test
    void bareMetadataOfAnArtifactWhoseNameEndsInSnapshotIsRefusedWhenThatArtifactIsBlocked() {
        blockPublish("com.example", "widget-SNAPSHOT");

        Response response = controller.deploy(headers, DOMAIN, REPOSITORY,
                "com/example/widget-SNAPSHOT/maven-metadata.xml",
                new ByteArrayInputStream("<metadata/>".getBytes(StandardCharsets.UTF_8)));

        assertEquals(409, response.getStatus());
        verify(reposilite, never()).deployArtifact(any(), any(), any(Path.class));
    }

    @Test
    void publishCheckedPackagesNamesBothReadingsOnlyForAmbiguousMetadata() {
        assertEquals(List.of("com.example:widget", "com.example.widget:1.0-SNAPSHOT"),
                readings("com/example/widget/1.0-SNAPSHOT/maven-metadata.xml.sha1"));
        assertEquals(List.of("com.example:widget"), readings("com/example/widget/maven-metadata.xml"));
        assertEquals(List.of("com.example:widget"),
                readings("com/example/widget/1.0-SNAPSHOT/widget-1.0-SNAPSHOT.jar"));
    }

    private static List<String> readings(String gav) {
        return CodeArtifactMavenController.publishCheckedPackages(gav).stream()
                .map(pair -> pair[0] + ":" + pair[1])
                .toList();
    }

    private void blockPublish(String namespace, String packageName) {
        // What Reposilite would answer if the deploy got through, so a missing refusal fails on
        // the status assertion rather than on a null outcome.
        when(reposilite.deployArtifact(any(), any(), any(Path.class)))
                .thenReturn(new DeployOutcome(201, true));
        doThrow(new AwsException("ConflictException", "Package '" + packageName + "' cannot be published because "
                + "its origin configuration blocks direct publish.", 409))
                .when(service).requireContainerBackedPackagePublishAllowed(eq(REGION), eq(DOMAIN), eq(OWNER),
                        eq(REPOSITORY), eq("maven"), eq(namespace), eq(packageName));
    }
}
