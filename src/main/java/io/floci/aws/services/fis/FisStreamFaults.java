package io.floci.aws.services.fis;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.kinesis.KinesisFaults;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * Fails the Kinesis calls a running {@link FisStreamFault} impairs. Unlike the {@code aws:fis:inject-api-*} actions,
 * it targets streams, so the caller's role does not matter.
 */
@ApplicationScoped
public class FisStreamFaults implements KinesisFaults {

    private final EmulatorConfig config;
    private final FisService fisService;
    /** An instance field, not a static one, so the native image needs no run-time initialization for it. */
    private final RandomGenerator random;

    @Inject
    public FisStreamFaults(EmulatorConfig config, FisService fisService) {
        this(config, fisService, new Random());
    }

    FisStreamFaults(EmulatorConfig config, FisService fisService, RandomGenerator random) {
        this.config = config;
        this.fisService = fisService;
        this.random = random;
    }

    @Override
    public void check(String operation, String region, Supplier<Optional<String>> streamArn) {
        if (!FisStreamFault.OPERATIONS.contains(operation) || !config.services().fis().enabled()) {
            return;
        }
        List<FisStreamFault> faults = fisService.activeStreamFaults(region);
        if (faults.isEmpty()) {
            return;
        }
        String arn = streamArn.get().orElse(null);
        for (FisStreamFault fault : faults) {
            if (arn != null && fault.streamArns().contains(arn) && random.nextInt(100) < fault.percentage()) {
                throw new AwsException("ProvisionedThroughputExceededException",
                        "The request rate for the stream is too high, or the requested data is too large for the "
                                + "available throughput. Reduce the frequency or size of your requests.", 400);
            }
        }
    }
}
