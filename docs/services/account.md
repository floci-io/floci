# AWS Account Management

**Protocol:** REST JSON

**Endpoint:** `http://localhost:4566`

Floci supports alternate contacts, primary contact information with phone number verification, account information, Regions, primary email updates and multi-party approval over the AWS REST JSON protocol.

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
| `ListRegions` | Lists the Regions of the partition and their opt-in status for an account (`POST /listRegions`) |
| `GetRegionOptStatus` | Returns the opt-in status of a Region (`POST /getRegionOptStatus`) |
| `EnableRegion` | Enables an opt-in Region (`POST /enableRegion`) |
| `DisableRegion` | Disables an opt-in Region (`POST /disableRegion`) |
| `GetPrimaryEmail` | Returns the primary email of a member account (`POST /getPrimaryEmail`) |
| `StartPrimaryEmailUpdate` | Mails a one-time passcode to the new primary email of a member account (`POST /startPrimaryEmailUpdate`) |
| `AcceptPrimaryEmailUpdate` | Changes the primary email with that passcode (`POST /acceptPrimaryEmailUpdate`) |
| `GetPrimaryEmailUpdateStatus` | Returns the status of the last primary email update (`POST /getPrimaryEmailUpdateStatus`) |
| `PutMpaConfiguration` | Enables multi-party approval for the management account, or changes its approval team (`POST /putMpaConfiguration`) |
| `GetMpaConfiguration` | Returns the approval team in effect and the last configuration request (`POST /getMpaConfiguration`) |
| `DeleteMpaConfiguration` | Removes multi-party approval from the management account (`POST /deleteMpaConfiguration`) |
| `GetGovCloudAccountInformation` | Returns the AWS GovCloud (US) account linked to a standard account (`POST /getGovCloudAccountInformation`) |
<!-- floci:actions:end -->

Alternate contacts and primary contact information are isolated by caller account and stored through `StorageFactory`.

## Phone verification

`SendPhoneNumberVerification` texts a six-digit passcode to the phone number of the primary contact and answers `PENDING`. The text goes through SNS, like any SMS Floci sends, and is kept for the account whose contact it is, in the request's Region, so a test reads it back from `GET /_aws/sns?phone=<number>` signed as that account (`Your verification code is 123456`), also when its management account or delegated administrator asked for it. `VerifyPhoneNumber` with that passcode as its `Otp` answers `VERIFIED`, and `GetContactInformation` then reports `VerificationStatus` as `VERIFIED`.

As the AWS user guide describes, a passcode expires after five minutes, and a new one replaces any passcode sent earlier. A passcode that is wrong or has expired fails with `ValidationException` and is used up, so the caller requests a new one, as the user guide says to after such a failure. The status describes the number on file: a `PutContactInformation` that changes the phone number makes it `UNVERIFIED` again, while one that keeps the number keeps the status, also when it writes the number with other spaces, parentheses or hyphens. A passcode can't be used once the number changes after it was sent, also when the number is changed back: `VerifyPhoneNumber` fails with `ConflictException`, as the API reference describes, without checking or using up the passcode, until the caller sends a new passcode to the current number. Sending a passcode to a verified number leaves it `VERIFIED` until the number changes.

An account in an organization takes its name, creation date and state from its Organizations record. `PutAccountName` renames that record, so `DescribeAccount` and `ListAccounts` answer the new name at once. `AccountCreatedDate` is the `JoinedTimestamp` of an account that Organizations `CreateAccount` made; an invited account and the management account have none. An account that `CloseAccount` closed reports `CLOSED`.

Account Management also keeps a name for each account through `StorageFactory`: the one `PutAccountName` last set, or else the name the account had in Organizations when it was created in or invited into an organization. An account that leaves its organization answers that name. The management account keeps one only if `PutAccountName` gave it one, so it has none after `DeleteOrganization` otherwise. An account in no organization is `ACTIVE`. It has no creation date, and no name until it is given one, because Floci has no sign-up to take them from.

## Regions

A Region that needs no opt-in is `ENABLED_BY_DEFAULT`, and enabling or disabling it fails with `ValidationException`. An opt-in Region is `DISABLED` until `EnableRegion`, and EC2 `DescribeRegions` then lists it as `opted-in` for that account. AWS takes minutes to hours to change a Region. Floci changes it at once, so a Region is never read as `ENABLING` or `DISABLING`. The two `Region Opt-In Status Change` events, one for the start and one for the end, still go to the default event bus of the calling account in `us-east-1` (or the matching Region of another partition).

