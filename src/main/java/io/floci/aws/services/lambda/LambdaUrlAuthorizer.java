package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SigV4CredentialScope;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.UrlInvocationAction;
import io.floci.aws.services.lambda.model.LambdaUrlConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The check a function URL makes before it invokes its function, as the Lambda developer guide gives it for each auth
 * type: each action the IAM table lists for an invocation ({@link IamAuthorizedActions#functionUrlInvocation}) is
 * checked on the function the URL invokes, with the condition keys the table gives it. Under {@code AWS_IAM} the
 * signing caller's policies and the function's decide together, both having to allow across accounts; under
 * {@code NONE} "Lambda doesn't use IAM to authenticate requests", and the function's policy alone has to allow each
 * action to anyone. A URL with neither auth type invokes nothing. With IAM enforcement off only the service a request
 * is signed for is checked, where signatures are validated ({@link #isSignedForAnotherService}).
 *
 * <p>Everything the check reads comes from one copy of the URL taken at its start, so an update to the URL while a
 * request is checked never mixes the old auth type with the new.
 */
@ApplicationScoped
public class LambdaUrlAuthorizer {

    private static final Logger LOG = Logger.getLogger(LambdaUrlAuthorizer.class);
    private static final String AWS_IAM = "AWS_IAM";
    private static final String NONE = "NONE";
    static final String SIGNING_NAME = "lambda";

    private final IamEnforcementFilter iamEnforcement;
    private final ObjectMapper objectMapper;
    private final EmulatorConfig config;

    @Inject
    public LambdaUrlAuthorizer(IamEnforcementFilter iamEnforcement, ObjectMapper objectMapper, EmulatorConfig config) {
        this.iamEnforcement = iamEnforcement;
        this.objectMapper = objectMapper;
        this.config = config;
    }

    /**
     * Whether a request to a URL of the auth type {@code AWS_IAM} is signed for another service than Lambda, which is
     * asked wherever its signature or its caller is checked, of the credential both checks read. Under {@code NONE} a
     * signature is the function's to read, whatever service it names.
     */
    boolean isSignedForAnotherService(LambdaUrlConfig urlConfig, HttpHeaders headers, UriInfo uriInfo) {
        if (!config.auth().validateSignatures() && !iamEnforcement.enforces()) {
            return false;
        }
        if (urlConfig == null || !AWS_IAM.equals(urlConfig.getAuthType())) {
            return false;
        }
        String authorization = IamEnforcementFilter.requestAuthorization(
                headers.getHeaderString(HttpHeaders.AUTHORIZATION), uriInfo.getQueryParameters());
        return SigV4CredentialScope.serviceName(IamEnforcementFilter.signedCredential(authorization))
                .filter(name -> !SIGNING_NAME.equals(name)).isPresent();
    }

    /**
     * Whether the request may invoke the function behind {@code urlConfig}, the stored function URL it was sent to. A
     * failure inside Floci is thrown rather than taken for a refusal.
     */
    public boolean allows(LambdaUrlConfig urlConfig, HttpHeaders headers, UriInfo uriInfo) {
        if (!iamEnforcement.enforces()) {
            return true;
        }
        if (urlConfig == null) {
            return false;
        }
        JsonNode stored = objectMapper.valueToTree(urlConfig);
        String function = JsonNodes.asText(stored.path("FunctionArn"), null);
        String authType = JsonNodes.asText(stored.path("AuthType"), null);
        boolean signed = AWS_IAM.equals(authType);
        if (function == null || (!signed && !NONE.equals(authType))) {
            return false;
        }
        String authorization = signed ? IamEnforcementFilter.requestAuthorization(
                headers.getHeaderString(HttpHeaders.AUTHORIZATION), uriInfo.getQueryParameters()) : null;
        for (UrlInvocationAction needed : IamAuthorizedActions.functionUrlInvocation()) {
            Map<String, List<String>> conditions = conditions(needed, stored);
            if (!signed) {
                if (!iamEnforcement.allowsAnonymousCaller(needed.action(), function, conditions)) {
                    return false;
                }
                continue;
            }
            try {
                iamEnforcement.authorizeSignedCaller(authorization, needed.action(), function, conditions);
            } catch (AwsException e) {
                if (e.getHttpStatus() >= 500) {
                    throw e;
                }
                LOG.debugv("Function URL of {0} refused its caller {1}: {2}", function, needed.action(),
                        e.getErrorCode());
                return false;
            }
        }
        return true;
    }

    /** The condition keys an invocation carries for {@code needed}, read from the stored URL or given by the table. */
    private static Map<String, List<String>> conditions(UrlInvocationAction needed, JsonNode stored) {
        Map<String, List<String>> conditions = new HashMap<>();
        needed.keys().forEach((key, source) -> {
            String value = source.value() != null ? source.value()
                    : JsonNodes.asText(stored.path(source.member()), null);
            if (value != null) {
                conditions.put(key, List.of(value));
            }
        });
        return conditions;
    }
}
