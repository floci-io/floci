# KMS

**Protocol:** JSON 1.1 (`X-Amz-Target: TrentService.*`)
**Endpoint:** `POST http://localhost:4566/`

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateKey` | Create a new KMS key |
| `GenerateRandom` | Generate random bytes |
| `GetPublicKey` | Get public key material for asymmetric keys |
| `DescribeKey` | Get key metadata |
| `GetKeyLastUsage` | - |
| `ReplicateKey` | Create a multi-Region replica of a primary key |
| `UpdatePrimaryRegion` | Make a replica the primary key of its multi-Region set |
| `ListKeys` | List all keys |
| `CreateGrant` | Create a grant for a KMS key |
| `ListGrants` | List grants for a KMS key |
| `ListRetirableGrants` | List grants retirable by a principal |
| `RevokeGrant` | Revoke (administratively delete) a grant |
| `RetireGrant` | Retire a grant (token- or key+grant-based) |
| `Encrypt` | Encrypt plaintext with a key |
| `Decrypt` | Decrypt ciphertext |
| `ReEncrypt` | Re-encrypt under a different key |
| `GenerateDataKey` | Generate a data key (plaintext + encrypted) |
| `GenerateDataKeyWithoutPlaintext` | Generate only the encrypted data key |
| `GenerateDataKeyPair` | Generate an asymmetric data key pair (plaintext + encrypted private key, public key) |
| `GenerateDataKeyPairWithoutPlaintext` | Generate an asymmetric data key pair (encrypted private key, public key) |
| `Sign` | Sign a message with an asymmetric key |
| `Verify` | Verify a signature |
| `GenerateMac` | Generate a MAC with an HMAC key |
| `VerifyMac` | Verify a MAC with an HMAC key |
| `DeriveSharedSecret` | Derive a raw shared secret by ECDH from a key agreement key and a peer's public key |
| `Encapsulate` | Generate a shared secret and its ciphertext with an ML-KEM key |
| `Decapsulate` | Recover a shared secret from its ciphertext with an ML-KEM key |
| `CreateAlias` | Create a friendly name for a key |
| `UpdateAlias` | Repoint an alias at a different key |
| `DeleteAlias` | Remove an alias |
| `ListAliases` | List all aliases |
| `ScheduleKeyDeletion` | Mark a key for deletion |
| `CancelKeyDeletion` | Cancel pending deletion |
| `TagResource` | Tag a key |
| `UntagResource` | Remove tags |
| `ListResourceTags` | List tags |
| `GetKeyPolicy` | Get a key's resource policy |
| `PutKeyPolicy` | Update a key's resource policy |
| `ListKeyPolicies` | List a key's policy names (always the single `default` policy) |
| `UpdateKeyDescription` | Update a key's description |
| `GetKeyRotationStatus` | Check if automatic key rotation is enabled, with its period and next rotation date |
| `EnableKeyRotation` | Enable automatic key rotation (symmetric keys only), with an optional `RotationPeriodInDays` |
| `DisableKeyRotation` | Disable automatic key rotation |
| `EnableKey` | Enable a key |
| `DisableKey` | Disable a key |
| `RotateKeyOnDemand` | Rotate key material on demand (symmetric keys only) |
| `ListKeyRotations` | List completed rotations or all key materials, with pagination |
| `GetParametersForImport` | Get the wrapping key and import token for an `EXTERNAL` key |
| `ImportKeyMaterial` | Import key material into an `EXTERNAL` key |
| `DeleteImportedKeyMaterial` | Delete imported key material, returning the key to `PendingImport` |
| `CreateCustomKeyStore` | Create an external key store (`EXTERNAL_KEY_STORE`, `PUBLIC_ENDPOINT`) |
| `UpdateCustomKeyStore` | Rename an external key store or change its proxy settings |
| `ConnectCustomKeyStore` | Connect an external key store, checking its proxy's health |
| `DisconnectCustomKeyStore` | Disconnect an external key store |
| `DeleteCustomKeyStore` | Delete a disconnected external key store |
| `DescribeCustomKeyStores` | Describe external key stores, with pagination |
<!-- floci:actions:end -->

## Asymmetric Encryption

`Encrypt`, `Decrypt`, and `ReEncrypt` apply real RSAES-OAEP for RSA keys (`RSA_2048`, `RSA_3072`, `RSA_4096`) when `EncryptionAlgorithm` is `RSAES_OAEP_SHA_1` or `RSAES_OAEP_SHA_256`. The ciphertext is raw RSA output of the modulus length, for example exactly 256 bytes for `RSA_2048`. A ciphertext produced locally with the public key from `GetPublicKey` decrypts the same way it does on real AWS, which makes the usual envelope pattern work. Only the encrypting side needs the public key. As on real AWS, asymmetric `Decrypt` requires `KeyId`, an `EncryptionContext` is rejected for asymmetric keys, and plaintext larger than the OAEP capacity of the key fails validation.

Symmetric keys keep the emulator's internal ciphertext format, described below, which is not compatible with ciphertexts from real AWS KMS.

## Key Encapsulation

`CreateKey` takes the ML-KEM key specs `ML_KEM_512`, `ML_KEM_768` and `ML_KEM_1024` with the key usage `ENCAPSULATE_DECAPSULATE`, and `Encapsulate` and `Decapsulate` run ML-KEM as FIPS 203 defines it. `Encapsulate` returns a new 32-byte shared secret with its ciphertext, of 768, 1088 or 1568 bytes by key spec. A secret encapsulated outside Floci with the public key `GetPublicKey` returns is recovered by `Decapsulate` too.

As on AWS, `Decapsulate` refuses a ciphertext whose length does not fit the key spec with `InvalidCiphertextException`. Any other ciphertext, altered or made for another key, gives a pseudo-random secret and no error, so the two parties have to confirm they hold the same one.

`GenerateDataKeyPair` and `GenerateDataKeyPairWithoutPlaintext` take the three specs as `KeyPairSpec`, and give the private key in seed format, which has the same length for each. ML-KEM key material cannot be imported, and the China Regions refuse the specs with `UnsupportedOperationException`.

## Symmetric Ciphertext Envelope

`Encrypt`, `Decrypt`, `ReEncrypt` and `GenerateDataKey` protect `SYMMETRIC_DEFAULT` plaintext with
real AES-256-GCM, using a per-key data-encryption key ("backing key") that is generated when the
key is created, or is the material imported into an `Origin=EXTERNAL` key, and is never exposed by
any API. The blob is opaque bytes, base64-encoded in JSON exactly like real AWS KMS, but
internally it is a versioned envelope:

```
offset      size  field
0           4     magic "KMS3" (0x4B 0x4D 0x53 0x33)
4           1     format version (currently 1)
5           2     key id length (big-endian unsigned short)
7           N     key id (UTF-8)
7+N         2     backing key id length (big-endian unsigned short)
9+N         M     backing key id (UTF-8)
9+N+M       12    AES-GCM IV (random, generated per call)
21+N+M      ...   AES-256-GCM ciphertext, followed by the 16-byte GCM tag
```

The key id lets `Decrypt` identify the key from the blob alone, matching AWS KMS, which does not
require `KeyId` on `Decrypt` for symmetric keys. The GCM additional authenticated data (AAD) is
every header byte up to and including the IV, plus the SHA-256 fingerprint of the canonicalized
`EncryptionContext`. Binding the header into the AAD means decrypting with the wrong key, the
wrong backing key version, or the wrong `EncryptionContext`, and any bit flip anywhere in the
blob (header, IV, ciphertext or tag), all fail GCM tag verification the same way and surface as
`InvalidCiphertextException`, never a plaintext.

`RotateKeyOnDemand` mints a new backing key and switches future encryptions to it, but keeps prior
backing keys in the key's state, so ciphertext encrypted before a rotation keeps decrypting after
it, matching real AWS KMS, which also retains prior backing keys.

### Rotation history

`ListKeyRotations` returns the material identifier, completion time and `ON_DEMAND` rotation type
for each completed `RotateKeyOnDemand` call. By default it lists only rotated material.
`IncludeKeyMaterial=ALL_KEY_MATERIAL` also includes the first material, which has no rotation date
or type. `KeyMaterialState` identifies the `CURRENT` encryption material and the `NON_CURRENT`
material retained for decryption. Each entry returns the bare key ID in `KeyId`, including when
the request uses a key ARN. The listing accepts a key ID or key ARN, with `Limit` from 1 to
1000 (default 100) and `Marker`/`NextMarker` pagination.

History is stored with the key and follows multi-Region material replication. Disabling a key
or scheduling its deletion does not remove the history. For imported symmetric material, the
all-material listing includes `ImportState`, and the configured expiration while the material
is imported. The existing limitation on rotating imported material still applies.

Rotation dates are recorded for rotations performed by versions supporting this operation.
Older persisted backing material remains usable and appears in the all-material listing, but
Floci cannot reconstruct its historical rotation dates. Enabling automatic rotation stores the
setting and its `RotationPeriodInDays` (365 when the request leaves it out); it does not perform
the scheduled rotations or create synthetic rotation-history entries. While rotation is enabled,
`GetKeyRotationStatus` reports that period and a `NextRotationDate` at the first whole period after
rotation was enabled that is still ahead; changing the period keeps that start date. With rotation off it reports neither, as AWS
does. An AWS managed key, or a key whose rotation was enabled by a version that did not record the
period, reports 365 days from its creation.

### Legacy blob formats (read-only)

Two older, unauthenticated formats are still accepted by `Decrypt` for backward compatibility with
ciphertext produced by earlier versions of this emulator, but are never produced by `Encrypt`
anymore:

- `kms:v2:<keyId>:<nonceHex>:<contextFingerprintHex>:<base64(plaintext)>`
- `kms:<keyId>:<base64(plaintext)>`

Neither format used real key material: the payload was the plaintext itself, base64-encoded, so
anyone holding a v1 or v2 blob could read the plaintext directly, and a tampered blob still
"decrypted" to the original value. Any ciphertext already persisted in this shape (for example,
stored in a database from before this fix) keeps decrypting so existing data is not orphaned, but
new calls to `Encrypt` always produce the AES-GCM envelope described above. Keys created before
backing keys existed generate their backing key material lazily the first time they are used for
a cryptographic operation, and persist it from then on.

## Imported Key Material

`CreateKey` accepts `Origin=EXTERNAL`, which creates a key with no key material in state
`PendingImport`. `GetParametersForImport` returns a real RSA public key and an import token;
material wrapped with that public key by a standard client is unwrapped by `ImportKeyMaterial`,
which puts the key in state `Enabled`. Wrapping material against the wrong key, or with a
different algorithm than the one requested, fails with `InvalidCiphertextException` the same way
it does on AWS.

Supported wrapping algorithms depend on the type of imported key material. Floci supports the
following combinations:

| Key material | Supported wrapping algorithm and spec |
| --- | --- |
| Symmetric encryption key (`SYMMETRIC_DEFAULT`) | **Wrapping algorithms:** `RSAES_OAEP_SHA_256`, `RSAES_OAEP_SHA_1`<br>**Wrapping key specs:** `RSA_2048`, `RSA_3072`, `RSA_4096` |
| HMAC key (`HMAC_*`) | **Wrapping algorithms:** `RSAES_OAEP_SHA_256`, `RSAES_OAEP_SHA_1`<br>**Wrapping key specs:** `RSA_2048`, `RSA_3072`, `RSA_4096` |
| Asymmetric RSA private key (`RSA_*`) | **Wrapping algorithms:** `RSA_AES_KEY_WRAP_SHA_256`, `RSA_AES_KEY_WRAP_SHA_1`<br>**Wrapping key specs:** `RSA_2048`, `RSA_3072`, `RSA_4096` |
| Asymmetric elliptic curve private key (`ECC_NIST_P256`, `ECC_NIST_P384`, `ECC_NIST_P521`, `ECC_SECG_P256K1`) | **Wrapping algorithms:** `RSA_AES_KEY_WRAP_SHA_256`, `RSA_AES_KEY_WRAP_SHA_1`, `RSAES_OAEP_SHA_256`, `RSAES_OAEP_SHA_1`<br>**Wrapping key specs:** `RSA_2048`, `RSA_3072`, `RSA_4096` |

As on AWS, `ECC_NIST_P521` material cannot use an `RSAES_OAEP_*` algorithm with the `RSA_2048`
wrapping key spec: `GetParametersForImport` rejects that combination with
`UnsupportedOperationException`. Use a larger wrapping key or an `RSA_AES_KEY_WRAP_*` algorithm.

The hybrid `RSA_AES_KEY_WRAP_*` algorithms require a 256-bit AES key. `RSAES_PKCS1_V1_5` is
rejected, matching AWS, which stopped supporting it on October 10, 2023.

An import token is scoped to one key. It stays valid until it expires and can be used again; a
reimport must carry the key's original material. Unlike AWS, a later `GetParametersForImport` call
still replaces the earlier token. Tokens expire 24 hours after they are issued.

`ExpirationModel=KEY_MATERIAL_EXPIRES` (the default) requires `ValidTo`, which must be in the
future and no more than 365 days out. Once `ValidTo` passes, the material is dropped and the key
returns to `PendingImport`, as does `DeleteImportedKeyMaterial`. Expiry is evaluated when the key
is next read rather than on a timer, which is not observable through the API. Deleting the
material of a key that is already in `PendingDeletion` leaves that state in place.

A `SYMMETRIC_DEFAULT` key with `Origin=EXTERNAL` encrypts under the imported material itself: it
is the backing key named in the ciphertext envelope described above, and no other material is
ever generated for the key. Deleting or expiring the material removes that backing key, so
ciphertext produced under it decrypts again only once the same material has been re-imported.

A key in `PendingImport` rejects cryptographic operations, `EnableKey` and `DisableKey` with
`KMSInvalidStateException`. `CancelKeyDeletion` on a key whose material was never imported, or was
deleted or expired while it was pending deletion, returns it to `PendingImport` rather than to a
usable state it could not serve. `DeleteImportedKeyMaterial` on a key that holds no material
succeeds, as it does on AWS. `ImportKeyMaterial` and `DeleteImportedKeyMaterial` return a
`KeyMaterialId`, derived from the key id and the material as AWS derives it. Re-importing
requires the same material the key was first given; different material is rejected with
`IncorrectKeyMaterialException`.

Automatic key rotation is rejected for keys with imported material, matching AWS: KMS does not
own the material and cannot rotate it.

**Deviations:**

- `Origin=EXTERNAL` supports `SYMMETRIC_DEFAULT`, the `HMAC_*` key specs, the `RSA_*` key specs, and
  `ECC_NIST_P256`, `ECC_NIST_P384`, `ECC_NIST_P521` and `ECC_SECG_P256K1`. Imported elliptic curve
  material is a PKCS#8 private key on the key spec's named curve; as on AWS, the public key is
  derived from it, and an embedded public key must match.
- Other asymmetric key specs, including `ECC_NIST_EDWARDS25519`, which AWS can import, are rejected at
  `CreateKey` with `UnsupportedOperationException`.
- Holding several imported key materials on one symmetric key, which real KMS uses for on-demand
  rotation of imported material, is not emulated. `ImportType=NEW_KEY_MATERIAL` on a key that
  already has key material is rejected with `UnsupportedOperationException`.

## AWS Managed Keys

Every AWS account has a per-region AWS managed key for each service that encrypts data on the
account's behalf, published under the reserved `alias/aws/<service>` alias: `alias/aws/s3`,
`alias/aws/ebs`, `alias/aws/rds` and so on. Nothing creates them, so no template declares them,
but a module that leaves a service's encryption at its default resolves one through a data
source. Floci ships the same catalog.

The catalog holds only **AWS managed** keys, which live in your account and do have that alias.
It deliberately excludes services that encrypt with an **AWS owned** key, which lives in an
AWS-owned account and has no alias in yours: EKS API-data envelope encryption is the clearest
case. Resolving an alias AWS does not publish would be worse than not having it, since the call
would succeed here and fail against a real account.

```bash
aws kms list-aliases --query 'Aliases[?starts_with(AliasName, `alias/aws/`)].AliasName' \
  --endpoint-url $AWS_ENDPOINT_URL

