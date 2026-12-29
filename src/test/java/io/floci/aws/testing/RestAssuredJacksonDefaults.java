package io.floci.aws.testing;

import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.junit.callback.QuarkusTestBeforeClassCallback;
import io.restassured.RestAssured;
import io.restassured.config.ObjectMapperConfig;
import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;

/**
 * RestAssured serializes a request body object with Jackson 3 once Jackson 3 is on the classpath, with
 * Jackson 3's defaults: a surrogate pair goes out as raw UTF-8 rather than escaped, so a body sent with a
 * content type RestAssured encodes as ISO-8859-1 ({@code application/x-amz-json-1.1}) loses it. With
 * Jackson 2 the body was escaped ASCII. This gives RestAssured Floci's mapper with Jackson 2's defaults (and
 * the parameter-name detection its Jackson 2 mapper found), so the tests send the bytes they always sent.
 *
 * <p>It also applies {@link RestAssuredJsonUtils#configureAwsContentTypes()}, so a test class that sends or reads
 * {@code application/x-amz-json-1.0} or {@code 1.1} without calling it does not depend on one that ran before it.
 * RestAssured then reports such a response as {@code application/json} in every test. A test of the raw
 * {@code Content-Type} header calls {@code given().noFilters()}, which leaves the header as it was sent.
 *
 * <p>Registered like {@link AwaitilityDefaults}, for plain test classes and for each Quarkus test application.
 */
public class RestAssuredJacksonDefaults implements LauncherSessionListener, QuarkusTestBeforeClassCallback {

    @Override
    public void launcherSessionOpened(LauncherSession session) {
        applyDefaults();
    }

    @Override
    public void beforeClass(Class<?> testClass) {
        applyDefaults();
    }

    private static void applyDefaults() {
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder().enable(MapperFeature.DETECT_PARAMETER_NAMES).build();
        RestAssured.config = RestAssured.config().objectMapperConfig(
                ObjectMapperConfig.objectMapperConfig().jackson3ObjectMapperFactory((type, charset) -> mapper));
        RestAssuredJsonUtils.configureAwsContentTypes();
    }
}
