#!/usr/bin/env python3
"""Vendor what the KMS developer guide says each attestation condition key holds, and the attestation document it is
read from, into tools/aws/sources/kms-attestation.json, a source of the request condition key table and of the KMS
request shapes.

A request to five KMS operations may carry a signed attestation document in its `Recipient`. The developer guide has a
page of condition keys for each platform that signs one, and one for all of them:

    The kms:RecipientAttestation:ImageSha384 condition key controls access [...] when the image digest from the signed
    attestation document in the request matches the value in the condition key. The ImageSha384 value corresponds to
    PCR0 in the attestation document.

    kms:RecipientAttestation:PCR<PCR_ID>  Concatenate the PCR ID to the condition key name. [...] The PCR value must be
    a lower-case hexadecimal string of up to 96 bytes.

    AWS KMS maintains a mapping of PCR8 values to AWS service names and populates this condition key with the matching
    service name.

    https://docs.aws.amazon.com/kms/latest/developerguide/conditions-nitro-enclave.html

    kms:RecipientAttestation:NitroTPMPCR<PCR_ID>

    https://docs.aws.amazon.com/kms/latest/developerguide/conditions-nitro-tpm.html

    AWS KMS computes the value as the age of the attestation document by subtracting the attestation document timestamp
    from the current time at AWS KMS and rounds the result down to the nearest whole second. [...] AWS KMS rejects
    attestation documents with a timestamp more than 150 seconds in the future with a ValidationException. AWS KMS
    rejects attestation documents 300 seconds (5 minutes) or older with a ValidationException

    https://docs.aws.amazon.com/kms/latest/developerguide/conditions-attestation-common.html

The Nitro Enclaves and EC2 user guides give the document each platform signs, the same but for the field holding its
registers (`pcrs`, `nitrotpm_pcrs`), and the fingerprint of the root certificate it chains to:

    AttestationDocument = { module_id: text, timestamp: uint .size 8, digest: digest, pcrs: { + index => pcr }, [...] }

    The root certificate can be downloaded from [...]AWS_NitroEnclaves_Root-G1.zip, and it can be verified using the
    following fingerprint.

    https://docs.aws.amazon.com/enclaves/latest/user/verify-root.html
    https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/nitrotpm-attestation-document-validate.html

This script gives each attestation key the Service Authorization Reference's table lists the operations its section's
table names and where in the document it is read (`keys`): a register by its number in its platform's field, the image
digest from the register it corresponds to, and, of what KMS computes from the document, its age (`age_in_seconds`) and
the service a register's value is mapped to (`service_names`). A key the reference lists and no section gives, or a
section giving no key it lists, is refused. `document` holds the document's fields, the lengths of their values, the
limits on its age, and the root certificate, refused unless its fingerprint is the one both guides give.

Nothing in the output is written by hand; regen_request_condition_keys.py and regen_kms_shapes.py read it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_kms_attestation.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_kms_attestation.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import hashlib
import io
import re
import ssl
import sys
import urllib.request
import zipfile
from datetime import datetime, timezone
from pathlib import Path

import fetch_eks_conditions
import vendored_sources
from fetch_eks_conditions import key_rows
from fetch_kms_conditions import keys_section

REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_kms.html"
COMMON = "https://docs.aws.amazon.com/kms/latest/developerguide/conditions-attestation-common.md"
ENCLAVE = "https://docs.aws.amazon.com/kms/latest/developerguide/conditions-nitro-enclave.md"
TPM = "https://docs.aws.amazon.com/kms/latest/developerguide/conditions-nitro-tpm.md"
ENCLAVE_DOCUMENT = "https://docs.aws.amazon.com/enclaves/latest/user/verify-root.md"
TPM_DOCUMENT = "https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/nitrotpm-attestation-document-validate.md"
ROOT = "https://aws-nitro-enclaves.amazonaws.com/AWS_NitroEnclaves_Root-G1.zip"
# The pages, in the order `stale` takes them.
PAGES = (REFERENCE, COMMON, ENCLAVE, TPM, ENCLAVE_DOCUMENT, TPM_DOCUMENT, ROOT)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/kms-attestation.json"
# What --verify compares, the file's date aside.
FIELDS = ("keys", "document")

# The request member holding the document, which regen_request_condition_keys.py finds in botocore's model.
MEMBER = "Recipient.AttestationDocument"
# What KMS computes from a document, beside its own fields: its age, and the service each register's value is mapped to.
AGE, SERVICE_NAMES = "age_in_seconds", "service_names"

KEY_RE = re.compile(r"^kms:RecipientAttestation\S+$")
SECTION_RE = re.compile(r"^## (?P<key>kms:\S+)\n(?P<body>.*?)(?=^## |\Z)", re.S | re.M)
OPERATION_RE = re.compile(r"`(?P<operation>[A-Z][A-Za-z]+)`")
NUMBERED = "<PCR_ID>"
HEX_RE = re.compile(r"\bThe PCR value must be a lower-case hexadecimal string\b")
CORRESPONDS_RE = re.compile(r"\bThe `(?P<name>\w+)` value corresponds to PCR(?P<index>\d+) in the attestation "
                            r"document\.")
MAPPED_RE = re.compile(r"\bAWS KMS maintains a mapping of PCR(?P<index>\d+) values to AWS service names and populates "
                       r"this condition key with the matching service name\.")
AGE_RE = re.compile(r"\bby subtracting the attestation document timestamp from the current time at AWS KMS and rounds "
                    r"the result down to the nearest whole second\. If the attestation timestamp is slightly in the "
                    r"future due to clock skew, AWS KMS sets the value to zero\.")
FUTURE_RE = re.compile(r"\bAWS KMS rejects attestation documents with a timestamp more than (?P<seconds>\d+) seconds "
                       r"in the future with a `ValidationException`")
OLD_RE = re.compile(r"\bAWS KMS rejects attestation documents (?P<seconds>\d+) seconds \([^)]*\) or older with a "
                    r"`ValidationException`")
# The document's structure, and in it a field, optional after `?`, and the rules of the values fields hold.
STRUCTURE_RE = re.compile(r"^\s*AttestationDocument = \{\n(?P<fields>.*?)^\s*\}\n(?P<rules>.*?)^\s*```", re.S | re.M)
FIELD_RE = re.compile(r"^\s*(?P<optional>\? )?(?P<name>\w+): (?P<value>[^;\n]+?),?\s*(?:;|$)", re.M)
REGISTERS = "{ + index => pcr }"
RANGE_RE = r"^\s*{name} = bytes \.size \((?P<min>\d+)\.\.(?P<max>\d+)\)"
SIZES_RE = re.compile(r"^\s*pcr = bytes \.size \((?P<sizes>\d+(?:/\d+)*)\)", re.M)
INDEX_RE = re.compile(r"^\s*index = 0\.\.(?P<max>\d+)", re.M)
DIGEST_RE = re.compile(r'^\s*digest = "(?P<digest>\w+)"', re.M)
ALGORITHM_RE = re.compile(r"\{1: (?P<algorithm>-\d+)\}, /\* This is equivalent with")
FINGERPRINT_RE = re.compile(r"^\s*(?P<fingerprint>[0-9A-F]{2}(?::[0-9A-F]{2}){31})\s*$", re.M)


def fetch_url(url: str) -> str:
    """A page as text; for the root certificate's archive, the one PEM certificate it holds."""
    if not url.endswith(".zip"):
        return fetch_eks_conditions.fetch_url(url)
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return archived_certificate(response.read())


