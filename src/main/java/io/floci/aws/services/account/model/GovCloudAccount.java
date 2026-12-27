package io.floci.aws.services.account.model;

/** The AWS GovCloud (US) account linked to a standard account. */
public record GovCloudAccount(String accountId, String state) {
}
