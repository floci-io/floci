package io.floci.aws.services.account.model;

/** What {@code GetContactInformation} answers: the primary contact and whether its phone number is verified. */
public record PrimaryContact(ContactInformation contactInformation, String verificationStatus) {
}
