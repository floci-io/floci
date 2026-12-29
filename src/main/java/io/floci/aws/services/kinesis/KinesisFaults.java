package io.floci.aws.services.kinesis;

import java.util.Optional;
import java.util.function.Supplier;

/** Fails the calls to a stream that a fault injected from outside Kinesis impairs. */
@FunctionalInterface
public interface KinesisFaults {

    /**
     * @param streamArn the stream the call reaches, asked for only while a fault is running; none when it has none
     */
    void check(String operation, String region, Supplier<Optional<String>> streamArn);
}