Floci does not refuse requests to a disabled Region.

## Primary email

`StartPrimaryEmailUpdate` mails a six-digit passcode to the new address and answers `PENDING`. The mail goes through SES and is kept for the member account, so a test reads it back from `GET /_aws/ses` signed as that account (`Your verification code is 123456`). `AcceptPrimaryEmailUpdate` with that passcode as its `Otp` and the same `PrimaryEmail` answers `ACCEPTED` and changes the email in the account's Organizations record at once, after which `GetPrimaryEmailUpdateStatus` reports `COMPLETED`. An address another account of an organization has fails with `ConflictException`. The passcode is valid for 24 hours, or until a new update replaces it. The account keeps its changed email when it leaves the organization or deletes it, and has it in the next one.

`GetGovCloudAccountInformation` answers the account that Organizations `CreateGovCloudAccount` made along with the standard one, always `ACTIVE`.

## Multi-party approval

`PutMpaConfiguration` associates an approval team with the management account of an organization, and `DeleteMpaConfiguration` removes it. Any other account gets `AccessDeniedException`. On AWS the change waits for the team to approve a session. Floci does not serve the Multi-party approval service, so nobody can vote: every session is approved at once, and `GetMpaConfiguration` reports the request as `APPROVED`, never as `PENDING`. For the same reason Floci cannot look the team up: it only checks that `MpaApprovalTeamArn` names a team of the calling account other than the current one. AWS also takes the first request from the root user only, which Floci does not check.

A repeated `ClientToken` answers the last request again, or fails with `ConflictException` when its parameters differ. Earlier tokens are not kept. The configuration ends with the organization, so a new organization starts without one.

With multi-party approval enabled, the management account can leave `AccountId` out of `GetPrimaryEmail`, `StartPrimaryEmailUpdate` and `AcceptPrimaryEmailUpdate` to act on its own email; without it that fails with `AccessDeniedException`. `AcceptPrimaryEmailUpdate` then answers `PENDING_APPROVAL` with the approval session, and `GetPrimaryEmailUpdateStatus` reports it `COMPLETED` with an `APPROVED` session.

## AWS-compatible failures

Requests of all twenty-one operations are checked by `RequestConstraintCheck` against the member types, required members, lengths, patterns and enum values generated from botocore's Account model, such as the `AlternateContactType` values (`BILLING`, `OPERATIONS`, `SECURITY`), the `PhoneNumber` pattern of `PutContactInformation` (a `+` followed by digits, spaces, parentheses, or hyphens), the six letters or digits of the `Otp` of `VerifyPhoneNumber`, and the `AccountName` of `PutAccountName` (1 to 50 printable ASCII characters other than `<` and `>`). `tools/aws/regen_account_shapes.py` vendors them; `make aws-data-sync` regenerates them and `make aws-data-check` checks for drift. A member of the wrong JSON type fails with `SerializationException` and any other violation with `ValidationException`. `PutContactInformation` also requires `StateOrRegion` for the countries the API reference documents as requiring it (`US`, `CA`, `GB`, `DE`, `JP`, `IN`, `BR`), a rule the model does not carry. `GetAlternateContact` and `DeleteAlternateContact` return `ResourceNotFoundException` when the requested contact has not been configured, and `GetContactInformation`, `SendPhoneNumberVerification` and `VerifyPhoneNumber` when no contact information has been stored.

A request that names an `AccountId` runs in the organizations context: the caller must be the organization's management account or its delegated administrator for Account Management, the organization must have all features and trusted access for Account Management enabled, and the `AccountId` must name a member account of that organization other than the management account. Any other request that names an `AccountId` returns `AccessDeniedException`, including the management account naming itself, whose own contacts and account information are reached by leaving `AccountId` out.

Three behaviors are Floci's own. An account has no primary contact until `PutContactInformation` stores one, because Floci has no sign-up contact to return. `CountryCode` is checked for its two-character length only, not against the ISO 3166-1 list. `GetContactInformation` never reports `VerificationStatus` as `NOT_SUPPORTED`: `SendPhoneNumberVerification` texts any phone number that is in E.164 form once its spaces, parentheses and hyphens are removed, and fails with `ValidationException` for any other.

AWS models provider-side `InternalServerException` and `TooManyRequestsException`; Floci does not synthesize those failures without an actual triggering condition.

See the [AWS Account Management API Reference](https://docs.aws.amazon.com/accounts/latest/reference/API_Operations.html).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ACCOUNT_ENABLED` | `true` | Enable or disable AWS Account Management |