def archived_certificate(archive: bytes) -> str:
    """The one PEM certificate of the root certificate's archive."""
    with zipfile.ZipFile(io.BytesIO(archive)) as opened:
        held = [name for name in opened.namelist() if name.endswith(".pem") and not name.startswith("__MACOSX")]
        if len(held) != 1:
            raise ValueError(f"{ROOT} holds {len(held)} PEM files, not one")
        return opened.read(held[0]).decode("ascii")


def found(pattern: re.Pattern, page: str, url: str, what: str) -> re.Match:
    """The one place a page says something; refused where it says it nowhere."""
    match = pattern.search(page)
    if match is None:
        raise ValueError(f"{url} does not say {what}: its wording changed")
    return match


def sections(page: str, url: str) -> list[tuple[str, list[str], str]]:
    """Each key's section of a page: the key as its heading spells it, a register's number as `<PCR_ID>`, the
    operations its table names, and its text."""
    read = []
    for section in SECTION_RE.finditer(page):
        key, body = section.group("key").replace("\\", ""), section.group("body")
        rows = [line.split("|")[1:-1] for line in body.splitlines() if line.startswith(f"| `{key}` |")]
        operations = OPERATION_RE.findall(rows[0][3]) if len(rows) == 1 and len(rows[0]) == 5 else []
        if not operations:
            raise ValueError(f"{url} gives {key} no table of its operations: its layout changed")
        read.append((key, operations, body))
    if not read:
        raise ValueError(f"{url} has no section of a condition key: its layout changed")
    return read


def field_of(key: str, listed: str, registers: str | None, body: str, url: str) -> str | None:
    """Where in the document `listed`, a key of the reference, is read as the section of `key` says; None where the
    section is not of it."""
    if NUMBERED in key:
        numbered = re.fullmatch(re.escape(key).replace(re.escape(NUMBERED), r"(?P<index>\d+)"), listed)
        if numbered is None:
            return None
        found(HEX_RE, body, url, f"how {key} spells a register")
        return f"{registers}.{numbered.group('index')}"
    if key != listed:
        return None
    if CORRESPONDS_RE.search(body):
        corresponds = CORRESPONDS_RE.search(body)
        if key.rsplit(":", 1)[1] != corresponds.group("name"):
            raise ValueError(f"{url} says what {corresponds.group('name')} corresponds to in the section of {key}")
        return f"{registers}.{corresponds.group('index')}"
    if MAPPED_RE.search(body):
        return f"{SERVICE_NAMES}.{MAPPED_RE.search(body).group('index')}"
    found(AGE_RE, body, url, f"what {key} holds")
    return AGE


