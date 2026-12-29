package io.floci.aws.services.amplifygen3;

import io.floci.aws.testing.PresignedUploads;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class AmplifyGen3IntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/site";
    private static final Pattern HIDDEN_FIELD =
            Pattern.compile("<input type=\"hidden\" name=\"([^\"]*)\" value=\"([^\"]*)\">");

    @Inject
    Gen3AccessLogs accessLogs;

    @Test
    void appHasItsOwnEnvironmentsVariablesAndTags() {
        String name = "gen3-" + UUID.randomUUID().toString().substring(0, 8);
        String app = "/apps/" + name;
        String arn = create(name).statusCode(200).extract().path("AppArn");
        try {
            refused(create(name), 409, "ConflictException", "App with name '" + name + "' already exists");
            gen3().when().get(app).then().statusCode(200).body("AppArn", equalTo(arn))
                    .body("UpdatedAt", notNullValue()).body("Web", nullValue());
            gen3().when().get("/apps").then().statusCode(200).body("Apps.AppName", hasItem(name));
            given().header("Authorization", auth(ACCOUNT, "amplify")).when().get("/apps").then().statusCode(200)
                    .body("apps.name", not(hasItem(name)));

            gen3().when().get(app + "/environments").then().statusCode(200)
                    .body("Environments.EnvironmentName", contains("preview", "production"));
            gen3().when().get(app + "/environments/production").then().statusCode(200)
                    .body("Type", equalTo("PRODUCTION"))
                    .body("NetworkConfig", anEmptyMap())
                    .body("Web.AccessLogConfig.CloudWatchLogsConfig.SamplingRate", equalTo(5));
            given().header("Authorization", auth(ACCOUNT, "logs")).contentType("application/x-amz-json-1.1")
                    .header("X-Amz-Target", "Logs_20140328.DescribeLogGroups")
                    .body("{\"logGroupNamePrefix\":\"/aws/amplifygen3/" + name + "/\"}").when().post("/")
                    .then().statusCode(200)
                    .body("logGroups.logGroupName", contains("/aws/amplifygen3/" + name + "/production/access-logs"))
                    .body("logGroups.retentionInDays", contains(7));
            gen3().body("{\"EnvironmentRolePermissionMode\":\"FULL\"}").when().patch(app + "/environments/preview")
                    .then().statusCode(200).body("EnvironmentRolePermissionMode", equalTo("FULL"))
                    .body("EnvironmentName", equalTo("preview"));

            String variables = app + "/environments/preview/environment-variables";
            gen3().body("{\"EnvironmentVariables\":[{\"Key\":\"A\",\"Value\":\"1\",\"Type\":\"PLAINTEXT\"},"
                            + "{\"Key\":\"B\",\"Value\":\"2\",\"Type\":\"SENSITIVE\"}]}")
                    .when().put(variables).then().statusCode(200);
            gen3().when().get(variables).then().statusCode(200)
                    .body("EnvironmentVariables.Key", contains("A", "B"))
                    .body("EnvironmentVariables[0].Value", equalTo("1"))
                    .body("EnvironmentVariables[1].Value", nullValue());
            gen3().queryParam("keys", "A", "B").when().delete(variables).then().statusCode(200);
            gen3().when().get(variables).then().statusCode(200).body("EnvironmentVariables", empty());

            gen3().body("{\"Tags\":{\"stage\":\"blue\"}}").when().post("/tags/{arn}", arn).then().statusCode(200);
            gen3().when().get("/tags/{arn}", arn).then().statusCode(200).body("Tags.stage", equalTo("blue"));
            gen3().queryParam("tagKeys", "stage").when().delete("/tags/{arn}", arn).then().statusCode(200);
            gen3().when().get("/tags/{arn}", arn).then().statusCode(200).body("Tags", anEmptyMap());
        } finally {
            gen3().when().delete(app);
        }
        refused(gen3().when().get(app).then(), 404, "ResourceNotFoundException",
                "App with name '" + name + "' not found");
        refused(gen3().when().get("/tags/{arn}", arn).then(), 404, "ResourceNotFoundException",
                "Resource was not found");
    }

    @Test
    void anUploadTakesTheZipOfItsDigestAndRecordsItsSize() throws Exception {
        byte[] zip = "a zip".getBytes(StandardCharsets.UTF_8);
        String digest = PresignedUploads.sha256(zip);
        JsonPath created = gen3().body("{\"ZipUpload\":{\"Digest\":\"" + digest + "\"}}").when().post("/source-uploads")
                .then().statusCode(200).body("ZipUpload.Digest", equalTo(digest)).extract().jsonPath();
        String upload = "/source-uploads/" + created.getString("SourceUploadId");
        gen3().when().get(upload).then().statusCode(200).body("SizeInBytes", equalTo(0));

        URI url = URI.create(created.getString("ZipUpload.UploadUrl"));
        PresignedUploads.put(url, digest, "other".getBytes(StandardCharsets.UTF_8)).statusCode(400);
        gen3().when().get(upload).then().statusCode(200).body("SizeInBytes", equalTo(0));
        PresignedUploads.put(url, digest, zip).statusCode(200);

        gen3().when().get(upload).then().statusCode(200).body("SizeInBytes", equalTo(zip.length))
                .body("ZipUpload.UploadUrl", equalTo(url.toString()));
        gen3().when().get("/source-uploads").then().statusCode(200)
                .body("SourceUploads.SourceUploadId", hasItem(created.getString("SourceUploadId")));
        gen3().when().delete(upload).then().statusCode(204);
        gen3().when().get(upload).then().statusCode(404);
    }

    @Test
    void anUploadedSiteIsDeployed() throws Exception {
        String name = "gen3-" + UUID.randomUUID().toString().substring(0, 8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("index.html"));
            zip.write("<h1>hi</h1>".getBytes(StandardCharsets.UTF_8));
        }
        String digest = PresignedUploads.sha256(bytes.toByteArray());
        create(name).statusCode(200);
        try {
            JsonPath upload = gen3().body("{\"ZipUpload\":{\"Digest\":\"" + digest + "\"}}").when()
                    .post("/source-uploads").then().statusCode(200).extract().jsonPath();
            PresignedUploads.put(URI.create(upload.getString("ZipUpload.UploadUrl")), digest, bytes.toByteArray())
                    .statusCode(200);
            String path = "/apps/" + name + "/environments/preview/deployments";
            String id = gen3().body("{\"SourceConfig\":{\"ManualUploadSource\":{\"SourceUploadId\":\""
                            + upload.getString("SourceUploadId") + "\",\"SourceType\":\"PREBUILT_ARTIFACT\"}}}")
                    .when().post(path).then().statusCode(200).body("Status", equalTo("QUEUED")).extract()
                    .path("DeploymentId");

            await().atMost(Duration.ofSeconds(30)).until(() -> gen3().when().get(path + "/" + id).then()
                    .statusCode(200).extract().path("Status"), equalTo("SUCCEEDED"));

            gen3().when().get(path + "/" + id).then().body("DomainName", equalTo(id + "--" + name + ".amplify.app"))
                    .body("Steps.Deploy.Status", equalTo("SUCCEEDED"));
            gen3().when().get("/apps/" + name + "/deployments").then().statusCode(200)
                    .body("Deployments.DeploymentId", contains(id));
            String aliases = "/apps/" + name + "/environments/preview/aliases";
            gen3().when().get(aliases + "/preview").then().statusCode(200)
                    .body("RoutingConfig[0].DeploymentId", equalTo(id)).body("Type", equalTo("ENVIRONMENT"));
            String host = id + "--" + name + ".amplify.app";
            given().header("Host", host).when().get("/").then().statusCode(200).body(equalTo("<h1>hi</h1>"))
                    .header("Content-Type", startsWith("text/html"));
            given().header("Host", host).when().get("/missing.js").then().statusCode(404);
            String site = URI.create(gen3().when().get(aliases + "/preview").then().extract().path("Url")).getHost();
            given().header("Host", site.replace(".amplify.app", ".amplify.localhost.floci.io"))
                    .header("Accept", "text/html").when().get("/").then().statusCode(200)
                    .cookie("amplify-deployment", id);
            given().when().get("/_amplifygen3-site").then().statusCode(404);
            given().when().get("/_amplifygen3-backend").then().statusCode(404);
            customDomainsServeAndRedirect(name, gen3().when().get(aliases + "/preview").then().extract()
                    .path("AliasArn"));
            visitorsSignInWithAUserPool(name, host);
            visitsAreLogged(name, host, digest);
            visitsAreDeliveredToABucket(name, host);
            gen3().body("{\"AppName\":\"" + name + "\",\"EnvironmentName\":\"preview\",\"DeploymentId\":\"" + id
                    + "\",\"CacheTags\":[\"a\"]}").when().post("/runtime/reset-cache").then().statusCode(202);
            gen3().when().delete(path + "/" + id).then().statusCode(409);
            gen3().when().delete(aliases + "/preview").then().statusCode(200);
            gen3().when().delete(path + "/" + id).then().statusCode(200);
            gen3().when().get(path + "/" + id).then().statusCode(404);
        } finally {
            gen3().when().delete("/apps/" + name).then().statusCode(200);
        }
    }

    private static void customDomainsServeAndRedirect(String name, String alias) {
        String domains = "/apps/" + name + "/domains";
        String www = "www." + name + ".test";
        String root = name + ".test";
        String body = "{\"DomainName\":\"%s\",\"DnsManagementType\":\"MANUAL\",\"Routing\":%s}";
        String arn = gen3().body(body.formatted(www, "{\"alias\":{\"AliasArn\":\"" + alias + "\"}}")).when()
                .post(domains).then().statusCode(201).body("DomainStatus", equalTo("CREATING"))
                .body("DnsRecords.Purpose", contains("CERTIFICATE_VALIDATION", "DNS_VALIDATION"))
                .body("DnsRecords[1].Value", equalTo(name + ".amplify.app.")).extract().path("DomainAssociationArn");
        gen3().body(body.formatted(root, "{\"redirect\":{\"TargetUrl\":\"https://" + www
                + "\",\"StatusCode\":\"HTTP_301\"}}")).when().post(domains).then().statusCode(201);

        gen3().when().get(domains + "/" + www).then().statusCode(200).body("DomainStatus", equalTo("ACTIVE"))
                .body("DomainAssociationArn", equalTo(arn)).body("Routing.alias.AliasArn", equalTo(alias))
                .body("CertificateStatus", equalTo("ISSUED")).body("OwnershipVerificationStatus", equalTo("VERIFIED"));
        gen3().when().get(domains).then().statusCode(200).body("DomainAssociations.DomainName", contains(root, www));
        gen3().when().get("/domains").then().statusCode(200).body("DomainAssociations.DomainName", hasItem(www));
        gen3().when().get(domains + "/" + www + "/domain-connect").then().statusCode(200)
                .body("Status", equalTo("UNSUPPORTED"));
        given().header("Host", www).when().get("/").then().statusCode(200).body(equalTo("<h1>hi</h1>"));
        given().header("Host", root).redirects().follow(false).when().get("/a?b=c").then().statusCode(301)
                .header("x-amz-cf-id", notNullValue())
                .header("Location", equalTo("https://" + www + "/a?b=c"));

        gen3().body("{\"Routing\":{\"redirect\":{\"TargetUrl\":\"https://other.test/x\",\"StatusCode\":"
                        + "\"HTTP_302\"}}}").when().patch(domains + "/" + root).then().statusCode(202)
                .body("DomainStatus", equalTo("UPDATING"));
        given().header("Host", root).redirects().follow(false).when().get("/a").then().statusCode(302)
                .header("Location", equalTo("https://other.test/x"));
        for (String domain : List.of(root, www)) {
            gen3().when().delete(domains + "/" + domain).then().statusCode(202)
                    .body("DomainStatus", equalTo("DELETING"));
        }
        refused(gen3().when().get(domains + "/" + www).then(), 404, "ResourceNotFoundException",
                "Domain '" + www + "' not found in app '" + name + "'");
    }

    /** Follows the redirects as a browser would, from the site to the pool's sign-in page and back. */
    private static void visitorsSignInWithAUserPool(String name, String host) {
        String provider = "/apps/" + name + "/identity-provider-config";
        String control = "/apps/" + name + "/environments/preview/access-control";
        refused(gen3().when().get(provider).then(), 404, "ResourceNotFoundException",
                "No identity provider configured for app '" + name + "'. Call PutIdentityProviderConfig first.");
        gen3().when().get("/apps/" + name + "/access-controls").then().statusCode(200).body("AccessControls", empty());
        String pool = cognito("CreateUserPool", "{\"PoolName\":\"" + name + "\"}").getString("UserPool.Id");
        try {
            JsonPath client = cognito("CreateUserPoolClient", "{\"UserPoolId\":\"" + pool + "\","
                    + "\"ClientName\":\"site\",\"GenerateSecret\":true,\"AllowedOAuthFlowsUserPoolClient\":true,"
                    + "\"AllowedOAuthFlows\":[\"code\"],"
                    + "\"AllowedOAuthScopes\":[\"openid\",\"email\"],\"SupportedIdentityProviders\":[\"COGNITO\"],"
                    + "\"CallbackURLs\":[\"https://auth.amplify.app/callback\"]}");
            cognito("AdminCreateUser", "{\"UserPoolId\":\"" + pool + "\",\"Username\":\"ann\",\"UserAttributes\":"
                    + "[{\"Name\":\"email\",\"Value\":\"ann@example.com\"}]}");
            cognito("AdminSetUserPassword", "{\"UserPoolId\":\"" + pool + "\",\"Username\":\"ann\","
                    + "\"Password\":\"Perm1234!\",\"Permanent\":true}");
            gen3().body("{\"IdentityProviderName\":\"pool\",\"IdentityProviderConfig\":{\"Oidc\":{\"IssuerUrl\":"
                            + "\"https://cognito-idp.us-east-1.amazonaws.com/" + pool + "\",\"ClientId\":\""
                            + client.getString("UserPoolClient.ClientId") + "\",\"ClientSecret\":\""
                            + client.getString("UserPoolClient.ClientSecret") + "\",\"AuthorizeRequestParams\":"
                            + "{\"scope\":\"openid email\"}}}}").when().put(provider)
                    .then().statusCode(200).body("Status", equalTo("ACTIVE"));
            String authorization = given().when().get("/" + pool + "/.well-known/openid-configuration").then()
                    .extract().path("authorization_endpoint");
            gen3().when().get(provider).then().statusCode(200)
                    .body("IdentityProviderConfig.Oidc.AuthorizationEndpoint", equalTo(authorization))
                    .body("IdentityProviderConfig.Oidc.ClientSecret", nullValue());
            gen3().body("{\"Rule\":{\"UserClaims\":[{\"Key\":\"email\",\"Operator\":\"ENDS_WITH\",\"Value\":"
                            + "\"@example.com\"}]}}").when().post(control).then().statusCode(200)
                    .body("Status", equalTo("ENABLING"));
            gen3().when().get(control).then().statusCode(200).body("Status", equalTo("ENABLED"))
                    .body("ProviderType", equalTo("OIDC")).body("Rule.UserClaims[0].Operator", equalTo("ENDS_WITH"));

            Response refused = visit(host, "/?a=1", Map.of());
            refused.then().statusCode(302).header("Location", startsWith(authorization + "?"))
                    .header("Cache-Control", equalTo("private, no-store"));
            Response callback = signIn(refused.getHeader("Location"));
            String back = visit("auth.amplify.app", pathOf(callback.getHeader("Location")), Map.of()).then()
                    .statusCode(303).extract().header("Location");
            assertTrue(back.startsWith("http://" + host + "/"), back);
            Response signedIn = visit(host, pathOf(back), refused.getCookies());
            signedIn.then().statusCode(303).header("Location", equalTo("http://" + host + "/?a=1"));
            visit(host, "/?a=1", signedIn.getCookies()).then().statusCode(200).body(equalTo("<h1>hi</h1>"))
                    .header("Cache-Control", equalTo("private, no-store"));

            gen3().body("{\"Rule\":{\"UserClaims\":[{\"Key\":\"email\",\"Value\":\"bob@example.com\"}]}}").when()
                    .patch(control).then().statusCode(200).body("Status", equalTo("UPDATING"));
            visit(host, "/", signedIn.getCookies()).then().statusCode(403);
            gen3().body("{\"Scope\":\"NON_ACTIVE_DEPLOYMENTS\"}").when().patch(control).then().statusCode(200)
                    .body("Status", equalTo("ENABLED"));
            visit(host, "/", Map.of()).then().statusCode(200);
            gen3().when().get("/apps/" + name + "/access-controls").then().statusCode(200)
                    .body("AccessControls.EnvironmentName", contains("preview"))
                    .body("AccessControls[0].Scope", equalTo("NON_ACTIVE_DEPLOYMENTS"));
            gen3().body("{\"ClientSecret\":\"other\"}").when().patch(provider + "/secret").then().statusCode(200);
            gen3().when().delete(provider).then().statusCode(409);
            gen3().when().delete(control).then().statusCode(200);
            refused(gen3().when().get(control).then(), 404, "ResourceNotFoundException",
                    "Access control is not enabled on environment 'preview' in app '" + name + "'.");
            gen3().when().delete(provider).then().statusCode(200).body("", anEmptyMap());
        } finally {
            cognito("DeleteUserPool", "{\"UserPoolId\":\"" + pool + "\"}");
        }
    }

    /** Signs in at the pool's page, which the location names by Floci's base URL. */
    private static Response signIn(String location) {
        String login = given().redirects().follow(false).urlEncodingEnabled(false).when().get(pathOf(location)).then()
                .statusCode(302).extract().header("Location");
        Response page = given().urlEncodingEnabled(false).when().get(pathOf(login));
        RequestSpecification form = given().redirects().follow(false).cookies(page.getCookies());
        Matcher field = HIDDEN_FIELD.matcher(page.asString());
        while (field.find()) {
            form.formParam(field.group(1), field.group(2).replace("&amp;", "&"));
        }
        return form.formParam("username", "ann").formParam("password", "Perm1234!").when()
                .post("/cognito-idp/login").then().statusCode(302)
                .header("Location", startsWith("https://auth.amplify.app/callback?")).extract().response();
    }

    private static Response visit(String host, String path, Map<String, String> cookies) {
        return given().header("Host", host).cookies(cookies).redirects().follow(false).urlEncodingEnabled(false)
                .when().get(path);
    }

    private static String pathOf(String url) {
        return url.replaceFirst("^https?://[^/]+", "");
    }

    private static JsonPath cognito(String action, String body) {
        String type = "application/x-amz-json-1.1";
        String answer = given().header("Authorization", auth(ACCOUNT, "cognito-idp"))
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + action)
                .config(RestAssuredConfig.config().encoderConfig(EncoderConfig.encoderConfig()
                        .encodeContentTypeAs(type, ContentType.TEXT))).contentType(type).body(body)
                .when().post("/").then().statusCode(200).extract().asString();
        return JsonPath.from(answer.isEmpty() ? "{}" : answer);
    }

    private static void visitsAreLogged(String name, String host, String digest) {
        gen3().body("{\"Web\":{\"AccessLogConfig\":{\"CloudWatchLogsConfig\":{\"Status\":\"ENABLED\","
                        + "\"SamplingRate\":100}}}}").when().patch("/apps/" + name + "/environments/preview")
                .then().statusCode(200);
        String visit = given().header("Host", host).when().get("/?a=1").then().statusCode(200).extract()
                .header("x-amz-cf-id");
        String body = "x".repeat(5000);
        String post = given().header("Host", host).body(body).when().post("/").then().statusCode(405).extract()
                .header("x-amz-cf-id");
        // Its zip never arrives, so the host has nothing to serve.
        String upload = gen3().body("{\"ZipUpload\":{\"Digest\":\"" + digest + "\"}}").when()
                .post("/source-uploads").then().statusCode(200).extract().path("SourceUploadId");
        String path = "/apps/" + name + "/environments/preview/deployments";
        String failed = gen3().body("{\"SourceConfig\":{\"ManualUploadSource\":{\"SourceUploadId\":\"" + upload
                        + "\",\"SourceType\":\"PREBUILT_ARTIFACT\"}}}").when().post(path).then().statusCode(200)
                .extract().path("DeploymentId");
        await().atMost(Duration.ofSeconds(30)).until(() -> gen3().when().get(path + "/" + failed).then()
                .statusCode(200).extract().path("Status"), equalTo("FAILED"));
        String missing = given().header("Host", failed + "--" + name + ".amplify.app").when().get("/").then()
                .statusCode(404).extract().header("x-amz-cf-id");

        String group = "/aws/amplifygen3/" + name + "/preview/access-logs";
        Map<String, JsonPath> lines = new HashMap<>();
        await().atMost(Duration.ofSeconds(30)).until(() -> {
            List<String> messages = given().header("Authorization", auth("test", "logs"))
                    .header("X-Amz-Target", "Logs_20140328.FilterLogEvents").config(RestAssuredConfig.config()
                            .encoderConfig(EncoderConfig.encoderConfig()
                                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
                    .contentType("application/x-amz-json-1.1").body("{\"logGroupName\":\"" + group + "\"}")
                    .when().post("/").then().statusCode(200).extract().jsonPath().getList("events.message");
            messages.stream().map(JsonPath::from).forEach(line -> lines.put(line.getString("request_id"), line));
            return lines.keySet().containsAll(List.of(visit, post, missing));
        });
        assertEquals("a=1", lines.get(visit).getString("query_string"));
        assertEquals(host, lines.get(visit).getString("host"));
        assertEquals("127.0.0.1", lines.get(visit).getString("client_ip"));
        assertTrue(lines.get(visit).getLong("response_bytes") > "<h1>hi</h1>".length());
        assertEquals(405, lines.get(post).getInt("status_code"));
        assertTrue(lines.get(post).getLong("request_bytes") > body.length());
        assertEquals(404, lines.get(missing).getInt("status_code"));
    }

    private void visitsAreDeliveredToABucket(String name, String host) throws IOException {
        String bucket = name + "-logs";
        s3().when().put("/" + bucket).then().statusCode(200);
        String key = null;
        try {
            gen3().body("{\"Web\":{\"AccessLogConfig\":{\"S3Config\":{\"Status\":\"ENABLED\",\"SamplingRate\":100,"
                            + "\"BucketArn\":\"arn:aws:s3:::" + bucket + "\"}}}}").when()
                    .patch("/apps/" + name + "/environments/preview").then().statusCode(200);
            given().header("Host", host).when().get("/?b=2").then().statusCode(200);
            key = await().atMost(Duration.ofSeconds(30)).until(() -> {
                accessLogs.deliver();
                return s3().when().get("/" + bucket + "?list-type=2").then().statusCode(200).extract().xmlPath()
                        .getString("ListBucketResult.Contents[0].Key");
            }, startsWith("AWSLogs/"));
            byte[] file = s3().when().get("/" + bucket + "/" + key).then().statusCode(200).extract().asByteArray();
            try (GZIPInputStream lines = new GZIPInputStream(new ByteArrayInputStream(file))) {
                String text = new String(lines.readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(text.contains("/environment/preview/S3\""), text);
                assertTrue(text.contains("\"query_string\":\"b=2\""), text);
            }
        } finally {
            if (key != null) {
                s3().when().delete("/" + bucket + "/" + key);
            }
            s3().when().delete("/" + bucket);
        }
    }

    private static RequestSpecification s3() {
        return given().header("Authorization", auth(ACCOUNT, "s3")).contentType("text/plain");
    }

    @Test
    void integrationKeepsItsSecretToItself() {
        String name = "queue-" + UUID.randomUUID().toString().substring(0, 8);
        gen3().when().get("/integration-types").then().statusCode(200)
                .body("IntegrationTypes.find { it.Id == 'aws:s3:bucket' }.EnvironmentVariables.Key",
                        contains("BUCKET_NAME", "BUCKET_REGION"));
        gen3().body("{\"IntegrationName\":\"" + name + "\",\"IntegrationTypeId\":\"custom\",\"Tags\":{\"a\":\"1\"},"
                        + "\"EnvironmentVariables\":[{\"Key\":\"TOKEN\",\"Value\":\"hidden\",\"Type\":\"SENSITIVE\"}]}")
                .when().post("/integration-configurations").then().statusCode(200)
                .body("IntegrationArn", endsWith(":integration-configuration/" + name));
        try {
            gen3().when().get("/integration-configurations/" + name).then().statusCode(200)
                    .body("EnvironmentVariables[0].Key", equalTo("TOKEN"))
                    .body("EnvironmentVariables[0].Value", nullValue());
        } finally {
            gen3().when().delete("/integration-configurations/" + name).then().statusCode(200);
        }
        refused(gen3().when().get("/network-connectors/absent").then(), 404, "ResourceNotFoundException",
                "Network connector 'absent' not found");
    }

    @Test
    void gitAccountIsConnectedOnAPageOfFloci() {
        String url = gen3().body("{\"Provider\":\"GITHUB\",\"RedirectUrl\":\""
                + "https://us-east-1.console.aws.amazon.com/amplify/home\"}").when()
                .post("/git-connections/authorization/start").then().statusCode(200).extract()
                .path("GitProviderAuthorizationUrl");
        String page = url.substring(url.indexOf("/_floci/"));
        given().when().get(page).then().statusCode(200).contentType(containsString("text/html"))
                .body(containsString("Connect a GitHub account"));
        given().contentType("application/x-www-form-urlencoded; charset=UTF-8").formParam("token", " ").when()
                .post(page).then().statusCode(400).body(containsString("Enter an access token."));

        gen3().when().get("/git-connections/connections").then().statusCode(200).body("GitConnections", empty());
        gen3().queryParam("provider", "GITHUB").queryParam("owner", "nobody").when()
                .delete("/git-connections/connections").then().statusCode(204);
        gen3().queryParam("provider", "GITHUB").queryParam("owner", "nobody").when()
                .get("/git-connections/repositories").then().statusCode(409)
                .header("x-amzn-errortype", containsString("GitConnectionDisconnectedException"));
        refused(gen3().queryParam("provider", "GITHUB").when().get("/git-connections/repositories").then(), 400,
                "ValidationException", "1 validation error detected: Value null at 'owner' failed to satisfy "
                        + "constraint: Member must not be null");
    }

    @Test
    void onlyADeliveredCommitOfAForkCanBeAccepted() {
        given().contentType("application/json").queryParam("t", "none").body("{}").when()
                .post("/_floci/amplifygen3/git-webhooks").then().statusCode(404);
        gen3().body("{\"EnvironmentName\":\"preview\",\"CommitSha\":\"" + "a".repeat(40) + "\"}").when()
                .post("/apps/absent/fork-pr-authorizations").then().statusCode(404)
                .header("x-amzn-errortype", containsString("ResourceNotFoundException"));
        gen3().body("{\"EnvironmentName\":\"preview\",\"CommitSha\":\"abc\"}").when()
                .post("/apps/absent/fork-pr-authorizations").then().statusCode(400)
                .header("x-amzn-errortype", containsString("ValidationException"));
    }

    @Test
    void aBackendIsAddedAndRemoved() {
        String name = "gen3-" + UUID.randomUUID().toString().substring(0, 8);
        String app = "/apps/" + name;
        String branches = app + "/environments/preview/branches";
        create(name).statusCode(200);
        try {
            refused(gen3().when().post(app + "/backend/resume").then(), 404, "ResourceNotFoundException",
                    "App '" + name + "' has no backend");
            gen3().body("{\"Backend\":{}}").when().patch(app).then().statusCode(200);
            gen3().when().get(app).then().statusCode(200).body("Backend.Status", equalTo("READY"))
                    .body("Backend.MigrationsDirectory", equalTo("migrations"));
            refused(gen3().when().post(app + "/backend/resume").then(), 409, "ConflictException",
                    "The backend of app '" + name + "' is not paused.");

            // The first deployment creates the first branch.
            gen3().when().get(branches).then().statusCode(200).body("Branches", empty());
            refused(gen3().when().get(branches + "/source-upload").then(), 404, "ResourceNotFoundException",
                    "Branch with name 'source-upload' not found");
            refused(gen3().when().delete(branches + "/source-upload").then(), 404, "ResourceNotFoundException",
                    "Branch with name 'source-upload' not found");

            // Its publishable keys come with it.
            String arn = "arn:aws:amplifygen3:us-east-1:000000000000:app/" + name
                    + "/environment/preview/branch/source-upload";
            String missing = "Branch '" + arn + "' not found";
            refused(gen3().queryParam("branchArn", arn).when().get("/branches/api-keys").then(), 404,
                    "ResourceNotFoundException", missing);
            refused(gen3().queryParam("branchArn", arn).when().get("/branches/api-keys/k").then(), 404,
                    "ResourceNotFoundException", missing);
            refused(gen3().body("{\"BranchArn\":\"" + arn + "\"}").when().post("/branches/api-keys/k/revoke").then(),
                    404, "ResourceNotFoundException", missing);
            gen3().when().get("/branches/api-keys").then().statusCode(400);

            gen3().when().delete(app + "/backend").then().statusCode(200);
            gen3().when().delete(app + "/backend").then().statusCode(200);
            gen3().when().get(app).then().statusCode(200).body("Backend", nullValue());
        } finally {
            gen3().when().delete(app).then().statusCode(200);
        }
    }

    @Test
    void planViolationsNeedAPlan() {
        refused(gen3().when().get("/violations").then(), 400, "ValidationException",
                "1 validation error detected: Value null at 'targetPlan' failed to satisfy constraint: "
                        + "Member must not be null");
        gen3().queryParam("targetPlan", "PRO").when().get("/violations").then().statusCode(200)
                .body("Violations", notNullValue());
    }

    private static ValidatableResponse create(String name) {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":{\"ExecutionRoleArn\":\""
                + ROLE + "\"}}";
        return gen3().body("{\"AppName\":\"" + name + "\",\"DefaultEnvironmentsConfiguration\":["
                        + environment.formatted("PRODUCTION") + "," + environment.formatted("PREVIEW") + "]}")
                .when().post("/apps").then();
    }

    private static void refused(ValidatableResponse answer, int status, String type, String message) {
        answer.statusCode(status).header("x-amzn-errortype", equalTo(type)).body("message", equalTo(message));
    }

    private static RequestSpecification gen3() {
        return given().header("Authorization", auth(ACCOUNT, "amplifygen3")).contentType("application/json");
    }
}
