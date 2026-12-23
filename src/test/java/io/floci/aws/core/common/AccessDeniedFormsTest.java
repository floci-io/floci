package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The form an API's access denied message takes, as the table generated from AWS's evaluation suite gives it, picked by
 * the API a request reached.
 */
class AccessDeniedFormsTest {

    private static final String CALLER = "arn:aws:iam::111111111111:user/sender";
    private static final String IDENTITY = "arn:aws:ses:us-east-1:111111111111:identity/sender@example.com";
    private static final String REASON = "with an explicit deny in an identity-based policy";
    private static final RequestResources.Api SES_V1 = new RequestResources.Api("query", "2010-12-01");
    private static final RequestResources.Api SES_V2 = new RequestResources.Api("rest", "2019-09-27");

    /**
     * SES's v1 API names the caller, the action and the identity quoted, and no reason: "User '{user_arn}' is not
     * authorized to perform 'ses:SendEmail' on resource 'arn:aws:ses:{region}:{account}:identity/{denied}'".
     */
    @Test
    void sesV1NamesTheCallerTheActionAndTheIdentityQuoted() {
        assertEquals(Optional.of("User '" + CALLER + "' is not authorized to perform 'ses:SendEmail' on resource '"
                        + IDENTITY + "'"),
                AccessDeniedForms.message("ses", SES_V1, true, CALLER, "ses:SendEmail", IDENTITY, REASON));
    }

    /** A Query request naming another version, or none, reaches v1's handler, the one Query API signed as SES. */
    @Test
    void aQueryRequestNamingAnotherVersionIsAnsweredAsV1() {
        String v1 = "User '" + CALLER + "' is not authorized to perform 'ses:SendEmail' on resource '" + IDENTITY + "'";
        assertEquals(Optional.of(v1), AccessDeniedForms.message("ses", null, true, CALLER, "ses:SendEmail", IDENTITY,
                REASON));
        assertEquals(Optional.of(v1), AccessDeniedForms.message("ses", new RequestResources.Api("query", "2011-01-01"),
                true, CALLER, "ses:SendEmail", IDENTITY, REASON));
    }

    /** SESv2 names the caller and the action alone for a refusal on {@code *}, and the table gives it no other. */
    @Test
    void sesV2NamesTheCallerAndTheActionOnAny() {
        assertEquals(Optional.of("User '" + CALLER + "' is not authorized to perform "
                        + "'ses:ApplyTrackingConfigurationOverrides'"),
                AccessDeniedForms.message("ses", SES_V2, false, CALLER, "ses:ApplyTrackingConfigurationOverrides",
                        "*", REASON));
        assertEquals(Optional.empty(), AccessDeniedForms.message("ses", SES_V2, false, CALLER, "ses:SendEmail",
                IDENTITY, REASON));
    }

    /**
     * An API signed as another is, whose form the table does not give, keeps the IAM user guide's: Pinpoint Email signs
     * as SES, and a request naming no API cannot be told apart from it.
     */
    @Test
    void anApiSignedAsAnotherWithNoFormOfItsOwnHasNone() {
        assertEquals(Optional.empty(), AccessDeniedForms.message("ses", new RequestResources.Api("rest", "2018-07-26"),
                false, CALLER, "ses:SendEmail", IDENTITY, REASON));
        assertEquals(Optional.empty(), AccessDeniedForms.message("ses", null, false, CALLER, "ses:SendEmail",
                IDENTITY, REASON));
    }

    /**
     * An API no other signs as is told by its signing name alone, a JSON request naming none: Secrets Manager names no
     * resource for a refusal on {@code *}, and ends with the reason where there is one.
     */
    @Test
    void anApiSignedAsNoOtherIsToldByItsSigningName() {
        String refused = "User: " + CALLER + " is not authorized to perform: secretsmanager:ListSecrets";
        assertEquals(Optional.of(refused + " " + REASON), AccessDeniedForms.message("secretsmanager", null, false,
                CALLER, "secretsmanager:ListSecrets", "*", REASON));
        assertEquals(Optional.of(refused), AccessDeniedForms.message("secretsmanager", null, false, CALLER,
                "secretsmanager:ListSecrets", "*", null));
    }

    /** A value naming a part of the form is put in its place as it is, never read as a part. */
    @Test
    void aValueNamingAPartIsNotReadAsOne() {
        assertEquals("User '{action}' is not authorized to perform 'ses:SendEmail' on resource '{reason}'",
                AccessDeniedForms.worded("User '{caller}' is not authorized to perform '{action}' on resource "
                        + "'{resource}'", "{action}", "ses:SendEmail", "{reason}", "{caller}"));
    }
}