aws kms describe-key --key-id alias/aws/s3 \
  --query KeyMetadata.KeyManager --endpoint-url $AWS_ENDPOINT_URL   # -> "AWS"
```

A region's AWS managed keys are minted the first time anything reads that region's key or alias
namespace: `ListKeys`, `ListAliases`, or a lookup naming one of the reserved aliases. An entry is
skipped only when its alias is present *and* targets an AWS managed key, so a lost or
quarantined `kms-keys.json` rebuilds from the catalog rather than leaving every alias dangling,
and a reserved alias persisted on a customer key is re-pointed. A lost `kms-aliases.json`
re-aliases the surviving AWS managed keys instead of minting a second set.
They behave as AWS's keys, not the account's:

- `DescribeKey` reports `KeyManager: AWS`, and `GetKeyRotationStatus` reports `true`, since AWS
  rotates them and the customer cannot turn that off.
- They encrypt and decrypt like any other symmetric key.
- Every administrative operation is refused with `AccessDeniedException`: `ScheduleKeyDeletion`,
  `CancelKeyDeletion`, `PutKeyPolicy`, `UpdateKeyDescription`, `EnableKey`, `DisableKey`,
  `EnableKeyRotation`, `DisableKeyRotation`, `RotateKeyOnDemand`, `TagResource`,
  `UntagResource` and `CreateGrant` (AWS's key policy allows grants only via the owning service).
- The `alias/aws/` namespace is reserved. `CreateAlias` under it is rejected with
  `NotAuthorizedException` (see [Aliases](#aliases)), and `UpdateAlias` or `DeleteAlias` against
  one of these aliases is rejected with `AccessDeniedException`.
- They cannot be given a second alias. `CreateAlias` or `UpdateAlias` naming an AWS managed key as
  the target is rejected with `AccessDeniedException`.

Their key policy holds the default account-root statement and the statement the KMS developer guide
gives an AWS managed key ("This policy statement is in the key policy for the AWS managed key for
Amazon EBS"): every principal of the account (`kms:CallerAccount`) may use the key through the
service that created it (`kms:ViaService`), since "All AWS managed keys use a kms:ViaService
condition key in their key policy document. This condition allows the KMS key to be used only for
requests that come from the service that created the KMS key." That service is the one the alias
names ("aliases, which have the format aws/service-name"), where the guide's table gives that
service a ViaService name, named as a request the service forwards names it, by its endpoint in the
key's Region: `alias/aws/ssm` is used through `ssm.<region>.amazonaws.com`. The
statement, the table and the alias format come from the guide (`tools/aws/fetch_kms_conditions.py`
vendors them, `regen_kms_shapes.py` writes them into `kms-request-shapes.json`). The table gives
EBS `ec2.<region>.amazonaws.com` "(EBS only)", so `alias/aws/ebs` is used through EC2. An alias of
a service the table does not list (`alias/aws/acm`, `alias/aws/codecommit`) gets the account-root
statement alone. `GetKeyPolicy` returns that policy, whatever a
version before it stored. One simplification remains: AWS distinguishes some of the refusals above as
unsupported operations rather than access denials.
The catalog itself is `src/main/resources/kms/aws-managed-keys.yaml`; adding a service is a line
there.

## External key stores

Floci serves the management plane of [external key stores](https://docs.aws.amazon.com/kms/latest/developerguide/keystore-external.html): custom key stores of type `EXTERNAL_KEY_STORE` reaching their external key store proxy over `PUBLIC_ENDPOINT` connectivity. A `CustomKeyStoreType` of `AWS_CLOUDHSM`, which is what a request giving no type asks for, and `VPC_ENDPOINT_SERVICE` connectivity are refused with `UnsupportedOperationException`. Keys cannot yet be created in a custom key store.

Each request member is checked against botocore's KMS model, read from `kms-request-shapes.json`: its length, its pattern and its enum, including the two members of `XksProxyAuthenticationCredential`. `XksProxyUriPath` must end in `/kms/xks/v<n>`. A member the model marks sensitive, such as `RawSecretAccessKey`, is refused without its value, `Value at 'xksProxyAuthenticationCredential.rawSecretAccessKey'`. Store names are unique in an account and Region (`CustomKeyStoreNameInUseException`), and so are a proxy's endpoint and path together (`XksProxyUriInUseException`) and its endpoint alone (`XksProxyUriEndpointInUseException`). An account holds at most 10 custom key stores in a Region, the [resource quota](https://docs.aws.amazon.com/kms/latest/developerguide/resource-limits.html) the developer guide gives, and an eleventh `CreateCustomKeyStore` is refused with `LimitExceededException`.

`CreateCustomKeyStore` leaves a store `DISCONNECTED` and does not call the proxy. `ConnectCustomKeyStore` answers at once and leaves the store `CONNECTING` while Floci asks the proxy for its health, `POST <XksProxyUriEndpoint><XksProxyUriPath>/health` signed with SigV4 for the service `kms-xks-proxy` with the store's credential, within the 250 ms the [XKS proxy API specification](https://github.com/aws/aws-kms-xksproxy-api-spec) gives. A response carrying every member that specification requires makes the store `CONNECTED`. Anything else makes it `FAILED` with this `ConnectionErrorCode`:

| Outcome | `ConnectionErrorCode` |
|---|---|
| HTTP 401, or `AuthenticationFailedException` | `INVALID_CREDENTIALS` |
| HTTP 403, or `AccessDeniedException` | `XKS_PROXY_ACCESS_DENIED` |
| `InvalidUriPathException` | `XKS_PROXY_INVALID_CONFIGURATION` |
| `ThrottlingException`, `DependencyTimeoutException`, a host that does not resolve or refuses the connection | `XKS_PROXY_NOT_REACHABLE` |
| No answer within the deadline, or a host that does not resolve within it | `XKS_PROXY_TIMED_OUT` |
| A TLS handshake that fails, such as an untrusted certificate | `XKS_PROXY_INVALID_TLS_CONFIGURATION` |
| Any other error, or a health status missing a required member | `XKS_PROXY_INVALID_RESPONSE` |

A `FAILED` store must be disconnected before it is connected again. A connection still running when Floci stops is started again the next time the store is read.

`UpdateCustomKeyStore` changes the name, the path and the credential of a store that is `CONNECTED` or `DISCONNECTED`, and its endpoint and connectivity only while it is `DISCONNECTED`. `DeleteCustomKeyStore` needs a `DISCONNECTED` store. `DescribeCustomKeyStores` never returns the secret access key.

Floci calls a proxy only at a public address, as the endpoint must be one on AWS: a host resolving to a private, loopback or link-local address is answered `XKS_PROXY_NOT_REACHABLE` unless it is listed in `FLOCI_SERVICES_KMS_XKS_ALLOWED_PRIVATE_PROXY_HOSTS`, and a metadata address is never called. An endpoint written as an IP address is refused the same way. The secret access key is stored as given unless `FLOCI_SERVICES_KMS_XKS_CREDENTIAL_ENCRYPTION_KEY` holds a base64 encoded 32 byte key, which seals it with AES-256-GCM. A value that is blank, not base64 or not 32 bytes stops Floci at startup. A secret sealed under a key can be read only with that key: a store whose secret cannot be opened fails to connect with `INTERNAL_ERROR`.

## Grant Support Scope

Grant lifecycle operations (`CreateGrant`, `ListGrants`, `ListRetirableGrants`, `RevokeGrant`, `RetireGrant`) are supported. With IAM enforcement on (see [IAM Enforcement](#iam-enforcement)), a grant is evaluated as the [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/grants.html) says: "When you create a grant for a KMS key, the grant allows the grantee principal to call the specified grant operations on the KMS key provided that all conditions specified in the grant are met." A grant naming a user or a role allows it, and that role's sessions, the operations the grant names on its key with no permission of their own, from another account too. A grant naming an account leaves the decision to that account's IAM policies. A grant naming a service principal, as the grant Amazon Managed Service for Prometheus creates names `aps.<region>.amazonaws.com`, allows that service the operations it names on the requests it makes as itself. An explicit `Deny` in the key policy or in the caller's own policies still refuses the request. An encryption context constraint is met as the [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/create-grant-overview.html) says: `EncryptionContextEquals` by exactly the encryption context the request carries, `EncryptionContextSubset` by one including its pairs, keys and values compared case-sensitively. It is ignored for an operation whose request carries no encryption context, such as `DescribeKey`. A `SourceArn` constraint is checked only on a request a service makes. A `CreateGrant` a grant allows may give only that grant's operations, under constraints as strict as its own or stricter. The [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/grant-delete.html) says "Principals specified in the grant can retire a grant without the kms:RetireGrant permission", so a grant's retiring principal, and its grantee where the grant includes `RetireGrant`, retire it with no permission of their own. "The kms:RetireGrant permission is not effective in a key policy or resource control policy", so a key policy does not decide `RetireGrant`, and the caller's own policies do. Both rules are vendored in `src/main/resources/aws/resource-policy-requirements.json`. `CreateGrant` refuses a `GranteePrincipal` or `RetiringPrincipal` the pattern of botocore's `PrincipalIdType` (`^[\w+=,.@:/-]+$`) does not match, such as `*`, with `ValidationException` "Member must satisfy regular expression pattern", the pattern read from `kms-request-shapes.json`.

## Primary Region

`UpdatePrimaryRegion` makes the replica in `PrimaryRegion` the primary key and the current primary its replica, along with every other replica of the set. Both keys must be enabled. The change is complete when the call returns: the keys never show the transient `Updating` state.

## Key identifiers

Each operation checks the key identifier members its request requires before it runs, and refuses an alias with `InvalidArnException` ("Key Aliases are not supported for this operation.") in a member that names the key by its key ID or key ARN alone. Both come from botocore's KMS model, through `tools/aws/regen_kms_shapes.py` into `kms-request-shapes.json`: a refused member is one whose documentation says "Specify the key ID or key ARN of the KMS key" or "use its key ID or key ARN", of an operation the model gives `InvalidArnException`. That is the `KeyId` of the operations that change or read one key's state, policy, tags, grants, rotation or key material, `ReplicateKey`, `UpdatePrimaryRegion`, `GetKeyLastUsage`, and a `ListAliases` naming a key. `DescribeKey`, `GetPublicKey` and the cryptographic operations take an alias. `CreateAlias` and `UpdateAlias` word their `TargetKeyId` the same way but give no such error, and the [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/alias-create.html) says of it "You cannot use another alias". The model gives them `NotFoundException`, which KMS answers an identifier naming no key with, so an alias there is read as a key ID naming no key and answered `NotFoundException` ("Invalid keyId 'alias/ExampleAlias'", and for an alias ARN "Invalid keyId alias/ExampleAlias"), before the alias is looked up. The generator puts such a member in `aliasNamesNoKey`, and stops where a member named the same way is of an operation the model gives neither error. An `AWS::KMS::Alias` in a CloudFormation stack is checked the same way, its properties read as the `CreateAlias` or `UpdateAlias` request CloudFormation makes, so a stack naming an alias as its `TargetKeyId` fails as that request would.

An identifier names an alias only when it is an alias name, `alias/ExampleAlias`, or a KMS ARN whose resource is one, `arn:aws:kms:<region>:<account>:alias/ExampleAlias`, whose name may itself hold a `:`. Anything else names a key: a key ARN names the key whose ID follows its `key/`, so `arn:aws:kms:<region>:<account>:key/x/<key-id>` names no key and is answered `NotFoundException` ("Invalid keyId x/<key-id>"), as is a KMS ARN whose resource is neither a key nor an alias, and an ID that only carries `:alias/`, or another service's ARN with an `alias/` resource, is a key ID KMS does not hold rather than the alias after it, so it is not refused as an alias either.

## Aliases

`CreateAlias` refuses a name without the `alias/` prefix with `ValidationException` ("Alias must start with the prefix "alias/". Please see https://docs.aws.amazon.com/kms/latest/developerguide/kms-alias.html"), and one in the reserved `alias/aws/` namespace with `NotAuthorizedException` ("The alias name for a customer managed CMK cannot begin with alias/aws/."), as AWS answers each. botocore's model gives neither: the prefix rule is the developer guide's, and `NotAuthorizedException` is not among `CreateAlias`'s errors. The model says the name "must begin with alias/ followed by a name", and no source gives AWS's answer to the bare prefix `alias/`, so Floci reads it as a name without the prefix and refuses it the same way.

`CreateAlias`, `UpdateAlias` and `DeleteAlias` read their required `AliasName` as botocore's `AliasNameType` gives it, a string of 1 to 256 characters matching `^[a-zA-Z0-9:/_-]+$`, its length and pattern read from `kms-request-shapes.json`. One missing or null is refused with `ValidationException` ("Member must not be null"), one that is not a JSON string with `SerializationException` ("NUMBER_VALUE can not be converted to a String"), and one outside its length or pattern, such as `alias/my alias`, with `ValidationException` listing each constraint it fails, an empty name failing both its length and its pattern.

## Resource tags

Floci pages [`ListResourceTags`](https://docs.aws.amazon.com/kms/latest/APIReference/API_ListResourceTags.html)
in tag key order. The request model accepts a `Limit` from 1 to 1000. Floci uses the documented
page size of 50 by default and caps larger requests at 50. When `Truncated` is true, pass
`NextMarker` as `Marker` with the same key ID or its ARN. The next page starts after the last
tag key returned, even if that tag has since been removed.

## Key last usage

`GetKeyLastUsage` gives a key's last successful cryptographic operation with its `Timestamp`, its `KmsRequestId` and its `CloudTrailEventId`. The `KmsRequestId` is the `x-amzn-RequestId` the request that used the key answered with. A use another service makes on the caller's behalf, an SSM `SecureString` or a Glue connection password, is a KMS request of its own, with its own ID. `ReEncrypt` records its use on both of its keys with its one request ID and one event ID for each key owner's account, as botocore's model says: "Usage information is recorded for both keys independently, each with the CloudTrail event ID from the respective key owner's account". Floci's CloudTrail records no KMS call, so `LookupEvents` finds no event by that ID. A use recorded before Floci kept these IDs gives its `Operation` and `Timestamp` alone.

## Key deletion and key policies

`ScheduleKeyDeletion` takes a `PendingWindowInDays` of 7 to 30 days, and reads 30 when the request gives none, as its [API reference](https://docs.aws.amazon.com/kms/latest/APIReference/API_ScheduleKeyDeletion.html) says: "If you include a value, it must be between 7 and 30, inclusive. If you do not include a value, it defaults to 30." botocore's model gives the member a range of 1 to 365, so those sentences are vendored by `tools/aws/fetch_kms_parameter_windows.py` and read by `tools/aws/regen_kms_shapes.py` into `kms-request-shapes.json`. A value within the model's range but outside the window is refused with `ValidationException` ("PendingWindowInDays must be between 7 and 30"), the same text for both ends, as AWS answers it. A value outside the model's range is refused as the model refuses it ("1 validation error detected: Value '0' at 'pendingWindowInDays' failed to satisfy constraint: Member must have value greater than or equal to 1"), and one that is not an integer, a fraction or a string, with `SerializationException`, as `Limit` is. A refused request leaves the key as it was.

A multi-Region primary key that still has replicas goes to `PendingReplicaDeletion` instead: the response has no `DeletionDate`, and `DescribeKey` gives the waiting period as `PendingDeletionWindowInDays`. Floci keeps a key whose waiting period has ended, so the primary stays in that state until `CancelKeyDeletion`.

`CancelKeyDeletion` leaves the key `Disabled` until `EnableKey`, and refuses a key that is not pending deletion with `KMSInvalidStateException`, as the [key state table](https://docs.aws.amazon.com/kms/latest/developerguide/key-state.html) says.

`GetKeyPolicy` and `PutKeyPolicy` take the key policy names botocore's model documents for their `PolicyName`, `default` and `AWS_RAM`, and read `default` when the request gives none. A key holds one policy, its `default`. Floci shares no key through RAM, so `GetKeyPolicy` naming `AWS_RAM` is answered `NotFoundException` ("No such policy exists"), as the [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/key-policy-viewing.html) says GetKeyPolicy answers a key with no such policy. `PutKeyPolicy` can set only `default`, as the model says, and naming `AWS_RAM` is refused with `ValidationException` ("The AWS_RAM policy can only be managed by the RAM service."), as its [API reference](https://docs.aws.amazon.com/kms/latest/APIReference/API_PutKeyPolicy.html) says. A `PolicyName` that is not a string is refused with `SerializationException`, as `Marker` is. Any other name is refused with `ValidationException` ("Invalid policy name"), as AWS answers it on `PutKeyPolicy`; `GetKeyPolicy` answers it the same way, Floci's reading where no source gives that operation's answer.

## DryRun

`CreateGrant`, `RetireGrant`, `RevokeGrant`, `Encrypt`, `Decrypt`, `ReEncrypt`, the four `GenerateDataKey` actions, `Sign`, `Verify`, `GenerateMac`, `VerifyMac`, `DeriveSharedSecret`, `Encapsulate` and `Decapsulate` take `DryRun`, each operation whose request botocore gives the member (`kms-request-shapes.json`). A dry run is checked as the call is, so a request the call would refuse keeps its error. A `RetireGrant` grant token no grant has is refused with `InvalidGrantTokenException`, as AWS refuses one KMS didn't give (measured). A request the call would accept is answered with `DryRunOperationException` (HTTP 400) and changes nothing: no grant is created or removed, and no result is returned. `DryRun` is read as AWS reads it: a boolean, or a string naming one in any case (`true`, `yes`, `y`, `t`, `1`, `false`, `no`, `n`, `f`, `0`), with any other value refused with `SerializationException`. `DryRunModifiers` is not read, so a `Decrypt` or `ReEncrypt` dry run always checks its ciphertext.

Every member botocore's model gives an operation as a boolean (`DryRun`, `MultiRegion`, `BypassPolicyLockoutSafetyCheck`) is read that way before the operation runs, so a number is refused with `SerializationException` (`NUMBER_VALUE can not be converted to a Boolean`). Floci runs no policy lockout safety check, so `BypassPolicyLockoutSafetyCheck` on `CreateKey`, `PutKeyPolicy` and `ReplicateKey` is read for its type alone; IAM gives a number no `kms:BypassPolicyLockoutSafetyCheck`, and such a request never goes on.

## Attested Requests

`Decrypt`, `DeriveSharedSecret`, `GenerateDataKey`, `GenerateDataKeyPair` and `GenerateRandom` take a `Recipient` holding the signed attestation document of an AWS Nitro Enclave or a NitroTPM. Floci verifies the document as AWS documents it for [Nitro Enclaves](https://docs.aws.amazon.com/enclaves/latest/user/verify-root.html) and [NitroTPM](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/nitrotpm-attestation-document-validate.html): its COSE signature (ECDSA with SHA-384), its fields and their lengths, and its certificate chain up to the root of the AWS Nitro Attestation PKI. It is refused at 300 seconds old and at more than 150 seconds in the future, as the [KMS developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/conditions-attestation-common.html) says. Any document that fails is refused with `ValidationException`; AWS does not publish the message, so the text is Floci's own.

The response carries `CiphertextForRecipient` in place of `Plaintext` (`PrivateKeyPlaintext` for `GenerateDataKeyPair`, `SharedSecret` for `DeriveSharedSecret`): the plaintext in a CMS `EnvelopedData` under the RSA public key of the document, with RSAES-OAEP and SHA-256 over an AES-256-CBC content key. A `Recipient` with no document, or whose document has no public key, is refused and never answered in plaintext.

What a document holds, its limits and the root certificate are vendored from AWS's pages in `tools/aws/sources/kms-attestation.json` by `tools/aws/fetch_kms_attestation.py`, and read by `tools/aws/regen_kms_shapes.py` into `kms-request-shapes.json`.

Only AWS's root is trusted by default, so only a document Nitro hardware signed is taken. To test an attested request without that hardware, sign documents under a root certificate of your own and name its PEM file in `FLOCI_SERVICES_KMS_ATTESTATION_TRUSTED_ROOT_CERTIFICATES_PATH`. Whoever holds that root's private key can attest to anything.

## IAM Enforcement

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, a KMS request is checked as AWS checks it, read from the generated tables like other services' requests. An operation that names a key is evaluated against that key's ARN. A `KeyId` given as a key id, an alias name, an alias ARN or a key ARN resolves to the key it names, whatever the key's state, so a policy scoped to one key ARN allows that key and no other, and a `Deny` scoped to one fires for that key. A request reads an alias once, so the operation acts on the key the check found the alias pointing at, even when another request moves the alias with `UpdateAlias` between the two. An `UpdateAlias` or `DeleteAlias` that finds its alias moved or deleted since its check answers `NotFoundException`, one of the errors the [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/accessing-kms.html#programming-eventual-consistency) says a change not yet visible throughout AWS KMS can cause, rather than take the alias off a key it was not checked on. Work that is no request a client sent, such as a Step Functions execution, reads an alias as it stands each time. The check and the operation read an identifier the same way (see [Key identifiers](#key-identifiers)), so a key ARN with more path before the key's ID names no key to either and cannot reach a key a `Deny` covers. A key KMS holds none of is checked on its id in the request's partition. A `Decrypt` that names no `KeyId` is evaluated against the key that encrypted its `CiphertextBlob`, as the [API reference](https://docs.aws.amazon.com/kms/latest/APIReference/API_Decrypt.html) says KMS reads it from the ciphertext's metadata. A request whose ciphertext names no key KMS holds is checked on `*`.

Where an operation acts on several resources, the developer guide's [permissions table](https://docs.aws.amazon.com/kms/latest/developerguide/kms-api-permissions-reference.html) says which:

- `ReEncrypt` is checked as `kms:ReEncryptFrom` on the key it decrypts with, its `SourceKeyId` or else the key that encrypted its `CiphertextBlob`, and as `kms:ReEncryptTo` on its `DestinationKeyId`. There is no `kms:ReEncrypt` permission; `kms:ReEncrypt*` grants both.
- `CreateAlias` is checked on the alias and the key it associates, `UpdateAlias` on the alias, the key it will point at and the key it points at now, and `DeleteAlias` on the alias and the key it points at. An alias name, `alias/ExampleAlias`, is the alias ARN's resource: `arn:aws:kms:<region>:<account>:alias/ExampleAlias`.
- `ReplicateKey` is checked as `kms:ReplicateKey` on the primary key and as `kms:CreateKey`.
- `UpdatePrimaryRegion` is checked on the current primary key and on the replica that takes its place, in its own Region.

`RevokeGrant`, `RetireGrant` and `ListGrants` are evaluated against the key their `KeyId` names and the key the grant their `GrantId` names is on. A `RetireGrant` that names its grant by `GrantToken` alone names no key and is checked on `*`. `CreateKey`, `GenerateRandom`, `ListKeys`, `ListAliases`, `ListRetirableGrants` and the custom key store operations name no key resource and are evaluated against `*`, as on AWS. The `aws:ResourceTag/<key>` condition key holds the tags of the key a request is checked on.

`kms:EncryptionContext:<context-key>` holds the value of each pair of the encryption context an `Encrypt`, `Decrypt`, `GenerateDataKey`, `GenerateDataKeyWithoutPlaintext`, `GenerateDataKeyPair` or `GenerateDataKeyPairWithoutPlaintext` request carries, under the pair's key, which a policy names letter case aside, as the [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html#conditions-kms-encryption-context) says. Two pairs whose keys differ only in letter case are read as [IAM](iam.md) reads any key a request spells two ways: an `Allow` holds where both pairs match it, a `Deny` applies where either does. `kms:EncryptionContextKeys` holds the key of each of those pairs, without its value, as the [Service Authorization Reference](https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html) says: "This condition key evaluates only the key in each key-value encryption context pair". A request with no encryption context carries neither key. A request S3 sends KMS as the caller, for an object it encrypts or decrypts with a customer managed key, carries the encryption context S3 sends, the object's ARN under `aws:s3:arn` (see [IAM](iam.md)). A `ReEncrypt` carries both keys on each of the two parts it is checked as, from its own side: `kms:ReEncryptFrom` from the `SourceEncryptionContext` it decrypts with, and `kms:ReEncryptTo` from the `DestinationEncryptionContext` it encrypts with. Neither key is read yet from `CreateGrant`'s constraints.

`kms:CallerAccount` holds the caller's account on every action the Service Reference gives it, a request another service sends KMS as the caller included, as the Service Authorization Reference says: "based on the AWS account ID of the caller".

The `kms:RecipientAttestation` keys hold what the verified attestation document of a request's `Recipient` gives them (see [Attested Requests](#attested-requests)): `kms:RecipientAttestation:ImageSha384` and `kms:RecipientAttestation:PCR<n>` the registers of an enclave's document, in lower-case hexadecimal, `kms:RecipientAttestation:NitroTPMPCR<n>` those of a NitroTPM's, and `kms:RecipientAttestationDocumentAgeInSeconds` its age in whole seconds, rounded down. A request with no document, or with one Floci refuses, carries none of them, so a policy requiring one denies it, as the [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/conditions-nitro-enclave.html) says. `kms:RecipientAttestation:PCR8:ServiceName` holds the AWS service whose certificate signed the enclave's image. The guide says AWS KMS "maintains a mapping of PCR8 values to AWS service names", which AWS does not publish, so the key is absent unless `floci.services.kms.attestation.pcr8-service-names` maps the document's PCR8 to a service:

```yaml
floci:
  services:
    kms:
      attestation:
        pcr8-service-names:
          "<PCR8 in hexadecimal>": ecs.amazonaws.com
