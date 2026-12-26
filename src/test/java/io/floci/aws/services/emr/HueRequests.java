package io.floci.aws.services.emr;

import io.restassured.RestAssured;
import io.restassured.config.RestAssuredConfig;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Requests to a cluster's Hue through Floci on the cluster's own host, as a browser outside the cluster makes them. */
final class HueRequests {

    // The form token Django puts in Hue's sign-in page, in single quotes on Hue 4.11.0's, in either.
    private static final Pattern FORM_TOKEN =
            Pattern.compile("name=['\"]csrfmiddlewaretoken['\"] value=['\"]([^'\"]+)['\"]");

    private HueRequests() {
    }

    /** The host of the Hue of the cluster of that id, on Floci's port. */
    static String host(String clusterId) {
        return clusterId.toLowerCase(Locale.ROOT) + "." + EmrHue.HOST_LABEL + ".localhost:" + RestAssured.port;
    }

    /**
     * A request to the Hue whose host is {@code host}, its answer waited on as long as Floci's host waits on Hue
     * ({@link EmrHue#REQUEST_TIMEOUT}), past the half minute a test's requests wait otherwise: Hue answers the request
     * that opens a Spark notebook session only once Livy has the session idle.
     */
    static RequestSpecification hue(String host) {
        RestAssuredConfig config = RestAssured.config();
        return given().config(config.httpClient(config.getHttpClientConfig()
                        .setParam("http.socket.timeout", Math.toIntExact(EmrHue.REQUEST_TIMEOUT.toMillis()))))
                .header("Host", host);
    }

    /**
     * Waits for the Hue whose host is {@code host} to answer: the host answers with a 503 until Hue's container runs,
     * and Hue answers once it has made its database.
     */
    static void awaitHue(String host, Duration atMost) {
        await("the Hue at " + host + " to answer").atMost(atMost).pollInterval(Duration.ofSeconds(2))
                .until(() -> hue(host).get("/hue/accounts/login/").statusCode(), status -> status == 200);
    }

    /**
     * A browser's session of {@code user}: the sign-in page's form token and cookie, then the form, which makes the
     * first user, Hue's superuser, as on EMR, and gives a session, with a new form token for the requests that change
     * something.
     */
    static Map<String, String> signIn(String host, String user, String password) {
        Response page = signInPage(host);
        Response signedIn = postSignIn(host, page, user, password);
        assertEquals(302, signedIn.statusCode(), signedIn.asString());
        Map<String, String> session = new HashMap<>(page.cookies());
        session.putAll(signedIn.cookies());
        return session;
    }

    /**
     * That the Hue whose host is {@code host} refuses {@code user}'s sign-in, as it does anyone but its users once its
     * first sign-in has made its superuser: it shows its sign-in page again, where a sign-in it lets in moves on.
     */
    static void assertSignInRefused(String host, String user, String password) {
        Response refused = postSignIn(host, signInPage(host), user, password);
        assertEquals(200, refused.statusCode(), refused.asString());
    }

    // Hue's sign-in page, with its form token and cookie.
    private static Response signInPage(String host) {
        return hue(host).get("/hue/accounts/login/").then().statusCode(200).extract().response();
    }

    // The sign-in form of page sent for user, its answer not followed.
    private static Response postSignIn(String host, Response page, String user, String password) {
        Matcher token = FORM_TOKEN.matcher(page.asString());
        assertTrue(token.find(), page.asString());
        return hue(host).cookies(page.cookies()).redirects().follow(false)
                .contentType("application/x-www-form-urlencoded")
                .formParam("csrfmiddlewaretoken", token.group(1)).formParam("username", user)
                .formParam("password", password).post("/hue/accounts/login/");
    }

    /**
     * What Hue's job browser lists in a session, {@code session}, of the interface named {@code jobs}, {@code jobs} for
     * the cluster's YARN applications, {@code workflows} for its Oozie workflows, with its {@code filters}, as Hue's
     * page sends them, a JSON array of objects of one filter each.
     */
    static JsonPath jobs(String host, Map<String, String> session, String jobs, String filters) {
        JsonPath listed = hue(host).cookies(session).header("X-CSRFToken", session.get("csrftoken"))
                .contentType("application/x-www-form-urlencoded").formParam("interface", "\"" + jobs + "\"")
                .formParam("filters", filters).post("/jobbrowser/api/jobs/" + jobs).then().statusCode(200).extract()
                .jsonPath();
        assertEquals(0, listed.getInt("status"), listed.prettify());
        return listed;
    }
}
