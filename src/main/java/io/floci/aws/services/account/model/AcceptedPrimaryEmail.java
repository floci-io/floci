package io.floci.aws.services.account.model;

/** What accepting a primary email update answers, {@code mpaSessionArn} being null when it needed no approval. */
public record AcceptedPrimaryEmail(String status, String mpaSessionArn) {
}
