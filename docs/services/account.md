# AWS Account Management

**Protocol:** REST JSON

**Endpoint:** `http://localhost:4566`

Floci supports alternate contacts, primary contact information with phone number verification, and account information over the AWS REST JSON protocol.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `PutAlternateContact` | - |
| `GetAlternateContact` | - |
| `DeleteAlternateContact` | - |
| `PutContactInformation` | Creates or replaces the primary contact information of an account (`POST /putContactInformation`) |
| `GetContactInformation` | Returns the primary contact information of an account and its phone verification status (`POST /getContactInformation`) |
| `SendPhoneNumberVerification` | Texts a one-time passcode to the phone number of the primary contact (`POST /sendPhoneNumberVerification`) |
| `VerifyPhoneNumber` | Verifies the phone number of the primary contact with that passcode (`POST /verifyPhoneNumber`) |
| `GetAccountInformation` | Returns the ID, name, creation date and state of an account (`POST /getAccountInformation`) |
| `PutAccountName` | Renames an account (`POST /putAccountName`) |
<!-- floci:actions:end -->

Alternate contacts and primary contact information are isolated by caller account and stored through `StorageFactory`.

## Phone verification

`SendPhoneNumberVerification` texts a six-digit passcode to the phone number of the primary contact and answers `PENDING`. The text goes through SNS, like any SMS Floci sends, and is kept for the account whose contact it is, in the request's Region, so a test reads it back from `GET /_aws/sns?phone=<number>` signed as that account (`Your verification code is 123456`), also when its management account or delegated administrator asked for it. `VerifyPhoneNumber` with that passcode as its `Otp` answers `VERIFIED`, and `GetContactInformation` then reports `VerificationStatus` as `VERIFIED`.

As the AWS user guide describes, a passcode expires after five minutes, and a new one replaces any passcode sent earlier. A passcode that is wrong or has expired fails with `ValidationException` and is used up, so the caller requests a new one, as the user guide says to after such a failure. The status describes the number on file: a `PutContactInformation` that changes the phone number makes it `UNVERIFIED` again, while one that keeps the number keeps the status, also when it writes the number with other spaces, parentheses or hyphens. A passcode can't be used once the number changes after it was sent, also when the number is changed back: `VerifyPhoneNumber` fails with `ConflictException`, as the API reference describes, without checking or using up the passcode, until the caller sends a new passcode to the current number. Sending a passcode to a verified number leaves it `VERIFIED` until the number changes.

An account in an organization takes its name, creation date and state from its Organizations record. `PutAccountName` renames that record, so `DescribeAccount` and `ListAccounts` answer the new name at once. `AccountCreatedDate` is the `JoinedTimestamp` of an account that Organizations `CreateAccount` made; an invited account and the management account have none. An account that `CloseAccount` closed reports `CLOSED`.

Account Management also keeps a name for each account through `StorageFactory`: the one `PutAccountName` last set, or else the name the account had in Organizations when it was created in or invited into an organization. An account that leaves its organization answers that name. The management account keeps one only if `PutAccountName` gave it one, so it has none after `DeleteOrganization` otherwise. An account in no organization is `ACTIVE`. It has no creation date, and no name until it is given one, because Floci has no sign-up to take them from.

## AWS-compatible failures

Requests of all nine operations are checked by `RequestConstraintCheck` against the member types, required members, lengths, patterns and enum values generated from botocore's Account model, such as the `AlternateContactType` values (`BILLING`, `OPERATIONS`, `SECURITY`), the `PhoneNumber` pattern of `PutContactInformation` (a `+` followed by digits, spaces, parentheses, or hyphens), the six letters or digits of the `Otp` of `VerifyPhoneNumber`, and the `AccountName` of `PutAccountName` (1 to 50 printable ASCII characters other than `<` and `>`). `tools/aws/regen_account_shapes.py` vendors them; `make aws-data-sync` regenerates them and `make aws-data-check` checks for drift. A member of the wrong JSON type fails with `SerializationException` and any other violation with `ValidationException`. `PutContactInformation` also requires `StateOrRegion` for the countries the API reference documents as requiring it (`US`, `CA`, `GB`, `DE`, `JP`, `IN`, `BR`), a rule the model does not carry. `GetAlternateContact` and `DeleteAlternateContact` return `ResourceNotFoundException` when the requested contact has not been configured, and `GetContactInformation`, `SendPhoneNumberVerification` and `VerifyPhoneNumber` when no contact information has been stored.

A request that names an `AccountId` runs in the organizations context: the caller must be the organization's management account or its delegated administrator for Account Management, the organization must have all features and trusted access for Account Management enabled, and the `AccountId` must name a member account of that organization other than the management account. Any other request that names an `AccountId` returns `AccessDeniedException`, including the management account naming itself, whose own contacts and account information are reached by leaving `AccountId` out.

Three behaviors are Floci's own. An account has no primary contact until `PutContactInformation` stores one, because Floci has no sign-up contact to return. `CountryCode` is checked for its two-character length only, not against the ISO 3166-1 list. `GetContactInformation` never reports `VerificationStatus` as `NOT_SUPPORTED`: `SendPhoneNumberVerification` texts any phone number that is in E.164 form once its spaces, parentheses and hyphens are removed, and fails with `ValidationException` for any other.

AWS models provider-side `InternalServerException` and `TooManyRequestsException`; Floci does not synthesize those failures without an actual triggering condition.

See the [AWS Account Management API Reference](https://docs.aws.amazon.com/accounts/latest/reference/API_Operations.html).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ACCOUNT_ENABLED` | `true` | Enable or disable AWS Account Management |
