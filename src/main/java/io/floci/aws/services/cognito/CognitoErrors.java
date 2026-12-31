package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cognito.model.UserPoolClient;

import java.util.Locale;

/**
 * The error messages Cognito User Pools gives for refusals Floci used to word its own way. Each
 * constant or factory is the exact text AWS answers, so a caller that matches on it, or an SDK that
 * surfaces it, sees what a real pool sends; the codes and statuses are unchanged by living here.
 */
final class CognitoErrors {

    /** The refusal for a wrong password, which Cognito words alike whether or not the user exists. */
    static final String INCORRECT_CREDENTIALS = "Incorrect username or password.";

    /** A token that is no access token Cognito issued, malformed or from another pool. */
    static final String INVALID_ACCESS_TOKEN = "Invalid Access Token";

    /** A token that is no refresh token Cognito issued to this client. */
    static final String INVALID_REFRESH_TOKEN = "Invalid Refresh Token";

    private CognitoErrors() {
    }

    /** Whether {@code exception} is an unknown user that the client's PreventUserExistenceErrors hides. */
    static boolean hidesUnknownUser(UserPoolClient client, AwsException exception) {
        return "UserNotFoundException".equals(exception.getErrorCode())
                && "ENABLED".equals(client.getPreventUserExistenceErrors());
    }

    /** A wrong password, or a user that does not exist where saying so would reveal it. */
    static AwsException incorrectCredentials() {
        return new AwsException("NotAuthorizedException", INCORRECT_CREDENTIALS, 400);
    }

    /** A threat-protection operation on a pool without threat protection (Plus tier, AUDIT or ENFORCED). */
    static AwsException threatProtectionNotEnabled() {
        return new AwsException("UserPoolAddOnNotEnabledException", "This is an add on feature. Please update "
                + "AdvancedSecurityMode for your user pool to access this API.", 400);
    }

    /** An unknown user: the same sentence whichever pool and username were asked for. */
    static AwsException userNotFound() {
        return new AwsException("UserNotFoundException", "User does not exist.", 400);
    }

    /**
     * An unknown user for the public operations that resolve it from {@code ClientId} and
     * {@code Username} together (ForgotPassword, ConfirmForgotPassword, ConfirmSignUp, ResendConfirmationCode).
     */
    static AwsException usernameClientNotFound() {
        return new AwsException("UserNotFoundException", "Username/client id combination not found.", 400);
    }

    /** An unknown group: the same sentence whichever name was asked for. */
    static AwsException groupNotFound() {
        return new AwsException("ResourceNotFoundException", "Group not found.", 400);
    }

    /** An app client that is not there, for the operations that address it by pool and id together. */
    static AwsException userPoolClientDoesNotExist() {
        return new AwsException("ResourceNotFoundException", "User pool client does not exist.", 400);
    }

    /** An app client that is not there, for the operations that name the id they were asked for. */
    static AwsException userPoolClientNotFound(String clientId) {
        return new AwsException("ResourceNotFoundException",
                "User pool client " + clientId + " does not exist.", 400);
    }

    /** An app client that exists, but in a pool other than the one the request named. */
    static AwsException userPoolClientNotInPool(String clientId, String userPoolId) {
        return new AwsException("ResourceNotFoundException",
                "User pool client " + clientId + " does not exist in user pool " + userPoolId + ".", 400);
    }

    /**
     * A missing pool, for UpdateUserPool and CreateUserPoolClient, which AWS refuses with the code
     * and status alone: unlike the other pool operations, nothing says which pool.
     */
    static AwsException userPoolNotFoundWithoutMessage() {
        return new AwsException("ResourceNotFoundException", "", 400);
    }

    /** A domain prefix already taken, by this pool or another: the same sentence whichever name was asked for. */
    static AwsException domainExists() {
        return new AwsException("InvalidParameterException", "Domain already exists.", 400);
    }

    /** A flow the app client does not allow, as InitiateAuth words it: naming the flow asked for. */
    static AwsException authFlowNotEnabled(String authFlow) {
        return new AwsException("InvalidParameterException", authFlow + " flow not enabled for this client", 400);
    }

    /** A flow the app client does not allow, as AdminInitiateAuth words it: one sentence for every flow. */
    static AwsException adminAuthFlowNotEnabled() {
        return new AwsException("InvalidParameterException", "Auth flow not enabled for this client", 400);
    }

    /**
     * A custom attribute the pool's schema already declares. AWS reports it as a record of the
     * entity the schema belongs to, the attribute as the request named it (without the
     * {@code custom:} or {@code dev:} prefix it is stored under), and its data type in upper case.
     */
    static AwsException attributeNameNotUnique(String storedName, String dataType) {
        String bareName = storedName.startsWith("custom:") ? storedName.substring("custom:".length())
                : storedName.startsWith("dev:") ? storedName.substring("dev:".length()) : storedName;
        return new AwsException("InvalidParameterException",
                "Entity Type: USER, Message: AttributeName: " + bareName + ", DataType: "
                        + dataType.toUpperCase(Locale.ROOT) + ", Error: Attribute name is not unique", 400);
    }

    /** A token RevokeToken cannot revoke, which is any but a refresh token. */
    static AwsException unsupportedTokenType() {
        return new AwsException("UnsupportedTokenTypeException", "Unsupported token type", 400);
    }

    /** SetUserMFAPreference naming more than one MFA type as preferred. */
    static AwsException twoPreferredMfaTypes() {
        return new AwsException("InvalidParameterException",
                "Two MFA types marked as preferred, only one is allowed.", 400);
    }

    /** SetUserMFAPreference preferring an MFA type the same request leaves disabled. */
    static AwsException preferredMfaDisabled() {
        return new AwsException("InvalidParameterException", "Can't mark a disabled mfa as preferred", 400);
    }
}
