package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AccountResolver;

/**
 * Who an integration calls an AWS service as, for a check the service makes of its caller on a resource of its own,
 * such as Step Functions on a customer managed key. At most one of the two is set; neither is when the integration
 * has no credentials, or passes a caller through on a request nobody signed.
 *
 * @param roleArn       the role the integration's credentials name
 * @param authorization the credential the request was signed with, in the form
 *                      {@link io.floci.aws.core.common.IamEnforcementFilter#requestAuthorization} gives one, where the
 *                      credentials pass the caller through
 */
public record IntegrationCaller(String roleArn, String authorization) {

    /** No caller: nothing the service checks of one is checked. */
    public static final IntegrationCaller NOBODY = new IntegrationCaller(null, null);

    /**
     * @param credentials        the integration's credentials, with its stage variables resolved, or null or blank
     * @param verifiedCredential the credential an {@code AWS_IAM} method verified the signature of, or null
     */
    public static IntegrationCaller of(String credentials, String verifiedCredential) {
        if (credentials == null || credentials.isBlank()) {
            return NOBODY;
        }
        if (!ApiGatewayIntegrationAuthorizer.passesCallerThrough(credentials)) {
            return new IntegrationCaller(credentials, null);
        }
        return verifiedCredential == null ? NOBODY
                : new IntegrationCaller(null, AccountResolver.SIGV4_SCHEME + " Credential=" + verifiedCredential);
    }
}
