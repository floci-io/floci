# IAM Roles Anywhere

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566` (SigV4 service `rolesanywhere`)

Floci emulates the IAM Roles Anywhere control plane (API version `2018-05-10`): trust anchors,
profiles, attribute mappings, certificate revocation lists (CRLs), subjects, notification
settings, and tagging. Resources are persisted and isolated by account and region.

It also serves `CreateSession`, the data plane call that the
[credential helper](https://github.com/aws/rolesanywhere-credential-helper) signs with the private key of
an X.509 certificate.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateSession` | - |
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

## CreateSession

Point the credential helper at Floci with `--endpoint`:

```bash
aws_signing_helper credential-process \
  --endpoint http://localhost:4566 --region us-east-1 \
  --certificate client.pem --private-key client-key.pem \
  --trust-anchor-arn "$TRUST_ANCHOR_ARN" --profile-arn "$PROFILE_ARN" --role-arn "$ROLE_ARN"
```

Floci checks a request in this order, and refuses it with `AccessDeniedException` where nothing else is named:

1. **Signature.** SigV4 with an RSA, EC or ML-DSA key, checked with the certificate in `X-Amz-X509`, not more than
   15 minutes from Floci's clock. This and every check below run whether or not signature validation and IAM
   enforcement are on.
2. **Trust anchor.** It exists (`ResourceNotFoundException`), is enabled, and is in the Region the request is
   signed for. The session belongs to its account.
3. **Certificate.** X.509v3, not a CA, with the Digital Signature key usage, a subject and a SHA-256 or stronger
   signature. Its path, through the certificates in `X-Amz-X509-Chain`, ends at a certificate of the bundle that is
   valid now and has `CA:true` and the Certificate Sign key usage.
4. **Revocation.** No certificate of the path is in an enabled CRL that the trust anchor holds and that the
   certificate's own issuer signed. As on AWS, the CRL's `nextUpdate` is not read.
5. **Profile.** It exists (`ResourceNotFoundException`), is enabled, and lists the role.
6. **Role.** Its trust policy allows `rolesanywhere.amazonaws.com` to call `sts:AssumeRole`, `sts:SetSourceIdentity`
   and `sts:TagSession`. Conditions can read `aws:SourceArn`, `aws:SourceAccount`, `sts:RoleSessionName`,
   `sts:SourceIdentity` and the session's principal tags, such as `aws:PrincipalTag/x509Subject/CN`. The session is
   not longer than the role's `MaxSessionDuration`.

The session lasts for the shorter of the profile's and the request's `durationSeconds`, and carries the profile's
session policy and managed policies. The certificate is recorded on the subject that `ListSubjects` and `GetSubject`
return.

The session's source identity follows the
[source identity rules](https://docs.aws.amazon.com/rolesanywhere/latest/userguide/trust-model.html): `CN=` and the
subject's common name when it is up to 61 characters, the common name alone from 62 to 256 characters, and `ID=` and
the serial number in hex, left-padded with zero to an even length, when the subject has none. A common name longer
than 256 characters refuses the session. `CreateSession` returns it as `sourceIdentity`, and the session's requests
carry it as `aws:SourceIdentity`.

The session's principal tags are what the profile's
[attribute mappings](https://docs.aws.amazon.com/rolesanywhere/latest/userguide/attribute-mapping.html) select from the
certificate: `x509Subject/<RDN>` and `x509Issuer/<RDN>` for the subject's and issuer's RDNs, and `x509SAN/DNS`,
`x509SAN/URI` and `x509SAN/Name/<RDN>` for the first DNS name, URI and directory name of the alternative names. Several
values of one RDN are joined with `/` in the certificate's order. A new profile starts with the guide's default
mappings, every RDN of the subject and the issuer and each of those alternative names. A value the STS session tag
pattern does not allow is left out.

Floci logs why it refused a certificate or a role, as the answer does not say.

## Limitations

- `CreateTrustAnchor` only checks that a bundle is PEM certificates, and `ImportCrl` only that a CRL is base64. What
  AWS refuses there (a certificate that is not a CA, data that is not a CRL) shows at `CreateSession`: the certificate
  is not trusted, and the CRL refuses every session of its trust anchor while it is enabled.
- `requireInstanceProperties` is stored without effect, as AWS documents it as unused.
- Floci has no AWS Private CA, so a trust anchor with an `AWS_ACM_PCA` source authenticates no certificate.
- AWS publishes no error for some refusals, such as a bad signature, a disabled trust anchor or an expired
  certificate. The messages for those are Floci's own.
- `tipConfiguration` is stored and reported, but has no effect on a session. AWS adds the certificate's identity to a
  session of a profile that enables it, in
  [`aws:OriginIdentity` condition keys](https://docs.aws.amazon.com/rolesanywhere/latest/APIReference/API_TipConfiguration.html).
- A `trustAnchorId` is checked against the UUID part of the model's pattern only. AWS checks and quotes the
  whole pattern, which also allows an ARN or an alias around the UUID. Reading those forms needs the IAM tables,
  so an ARN or alias in `trustAnchorId` is refused as an invalid ID for now.
- Aliases of trust anchors and CRLs are reported as `alias/trust-anchor/<name>` and `alias/crl/<name>`, as the
  profile alias is `alias/profile/<name>`. `crlDpRevocationEnabled` is stored and reported on trust anchors, but
  Floci does not download CRLs from a certificate's distribution points: only imported CRLs revoke.
- Default notification settings (`CA_CERTIFICATE_EXPIRY` and `END_ENTITY_CERTIFICATE_EXPIRY`,
  threshold `45`, channel `ALL`) are initialized on each trust anchor with `configuredBy` set to
  the `rolesanywhere` service principal. Custom settings record the caller's account ID.
