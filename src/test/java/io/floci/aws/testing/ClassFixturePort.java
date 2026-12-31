package io.floci.aws.testing;

import io.restassured.RestAssured;

import java.net.URI;

/**
 * RestAssured's port for a class fixture built in {@code @BeforeAll}: Quarkus sets the test port only per test, so
 * a fixture built before the first one pins it, and puts the previous port back once the class is done.
 */
public final class ClassFixturePort {

    private ClassFixturePort() {
    }

    /** Points RestAssured at {@code baseUri}'s port, and returns the port it had, for {@link #restore}. */
    public static int pin(URI baseUri) {
        int previous = RestAssured.port;
        RestAssured.port = baseUri.getPort();
        return previous;
    }

    /** Puts back the port {@link #pin} returned. */
    public static void restore(int previous) {
        RestAssured.port = previous;
    }
}
