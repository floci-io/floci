package io.floci.aws.services.amplify;

import io.floci.aws.services.amplify.AmplifyDeployManifest.Compute;
import io.floci.aws.services.amplify.AmplifyDeployManifest.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmplifyDeployManifestTest {

    private static final String COMPUTE = "{'path':'/*','target':{'kind':'Compute','src':'default'}}";
    private static final String STATIC = "{'path':'/*','target':{'kind':'Static'}}";
    private static final String SERVER = "'computeResources':[{'name':'default','runtime':'nodejs22.x',"
            + "'entrypoint':'server.js'}]";

    @TempDir
    Path site;

    @Test
    void firstRouteThatMatchesAnswers() {
        AmplifyDeployManifest manifest = parse(manifest("{'path':'/_nuxt/*','target':{'kind':'Static',"
                + "'cacheControl':'max-age=1'}},{'path':'/*.*','target':{'kind':'Static'},'fallback':{'kind':'Compute',"
                + "'src':'default'}}," + COMPUTE, SERVER));

        assertEquals("max-age=1", manifest.routeOf("/_nuxt/a/b.js").target().cacheControl());
        assertNull(manifest.routeOf("/_nuxt/a").fallback());
        assertEquals(Kind.COMPUTE, manifest.routeOf("/favicon.ico").fallback().kind());
        assertEquals(Kind.COMPUTE, manifest.routeOf("/blog/1").target().kind());
        assertEquals(Optional.of(new Compute("nodejs22.x", "server.js")), manifest.compute());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "[]| must have the version 1.",
        "{'version':2}| must have the version 1.",
        "{'version':1}| must name its framework and the framework's version."})
    void contentThatIsNoManifestIsRefused(String content, String reason) {
        assertEquals("The deploy-manifest.json" + " " + reason, refusal(content));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{'path':'/a','target':{'kind':'Static'}}| does not end its routes with one for /*.",
        "{'path':'a','target':{'kind':'Static'}}| has a route whose path does not start with / or is longer than 255 "
                + "characters.",
        "{'path':'/*','target':{'kind':'Lambda'}}| has a target of the unknown kind Lambda.",
        "{'path':'/*','target':{'kind':'Compute','src':'api'}}| has a Compute target whose src is not default.",
        "{'path':'/*','target':{'kind':'Static'},'fallback':{'kind':'Static'}}| has a route for /* that falls back to "
                + "its own kind of target.",
        "{'path':'/*','target':{'kind':'Compute','src':'default'}}| has a Compute route, but no compute resource "
                + "default.",
        "{'path':'/*','target':{'kind':'ImageOptimization'}}| has an ImageOptimization route, which needs a Compute "
                + "route and imageSettings."})
    void routesThatBreakTheSpecificationAreRefused(String routes, String reason) {
        assertEquals("The deploy-manifest.json " + reason, refusal(manifest(routes, "'x':1")));
    }

    @Test
    void moreRoutesThanTheSpecificationAllowsAreRefused() {
        assertEquals(25, parse(manifest((STATIC + ",").repeat(24) + STATIC, "'x':1")).routes().size());
        assertEquals("The deploy-manifest.json has more than 25 routes.",
                refusal(manifest((STATIC + ",").repeat(25) + STATIC, "'x':1")));
    }

    @Test
    void catchAllRouteHasToBeTheLast() {
        assertEquals("The deploy-manifest.json does not end its routes with one for /*.",
                refusal(manifest(COMPUTE + ",{'path':'/a','target':{'kind':'Static'}}", SERVER)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "default| nodejs22.x| has more than one compute resource default.",
        "other| nodejs22.x| has a compute resource that is not named default.",
        "default| nodejs18.x| has a compute resource with the unsupported runtime nodejs18.x."})
    void everyComputeResourceIsChecked(String name, String runtime, String reason) {
        String second = ",{'name':'" + name + "','runtime':'" + runtime + "','entrypoint':'server.js'}]";
        assertEquals("The deploy-manifest.json " + reason,
                refusal(manifest(COMPUTE, SERVER.replace("]", second))));
    }

    @Test
    void computeResourceNeedsARoute() {
        assertEquals("The deploy-manifest.json has a compute resource, but no Compute route.",
                refusal(manifest(STATIC, SERVER)));
    }

    @Test
    void unsupportedRuntimeIsRefused() {
        assertEquals("The deploy-manifest.json has a compute resource with the unsupported runtime nodejs18.x.",
                refusal(manifest(COMPUTE, SERVER.replace("22", "18"))));
    }

    @Test
    void filesTheManifestNamesMustBeThere() throws IOException {
        assertEquals(Optional.empty(), AmplifyDeployManifest.of(site));

        Files.writeString(site.resolve(AmplifyDeployManifest.FILE), json(manifest("{'path':'/a','target':"
                + "{'kind':'Static'}}," + COMPUTE, SERVER)));
        assertEquals("The deploy-manifest.json has a Static route, but there is no folder static/.", missing());

        Files.createDirectories(site.resolve("static"));
        Files.createDirectories(site.resolve("compute/default"));
        assertEquals("The deploy-manifest.json names the entrypoint server.js, which is not in the folder "
                + "compute/default/.", missing());

        Files.writeString(site.resolve("compute/default/server.js"), "");
        assertTrue(AmplifyDeployManifest.of(site).isPresent());
    }

    @Test
    void entrypointOutsideTheServersFolderIsRefused() throws IOException {
        Files.createDirectories(site.resolve("compute/default"));
        Files.writeString(site.resolve(AmplifyDeployManifest.FILE),
                json(manifest(COMPUTE, SERVER.replace("server.js", "../../" + AmplifyDeployManifest.FILE))));

        assertThrows(IOException.class, () -> AmplifyDeployManifest.of(site));
    }

    @Test
    void outputThatCannotBeServedIsRefused() throws IOException {
        Path server = Files.createDirectories(site.resolve("compute/default")).resolve("server.js");
        try (RandomAccessFile file = new RandomAccessFile(server.toFile(), "rw")) {
            file.setLength(220L * 1024 * 1024 + 1);
        }
        Files.writeString(site.resolve(AmplifyDeployManifest.FILE), json(manifest(COMPUTE, SERVER)));
        assertEquals("The deploy-manifest.json has a compute resource that is larger than 220 MB.", missing());

        Files.delete(site.resolve(AmplifyDeployManifest.FILE));
        Files.writeString(site.resolve("required-server-files.json"), "{}");
        assertEquals("The build output is that of Next.js, which Floci serves only with a deploy-manifest.json.",
                missing());
    }

    private String missing() {
        return assertThrows(IllegalArgumentException.class, () -> AmplifyDeployManifest.of(site)).getMessage();
    }

    private static String manifest(String routes, String more) {
        return "{'version':1,'framework':{'name':'nuxt','version':'3.8.1'},'routes':[" + routes + "]," + more + "}";
    }

    private static AmplifyDeployManifest parse(String manifest) {
        return AmplifyDeployManifest.parse(json(manifest));
    }

    private static String refusal(String manifest) {
        return assertThrows(IllegalArgumentException.class, () -> parse(manifest)).getMessage();
    }

    private static String json(String singleQuoted) {
        return singleQuoted.replace('\'', '"');
    }
}
