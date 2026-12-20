package io.floci.aws.services.cloudformation;

import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.LambdaFunction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.Map;

/**
 * Decides how long a custom-resource ResponseURL callback may stay idle, by recognising the CDK
 * Provider framework's {@code framework.onEvent} Lambda from its environment.
 */
@ApplicationScoped
public class ProviderFrameworkDetector {

    private static final Logger LOG = Logger.getLogger(ProviderFrameworkDetector.class);

    /**
     * Environment variables the CDK Provider framework sets on {@code framework.onEvent} only when an
     * {@code isComplete} handler is configured — i.e. when the two-phase async waiter is in play. Their
     * presence distinguishes a Provider-framework onEvent (which PUTs asynchronously via the waiter)
     * from an onEvent-only provider or a plain single-Lambda handler (which PUT synchronously).
     */
    private static final String CR_USER_IS_COMPLETE_ENV = "USER_IS_COMPLETE_FUNCTION_ARN";
    private static final String CR_WAITER_STATE_MACHINE_ENV = "WAITER_STATE_MACHINE_ARN";

    /**
     * How long to wait when the ServiceToken is a CDK Provider-framework {@code framework.onEvent}
     * Lambda: it does not PUT itself but returns after starting the waiter state machine, so the
     * ResponseURL callback arrives asynchronously once {@code framework.isComplete} reports done (or
     * {@code framework.onTimeout} reports failure).
     *
     * <p>Every waiter poll resets the idle budget through {@link CustomResourceResponseStore#touch}.
     * For example, the Landing Zone Accelerator's {@code Custom::CreateOrganizationAccounts} handles
     * one account per poll. A larger set of accounts can exceed a fixed total deadline even while
     * the provider is making progress. An idle deadline lets that work finish and still bounds
     * the wait if polling stops.
     */
    private static final Duration ASYNC_CUSTOM_RESOURCE_TIMEOUT = Duration.ofMinutes(3);

    private final LambdaService lambdaService;

    @Inject
    ProviderFrameworkDetector(LambdaService lambdaService) {
        this.lambdaService = lambdaService;
    }

    /**
     * The idle budget to allow the handler behind {@code serviceToken}.
     *
     * <p>{@code framework.onEvent} returns without PUTting (it starts the waiter state machine, which
     * drives {@code framework.isComplete} on a Retry cadence until it PUTs). So the callback lands
     * asynchronously and needs a longer wait than the synchronous single-Lambda pattern. onEvent-only
     * providers and plain handlers PUT during the invoke, so their await returns immediately
     * regardless of this budget.
     *
     * @param synchronousTimeout the budget for a handler that PUTs during its own invocation
     */
    Duration responseTimeout(String serviceToken, String region, Duration synchronousTimeout) {
        return isProviderFrameworkOnEvent(serviceToken, region)
                ? ASYNC_CUSTOM_RESOURCE_TIMEOUT : synchronousTimeout;
    }

    /**
     * True when the ServiceToken resolves to a CDK Provider-framework {@code framework.onEvent} Lambda,
     * i.e. one whose environment carries both {@code USER_IS_COMPLETE_FUNCTION_ARN} and
     * {@code WAITER_STATE_MACHINE_ARN}. The framework sets these only when a two-phase async waiter is
     * configured, so their presence means the ResponseURL callback will arrive asynchronously via the
     * waiter rather than synchronously during the invoke. Best-effort: an unresolvable function (or one
     * with no environment) is treated as a synchronous handler.
     */
    boolean isProviderFrameworkOnEvent(String serviceToken, String region) {
        try {
            LambdaFunction fn = lambdaService.getFunction(region, serviceToken);
            Map<String, String> env = fn != null ? fn.getEnvironment() : null;
            if (env == null) {
                return false;
            }
            String isComplete = env.get(CR_USER_IS_COMPLETE_ENV);
            String waiter = env.get(CR_WAITER_STATE_MACHINE_ENV);
            return isComplete != null && !isComplete.isBlank()
                    && waiter != null && !waiter.isBlank();
        } catch (RuntimeException e) {
            LOG.debugv("Could not read environment for custom-resource handler {0}: {1}",
                    serviceToken, e.getMessage());
            return false;
        }
    }
}
