#!/usr/bin/env python3
"""Tests for fetch_kms_attestation.py, on pages in the markup of the Service Authorization Reference and of the
markdown form of the KMS, Nitro Enclaves and EC2 guides."""
from __future__ import annotations

import base64
import hashlib
import io
import json
import zipfile

import pytest

import fetch_kms_attestation as f

DER = b"a certificate"
PEM = f"-----BEGIN CERTIFICATE-----\n{base64.b64encode(DER).decode()}\n-----END CERTIFICATE-----\n"
FINGERPRINT = hashlib.sha256(DER).digest().hex(":").upper()
OPERATIONS = ["Decrypt", "GenerateRandom"]
KEYS = ["kms:RecipientAttestation:ImageSha384", "kms:RecipientAttestation:PCR0", "kms:RecipientAttestation:PCR17",
        "kms:RecipientAttestation:PCR8:ServiceName", "kms:RecipientAttestation:NitroTPMPCR4",
        "kms:RecipientAttestationDocumentAgeInSeconds"]


def reference(keys: list[str]) -> str:
    rows = "".join(f'<tr><td><a id="kms_{key}">{key}</a></td><td>Filters access</td><td>String</td></tr>'
                   for key in ["kms:CallerAccount", *keys])
    return (f'<h2 id="list_kms-policy-keys">Condition keys</h2><table><tr><th>Condition keys</th>'
            f"<th>Description</th><th>Type</th></tr>{rows}</table>")


def section(key: str, prose: str) -> str:
    operations = "<br />".join(f"`{name}`" for name in OPERATIONS)
    return (f"## {key.replace('_', chr(92) + '_')}\n| Keys | Type | Value | API Operations | Policy |\n"
            f"| --- | --- | --- | --- | --- |\n"
            f"| `{key}` | String | Single-valued | {operations} | Key policies and IAM policies |\n\n{prose}\n")


HEX = "The PCR value must be a lower-case hexadecimal string of up to 96 bytes."
AGE = ("AWS KMS computes the value by subtracting the attestation document timestamp from the current time at AWS KMS "
       "and rounds the result down to the nearest whole second. If the attestation timestamp is slightly in the future "
       "due to clock skew, AWS KMS sets the value to zero. AWS KMS rejects attestation documents with a timestamp more "
       "than 150 seconds in the future with a `ValidationException`.\n\nAWS KMS rejects attestation documents 300 "
       "seconds (5 minutes) or older with a `ValidationException`, regardless of the condition key value.")


def document(registers: str, fingerprint: str = FINGERPRINT, longest: int = 1024) -> str:
    return f"""# Verifying
```
AttestationDocument = {{
    module_id: text,               ; issuing module ID
    timestamp: uint .size 8,       ; UTC time when document was created, in
                                   ; milliseconds since UNIX epoch
    digest: digest,                ; the digest function
    {registers}: {{ + index => pcr }},      ; map of PCRs
    certificate: cert,             ; the certificate
    cabundle: [* cert],            ; issuing CA bundle
    ? public_key: user_data,       ; an optional key
}}
cert = bytes .size (1..1024)       ; DER encoded certificate
user_data = bytes .size (0..{longest})
pcr = bytes .size (32/48/64)       ; PCR content
index = 0..31
digest = "SHA384"
```
```
{fingerprint}
```
    {{1: -35}}, /* This is equivalent with {{algorithm: ECDS 384}} */
"""


def pages(**changed: str) -> dict[str, str]:
    enclave = (section("kms:RecipientAttestation:ImageSha384",
                       "The `ImageSha384` value corresponds to PCR0 in the attestation document.")
               + section("kms:RecipientAttestation:PCR<PCR_ID>", HEX)
               + section("kms:RecipientAttestation:PCR8:ServiceName",
                         "AWS KMS maintains a mapping of PCR8 values to AWS service names and populates this condition "
                         "key with the matching service name."))
    given = {f.REFERENCE: reference(KEYS), f.COMMON: section(KEYS[-1], AGE), f.ENCLAVE: enclave,
             f.TPM: section("kms:RecipientAttestation:NitroTPMPCR<PCR_ID>", HEX),
             f.ENCLAVE_DOCUMENT: document("pcrs"), f.TPM_DOCUMENT: document("nitrotpm_pcrs"), f.ROOT: PEM}
    return given | {getattr(f, name): page for name, page in changed.items()}


def build(**changed: str) -> dict:
    return f.build(pages(**changed).__getitem__)


