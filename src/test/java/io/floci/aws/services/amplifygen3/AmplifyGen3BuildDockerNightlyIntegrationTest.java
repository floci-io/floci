package io.floci.aws.services.amplifygen3;

import com.github.dockerjava.api.DockerClient;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.SimpleFileServer;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.PresignedUploads;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.builder.RequestSpecBuilder;
import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Builds an uploaded app in a container of the default build image, and serves what it made. */
@QuarkusTest
@Timeout(value = 15, unit = TimeUnit.MINUTES)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class AmplifyGen3BuildDockerNightlyIntegrationTest {

    private static final String CONFIG = """
            {
              // The app has no dependencies to install.
              "deploy": {"install": "node --version", "build": "node build.js", "output_directory": "dist"},
              "routes": {"/old": {"to": "/index.html", "status": 301}},
            }
            """;
    private static final String BUILD = """
            const fs = require('node:fs');
            fs.mkdirSync('dist');
            fs.writeFileSync('dist/index.html', 'hello ' + process.env.GREETING);
            """;

    /** Writes what an adapter does: files, a server and the manifest that says which answers what. */
    private static final String SERVER_BUILD = """
            const fs = require('node:fs');
            fs.mkdirSync('dist/static', {recursive: true});
            fs.mkdirSync('dist/compute/web', {recursive: true});
            fs.writeFileSync('dist/static/app.css', 'body {}');
            fs.writeFileSync('dist/compute/web/server.js', `
              const [host, port] = process.env.AWS_LAMBDA_HTTP_ENDPOINT.split(':');
              require('node:http').createServer((request, response) => {
                console.log('asked for ' + request.url);
                let body = '';
                request.on('data', part => body += part);
                request.on('end', () => response.end([request.method, request.url, process.env.GREETING,
                  body].join(' ')));
              }).listen(port, host);`);
            fs.writeFileSync('dist/deployment-manifest.json', JSON.stringify({version: 1, staticAssets: 'static',
              compute: {web: {runtime: 'NodeJs-24.x', directory: 'compute/web', entrypoint: 'server.js'}},
              routes: [{source: '.*', target: {kind: 'static'}, fallback: {kind: 'compute', computeName: 'web'}}]}));
            """;

    private static final String NOTES = "migrations/20260101000000_notes.sql";
    /** The first migration of the User Guide, whose rows belong to users, and an extension. */
    private static final String NOTES_SQL = """
            create extension if not exists "pg_trgm" with schema extensions cascade;
            create table public.notes (
              id bigint generated always as identity primary key,
              owner_id text default auth.uid() references auth."user"(id) on delete cascade,
              body text not null
            );
            create index notes_body_idx on public.notes using gin (body gin_trgm_ops);
            alter table public.notes enable row level security;
            create policy "notes_select_own" on public.notes for select
              to authenticated using ((select auth.uid()) = owner_id);
            create table public.products (id int primary key, name text not null);
            create table public.orders (buyer_id text references auth."user"(id));
            create policy "products_select" on public.products for select to anon using (id < 3);
            grant select, insert on public.products to anon;
            create function public.product_count() returns bigint language sql stable set search_path = ''
              as $$ select count(*) from public.products $$;
            create policy "notes_insert_own" on public.notes for insert
              to authenticated with check ((select auth.uid()) = owner_id);
            grant select, insert, update, delete on public.notes to authenticated;
            """;

    @Inject
    DockerClient dockerClient;

    @Inject
    MutableClock clock;

    private final String app = "gen3-" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void createTheApp() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient), "Docker daemon must be available");
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":{\"ExecutionRoleArn\":"
                + "\"arn:aws:iam::000000000000:role/site\"}}";
        gen3().body("{\"AppName\":\"" + app + "\",\"DefaultEnvironmentsConfiguration\":["
                        + environment.formatted("PRODUCTION") + "," + environment.formatted("PREVIEW") + "]}")
                .when().post("/apps").then().statusCode(200);
        gen3().body("{\"EnvironmentVariables\":[{\"Key\":\"GREETING\",\"Value\":\"world\","
                        + "\"Type\":\"PLAINTEXT\"}]}").when()
                .put("/apps/" + app + "/environments/preview/environment-variables").then().statusCode(200);
    }

    @AfterEach
    void deleteTheApp() {
        gen3().when().delete("/apps/" + app);
    }

    @Test
    void anUploadedSourceIsBuiltAndServed() throws Exception {
        String id = deploy(Map.of("amplify.jsonc", CONFIG, "build.js", BUILD));
        ended(id, "SUCCEEDED").body("Steps.Build.Status", equalTo("SUCCEEDED"))
                .body("Steps.Build.EndedAt", notNullValue()).body("Steps.Deploy.Status", equalTo("SUCCEEDED"));

        String host = id + "--" + app + ".amplify.app";
        given().header("Host", host).when().get("/").then().statusCode(200).body(equalTo("hello world"));
        given().header("Host", host).redirects().follow(false).when().get("/old").then().statusCode(301);
        logOf("/build", id, "v24.");
    }

    @Test
    void anAppWithAServerIsServedByIt() throws Exception {
        String id = deploy(Map.of("amplify.jsonc", CONFIG, "build.js", SERVER_BUILD));
        ended(id, "SUCCEEDED");

        String host = id + "--" + app + ".amplify.app";
        given().header("Host", host).when().get("/app.css").then().statusCode(200).body(equalTo("body {}"));
        given().header("Host", host).when().get("/blog/1?a=b").then().statusCode(200)
                .body(equalTo("GET /blog/1?a=b world "));
        given().header("Host", host).contentType("application/json").body("{}").when().post("/api").then()
                .statusCode(200).body(equalTo("POST /api world {}"));
        given().header("Host", host).redirects().follow(false).when().get("/old").then().statusCode(301);
        await("the server's log").atMost(Duration.ofMinutes(1)).untilAsserted(() ->
                logOf("/preview/runtime-logs.local", id + "/web", "asked for /blog/1?a=b"));
    }

    @Test
    void aBranchOfARepositoryIsBuiltAndServed(@TempDir Path folder) throws Exception {
        Path work = Files.createDirectories(folder.resolve("work/web"));
        Files.writeString(work.resolve("amplify.jsonc"), CONFIG);
        Files.writeString(work.resolve("build.js"), BUILD);
        for (String command : List.of("init --quiet --initial-branch=main work", "-C work add --all",
                "-C work -c user.name=Ann -c user.email=t@example.com -c commit.gpgsign=false commit --quiet "
                        + "--message=Page",
                "clone --quiet --bare work www/site.git", "-C www/site.git update-server-info")) {
            git(folder, command);
        }
        HttpServer repositories = SimpleFileServer.createFileServer(new InetSocketAddress(0),
                folder.resolve("www").toRealPath(), SimpleFileServer.OutputLevel.NONE);
        repositories.start();
        try {
            String url = "http://host.docker.internal:" + repositories.getAddress().getPort() + "/site.git";
            gen3().body("{\"SourceConfig\":{\"GitHubSource\":{\"RepositoryUrl\":\"" + url + "\"}},"
                    + "\"Web\":{\"BuildConfig\":{\"RootDirectory\":\"web\"}}}").when().patch("/apps/" + app).then()
                    .statusCode(200);

            String id = deployBranch("main");
            ended(id, "SUCCEEDED").body("SourceConfig.GitSource.RepositoryUrl", equalTo(url))
                    .body("SourceConfig.GitSource.CommitId", matchesPattern("[0-9a-f]{40}"))
                    .body("SourceConfig.GitSource.CommitMessage", equalTo("Page"))
                    .body("SourceConfig.GitSource.Author", equalTo("Ann"));
            given().header("Host", id + "--" + app + ".amplify.app").when().get("/").then().statusCode(200)
                    .body(equalTo("hello world"));

            ended(deployBranch("gone"), "FAILED").body("StatusReasonCode", equalTo("GIT_CLONE_FAILED"));
        } finally {
            repositories.stop(0);
        }
    }

    private String deployBranch(String branch) {
        return gen3().body("{\"SourceConfig\":{\"GitSource\":{\"GitRef\":\"" + branch + "\"}}}").when()
                .post(deployments()).then().statusCode(200).extract().path("DeploymentId");
    }

    private static void git(Path folder, String arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments.split(" ")));
        Path log = folder.resolve("git.log");
        Process process = new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        assertTrue(process.waitFor(1, TimeUnit.MINUTES));
        assertEquals(0, process.exitValue(), Files.readString(log));
    }

    @Test
    void aBackendHasADatabaseForEachBranch() throws Exception {
        gen3().body("{\"Backend\":{}}").when().patch("/apps/" + app).then().statusCode(200);
        String first = deploy(Map.of("amplify.jsonc", CONFIG, "build.js", BUILD, NOTES, NOTES_SQL));
        ended(first, "SUCCEEDED").body("Branch.BranchName", equalTo("source-upload"))
                .body("Steps.Migration.Status", equalTo("SUCCEEDED"))
                .body("Steps.Migration.AppliedMigrationNames", contains("20260101000000_notes"))
                .body("Steps.Build.Status", equalTo("SUCCEEDED"));
        logOf("/build", first, "[migrate] Applied 20260101000000_notes");

        JsonPath deployed = ended(first, "SUCCEEDED").extract().jsonPath();
        String key = deployed.getString("Branch.Backend.PublishableKeyId");
        String value = gen3().queryParam("branchArn", deployed.getString("Branch.BranchArn")).when()
                .get("/branches/api-keys/" + key).then().statusCode(200).body("Status", equalTo("ACTIVE"))
                .extract().path("ApiKey");
        assertEquals(value, deployed.getString(
                "EnvironmentVariables.find { it.Key == 'AMPLIFY_BACKEND_PUBLISHABLE_KEY' }.Value"));

        String branch = "/apps/" + app + "/environments/preview/branches/source-upload";
        JsonPath connection = gen3().when().get(branch).then().statusCode(200)
                .body("Backend.Status", equalTo("READY")).extract().jsonPath()
                .setRootPath("Backend.DatabaseConnection");
        String url = JdbcConnections.postgresUrl(connection.getString("Host"), connection.getInt("Port"),
                connection.getString("DatabaseName"), null);
        try (Connection database = JdbcConnections.open(url, connection.getString("Username"), "");
             Statement statement = database.createStatement()) {
            statement.execute("INSERT INTO notes (body) VALUES ('kept')");
        }

        String backend = gen3().when().get(branch).then().extract().path("Backend.Url");
        dataApiAnswers(backend, value);
        usersSignIn(backend, value);
        aUserOfAPoolSignsIn(backend, value);
        anAdminManagesUsers(backend, value, url, connection.getString("Username"));

        ended(deploy(Map.of("amplify.jsonc", CONFIG, "build.js", BUILD, NOTES, NOTES_SQL,
                "migrations/20260102000000_wrong.sql", "alter table public.gone add column a int;")), "FAILED")
                .body("StatusReasonCode", equalTo("MIGRATION_FAILED"))
                .body("StatusReason", equalTo("migration '20260102000000_wrong' failed: relation \"public.gone\" "
                        + "does not exist (SQLSTATE 42P01)"))
                .body("Steps.Migration.SkippedMigrationNames", contains("20260101000000_notes"))
                .body("Steps.Build.Status", equalTo("NOT_STARTED"));
        try (Connection database = JdbcConnections.open(url, connection.getString("Username"), "");
             Statement statement = database.createStatement();
             ResultSet notes = statement.executeQuery("SELECT body FROM notes WHERE owner_id IS NULL")) {
            assertTrue(notes.next());
            assertEquals("kept", notes.getString(1));
        }

        gen3().when().delete("/apps/" + app + "/backend").then().statusCode(200);
        gen3().when().get(branch).then().statusCode(404);
        await("the database to go").atMost(Duration.ofMinutes(1)).ignoreExceptions().until(() -> {
            try (Connection database = JdbcConnections.open(url, "amplify_admin", "")) {
                return false;
            } catch (SQLException e) {
                return true;
            }
        });
    }

    @Test
    void productionIsRestoredIntoANewBranch() throws Exception {
        gen3().body("{\"Backend\":{}}").when().patch("/apps/" + app).then().statusCode(200);
        ended("production", deploy("production", Map.of("amplify.jsonc", CONFIG, "build.js", BUILD, NOTES, NOTES_SQL)),
                "SUCCEEDED");
        String branches = "/apps/" + app + "/environments/production/branches/";
        try (Connection production = connect(branches + "production");
             Statement statement = production.createStatement()) {
            statement.execute("INSERT INTO notes (body) VALUES ('kept')");
        }

        String arn = gen3().when().get(branches + "production").then().statusCode(200).extract().path("BranchArn");
        // The window has whole seconds, so it opens within the one after the deployment.
        clock.advance(Duration.ofSeconds(1));
        Number time = gen3().queryParam("branchArn", arn).when().get("/branches/restore-window").then().statusCode(200)
                .body("LatestRestorableTime", notNullValue()).extract().path("LatestRestorableTime");
        String restored = "production-" + time.longValue();
        gen3().body("{\"BranchArn\":\"" + arn + "\",\"RestoreToTime\":" + time.longValue() + "}").when()
                .post("/branches/restore").then().statusCode(200).body("BranchArn", endsWith("/branch/" + restored));
        await("the restore").atMost(Duration.ofMinutes(3)).until(() -> gen3().when().get(branches + restored).then()
                .statusCode(200).extract().path("Backend.Status"), equalTo("READY"));

        try (Connection copy = connect(branches + restored); Statement statement = copy.createStatement()) {
            try (ResultSet notes = statement.executeQuery("SELECT body FROM notes")) {
                assertTrue(notes.next());
                assertEquals("kept", notes.getString(1));
            }
            // The copy has the owner, the grants and what a new table gets, too.
            statement.execute("CREATE TABLE later (id int)");
            try (ResultSet table = statement.executeQuery("SELECT relrowsecurity, "
                    + "has_table_privilege('authenticated', 'public.notes', 'INSERT'), "
                    + "(SELECT count(*) FROM amplify.migrations) FROM pg_class WHERE relname = 'later'")) {
                assertTrue(table.next());
                assertTrue(table.getBoolean(1));
                assertTrue(table.getBoolean(2));
                assertEquals(1, table.getInt(3));
            }
        }
        gen3().when().delete(branches + restored).then().statusCode(200);
        gen3().when().get(branches + "production").then().statusCode(200).body("Backend.Status", equalTo("READY"));
    }

    private static Connection connect(String branch) throws SQLException {
        JsonPath connection = gen3().when().get(branch).then().statusCode(200).extract().jsonPath()
                .setRootPath("Backend.DatabaseConnection");
        return JdbcConnections.open(JdbcConnections.postgresUrl(connection.getString("Host"),
                connection.getInt("Port"), connection.getString("DatabaseName"), null),
                connection.getString("Username"), "");
    }

    /** The first starts the container of the sign-in, which installs Better Auth. */
    private void usersSignIn(String url, String key) {
        RequestSpecification app = new RequestSpecBuilder().addHeader("Host", URI.create(url).getAuthority())
                .addHeader("apikey", key).setContentType(ContentType.JSON).build();
        String ann = tokenOf(app, "ann@example.com");
        String bob = tokenOf(app, "bob@example.com");
        given().spec(app).body("{\"email\":\"ann@example.com\",\"password\":\"password123\",\"name\":\"ann\"}").when()
                .post("/auth/sign-up/email").then().statusCode(422)
                .body("code", equalTo("USER_ALREADY_EXISTS_USE_ANOTHER_EMAIL"));

        given().spec(app).header("Authorization", "Bearer " + ann).body("{\"body\":\"hers\"}").when()
                .post("/rest/notes").then().statusCode(201);
        given().spec(app).header("Authorization", "Bearer " + ann).when().get("/rest/notes?select=body").then()
                .statusCode(200).body("body", contains("hers"));
        given().spec(app).header("Authorization", "Bearer " + bob).when().get("/rest/notes?select=body").then()
                .statusCode(200).body("size()", equalTo(0));

        String session = given().spec(app).header("X-AmplifyGen3-Session", "")
                .body("{\"email\":\"bob@example.com\",\"password\":\"password123\"}").when()
                .post("/auth/sign-in/email").then().statusCode(200).header("Set-Cookie", nullValue())
                .extract().header("X-AmplifyGen3-Set-Session");
        String jar = JsonPath.from(session).getString("[0]").split(";")[0];
        String token = given().spec(app).header("X-AmplifyGen3-Session", jar).when().get("/auth/token").then()
                .statusCode(200).extract().path("token");
        given().spec(app).header("X-AmplifyGen3-Session", jar).header("Origin", "https://example.com").when()
                .post("/auth/sign-out").then().statusCode(403).body("code", equalTo("INVALID_ORIGIN"));
        given().spec(app).header("X-AmplifyGen3-Session", jar).header("Origin", url).when()
                .post("/auth/sign-out").then().statusCode(200);
        given().spec(app).header("Authorization", "Bearer " + token).when().get("/rest/notes").then().statusCode(401)
                .body("message", equalTo("invalid credential"));
        passwordIsResetByEmail(app, URI.create(url).getAuthority());
    }

    /** As the client SDK does it for an app on another site, which finishes what the browser brings back. */
    private void aUserOfAPoolSignsIn(String url, String key) throws Exception {
        try (UserPoolOfAnn pool = UserPoolOfAnn.create(app, url + "/auth/callback/cognito")) {
            gen3().body("{\"EnvironmentVariables\":[{\"Key\":\"GREETING\",\"Value\":\"world\",\"Type\":\"PLAINTEXT\"},"
                            + "{\"Key\":\"POOL_SECRET\",\"Value\":\"" + pool.clientSecret() + "\","
                            + "\"Type\":\"SENSITIVE\",\"Scope\":\"BACKEND\"}]}").when()
                    .put("/apps/" + app + "/environments/preview/environment-variables").then().statusCode(200);
            String auth = """
                    "backend": {"auth": {
                      "emailAndPassword": {"enabled": true}, "trustedOrigins": ["https://app.example.com"],
                      "socialProviders": {"cognito": {"clientId": "%s", "clientSecret": "${env:POOL_SECRET}",
                        "domain": "auth.example.com", "region": "us-east-1", "userPoolId": "%s"}},
                      "plugins": {"passkey": {"enabled": true},
                        "twoFactor": {"enabled": true, "otp": {"enabled": true}}},
                      "platform": {"hostedUi": {"enabled": true}}
                    }},
                    """.formatted(pool.clientId(), pool.id());
            ended(deploy(Map.of("amplify.jsonc", CONFIG.replaceFirst("\\{", "{" + Matcher.quoteReplacement(auth)),
                    "build.js", BUILD, NOTES, NOTES_SQL)), "SUCCEEDED");

            String host = URI.create(url).getAuthority();
            RequestSpecification client = new RequestSpecBuilder().addHeader("Host", host).addHeader("apikey", key)
                    .setContentType(ContentType.JSON).build();
            ValidatableResponse started = given().spec(client).header("X-AmplifyGen3-Session", "")
                    .body("{\"provider\":\"cognito\",\"amplifygen3Resume\":true,"
                            + "\"callbackURL\":\"https://app.example.com/?amplifygen3_mode=token\"}").when()
                    .post("/auth/sign-in/social").then().statusCode(200);
            String state = cookieOf(started);

            // As a browser opens it, with neither the key nor the cookies.
            String landed = given().header("Host", host).urlEncodingEnabled(false).redirects().follow(false).when()
                    .get(UserPoolOfAnn.pathOf(pool.signIn(started.extract().path("url")))).then().statusCode(302)
                    .header("Location", startsWith("https://app.example.com/?amplifygen3_mode=token&"
                            + "amplifygen3_resume="))
                    .extract().header("Location");
            ValidatableResponse resumed = given().spec(client).header("X-AmplifyGen3-Session", state)
                    .body("{\"handle\":\"" + landed.replaceFirst(".*amplifygen3_resume=", "") + "\"}").when()
                    .post("/auth/token-mode/resume").then().statusCode(200)
                    .body("redirectTo", equalTo("https://app.example.com/?amplifygen3_mode=token"));
            RequestSpecification ann = new RequestSpecBuilder().addRequestSpecification(client)
                    .addHeader("X-AmplifyGen3-Session", cookieOf(resumed))
                    .addHeader("Origin", "https://app.example.com").build();
            given().spec(ann).when().get("/auth/get-session").then().statusCode(200)
                    .body("user.email", equalTo(UserPoolOfAnn.EMAIL));
            given().spec(ann).when().get("/auth/passkey/generate-register-options").then().statusCode(200)
                    .body("rp.id", equalTo("app.example.com"));
            given().spec(ann).body("{}").when().post("/auth/two-factor/send-otp").then().statusCode(200);
            RequestSpecification page = new RequestSpecBuilder().addHeader("Host", host).addQueryParam("key", key)
                    .addQueryParam("redirect_uri", "https://app.example.com/notes").build();
            given().spec(page).when().get("/auth/ui/sign-in").then().statusCode(200);
            given().spec(page).redirects().follow(false).when().get("/auth/ui/return").then().statusCode(302)
                    .header("Location", startsWith("/auth/ui/sign-in?key="));
        }
    }

    private void anAdminManagesUsers(String url, String key, String database, String username) throws SQLException {
        RequestSpecification admin = new RequestSpecBuilder().addRequestSpecification(gen3())
                .addHeader("Host", URI.create(url).getAuthority()).build();
        String id = given().spec(admin)
                .body("{\"email\":\"Eve@example.com\",\"password\":\"password123\",\"name\":\"Eve\"}").when()
                .post("/auth/admin/create-user").then().statusCode(200)
                .body("user.email", equalTo("eve@example.com")).extract().path("user.id");
        String user = "{\"userId\":\"" + id + "\"}";
        given().header("Host", URI.create(url).getAuthority()).header("apikey", key).contentType(ContentType.JSON)
                .body(user).when().post("/auth/admin/remove-user").then().statusCode(401);
        given().spec(admin).queryParam("searchValue", "EVE@").when().get("/auth/admin/list-users").then()
                .statusCode(200).body("total", equalTo(1));

        refused(admin, "create-user", "{\"email\":\"mallory\",\"name\":\"M\"}", "INVALID_EMAIL");
        refused(admin, "create-user", "{\"email\":\"m@example.com\",\"name\":\"M\",\"password\":\"short\"}",
                "PASSWORD_TOO_SHORT");
        refused(admin, "update-user", "{\"userId\":\"" + id + "\",\"data\":{\"name\":\"M\",\"banned\":true}}",
                "VALIDATION_ERROR");
        given().spec(admin).queryParam("limit", "many").when().get("/auth/admin/list-users").then().statusCode(400)
                .body("code", equalTo("VALIDATION_ERROR"));
        given().spec(admin).queryParam("searchOperator", "ends_with").when().get("/auth/admin/list-users").then()
                .statusCode(400).body("code", equalTo("VALIDATION_ERROR"));
        given().spec(admin).queryParam("searchValue", "m@example.com").when().get("/auth/admin/list-users").then()
                .statusCode(200).body("total", equalTo(0));
        given().spec(admin).queryParam("id", id).when().get("/auth/admin/get-user").then().statusCode(200)
                .body("user.name", equalTo("Eve")).body("user.banned", equalTo(false));

        try (Connection open = JdbcConnections.open(database, username, "");
             Statement statement = open.createStatement()) {
            statement.execute("INSERT INTO orders VALUES ('" + id + "')");
            given().spec(admin).body(user).when().post("/auth/admin/remove-user").then().statusCode(409)
                    .body("code", equalTo("USER_HAS_DEPENDENT_ROWS")).body("message", containsString("public.orders"));
            statement.execute("DELETE FROM orders");
        }
        given().spec(admin).body(user).when().post("/auth/admin/remove-user").then().statusCode(200);
        given().spec(admin).queryParam("id", id).when().get("/auth/admin/get-user").then().statusCode(404);
    }

    private static void refused(RequestSpecification admin, String action, String body, String code) {
        given().spec(admin).body(body).when().post("/auth/admin/" + action).then().statusCode(400)
                .body("code", equalTo(code));
    }

    /** The cookie that a client in token mode was given and is to keep, not one that is taken from it. */
    private static String cookieOf(ValidatableResponse response) {
        List<String> cookies = JsonPath.from(response.extract().header("X-AmplifyGen3-Set-Session")).getList("");
        return cookies.stream().filter(cookie -> !cookie.contains("Max-Age=0")).map(cookie -> cookie.split(";")[0])
                .findFirst().orElseThrow();
    }

    private static void passwordIsResetByEmail(RequestSpecification app, String host) {
        given().spec(app).body("{\"email\":\"bob@example.com\"}").when().post("/auth/request-password-reset").then()
                .statusCode(200);
        String text = given().when().get("/_aws/ses").then().statusCode(200).extract()
                .path("messages.findAll { it.Subject == 'Reset your password' }.last().Body.text_part");
        Matcher link = Pattern.compile("Reset password: http://[^/]+(/auth/reset-password/([^?]+)[^\\s]*)")
                .matcher(text);
        assertTrue(link.find(), text);

        // As a browser opens it, without the key.
        given().header("Host", host).urlEncodingEnabled(false).redirects().follow(false).when().get(link.group(1))
                .then().statusCode(302).header("Location", containsString("token=" + link.group(2)));
        given().spec(app).body("{\"token\":\"" + link.group(2) + "\",\"newPassword\":\"password456\"}").when()
                .post("/auth/reset-password").then().statusCode(200);
        given().spec(app).body("{\"email\":\"bob@example.com\",\"password\":\"password456\"}").when()
                .post("/auth/sign-in/email").then().statusCode(200);
    }

    private static String tokenOf(RequestSpecification app, String email) {
        String cookie = given().spec(app)
                .body("{\"email\":\"" + email + "\",\"password\":\"password123\",\"name\":\"a\"}").when()
                .post("/auth/sign-up/email").then().statusCode(200).body("user.emailVerified", equalTo(false))
                .extract().header("Set-Cookie").split(";")[0];
        return given().spec(app).header("Cookie", cookie).when().get("/auth/token").then().statusCode(200).extract()
                .path("token");
    }

    /** Asks by the {@code Host} header, since the name of the backend need not resolve where the test runs. */
    private void dataApiAnswers(String url, String key) {
        String host = URI.create(url).getAuthority();
        given().header("Host", host).when().get("/health").then().statusCode(200).body(equalTo("ok"));
        given().header("Host", host).when().get("/rest/products").then().statusCode(401)
                .body("code", equalTo("invalid_credential"));

        RequestSpecification signed = given().header("Host", host).header("Authorization", auth("test", "amplifygen3"))
                .contentType("application/json");
        signed.body("[{\"id\":1,\"name\":\"a\"},{\"id\":2,\"name\":\"b\"},{\"id\":3,\"name\":\"c\"}]").when()
                .post("/rest/products").then().statusCode(201);
        given().header("Host", host).header("Authorization", auth("test", "amplifygen3")).when()
                .get("/rest/rpc/product_count").then().statusCode(200).body(equalTo("3"));

        // The policy, and not the grant alone, decides what a visitor sees: RLS is on without being asked for.
        given().header("Host", host).header("apikey", key).when().get("/rest/products?select=name&order=id.desc")
                .then().statusCode(200).body("name", contains("b", "a"));
        given().header("Host", host).header("apikey", key).contentType("application/json")
                .body("{\"id\":4,\"name\":\"d\"}").when().post("/rest/products").then().statusCode(409)
                .body("code", equalTo("WRITE_CONFLICT"));
        given().header("Host", host).header("apikey", key).when().get("/rest/notes").then().statusCode(401)
                .body("code", equalTo("42501"));
        given().header("Host", host).header("apikey", key).when().get("/rest/rpc/product_count").then()
                .statusCode(401).body("code", equalTo("42501"));
        given().header("Host", host).header("apikey", key).when().get("/rest/v1/products").then().statusCode(404)
                .body("code", equalTo("PGRST125"));
    }

    @Test
    void aFailedBuildSaysWhy() throws Exception {
        String failed = deploy(Map.of("amplify.jsonc", CONFIG, "build.js", "throw new Error('no luck')"));
        ended(failed, "FAILED").body("StatusReasonCode", equalTo("BUILD_FAILED"))
                .body("Steps.Build.Status", equalTo("FAILED")).body("Steps.Deploy.Status", equalTo("NOT_STARTED"));
        logOf("/build", failed, "no luck");

        ended(deploy(Map.of("amplify.jsonc", CONFIG, "build.js", "")), "FAILED")
                .body("StatusReasonCode", equalTo("OUTPUT_DIRECTORY_NOT_FOUND"));
    }

    private String deploy(Map<String, String> files) throws Exception {
        return deploy("preview", files);
    }

    private String deploy(String environment, Map<String, String> files) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
        String digest = PresignedUploads.sha256(bytes.toByteArray());
        JsonPath upload = gen3().body("{\"ZipUpload\":{\"Digest\":\"" + digest + "\"}}").when()
                .post("/source-uploads").then().statusCode(200).extract().jsonPath();
        PresignedUploads.put(URI.create(upload.getString("ZipUpload.UploadUrl")), digest, bytes.toByteArray())
                .statusCode(200);
        String id = gen3().body("{\"SourceConfig\":{\"ManualUploadSource\":{\"SourceUploadId\":\""
                        + upload.getString("SourceUploadId") + "\",\"SourceType\":\"SOURCE_CODE\"}}}")
                .when().post(deployments(environment)).then().statusCode(200).extract().path("DeploymentId");
        gen3().when().delete("/source-uploads/" + upload.getString("SourceUploadId")).then().statusCode(204);
        return id;
    }

    private ValidatableResponse ended(String id, String status) {
        return ended("preview", id, status);
    }

    private ValidatableResponse ended(String environment, String id, String status) {
        String deployment = deployments(environment) + "/" + id;
        await("the build").atMost(Duration.ofMinutes(10)).until(() -> gen3().when().get(deployment)
                .then().statusCode(200).extract().path("EndedAt") != null);
        return gen3().when().get(deployment).then().statusCode(200).body("Status", equalTo(status));
    }

    private void logOf(String group, String stream, String text) {
        given().header("Authorization", auth("test", "logs")).header("X-Amz-Target", "Logs_20140328.GetLogEvents")
                .config(RestAssuredConfig.config().encoderConfig(EncoderConfig.encoderConfig()
                        .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
                .contentType("application/x-amz-json-1.1")
                .body("{\"logGroupName\":\"/aws/amplifygen3/" + app + group + "\",\"logStreamName\":\"" + stream
                        + "\"}")
                .when().post("/").then().statusCode(200).body(containsString(text));
    }

    private String deployments() {
        return deployments("preview");
    }

    private String deployments(String environment) {
        return "/apps/" + app + "/environments/" + environment + "/deployments";
    }

    private static RequestSpecification gen3() {
        return given().header("Authorization", auth("test", "amplifygen3")).contentType("application/json");
    }
}
