package io.floci.aws.services.bedrockruntime;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.bedrock.model.Guardrail;
import io.floci.aws.services.bedrockruntime.backend.CliBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Checks a guardrail's policies that need a model to read the text, through the cli command, when
 * {@code floci.services.bedrock-runtime.guardrails.semantic-checks} is {@code cli}. See
 * {@code docs/services/bedrock-runtime.md}.
 */
@ApplicationScoped
public class GuardrailSemanticChecks {

    private static final Logger LOG = Logger.getLogger(GuardrailSemanticChecks.class);
    private static final String CLI = "cli";
    /** The command's errors that say something about the caller or the account, and keep their own answer. */
    private static final Set<String> KEPT_ERRORS = Set.of("ThrottlingException", "AccessDeniedException");

    private final String modelId;
    private final BiFunction<String, ObjectNode, ObjectNode> converse;

    @Inject
    public GuardrailSemanticChecks(EmulatorConfig config, CliBackend cliBackend) {
        this(modelId(config.services().bedrockRuntime().guardrails()), cliBackend::converse);
    }

    /** {@code modelId} is null when the checks are off; {@code converse} answers a Converse request for a model id. */
    GuardrailSemanticChecks(String modelId, BiFunction<String, ObjectNode, ObjectNode> converse) {
        this.modelId = modelId;
        this.converse = converse;
    }

    private static String modelId(EmulatorConfig.BedrockGuardrailsConfig guardrails) {
        return CLI.equals(guardrails.semanticChecks()) ? guardrails.semanticChecksModelId().orElse(null) : null;
    }

    boolean enabled() {
        return modelId != null;
    }

    /**
     * Asks the classifier about the guarded text of {@code content} when the checks are on and a policy of
     * {@code guardrail} applies to {@code source}. A throttling or access denied answer of the command is kept; any
     * other failure, and a malformed answer, is a {@code 500 InternalServerException} without the command's message.
     */
    Optional<GuardrailSemanticVerdict> assess(Guardrail guardrail, String source,
            ApplyGuardrailService.Content content) {
        if (!enabled()) {
            return Optional.empty();
        }
        GuardrailSemanticVerdict verdict = GuardrailSemanticVerdict.of(guardrail, source, content);
        if (!verdict.applies()) {
            return Optional.empty();
        }
        if (verdict.hasText()) {
            verdict.accept(classify(verdict.request()));
        }
        return Optional.of(verdict);
    }

    /** Sends {@code request}, a Converse request, to the configured model. */
    ObjectNode classify(ObjectNode request) {
        if (!enabled()) {
            throw new IllegalStateException("Semantic guardrail checks are off");
        }
        try {
            return converse.apply(modelId, request);
        } catch (AwsException e) {
            if (KEPT_ERRORS.contains(e.getErrorCode())) {
                throw e;
            }
            LOG.warnv("semantic guardrail check failed: modelId={0}, error={1}", modelId, e.getErrorCode());
            throw GuardrailSemanticVerdict.failed("the command answered " + e.getErrorCode() + ".");
        } catch (RuntimeException e) {
            LOG.warnv(e, "semantic guardrail check failed: modelId={0}", modelId);
            throw GuardrailSemanticVerdict.failed("the command failed.");
        }
    }
}