def test_each_key_is_read_from_its_register_or_from_what_kms_computes():
    keys = {entry["key"]: entry for entry in build()["keys"]}
    assert {key: entry["path"].removeprefix("Recipient.AttestationDocument#") for key, entry in keys.items()} == {
        "kms:RecipientAttestation:ImageSha384": "pcrs.0",
        "kms:RecipientAttestation:PCR0": "pcrs.0",
        "kms:RecipientAttestation:PCR17": "pcrs.17",
        "kms:RecipientAttestation:PCR8:ServiceName": "service_names.8",
        "kms:RecipientAttestation:NitroTPMPCR4": "nitrotpm_pcrs.4",
        "kms:RecipientAttestationDocumentAgeInSeconds": "age_in_seconds"}
    assert all(entry["operations"] == OPERATIONS for entry in keys.values())


def test_the_document_is_the_one_both_guides_give():
    read = build()["document"]
    assert read["registers"] == ["pcrs", "nitrotpm_pcrs"]
    assert read["required"] == ["cabundle", "certificate", "digest", "module_id", "timestamp"]
    assert read["optional"] == ["public_key"]
    assert (read["registerLengths"], read["lastRegister"]) == ([32, 48, 64], 31)
    assert (read["digest"], read["signatureAlgorithm"]) == ("SHA384", -35)
    assert (read["refusedAgeSeconds"], read["allowedSkewSeconds"]) == (300, 150)
    assert read["rootCertificate"] == PEM.strip().splitlines()


def test_a_key_no_section_gives_is_refused():
    with pytest.raises(ValueError, match="the guide has no section of kms:RecipientAttestation:Other"):
        build(REFERENCE=reference([*KEYS, "kms:RecipientAttestation:Other"]))


def test_a_section_of_a_key_the_reference_does_not_list_is_refused():
    with pytest.raises(ValueError, match="NitroTPMPCR<PCR_ID>, which the reference lists no key of"):
        build(REFERENCE=reference([key for key in KEYS if "TPM" not in key]))


def test_a_section_saying_nothing_of_its_key_is_refused():
    with pytest.raises(ValueError, match="does not say what kms:RecipientAttestationDocumentAgeInSeconds holds"):
        build(COMMON=section(KEYS[-1], "Reworded."))
    with pytest.raises(ValueError, match="does not say how kms:RecipientAttestation:NitroTPMPCR<PCR_ID> spells"):
        build(TPM=section("kms:RecipientAttestation:NitroTPMPCR<PCR_ID>", "Reworded."))


def test_a_limit_the_page_no_longer_gives_is_refused():
    with pytest.raises(ValueError, match="does not say how old a document it refuses"):
        build(COMMON=section(KEYS[-1], AGE.replace("or older", "or so")))


def test_guides_giving_two_documents_are_refused():
    with pytest.raises(ValueError, match="do not give one document but for its registers"):
        build(TPM_DOCUMENT=document("nitrotpm_pcrs", longest=512))
    with pytest.raises(ValueError, match="do not give one document but for its registers"):
        build(TPM_DOCUMENT=document("pcrs"))


def test_a_root_of_another_fingerprint_is_refused():
    other = "-----BEGIN CERTIFICATE-----\nb3RoZXI=\n-----END CERTIFICATE-----\n"
    with pytest.raises(ValueError, match="another fingerprint than the one the guides give"):
        build(ROOT=other)


def test_the_archive_holds_one_certificate():
    def archive(*names: str) -> bytes:
        held = io.BytesIO()
        with zipfile.ZipFile(held, "w") as opened:
            for name in names:
                opened.writestr(name, PEM)
        return held.getvalue()

    assert f.archived_certificate(archive("root.pem", "__MACOSX/root.pem", "notes.txt")) == PEM
    with pytest.raises(ValueError, match="holds 2 PEM files, not one"):
        f.archived_certificate(archive("root.pem", "other.pem"))


def test_a_reworded_page_makes_the_file_stale():
    vendored = build()
    assert not f.stale(vendored, *pages().values())
    changed = pages(COMMON=section(KEYS[-1], AGE.replace("300 seconds", "240 seconds")))
    assert f.stale(vendored, *changed.values())


def test_the_vendored_file_gives_every_attestation_key_on_the_five_operations():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert len(vendored["keys"]) == 59
    assert {tuple(entry["operations"]) for entry in vendored["keys"]} == {
        ("Decrypt", "DeriveSharedSecret", "GenerateDataKey", "GenerateDataKeyPair", "GenerateRandom")}
