# Payment Cryptography

**Protocol:** JSON 1.0 (`X-Amz-Target: PaymentCryptographyControlPlane.*`)
**Endpoint:** `POST http://localhost:4566/`

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateKey` | Create a key with fresh material |
| `GetKey` | Get a key's attributes, state and check value |
| `ListKeys` | List the keys of a region |
| `DeleteKey` | Schedule a key for deletion |
| `RestoreKey` | Cancel a scheduled key deletion |
| `StartKeyUsage` | Start the use of a key |
| `StopKeyUsage` | Stop the use of a key |
| `CreateAlias` | Point an alias name at a key |
| `GetAlias` | Get the key an alias name points at |
| `ListAliases` | List the aliases of a region |
| `UpdateAlias` | Point an alias name at another key |
| `DeleteAlias` | Remove an alias name |
| `ExportKey` | Export a key under a wrapping key, a certificate or an agreed secret |
| `ImportKey` | Import a key under a wrapping key, a certificate or an agreed secret |
| `GetPublicKeyCertificate` | The certificate of an asymmetric key |
| `GetParametersForImport` | The token and the wrapping key certificate an import quotes back |
| `GetParametersForExport` | The token and the signing key certificate an export quotes back |
| `AddKeyReplicationRegions` | Add Regions to the key's replication |
| `RemoveKeyReplicationRegions` | Remove Regions from the key's replication |
| `GetDefaultKeyReplicationRegions` | The Regions the account replicates a new key to |
| `EnableDefaultKeyReplicationRegions` | Replicate every new key to the Regions named |
| `DisableDefaultKeyReplicationRegions` | Stop replicating every new key to the Regions named |
| `GetCertificateSigningRequest` | The certificate signing request a key pair signs |
| `TagResource` | Add tags to a key |
| `UntagResource` | Remove tags from a key |
| `ListTagsForResource` | List the tags of a key |
| `PutResourcePolicy` | Attach or replace the resource-based policy of a key |
| `GetResourcePolicy` | Get the resource-based policy of a key |
| `DeleteResourcePolicy` | Remove the resource-based policy of a key |
| `AssociateMpaTeam` | Associate a Multi-Party Approval team with a protected operation |
| `GetMpaTeamAssociation` | The Multi-Party Approval team of a protected operation |
| `DisassociateMpaTeam` | Remove the Multi-Party Approval team of a protected operation |
<!-- floci:actions:end -->

## Emulation Behavior

- **Real key material:** `CreateKey` generates the material the algorithm it names
  calls for: 32 bytes of AES-256 for an AES-256 key, 16 or 24 bytes for the two Triple
  DES ones, and a key pair for an RSA or EC one. The `KeyCheckValue` follows the
  algorithm: the leftmost three bytes of the CMAC of sixteen zero bytes under an AES
  key, and the ANSI X9.24 one for a Triple DES key. The material is held by the key
  while the emulator runs and is not written to the store.
- **Regional:** keys and aliases live in the region they were made in. The
  service is regional, and so is this.
- **Alias names are unique in a region, not in an account:** the same name may name a
  key in two regions, and the two are two aliases. A name that is already taken in
  the key's own region is a `ConflictException`.
- **Tags follow the key they are on.** A key's tags live with it, and a replica is a
  copy of its primary's material and metadata, so a replica carries the primary's tags
  and a change to them is replicated. The alias names are the region's own: an alias
  names a key in its own region, and a replica is named by an alias of that region.
- **Deletion and restore:** `DeleteKey` disables the key and answers with the key, its
  state `DELETE_PENDING` and the moment its deletion takes effect. The key is kept, so it
  stays readable and keeps its aliases and tags until the waiting period ends.
  `DeleteKeyInDays` is checked against the range the model states. `RestoreKey` cancels a
  scheduled deletion and returns the key to `CREATE_COMPLETE` with no pending deletion
  timestamp; a key that is not pending deletion is refused with `ConflictException`. The
  reference's own example of the restore says that two members change, the state and the
  pending timestamp, so the restored key stays disabled and keeps the moments of its use:
  it is `StartKeyUsage` that enables a key again. The waiting period is not swept by a
  timer: the emulator keeps the key pending rather than deleting it on a clock. A key that
  is already pending deletion is refused with `ConflictException`, because the deletion is
  already under way, and the replicas of the key carry its pending state and the moment the
  deletion takes effect, as they carry the rest of its metadata. A replica is read-only, so
  the deletion is cancelled on the primary: a request that names a replica is refused with
  `ValidationException`.
- **Creating a key:** `CreateKey` takes `Exportable`, `Enabled`, `Tags`,
  `DeriveKeyUsage` and `ReplicationRegions`, and a key created disabled or with tags
  comes back that way. The `KeyUsage` and the
  `KeyModesOfUse` of the key are required, as the reference requires them. The answer
  carries every mode of use the reference gives a key, the ones the key was not made
  with as false, so a caller reading them finds a boolean for each of them. The check
  value is a CMAC under an AES key and the ANSI X9.24 value under a Triple DES one, and a
  request that names another one is refused.
- **The key attributes this service makes.** The algorithms are the Triple DES, the AES,
  the RSA, the ECC and the keyed hash ones, so the hash a key carries is fixed at its
  creation, as the reference's guide says. The keyed hash algorithms are for the
  `TR31_M7_HMAC_KEY` usage alone, and the SHA-1 check value the reference's model also
  names is refused. The classes are the symmetric key, the asymmetric key pair and the
  public key, so the private key class the reference's model also names is refused. The
  usage says what the key is for and the algorithm has to serve it, so a key of a MAC
  usage may not be made of an AES key, and the asymmetric usages take the key pairs the
  reference's table gives them. The usage itself is checked against the reference's list of
   usages, so a `CreateKey` naming a usage the reference does not list is refused with
   `ValidationException`. An imported key keeps the usage its block carries, so the check
   applies to keys the service creates.

- **Which key a request may name:** `KeyIdentifier` takes the ARN of a key, the ARN of
  an alias or the name of an alias, while `KeyArn` and `ResourceArn` take the ARN of
  a key alone, as the reference states them. A request naming a key another way is
  refused, and the permission check reads the same member the request does.
- **Listing by state:** `ListKeys` takes a `KeyState` and answers with the keys in
  that state alone, and with every key when it names none. Each key in the list is the
  summary the model names: its identifier, its state, its attributes, its check value,
  its two flags and, for a key that is replicated, the kind of key it is and the region
  it is the primary of.
- **The members a request may name that the service does not read:** `ImportKey`,
  `AssociateMpaTeam` and `DisassociateMpaTeam` take `RequesterComment`, and the service
  reads none of it.
- **The Multi-Party Approval team of a protected operation:** a protected operation has one
  team, so a second association replaces the first. The association answers with the
  operation, the team and the state of the association, and removing it answers with the
  association as it was, its state now `DELETE_PENDING`, and the association is gone from
  the service. An operation with no team is refused as the resource the reference cannot
  find. The team's ARN is kept as the request names it: the emulator has no Multi-Party
  Approval service to check it against. The requester's comment is read by nobody, so no
  approval session is recorded.
- **The approval session itself is not made:** the reference holds the import of a root
  certificate pending until the team approves it, and answers with a key whose state is
  `CREATE_IN_PROGRESS` and whose `MpaStatus` carries the session. The emulator has no
  Multi-Party Approval service to ask, so the import is not held pending and the key is
  imported at once. The protected operation is the one the reference names, the import of
  a root public key certificate. The disassociation is not held either: the reference holds
  it pending the approval of the team that is associated, and the emulator answers it with
  the state `DELETE_PENDING` and takes the association away at once.
- **An alias may name no key:** `UpdateAlias` names the key of an alias, and an update
  that names none removes the key the alias names and leaves the alias. `CreateAlias`
  refuses an alias without a key, as the reference does, though its model requires
  only the name.
- **Paging:** `ListKeys`, `ListAliases` and `ListTagsForResource` take `MaxResults`
  and `NextToken`, and answer with one page and the token that asks for the next.
- **The key exchange:** `ExportKey` and `ImportKey` take the form of the key material the
  request names, one form per request. A key leaves under a TR-31 block the service wraps
  with a key it holds, under an RSA-OAEP cryptogram the receiver's certificate protects, under
  a TR-34 key block the service signs and wraps for the receiver, under an AS2805 cryptogram
  the receiver's key encryption key protects, or under a key the two parties agreed with ECDH;
  it comes back under the same protections, and a public key comes back under the certificate
  that carries it. A key that is not exportable
  does not leave, a key pair has no material a key block could carry, and a counterparty's
  certificate that the named authority did not sign is refused. An export may name an initial
  DUKPT key by its serial number, and the derived key leaves instead of the base derivation
  key. The base derivation key may not be exportable itself and still derive that initial key,
  which the export guide says the standards allow.
- **The keys a key exchange names:** a TR-31 block's wrapping key must be a key
  encryption key that may wrap, and of the family the block's own type names, so a TDES
  wrapping key carries a type B block and an AES one a type D block. A key agreement needs
  a key agreement key that may derive. The certificate a cryptogram or an agreement names
  must be one the named authority signed. A key that is disabled does no work, so it may
  not wrap, unwrap, agree or vouch for a certificate.
- **The strength a wrapping key must have:** a wrapping key must be at least as strong as
  the key it carries, by the matrix the guide publishes. A TR-31 block's wrapping key is
  therefore no weaker than the key it carries, an RSA cryptogram's is capped by its
  modulus, so RSA-2048 carries Triple DES but not AES-128, RSA-3072 and RSA-4096 carry
  AES-128, and no RSA size carries AES-192 or AES-256, and a key the two parties agreed
  is capped by the curve's strength, so P-256 carries no AES-192.
- **The check value of an export:** a key block carries the check value of the key it
  carries, and a cryptogram carries none, because it carries no key block at all.
- **The TR-34 key block:** a key leaves under a TR-31 block the service signs with its signing
  key and wraps for the receiver under the receiver's certificate, in the `X9_TR34_2012`
  format, and comes back the same way. The block carries the TR-31 header in the clear, the
  nonce the two passes agree on, and the digest of the envelope it wraps, all under the
  signature of the signing certificate, which has to chain to the named authority and be
  inside its validity window. The block names its recipient by the receiver's certificate,
  so the receiver can tell which of its keys the block is for. A block whose signature does
  not verify, whose digest does not match, whose nonce is not the one the request quotes,
  or that carries no header to say what it holds is refused.
- **The cipher of a TR-34 block:** the key block is enciphered with the cipher the key needs,
  as the reference does, so a key is never protected by something weaker than itself: a
  Triple DES key under Triple DES and an AES key under AES-128. The key a block may carry is
  therefore the one the guide's matrix allows for a receiver's certificate, which is a Triple
  DES key or an AES-128 key, and an AES-128 key needs a receiver whose certificate is
  RSA-3072 or RSA-4096.
- **The signing key of a TR-34 block:** the service signs the block with the key the export
  parameters issued, so the export has to name the export token they issued, and a request
  that names its own signing key is refused. The signing key is an RSA one, because the
  block's signature is an RSA signature, so `GetParametersForExport` takes `RSA_2048` and
  refuses the other algorithms.
- **The token of a TR-34 block:** the import has to name the import token the import
  parameters issued, and a request that names none, or that names a wrapping key instead,
  is refused with the reason rather than with a key that is not found.
- **The headers a TR-34 export names:** a request may narrow the modes of use and the
  exportability of the key, and it may name a version and optional blocks, and the header
  the block carries says so, the same as it does for a TR-31 block.
- **The nonce of a TR-34 block:** the nonce binds the block to the exchange, and it is
  optional in the model, so a block made without one is read without the freshness it
  carries. A request that names no nonce expects a block that carries none, so a block that
  carries one may not come in under a request that names none.
- **The AS2805 key cryptogram:** a key leaves under a key encryption key, bound to its
  purpose by the AS2805 variant, and comes back the same way. The variant is exclusive-ored
  into the key before it is encrypted, and the cryptogram carries a tag over the whole of
  it, so a cryptogram that was changed does not open at all: the tag catches a wrong
  wrapping key and a wrong variant as well as a changed ciphertext. The variants served
  are `TERMINAL_MAJOR_KEY_VARIANT_00`, `DATA_ENCRYPTION_KEY_VARIANT_22`,
  `MESSAGE_AUTHENTICATION_KEY_VARIANT_24` and `PIN_ENCRYPTION_KEY_VARIANT_28`. A variant
  says what the key is for, so a key may only leave under the variant that matches its own
  usage, and the wrapping key has to be at least as strong as the key it carries, on the
  import as well as on the export.
- **The bytes of an AS2805 cryptogram are this emulator's own.** The layout of the standard
  is not published, so the cryptogram this service reads and writes is its own
  construction. A cryptogram another producer built does not open here, and one this
  service built does not open there. The fields, the variant mapping and the key rules are
  the ones the service publishes, and those are what it implements. The layout is this,
  and another producer has to match it byte for byte to interoperate:

  ```
  "HDC2" || IV (8 bytes) || body || tag (32 bytes)

  body = TDES-CBC(PKCS#7(variant-xored key || ANSI X9.24 check value))
  tag  = HMAC-SHA256(authenticationKey, "HDC2" || algorithm name || variant byte || IV || body)

  encryptionKey     = SHA-256 concat KDF(wrapping key, "floci AS2805 encryption", len(wrapping key))
  authenticationKey = SHA-256 concat KDF(wrapping key, "floci AS2805 authentication", 32)
  ```

  The four choices a producer has to make the same are these:

  - **The variant is exclusive-ored into the first byte of the key only**, and the rest of
    the key is untouched. The variant's name carries its number in decimal, so
    `TERMINAL_MAJOR_KEY_VARIANT_00` is the byte `0x00`,
    `DATA_ENCRYPTION_KEY_VARIANT_22` is `0x16`,
    `MESSAGE_AUTHENTICATION_KEY_VARIANT_24` is `0x18`, and
    `PIN_ENCRYPTION_KEY_VARIANT_28` is `0x1C`.
  - **The three check-value bytes are the ANSI X9.24 value of the original key**, the one
    before the variant is exclusive-ored into it, and they are the raw bytes and not their
    hexadecimal.
  - **The algorithm name in the tag is the ASCII spelling of the key's algorithm**, so
    `TDES_2KEY` or `TDES_3KEY`, and not a name of the producer's own.
  - **Each derived key is `SHA-256(00000001 || wrappingKey || label)`, the label in ASCII**,
    and the first bytes of it are taken: the encryption key takes as many as the wrapping key
    has, and the authentication key takes thirty-two. The counter is the four bytes
    `00000001`, big-endian.

  The two labels are part of the bytes, so a producer that derives the keys under labels of
  its own gives a different cryptogram. The vector is fresh for every cryptogram, so two
  cryptograms of the same key under the same wrapping key are not the same bytes, and the
  tag is checked before anything is decrypted, so a cryptogram that was altered is refused
  without the key it claims to carry ever being computed. The cryptogram is written in
  upper-case hexadecimal, which is the pattern the model asks for. The cipher is Triple
  DES throughout, so the wrapping key and the carried key are both Triple DES keys, and the
  encryption key the derivation gives is widened to a Triple DES key before the cipher runs:
  a two-key Triple DES key is widened to three keys of the same halves.
- **The block headers a request names:** an export may name the modes of use, the
  exportability, the version and the optional blocks of the TR-31 block it produces, and
  the block carries them. An optional block is written with its length in hexadecimal, and
  the length covers the whole block, the identifier and the length included. The optional
  blocks take up a whole number of cipher blocks, so a block whose optional blocks are not
  aligned carries a padding block that fills the rest.
- **The block headers may only narrow the key.** A request that names modes of use or an
  exportability may not give the key a permission it does not have: a key that may only
  encrypt is refused an export that says it may decrypt, and a key that is already set to a
  stricter exportability is refused a looser one. A key encryption key wraps and unwraps
  where another key encrypts and decrypts, so for one the two spellings of a direction are
  the same permission.
- **The order of the exportabilities:** the exportability says what the receiver may do with
  the key once it has it. `SENSITIVE` is the loosest, for it lets the receiver export under
  a key block, a TR-34 block or a cryptogram, `EXPORTABLE` lets it export under a key block
  or a TR-34 block only, and `NON_EXPORTABLE` does not let it export at all.
- **The exportability of a key that comes in:** the exportability of the block says whether
  the key may leave the service again. An exportable or a sensitive key may, and only a
  non-exportable one may not.
- **The modes of use of a key that comes in:** the mode of use character of the block says
  what the key may be used for, and both spellings of a direction stand for it. A block
  that says `B` gives the key all four of `Encrypt`, `Decrypt`, `Wrap` and `Unwrap`,
  whichever use the key has.
- **The origin of a key that comes in:** a key that was imported says it came from outside
  the service, which is `EXTERNAL`, and a key the service made says `AWS_PAYMENT_CRYPTOGRAPHY`.
- **Only the type B and type D key blocks are read.** The standard also has the type A and
  the type C block, the key variant ones, and the reference reads them on import; this
  service refuses them and names the two it reads.
- **The certificate of a key:** `GetPublicKeyCertificate` answers with the certificate and
  its chain, and a certificate the service mints is valid for ninety days.
- **The import and export parameters:** `GetParametersForImport` answers with the token an
  import quotes back, the wrapping key's certificate and the chain, and the moment the
  parameters expire; `GetParametersForExport` answers with the same for an export, over a
  signing key. Each token is named for the operation that issued it, and a token is good
  until the parameters expire.
- **The data plane is a service of its own:** the operations that use a key are on
  [the data plane's page](payment-cryptography-data.md), which is reached at its own
  routes.
- **Multi-Region key replication:** a key may be replicated to other Regions, so the same
  key material is usable in several of them. The key is created in the Region of the
  request and is the *Primary Region key* there; every other Region holds a *Replica
  Region key* with the same key identifier and its own ARN. A key that is replicated has
  to be exportable, a replica cannot be replicated further, and a replica is read-only:
  every change is made on the primary. `AddKeyReplicationRegions` and
  `RemoveKeyReplicationRegions` change the Regions of a key, and the default Regions of
  the account are set with `EnableDefaultKeyReplicationRegions` and
  `DisableDefaultKeyReplicationRegions` and read with
  `GetDefaultKeyReplicationRegions`. A key created while the account has default Regions
  takes them unless it names its own, and says which it did. A key whose Regions are
  changed afterwards has a configuration of its own, and says so. Taking the replica
  Regions away is how the replication is turned off for a key, so a key that replicates
  nowhere is not a multi-region key and carries no type at all. A Region a request names
  has to be a name of a Region this service serves, and it has to be a Region of the
  partition the key is in, as the reference says: a key is replicated within its own
  partition and account. The Region of the primary is not one to replicate to, to add or
  to take away, so a request that cannot be carried out is refused rather than answered as
  if it had named no Region at all. A refused request leaves no key behind.
- **The default Regions are the ones of the Region they are read in:** each Region has its
  own default Regions, so a key created in a Region takes the default Regions of that
  Region and not the ones of another. A key's own replication takes precedence over the
  default Regions of its Region.
- **A replica is a complete copy of the key:** it carries the primary's material, so the
  key leaves the service from the Region of a replica as well as from the primary's, and
  it carries the primary's tags, so a change to them reaches it. The alias names are the
  Region's own, and an alias that names a replica goes with it when the replica does.
  A replica answers with the kind of the key and the Region of its primary, and the
  replication status and the defaults flag are the primary's alone, as the reference's
  own answer shows.
- **Not checked:** the permission to create a key in the Region a key is replicated to.
  The permission is checked in the Region of the request, which is the Region the
  replication is asked in.
- **The replication is in sync at once:** the service does not model the progress of a
  replication, so the status of a replica that is there is `SYNCHRONIZED` right away,
  where the reference answers `IN_PROGRESS` until the replication has finished.
- **The quotas of the reference are not enforced.** The reference holds two thousand keys
  and two thousand aliases in a Region and throttles the control plane to five requests a
  second. The emulator holds no such limit, and answers every request it is given.
- **Resource policies:** `PutResourcePolicy` attaches or replaces the policy stored on the
  key, `GetResourcePolicy` returns it and `DeleteResourcePolicy` removes it. A key without
  a policy is answered with `ResourceNotFoundException` by both reads. The policy is a JSON
  document, and one that does not parse, or that carries anything after the document, is
  refused with `ValidationException`. A grant names an effect, a principal, an action and
  a resource, and a policy that carries no statement, or a statement that names none of
  them, is refused with `ValidationException`. An `Allow` statement that reaches every
  principal and carries no condition is refused with `PublicPolicyException`, as the
  reference refuses one: a principal that is everyone, and a grant that excludes a
  principal and so reaches everyone else, both reach everyone. A statement that carries a
  condition is taken to be narrowed by it, so a condition that narrows nothing is not read.
  The resource a policy names must be every resource or the ARN of the key the policy is
  on, so a policy that names another key is refused. The reference attaches a policy to the
  primary key alone, so a replica takes none and a request that names one is refused. IAM
  reads the policy beside the caller's own when it checks a request on the key, so a call on
  another account's key is judged by it. A key that is pending deletion keeps its policy,
  because the key is still there.
- **Aliases in IAM:** a request on a key is checked with
  `payment-cryptography:ResourceAliases`, the name of each alias pointing at the key in its
  Region, as `ListAliases` answers for it, however the request names the key. An action
  checked on an alias holds no value for it (see
  [IAM](iam.md#condition-keys-floci-populates)).
- **Key exchanges in IAM:** an `ImportKey` or `ExportKey` is checked with the identifiers
  its key material names, as `payment-cryptography:WrappingKeyIdentifier`,
  `CertificateAuthorityPublicKeyIdentifier`, `PrivateKeyIdentifier` and
  `SigningKeyIdentifier`, whichever kind of key block holds them, and with the kind of key
  block it gives as `payment-cryptography:ImportKeyMaterial` or `ExportKeyMaterial`
  (`Tr31KeyBlock`, `Tr34KeyBlock` and so on). An `ExportKey` carrying the
  `ExportDukptInitialKey` of its `ExportAttributes`, an export of a DUKPT initial key, holds
  `payment-cryptography:ExportDukptInitialKey` `true`, and another export holds no value for
  it. `payment-cryptography:RequestAlias` holds no value (see
  [IAM](iam.md#condition-keys-floci-populates)).
- **Key usage:** `StopKeyUsage` disables the key and records when it stopped, and
  `StartKeyUsage` enables it again and records when it started. The moment recorded is the
  moment the key changed state, so a request that names a key that is already in the state
  it asks for changes nothing and keeps the moment it changed. A stopped key stays
  readable and its material stays where it is, so it can be started again. A replica is
  read-only, so the change is made on the primary, and a request that names a replica is
  refused. The change reaches the replicas: a stop on the primary stops the use of the
  replicas too, as the reference says. A key that is pending deletion is not the caller's
  to start or stop: the reference does not publish the answer for that case, so the
  request is refused with `ConflictException`, which is the code the service uses for a
  request that conflicts with the state of a key.
- **The certificate signing request of a key pair:** `GetCertificateSigningRequest` answers
  with a request the key pair signs, over the subject the request names and with the digest
  it names. The answer is the PEM of the request, base64 encoded, which is what the
  reference's own answer carries, so a caller that decodes it holds the file the
  `-----BEGIN CERTIFICATE REQUEST-----` and `-----END CERTIFICATE REQUEST-----` markers are
  in. The key has to be a key pair the service holds the private half of: a key that is not
  a key pair has no public half to certify, a key pair the service holds no private half of
  has nothing to sign with, and a key that is disabled does no work. The reference
  publishes no table of the keys this operation takes, so the rules here are this service's
  own: the usage and the mode of use of the key are not narrowed, and the reference's own
  flows are both served, the one that signs with a key pair of the digital signature usage
  whose mode of use is `Sign` and the one that signs with a key pair of the TR-34 usage
  whose modes of use are `Unwrap` and `Decrypt`. The signature algorithm is the one the
  key's own algorithm gives with that digest, so an RSA key signs with an RSA algorithm and
  an elliptic curve one with an ECDSA algorithm. The subject's members are written in the
  order the reference's own request writes them, the most general member first: the
  country, the state or province, the city, the organization, the organization unit, the
  common name and the email address. The email address is written as an IA5String, which
  holds ASCII alone, so an address with a character outside ASCII is refused with
  `ValidationException` rather than signed with that character narrowed to a byte. The
  model settles what the request may name: the digest is one of the four it names and the
  subject carries a common name, so a request that names another digest or leaves the
  common name out is refused with `ValidationException` by the model's own check.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_PAYMENTCRYPTOGRAPHY_ENABLED` | `true` | Enable or disable the service |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a key
KEY_ARN=$(aws payment-cryptography create-key \
  --key-attributes 'KeyAlgorithm=AES_256,KeyClass=SYMMETRIC_KEY,KeyUsage=TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY,KeyModesOfUse={Encrypt=true,Decrypt=true}' \
  --exportable \
  --query Key.KeyArn --output text)

# Name it
aws payment-cryptography create-alias \
  --alias-name alias/team/card-key --key-arn "$KEY_ARN"

# Tag it
aws payment-cryptography tag-resource \
  --resource-arn "$KEY_ARN" \
  --tags Key=Origin,Value=PRIMARY

# Read it back
aws payment-cryptography get-key --key-identifier "$KEY_ARN"
```