```

`kms:TrailingDaysWithoutKeyUsage` holds, on `DisableKey` and `ScheduleKeyDeletion`, the whole days, rounded down, since the key's last successful cryptographic operation, or, for a key not used since tracking started, since the later of its creation and the start of tracking, as the [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html#conditions-kms-trailing-days-without-key-usage) gives it. Floci tracks a key's use from its creation. A key stored before Floci recorded uses starts its tracking when its record is first read, which under IAM enforcement is the first request checked on it, or at its last use where it was used before then, and keeps that start across restarts. The use is recorded on each successful operation the guide's [list of tracked operations](https://docs.aws.amazon.com/kms/latest/developerguide/monitoring-keys-determining-usage.html#tracked-crypto-operations) names, on the key its result names, and on both keys of a `ReEncrypt`. That includes the uses another service makes of a key for its caller: writing an SSM `SecureString`, a Glue connection password, a Glue crawler's JDBC password and a Cognito custom sender code. Reading a `SecureString` with decryption makes no KMS request in Floci, so it records no use. A dry run records none. The use is recorded at once, while AWS may take up to an hour. Each key's last use is kept in the `kms-key-usage.json` store, journaled under `persistent` mode, since every use writes one. `GetKeyLastUsage` answers it: the key's `KeyCreationDate`, its `TrackingStartDate`, and a `KeyLastUsage` with the `Operation`, `Timestamp`, `KmsRequestId` and `CloudTrailEventId` of its last use, as [Key last usage](#key-last-usage) gives them, an empty object for a key not used since tracking started.

The keys the [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html) reads from a request parameter of another name hold that parameter: `kms:DataKeyPairSpec` a `GenerateDataKeyPair`'s `KeyPairSpec`, `kms:KeyOrigin` a `CreateKey`'s `Origin`, `kms:ScheduleKeyDeletionPendingWindowInDays` a `ScheduleKeyDeletion`'s `PendingWindowInDays`, `kms:GrantOperations` a `CreateGrant`'s `Operations`, and `kms:GrantConstraintSourceArn` the `SourceArn` of its `Constraints`. `kms:GrantConstraintType` holds the encryption context constraint a `CreateGrant` has, `EncryptionContextEquals` or `EncryptionContextSubset`. `kms:RequestAlias` holds the alias name a request's `KeyId` gives, as an alias name or an alias ARN, and is absent when it gives a key ID or key ARN. `kms:EncryptionAlgorithm` is `SYMMETRIC_DEFAULT` on an `Encrypt` or `Decrypt` giving no algorithm and on every data key operation, and `kms:PolicyName` is `default` on a `GetKeyPolicy` or `PutKeyPolicy` giving no name, as the guide says. Each of the two parts `ReEncrypt` is checked as holds the keys of its own side: `kms:ReEncryptFrom` takes `kms:RequestAlias` from `SourceKeyId` and `kms:EncryptionAlgorithm` from `SourceEncryptionAlgorithm`, `kms:ReEncryptTo` takes them from `DestinationKeyId` and `DestinationEncryptionAlgorithm`, and either algorithm is `SYMMETRIC_DEFAULT` where the request gives none. `kms:ReEncryptOnSameKey` is `true` on both parts when the destination key, named by its ID, its ARN or an alias, is the key the ciphertext was encrypted under, and `false` when it is another, as the guide says ("the same one used for the original encryption").

On every operation acting on a key, `kms:KeySpec`, `kms:KeyUsage`, `kms:KeyOrigin`, `kms:MultiRegion` and `kms:MultiRegionKeyType` hold the key's properties as `DescribeKey` gives them: its `KeySpec`, `KeyUsage`, `Origin`, `MultiRegion`, and the `MultiRegionKeyType` of a multi-Region key, `PRIMARY` or `REPLICA`. The [Service Authorization Reference](https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html) gives each as "the KeySpec property of the AWS KMS key that is created by or used in the operation", for "the CreateKey operation or any operation that is authorized for a KMS key resource". A key in one Region has no `kms:MultiRegionKeyType`. `CreateKey`, which acts on no stored key, reads `kms:KeySpec`, `kms:KeyUsage`, `kms:KeyOrigin` and `kms:MultiRegion` from its request, as above. It holds `kms:MultiRegionKeyType` as `PRIMARY` when its `MultiRegion` is `true`, and none otherwise: the guide's page on [creating multi-Region primary keys](https://docs.aws.amazon.com/kms/latest/developerguide/create-primary-keys.html) says the key can "allow or deny permission to create multi-Region primary keys", that such a key is created by `CreateKey` with "the MultiRegion parameter with a value of True", and its sample of `aws kms create-key --multi-region` answers `"MultiRegionKeyType": "PRIMARY"`.

On the same operations `kms:ResourceAliases` holds the name of each alias pointing at the key, as `ListAliases` answers for its key ID, however the request names the key. The [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html#conditions-kms-resource-aliases) gives it as "the aliases that are associated with the KMS key" and says to "use an alias name", not an alias ARN. It is a multivalued key, so a policy reads it with `ForAnyValue` or `ForAllValues`. A key with no alias has no `kms:ResourceAliases`, so `ForAnyValue` does not match it and `ForAllValues` does. The value is read when the request is checked, so moving an alias with `UpdateAlias` moves the condition with it at once, where the guide says a tag or alias change "might take up to five minutes to affect the authorization". The guide's table lists the key for "IAM policies only", so a key policy is evaluated without it: a key policy statement conditioned on `kms:ResourceAliases` finds no value, as one on any key the request lacks. The guide says the key is "effective only when the KMS key conforms to" the quota of aliases per KMS key, and Floci enforces that quota, so a key always conforms: its [resource quotas](https://docs.aws.amazon.com/kms/latest/developerguide/resource-limits.html) page gives "Aliases per KMS key" a default of 50 customer created aliases and says "You might encounter this quota when you create or update an alias". A `CreateAlias` on a key already holding 50 aliases, or an `UpdateAlias` moving an alias onto one, is refused with `LimitExceededException`, "The request was rejected because a length constraint or quota was exceeded. For more information, see Quotas in the AWS Key Management Service Developer Guide.", and the alias stays where it was. An `UpdateAlias` naming the key the alias already points at takes no place. Floci gives every account the default value; the quota is vendored, with the operations the page says meet each of its quotas, in `tools/aws/sources/kms-resource-quotas.json` by `tools/aws/fetch_kms_resource_quotas.py`, and `RotateKeyOnDemand` reads its own, 25 on-demand rotations, from the same page.

A key's tags are read the same way. The guide's [ABAC page](https://docs.aws.amazon.com/kms/latest/developerguide/abac.html) lists `aws:ResourceTag` for "IAM policy only" on "KMS key resource operations", and its page on [using tags to control access to KMS keys](https://docs.aws.amazon.com/kms/latest/developerguide/tag-authorization.html) says "In AWS KMS, the aws:ResourceTag/tag-key condition key is supported only in IAM policies. It isn't supported in key policies". So a key policy is evaluated without the key's `aws:ResourceTag/<key>` values, and a key policy statement conditioned on one finds no value, while an identity policy reads them as on any tagged resource. Another service's resource policy, such as a bucket policy, still reads its own resource's tags. The ABAC table is vendored in `tools/aws/sources/kms-condition-keys.json` by `tools/aws/fetch_kms_conditions.py`.

A key created with no policy gets the default one AWS's own `GetKeyPolicy` example prints, `key-default-1`, generated from botocore. A key's policy is evaluated as its resource policy. An explicit `Deny` in it refuses the request, and an `Allow` naming the caller grants it. A key in another account needs both its key policy and the caller's own policies to allow the request. An `Allow` naming only the account, as the default key policy's does, leaves the decision to the account's IAM policies. Within the account too, the key policy must allow the request, as the [developer guide](https://docs.aws.amazon.com/kms/latest/developerguide/key-policies.html) says: "Unless the key policy explicitly allows it, you cannot use IAM policies to allow access to a KMS key. Without permission from the key policy, IAM policies that allow permissions have no effect." So a key policy that allows the action neither for the caller nor for its account refuses it whatever the caller's own policies allow, with `AccessDeniedException` "User: `<caller>` is not authorized to perform: `<action>` on resource: `<key>` because no resource-based policy allows the `<action>` action", and a key policy delegating some actions to the account leaves only those to its IAM policies. This holds for the actions a key policy gives, "all actions (`kms:*`) on the KMS key" in the guide's words, so another service's action checked on a key, as `kinesis:StartStreamEncryption` is on the key it names, is left to the caller's own policies. The key types this holds for, and those actions, are vendored in `src/main/resources/aws/resource-policy-requirements.json` by `tools/aws/fetch_resource_policy_requirements.py`. A key that does not exist has no policy, so a request on one still answers `NotFoundException`. `SimulatePrincipalPolicy` and `SimulateCustomPolicy` given such a key policy still read it as any other resource policy, as AWS's evaluation suite records its simulator doing. A grant allows its grantee the operations it names where the key policy does not, an explicit `Deny` aside (see [Grant Support Scope](#grant-support-scope)).

The same check applies when another service asks KMS, as the caller, to use a key its resource is encrypted with. Restoring a Redshift or Redshift Serverless snapshot encrypted with a customer managed key needs `kms:Decrypt` on that key, read from the key policy in the snapshot owner's account and from the caller's own policies. The request carries `aws:ViaAWSService` as `true` and `kms:ViaService` naming the service's endpoint in the request's Region (`redshift-serverless.us-east-1.amazonaws.com`), as AWS's forward access sessions do. A key KMS would not use, disabled or pending deletion, refuses the restore whatever the policies say, as KMS refuses the request the service makes with it; Floci answers it as an access denial naming `kms:Decrypt`. A key AWS manages (`alias/aws/redshift`, which a snapshot copy grant made without a key records) is decided by its key policy as any key is: its statement lets every principal of its account use it through the service that created it ([AWS Managed Keys](#aws-managed-keys)), so a caller of that account needs no `kms:Decrypt` of its own when the request comes through that service, an explicit Deny in the caller's policies still refuses it, and a caller of another account is refused. KMS itself still serves only the caller's own keys: a direct request naming another account's key is refused.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_KMS_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_KMS_XKS_ALLOWED_PRIVATE_PROXY_HOSTS` | (none) | Comma separated external key store proxy hosts Floci may call at a private address |
| `FLOCI_SERVICES_KMS_XKS_CREDENTIAL_ENCRYPTION_KEY` | (none) | Base64 encoded 32 byte key sealing external key store proxy secrets at rest |
| `FLOCI_SERVICES_KMS_ATTESTATION_TRUSTED_ROOT_CERTIFICATES_PATH` | (none) | PEM file of root certificates trusted beside AWS's for attestation documents |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a symmetric key
KEY_ID=$(aws kms create-key \
  --description "My encryption key" \
  --query KeyMetadata.KeyId --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Create an alias
aws kms create-alias \
  --alias-name alias/my-key \
  --target-key-id $KEY_ID \
  --endpoint-url $AWS_ENDPOINT_URL

# Encrypt
CIPHER=$(aws kms encrypt \
  --key-id alias/my-key \
  --plaintext "Hello, World!" \
  --query CiphertextBlob --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Decrypt
aws kms decrypt \
  --ciphertext-blob $CIPHER \
  --query Plaintext --output text \
  --endpoint-url $AWS_ENDPOINT_URL | base64 --decode

# Generate a data key (envelope encryption)
aws kms generate-data-key \
  --key-id alias/my-key \
  --key-spec AES_256 \
  --endpoint-url $AWS_ENDPOINT_URL
```
`CreateKey` also accepts a reserved creation-time tag key, `floci:override-id`, when tests need a deterministic `KeyId`. Floci uses the tag value as the created key id, strips the reserved tag from stored resource tags, and rejects attempts to add `floci:*` tags later via `TagResource`.
