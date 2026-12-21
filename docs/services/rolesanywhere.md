# IAM Roles Anywhere

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566` (SigV4 service `rolesanywhere`)

Floci emulates the IAM Roles Anywhere control plane (API version `2018-05-10`): trust anchors,
profiles, attribute mappings, certificate revocation lists (CRLs), subjects, notification
settings, and tagging. Resources are persisted and isolated by account and region.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateTrustAnchor` | - |
| `GetTrustAnchor` | - |
| `UpdateTrustAnchor` | - |
| `DeleteTrustAnchor` | - |
| `EnableTrustAnchor` | - |
| `DisableTrustAnchor` | - |
| `ListTrustAnchors` | - |
| `PutNotificationSettings` | - |
| `ResetNotificationSettings` | - |
| `CreateProfile` | - |
| `GetProfile` | - |
| `UpdateProfile` | - |
| `DeleteProfile` | - |
| `EnableProfile` | - |
| `DisableProfile` | - |
| `ListProfiles` | - |
| `PutAttributeMapping` | - |
| `DeleteAttributeMapping` | - |
| `ImportCrl` | - |
| `GetCrl` | - |
| `UpdateCrl` | - |
| `DeleteCrl` | - |
| `EnableCrl` | - |
| `DisableCrl` | - |
| `ListCrls` | - |
| `GetSubject` | - |
| `ListSubjects` | - |
| `ListTagsForResource` | - |
| `TagResource` | - |
| `UntagResource` | - |
<!-- floci:actions:end -->

## Limitations

- `CreateSession` (the data plane call signed with an X.509 certificate by the credential helper)
  is not modeled by botocore and is out of scope here. Because `CreateSession` creates subjects
  in AWS, `ListSubjects` returns an empty list until the data plane is implemented.
- X.509 certificate bundles are parsed for valid PEM certificate syntax and CRL payloads are
  validated for base64 encoding; certificate chains and revocation signatures are not verified
  against a CA.
- A `trustAnchorId` is checked against the UUID part of the model's pattern only. AWS checks and quotes the
  whole pattern, which also allows an ARN or an alias around the UUID. Reading those forms needs the IAM tables,
  so an ARN or alias in `trustAnchorId` is refused as an invalid ID for now.
- Aliases of trust anchors and CRLs are reported as `alias/trust-anchor/<name>` and `alias/crl/<name>`, as the
  profile alias is `alias/profile/<name>`. `crlDpRevocationEnabled` is stored and reported on trust anchors but does
  not change how a CRL is read.
- Default notification settings (`CA_CERTIFICATE_EXPIRY` and `END_ENTITY_CERTIFICATE_EXPIRY`,
  threshold `45`, channel `ALL`) are initialized on each trust anchor with `configuredBy` set to
  the `rolesanywhere` service principal. Custom settings record the caller's account ID.