def structure(page: str, url: str) -> dict:
    """The document a platform signs: the field holding its registers, its other fields, and the rules of what they
    hold."""
    spec = found(STRUCTURE_RE, page, url, "the structure of an attestation document")
    fields = [(match.group("name"), match.group("value"), bool(match.group("optional")))
              for match in FIELD_RE.finditer(spec.group("fields"))]
    registers = [name for name, value, _ in fields if value == REGISTERS]
    if len(registers) != 1:
        raise ValueError(f"{url} gives {len(registers)} fields of registers, not one: its layout changed")
    rules = spec.group("rules")
    lengths = {}
    for name in ("cert", "user_data"):
        bounds = found(re.compile(RANGE_RE.format(name=name), re.M), rules, url, f"the length of a {name}")
        lengths[name] = {"min": int(bounds.group("min")), "max": int(bounds.group("max"))}
    return {
        "registers": registers[0],
        "required": sorted(name for name, _, optional in fields if not optional and name != registers[0]),
        "optional": sorted(name for name, _, optional in fields if optional),
        "certificateLength": lengths["cert"],
        "dataLength": lengths["user_data"],
        "registerLengths": [int(size) for size in found(SIZES_RE, rules, url, "a register's length")
                            .group("sizes").split("/")],
        "lastRegister": int(found(INDEX_RE, rules, url, "a register's number").group("max")),
        "digest": found(DIGEST_RE, rules, url, "the document's digest").group("digest"),
        "signatureAlgorithm": int(found(ALGORITHM_RE, page, url, "the signature's algorithm").group("algorithm")),
        "rootFingerprint": found(FINGERPRINT_RE, page, url, "the root certificate's fingerprint").group("fingerprint"),
    }


def build(fetch) -> dict:
    enclave = structure(fetch(ENCLAVE_DOCUMENT), ENCLAVE_DOCUMENT)
    tpm = structure(fetch(TPM_DOCUMENT), TPM_DOCUMENT)
    registers = [enclave.pop("registers"), tpm.pop("registers")]
    if enclave != tpm or registers[0] == registers[1]:
        raise ValueError(f"{ENCLAVE_DOCUMENT} and {TPM_DOCUMENT} do not give one document but for its registers")
    certificate = fetch(ROOT)
    digest = hashlib.sha256(ssl.PEM_cert_to_DER_cert(certificate.strip())).hexdigest().upper()
    if ":".join(re.findall("..", digest)) != enclave["rootFingerprint"]:
        raise ValueError(f"{ROOT} holds a certificate of another fingerprint than the one the guides give")
    listed = [key for key, _ in key_rows(keys_section(fetch(REFERENCE)), KEY_RE, REFERENCE)]
    keys, given = {}, set()
    for url, field in ((COMMON, None), (ENCLAVE, registers[0]), (TPM, registers[1])):
        for key, operations, body in sections(fetch(url), url):
            for name in listed:
                read = field_of(key, name, field, body, url)
                if read is None:
                    continue
                if name in keys:
                    raise ValueError(f"two sections of the guide give {name}")
                given.add(key)
                keys[name] = {"key": name, "path": f"{MEMBER}#{read}", "operations": operations, "section": key,
                              "page": url}
            if key not in given:
                raise ValueError(f"{url} has a section of {key}, which the reference lists no key of")
    if set(listed) != set(keys):
        raise ValueError(f"the guide has no section of {', '.join(sorted(set(listed) - set(keys)))}")
    common = fetch(COMMON)
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each attestation condition key the Service Authorization Reference lists, with the operations its "
                    "section of the KMS developer guide names and where in the attestation document of the request it "
                    "is read; and the document, as the Nitro Enclaves and EC2 user guides give it, with the ages KMS "
                    "refuses one at and the root certificate it chains to, of the fingerprint both guides give.",
        },
        "keys": [keys[key] for key in sorted(keys)],
        "document": {
            "registers": registers,
            **enclave,
            "refusedAgeSeconds": int(found(OLD_RE, common, COMMON, "how old a document it refuses").group("seconds")),
            "allowedSkewSeconds": int(found(FUTURE_RE, common, COMMON, "how far in the future a document may be")
                                      .group("seconds")),
            "rootCertificate": certificate.strip().splitlines(),
        },
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(dict(zip(PAGES, pages, strict=True)).__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the KMS, Nitro Enclaves and EC2 guides", "request-condition-keys-sync",
                                lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
