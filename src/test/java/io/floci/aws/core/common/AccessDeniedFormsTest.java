package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The form an API's access denied message takes, as the table generated from AWS's evaluation suite and published
 * measurements gives it, picked by the API a request reached and the action refused.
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
                AccessDeniedForms.message("ses", SES_V1, null, true, CALLER, "ses:SendEmail", IDENTITY, REASON));
    }

    /**
     * An API named as botocore names it words a refusal in its own form: S3 quotes the resource ("on resource:
     * \"arn:aws:s3:::bucket\""); an API the table gives no form has none.
     */
    @Test
    void anApiNamedAsBotocoreNamesItWordsARefusalInItsForm() {
        assertEquals(Optional.of("User: " + CALLER + " is not authorized to perform: s3:PutBucketAcl on resource: "
                        + "\"arn:aws:s3:::bucket\" " + REASON),
                AccessDeniedForms.apiMessage("s3", CALLER, "s3:PutBucketAcl", "arn:aws:s3:::bucket", REASON));
        assertEquals(Optional.empty(),
                AccessDeniedForms.apiMessage("s3control", CALLER, "s3:PutAccessPointPolicy", "arn", REASON));
    }

    /** A Query request naming another version, or none, reaches v1's handler, the one Query API signed as SES. */
    @Test
    void aQueryRequestNamingAnotherVersionIsAnsweredAsV1() {
        String v1 = "User '" + CALLER + "' is not authorized to perform 'ses:SendEmail' on resource '" + IDENTITY + "'";
        assertEquals(Optional.of(v1), AccessDeniedForms.message("ses", null, null, true, CALLER, "ses:SendEmail",
                IDENTITY, REASON));
        assertEquals(Optional.of(v1), AccessDeniedForms.message("ses", new RequestResources.Api("query", "2011-01-01"),
                null, true, CALLER, "ses:SendEmail", IDENTITY, REASON));
    }

    /**
     * SESv2's refusals disagree, so each action takes its own: a tracking override names the caller and the action
     * alone, a SendEmail on its identity is worded as v1 words it (a published measurement on AWS), and a refused
     * PutSuppressedDestination as the IAM user guide words one. An action of it the table records no refusal of has
     * none.
     */
    @Test
    void sesV2WordsEachActionAsItsOwnRefusalsAre() {
        assertEquals(Optional.of("User '" + CALLER + "' is not authorized to perform "
                        + "'ses:ApplyTrackingConfigurationOverrides'"),
                AccessDeniedForms.message("ses", SES_V2, null, false, CALLER, "ses:ApplyTrackingConfigurationOverrides",
                        "*", REASON));
        assertEquals(Optional.of("User '" + CALLER + "' is not authorized to perform 'ses:SendEmail' on resource '"
                        + IDENTITY + "'"),
                AccessDeniedForms.message("ses", SES_V2, null, false, CALLER, "ses:SendEmail", IDENTITY, REASON));
        assertEquals(Optional.of("User: " + CALLER + " is not authorized to perform: ses:PutSuppressedDestination "
                        + "on resource: * " + REASON),
                AccessDeniedForms.message("ses", SES_V2, null, false, CALLER, "ses:PutSuppressedDestination", "*",
                        REASON));
        assertEquals(Optional.empty(), AccessDeniedForms.message("ses", SES_V2, null, false, CALLER, "ses:GetAccount",
                "*", REASON));
    }

    /** EventBridge V2 answers every refusal "Access denied."; classic EventBridge, signed alike, names the caller. */
    @Test
    void eventBridgeV2AnswersEveryRefusalAlike() {
        String bus = "arn:aws:events:us-east-1:111111111111:event-bus/default";
        for (String resource : List.of("*", bus)) {
            assertEquals(Optional.of("Access denied."),
                    AccessDeniedForms.message("events", null, "eventsv2", false, CALLER, "events:PutEvents", resource,
                            REASON));
        }
        assertEquals(Optional.of("User: " + CALLER + " is not authorized to perform: events:PutEvents on resource: "
                        + bus + " " + REASON),
                AccessDeniedForms.message("events", null, "events", false, CALLER, "events:PutEvents", bus, REASON));
        assertEquals(Optional.of("Access denied."), AccessDeniedForms.fixedMessage("eventbridgev2"));
        assertEquals(Optional.empty(), AccessDeniedForms.fixedMessage("events"));
        assertEquals(Optional.empty(), AccessDeniedForms.fixedMessage("sesv2"));
    }

    /** An action is found whatever its case, as IAM reads one: SQS's refusals spell theirs in lower case. */
    @Test
    void anActionIsFoundWhateverItsCase() {
        assertEquals(Optional.of("User '" + CALLER + "' is not authorized to perform 'SES:SENDEMAIL' on resource '"
                        + IDENTITY + "'"),
                AccessDeniedForms.message("ses", SES_V2, null, false, CALLER, "SES:SENDEMAIL", IDENTITY, REASON));
    }

    /**
     * Lambda MicroVMs answers a refused ListMicrovmImageBuilds naming no action: "User: <caller> is not authorized to
     * perform this operation"; its other actions name their resource, and no reason.
     */
    @Test
    void anActionsOwnFormMaySayThisOperation() {
        RequestResources.Api microvms = new RequestResources.Api("rest", "2025-09-09");
        String build = "arn:aws:lambda:us-east-1:111111111111:microvm-image/build";
        assertEquals(Optional.of("User: " + CALLER + " is not authorized to perform this operation"),
                AccessDeniedForms.message("lambda", microvms, null, false, CALLER, "lambda:ListMicrovmImageBuilds",
                        build, REASON));
        assertEquals(Optional.of("User: " + CALLER + " is not authorized to perform: lambda:DeleteMicrovmImage on "
                        + "resource: " + build),
                AccessDeniedForms.message("lambda", microvms, null, false, CALLER, "lambda:DeleteMicrovmImage", build,
                        REASON));
    }

    /**
     * An API signed as another is, whose form the table does not give, keeps the IAM user guide's: Pinpoint Email signs
     * as SES, and a request naming no API cannot be told apart from it.
     */
    @Test
    void anApiSignedAsAnotherWithNoFormOfItsOwnHasNone() {
        assertEquals(Optional.empty(), AccessDeniedForms.message("ses", new RequestResources.Api("rest", "2018-07-26"),
                null, false, CALLER, "ses:SendEmail", IDENTITY, REASON));
        assertEquals(Optional.empty(), AccessDeniedForms.message("ses", null, null, false, CALLER, "ses:SendEmail",
                IDENTITY, REASON));
    }

    /**
     * An API no other signs as is told by its signing name alone, a JSON request naming none: Secrets Manager names no
     * resource for a refusal on {@code *}, and ends with the reason where there is one.
     */
    @Test
    void anApiSignedAsNoOtherIsToldByItsSigningName() {
        String refused = "User: " + CALLER + " is not authorized to perform: secretsmanager:ListSecrets";
        assertEquals(Optional.of(refused + " " + REASON), AccessDeniedForms.message("secretsmanager", null, null, false,
                CALLER, "secretsmanager:ListSecrets", "*", REASON));
        assertEquals(Optional.of(refused), AccessDeniedForms.message("secretsmanager", null, null, false, CALLER,
                "secretsmanager:ListSecrets", "*", null));
    }

    /**
     * The suite records a refused PutSubscriptionFilter naming the caller's account in the caller's place, "User with
     * accountId: <account> ...": a destination's access policy refusing the account. A refusal of the caller by its own
     * policies is no such refusal, so it keeps the IAM user guide's form, while another Logs action takes the form its
     * own refusals agree on.
     */
    @Test
    void aRefusalOfAnAccountIsNoFormOfTheCallers() {
        String group = "arn:aws:logs:us-east-1:111111111111:log-group:app:*";
        assertEquals(Optional.empty(), AccessDeniedForms.message("logs", null, null, false, CALLER,
                "logs:PutSubscriptionFilter", group, REASON));
        assertEquals(Optional.of("User: " + CALLER + " is not authorized to perform: logs:PutLogEvents on resource: "
                        + group + " " + REASON),
                AccessDeniedForms.message("logs", null, null, false, CALLER, "logs:PutLogEvents", group, REASON));
    }

    /** A value naming a part of the form is put in its place as it is, never read as a part. */
    @Test
    void aValueNamingAPartIsNotReadAsOne() {
        assertEquals("User '{action}' is not authorized to perform 'ses:SendEmail' on resource '{reason}'",
                AccessDeniedForms.worded("User '{caller}' is not authorized to perform '{action}' on resource "
                        + "'{resource}'", "{action}", "ses:SendEmail", "{reason}", "{caller}"));
    }
}
