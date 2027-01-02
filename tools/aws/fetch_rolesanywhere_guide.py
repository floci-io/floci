#!/usr/bin/env python3
"""Vendor the IAM Roles Anywhere User Guide into tools/aws/sources/rolesanywhere-guide.json, a source of the IAM
authorized actions table: the session IAM Roles Anywhere opens for the holder of a certificate.

Botocore models no CreateSession, and the Service Reference lists no action of it. The guide's trust model page says
what the role's trust policy must grant, what the session's source identity is, and which values of the certificate
become the session's principal tags:

    To use an IAM role with IAM Roles Anywhere, you must create a trust relationship with the IAM Roles Anywhere
    service principal rolesanywhere.amazonaws.com. To create the trust relationship, you create a trust policy, a JSON
    policy document. The policy must grant the permissions:
        sts:AssumeRole
        sts:SetSourceIdentity
        sts:TagSession

    We define a source identity prefix as follows:
        "CN=": the common name of the subject in the certificate is set and less than or equal to 61 characters.
        "ID=": the common name of the subject in the certificate is not set. This value is left-padded with zero to be
        even in length.
        "" (empty string): the common name of the subject in the certificate is set and has a length from 62 to 256
        characters.

    For the above certificate, the session principal tags and the SAN fields will look like the following:
        "aws:PrincipalTag/x509Subject/CN": "Alice",
        "aws:PrincipalTag/x509Issuer/C": "US", ...

    https://docs.aws.amazon.com/rolesanywhere/latest/userguide/trust-model.html

and its attribute mapping page gives the mapping a profile starts with:

    Default mapping rules in a JSON format:
        "attributeMappings": [{"mappingRules": [{"specifier": "*"}], "certificateField": "x509Issuer"}, ...]

    https://docs.aws.amazon.com/rolesanywhere/latest/userguide/attribute-mapping.html

This script reads every page of the guide, as its table of contents lists it, and copies what each page says as it
stands (`corpus`: every statement naming an action, every led list, every code block, every table), then derives from
it, refusing a page that words any of them otherwise:

- `principal`: the service principal the role's trust relationship is with;
- `trustActions`: the actions of the list the trust policy's paragraph leads;
- `assume`: the one of them CreateSession assumes the role with ("The provided value will be passed into the AssumeRole
  request"), and the members of its request it passes into it (the session name, the duration);
- `sourceIdentity`: the key the request carries it as, each prefix rule (the common name with its length bounds, or
  the serial number in hex, left-padded to an even length, which the guide's hex examples are checked against), and the
  length of a common name past which CreateSession fails;
- `attributeMappings`: the default mapping rules;
- `fields`: each certificate field of the default rules and the part of the certificate it maps, the SAN field's
  first value of each type it maps;
- `trustedIdentity`: the condition keys trusted identity propagation adds to a session, the digest of the trust
  anchor's CA certificate, the TIP Subject's sources and default, and the longest TIP Subject and its characters;
- `principalTags`: the prefix of each tag key, the separator joining several values of one field (checked against the
  guide's own example), the SAN type codes, those whose value is parsed as RDNs, and that a value not matching the
  STS session tag pattern is ignored.

Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_rolesanywhere_guide.py           # rewrite the vendored file
    python3 tools/aws/fetch_rolesanywhere_guide.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

import guide_corpus
from vendored_sources import fetch_url

GUIDE = "https://docs.aws.amazon.com/rolesanywhere/latest/userguide/"
# The guide's certificates are as `openssl x509 -text` prints them ("To examine the contents of a certificate, use the
# following command"), each SAN value led by the label OpenSSL prints its type with. OpenSSL's source gives the label
# of each type (GENERAL_NAME_print) and the GeneralName tag each type is (x509v3.h).
OPENSSL = "https://raw.githubusercontent.com/openssl/openssl/master/"
OPENSSL_PRINT = OPENSSL + "crypto/x509/v3_san.c"
OPENSSL_TYPES = OPENSSL + "include/openssl/x509v3.h.in"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/rolesanywhere-guide.json"
# What the file gives of the session the service opens, filed under its principal, beside the guide it is read from.
SESSION_FIELDS = ("assume", "trustActions", "sourceIdentity", "attributeMappings", "fields", "principalTags",
                  "trustedIdentity")
FIELDS = ("principal", *SESSION_FIELDS, "corpus")

PRINCIPAL_RE = re.compile(r"\byou must create a trust relationship with the IAM Roles Anywhere service principal "
                          r"(?P<principal>[a-z0-9-]+(?:\.[a-z0-9-]+)+)\. ")
# What CreateSession passes into the request it assumes the role with: the session name and the duration.
PASSED_RES = (
    re.compile(r"\bThe (?P<member>[a-z][A-Za-z]+) option in the CreateSession request allows you to customize the "
               r"identifier of a role session\. The provided value will be passed into the "
               r"(?P<operation>[A-Z][A-Za-z]+) request during the CreateSession process\b"),
    re.compile(r"\bfinalDurationSeconds is the value for (?P<member>[a-z][A-Za-z]+) that will be sent in the "
               r"(?P<operation>[A-Z][A-Za-z]+) request to assume the target role\."),
)
TRUST_LEAD_RE = re.compile(r"\bThe policy must grant the permissions:$")
PREFIX_LEAD = "We define a source identity prefix as follows:"
NAMED_RE = re.compile(r'^"(?P<prefix>[^"]*)": the common name of the subject in the certificate is set and less than '
                      r"or equal to (?P<max>\d+) characters\.$")
UNNAMED_RE = re.compile(r'^"(?P<prefix>[^"]*)": the common name of the subject in the certificate is not set\. This '
                        r"value is left-padded with zero to be even in length\.$")
LONG_RE = re.compile(r'^"(?P<prefix>)" \(empty string\): the common name of the subject in the certificate is set and '
                     r"has a length from (?P<min>\d+) to (?P<max>\d+) characters\.$")
RDN_PREFIX_RE = re.compile(r"^(?P<rdn>[A-Z]+)=$")
HEX_LEAD = "Hex encoding example:"
HEX_RE = re.compile(r"^Decimal serial number (?P<decimal>\d+) converts to hex (?P<hex>[0-9a-f]+), which becomes "
                    r"(?P<written>\S+)$")
REFUSED_RE = re.compile(r"\bdoes not support subject common names longer than (?P<max>\d+) characters, and the "
                        r"CreateSession request fails\.")
KEY_RE = re.compile(r"\bThe (?P<key>[a-z]+:[A-Za-z]+) key is present in the request when IAM Roles Anywhere initially "
                    r"sets the source identity\b")
EXTRACTED_RE = re.compile(r"\bIAM Roles Anywhere extracts values from the subject, issuer, and Subject Alternative "
                          r"Name \(SAN\) fields of the authenticating certificate and makes them available for "
                          r"policy evaluation via the sourceIdentity and principal tags\.")
MAPPINGS_LEAD = "Default mapping rules in a JSON format:"
DEFAULTS_LEAD_RE = re.compile(r"\bThe default mapping rules are as follows:$")
RDN_FIELD_RE = re.compile(r"^(?P<field>x509[A-Za-z]+): maps all supported Relative Distinguished Names \(RDNs\) "
                          r"from an authenticating certificate's (?P<part>Subject|Issuer) into distinct PrincipalTag "
                          r"elements in the session\.$")
SAN_FIELD_RE = re.compile(r"^(?P<field>x509[A-Za-z]+) \((?P<part>Subject Alternative Name)\): maps the first value "
                          r"of the following types: (?P<types>.+)$")
EXAMPLE_LEAD_RE = re.compile(r"\bthe session principal tags and the SAN fields will look like the following:$")
EXAMPLE_KEY_RE = re.compile(r'"(?P<prefix>aws:PrincipalTag/)(?P<field>x509[A-Za-z]+)(?P<join>/)(?P<rest>[^"]+)":\s*'
                            r'"(?P<value>[^"]*)"')
SEPARATOR_RE = re.compile(r"\bcombines multiple values into a single string, separating them with forward slashes "
                          r"\((?P<separator>.)\) in the order they appear in the certificate\.")
MULTIPLE_LEAD = "For example, consider a certificate with these Subject values:"
MULTIPLE_TAG_LEAD = "IAM Roles Anywhere creates the following principal tag:"
CODES_RE = re.compile(r"\bThe type code will be one of (?P<codes>[A-Za-z]+(?:, [A-Za-z]+)*,? or [A-Za-z]+)\.")
PARSED_RE = re.compile(r"\bFor values of type DN, the individual RDNs will be parsed, as with Subject and Issuer\.")
FIRST_RE = re.compile(r"\bIAM Roles Anywhere will map the first value of the following types:")
EXAMPLE_SAN_RE = re.compile(r"X509v3 Subject Alternative Name:\s*(?P<values>(?:\n\s*[^\n]+)+)")
PRINTED_RE = re.compile(r"^\s*(?P<label>[A-Za-z][A-Za-z0-9 ]*):(?P<value>.*?),?\s*$")
PRINT_FUNCTION_RE = re.compile(r"^int GENERAL_NAME_print\(BIO \*out, GENERAL_NAME \*gen\)\s*\{(?P<body>.*?)^\}",
                               re.S | re.M)
PRINT_CASE_RE = re.compile(r"\bcase (?P<type>GEN_[A-Z0-9]+):(?P<body>.*?)(?=\bcase GEN_|\Z)", re.S)
PRINT_LABEL_RE = re.compile(r'BIO_printf\(out, "(?P<label>[^":%]+):')
TYPE_RE = re.compile(r"^#\s*define (?P<type>GEN_[A-Z0-9]+) (?P<tag>\d+)$", re.M)
# Trusted identity propagation: the keys it adds to a session, the TIP Subject's sources and what refuses a session.
TIP_TABLE_LEAD = "The following table lists the condition keys that trusted identity propagation adds to sessions."
TIP_ROWS = {
    "subject": re.compile(r"^The end-user or workload identifier: the value of the certificate field that the profile "
                          r"uses as its TIP Subject\."),
    "subjectType": re.compile(r"^\w+ or \w+, as declared on the profile\. If the profile doesn't declare a subject "
                              r"type, sessions don't have this key\.$"),
    "issuer": re.compile(r"^The (?P<digest>SHA-\d+) hash of the certificate authority \(CA\) certificate in the trust "
                         r"anchor that the certificate chain validated to\. The hash is of the DER-encoded "
                         r"certificate, in lowercase hexadecimal\.$"),
    "provider": re.compile(r"^The Amazon Resource Name \(ARN\) of the trust anchor that authenticated the "
                           r"certificate\.$"),
}
TIP_SOURCES_LEAD_RE = re.compile(r"\bthe TIP Subject source, which you choose for the profile:$")
TIP_SOURCE_RE = re.compile(r"^(?P<source>x509[A-Za-z]+/[A-Za-z]+)(?P<default> \(default\))? \u2013 ")
TIP_REFUSALS_LEAD_RE = re.compile(r"\bWhen trusted identity propagation is on for a profile, IAM Roles Anywhere "
                                  r"doesn't issue a session in the following cases:$")
TIP_REFUSALS = (
    re.compile(r"^The profile has no mapping rule for the TIP Subject source\.$"),
    re.compile(r"^The certificate doesn't have a TIP Subject\.$"),
    re.compile(r"^The TIP Subject is longer than (?P<max>\d+) characters, or has characters other than letters, "
               r"numbers, spaces, and (?P<characters>(?:\S )*\S)\.$"),
)
PATTERN_RE = re.compile(r"\bThese values need to match the pattern defined in STS session tags\. The service ignores "
                        r"values that do not match this pattern\.")


def trust_actions(corpus: dict) -> list[str]:
    """The actions the role's trust policy must grant, the list the trust policy's paragraph leads."""
    listed = guide_corpus.led(corpus, TRUST_LEAD_RE, "the actions a trust policy grants")
    if not all(item["actions"] == [item["text"]] for item in listed["items"]):
        raise ValueError("an item of the trust policy's list is more than one action: it was reworded")
    return [item["text"] for item in listed["items"]]


def assume(said: list[str], trusted: list[str]) -> dict:
    """The action of the request CreateSession assumes the role with, the one of the trust actions the guide names as
    that request, and the members of CreateSession's request it passes into it."""
    found = [guide_corpus.one(pattern, said, "what CreateSession passes into the request assuming the role")
             for pattern in PASSED_RES]
    operations = {match.group("operation") for match in found}
    actions = [action for action in trusted if action.split(":", 1)[1] in operations]
    if len(operations) != 1 or len(actions) != 1:
        raise ValueError(f"the guide passes CreateSession's members into {sorted(operations)}, not one request of the "
                         f"trust actions {trusted}")
    return {"action": actions[0], "passed": [match.group("member") for match in found]}


def source_identity(corpus: dict, said: list[str], separator: str) -> dict:
    """The key the request carries the source identity as, its prefix rules, and the length of a common name past
    which CreateSession fails. A rule of the common name gives the RDN the guide's prefix names it by (`CN=`), and the
    rule of a certificate without one gives how its serial number is written: in hex (`radix`), left-padded with zero
    (`pad`) to an even length (`padMultiple`), as each of the guide's hex encoding examples is. The common name is the
    value extracted from the subject, as for the principal tags ("makes them available for policy evaluation via the
    sourceIdentity and principal tags"): several values joined by the tags' `separator`."""
    rules, rdns = [], set()
    for item in guide_corpus.led(corpus, PREFIX_LEAD, "source identity prefixes")["items"]:
        if named := NAMED_RE.match(item["text"]):
            rdn = RDN_PREFIX_RE.match(named.group("prefix"))
            if rdn is None:
                raise ValueError(f"the prefix of a common name names no RDN: {named.group('prefix')!r}")
            rdns.add(rdn.group("rdn"))
            rules.append({"prefix": named.group("prefix"), "maxLength": int(named.group("max"))})
        elif unnamed := UNNAMED_RE.match(item["text"]):
            rules.append({"prefix": unnamed.group("prefix"),
                          "serialNumber": {"radix": 16, "pad": "0", "padMultiple": 2}})
        elif long := LONG_RE.match(item["text"]):
            rules.append({"prefix": long.group("prefix"), "minLength": int(long.group("min")),
                          "maxLength": int(long.group("max"))})
        else:
            raise ValueError(f"a source identity prefix rule reads otherwise: {item['text']!r}")
    serial = [rule for rule in rules if "serialNumber" in rule]
    if len(serial) != 1 or len(rdns) != 1:
        raise ValueError("the guide gives no one rule of a certificate without a common name, or no one RDN of it")
    rules = [rule if "serialNumber" in rule else {**rule, "rdn": next(iter(rdns))} for rule in rules]
    written = serial[0]["serialNumber"]
    for item in guide_corpus.led(corpus, HEX_LEAD, "hex encoding examples")["items"]:
        example = HEX_RE.match(item["text"])
        digits = format(int(example.group("decimal")), "x") if example else None
        padded = digits.rjust(-(-len(digits) // written["padMultiple"]) * written["padMultiple"], written["pad"]) \
            if digits else None
        if example is None or digits != example.group("hex") \
                or example.group("written") != serial[0]["prefix"] + padded:
            raise ValueError(f"a hex encoding example is not the rule the guide gives: {item['text']!r}")
    guide_corpus.one(EXTRACTED_RE, said, "the values extracted for the source identity and the principal tags")
    return {"key": guide_corpus.one(KEY_RE, said, "the key the source identity is carried as").group("key"),
            "rules": rules,
            "refusedAbove": int(guide_corpus.one(REFUSED_RE, said, "the longest common name").group("max")),
            "separator": separator}


def attribute_mappings(corpus: dict) -> list[dict]:
    """The mapping rules a profile starts with."""
    held = guide_corpus.block(corpus, MAPPINGS_LEAD, "default mapping rules").get("json")
    mappings = held.get("attributeMappings") if isinstance(held, dict) else None
    if not isinstance(mappings, list) or not mappings or not all(
            isinstance(mapping.get("certificateField"), str) and isinstance(mapping.get("mappingRules"), list)
            and all(isinstance(rule.get("specifier"), str) for rule in mapping["mappingRules"])
            for mapping in mappings):
        raise ValueError("the default mapping rules are not a list of fields and specifiers: the page changed")
    return mappings


def fields(corpus: dict) -> dict[str, dict]:
    """Each certificate field of the default rules, with the part of the certificate it maps (as the guide words it)
    and, for the SAN field, that it maps the first value of each type it maps."""
    found = {}
    for item in guide_corpus.led(corpus, DEFAULTS_LEAD_RE, "default mapping rules")["items"]:
        if rdn := RDN_FIELD_RE.match(item["text"]):
            found[rdn.group("field")] = {"part": rdn.group("part")}
        elif san := SAN_FIELD_RE.match(item["text"]):
            found[san.group("field")] = {"part": san.group("part"), "first": True}
        else:
            raise ValueError(f"a default mapping rule reads otherwise: {item['text']!r}")
    return found


def general_names(printing: str, types: str) -> dict[str, int]:
    """The GeneralName tag of each label OpenSSL prints a SAN value's type with: GENERAL_NAME_print's first label of
    each type, and the tag x509v3.h defines the type as."""
    function = PRINT_FUNCTION_RE.search(printing)
    tags = {found.group("type"): int(found.group("tag")) for found in TYPE_RE.finditer(types)}
    labels = {}
    for case in PRINT_CASE_RE.finditer(function.group("body") if function else ""):
        label = PRINT_LABEL_RE.search(case.group("body"))
        if label and case.group("type") in tags:
            labels.setdefault(label.group("label"), tags[case.group("type")])
    if not labels or len(set(labels.values())) != len(labels):
        raise ValueError("OpenSSL's GENERAL_NAME_print gives no one label of each GeneralName type: it changed")
    return labels


def san_types(corpus: dict, codes: list[str], example: list[dict], san: list[str],
              labels: dict[str, int]) -> list[dict]:
    """Each SAN type code with the GeneralName tag of its values and whether its value is parsed as RDNs, by the
    guide's example: the label OpenSSL prints the certificate's value with, whose value the code's tag carries, a
    parsed type's tags (`Name/CN`) each carrying one of its RDNs."""
    certificates = [block for block in corpus["blocks"] if EXAMPLE_SAN_RE.search(block["text"])]
    if len(certificates) != 1:
        raise ValueError(f"the guide prints {len(certificates)} certificates with SAN values, not one: it changed")
    printed = [PRINTED_RE.match(line) for line in
               EXAMPLE_SAN_RE.search(certificates[0]["text"]).group("values").splitlines() if line.strip()]
    printed = [(found.group("label"), found.group("value").strip()) for found in printed
               if found and found.group("label") in labels]
    typed = []
    for code in codes:
        tags = [key for key in example if key["field"] in san
                and (key["rest"] == code or key["rest"].startswith(code + "/"))]
        parsed = bool(tags) and all(key["rest"] != code for key in tags)
        carrying = {label for label, value in printed for key in tags
                    if (key["rest"][len(code) + 1:] + "=" + key["value"] in re.split(r"\s*[/,]\s*", value)
                        if parsed else value == key["value"])}
        if not tags or len(carrying) != 1:
            raise ValueError(f"the guide's example gives the SAN type code {code} no one printed type: it changed")
        typed.append({"code": code, "generalName": labels[carrying.pop()], "parsed": parsed})
    return typed


def principal_tags(corpus: dict, said: list[str], mapped: dict[str, dict], mappings: list[dict],
                   labels: dict[str, int]) -> dict:
    """The prefix of each tag key, the separator joining several values of one field, the SAN type codes with the
    GeneralName tag of their values and whether each is parsed as RDNs, and whether a value not matching the STS
    session tag pattern is ignored. The key joins its field and what it maps as the guide's example keys do (`join`),
    and the specifier mapping every RDN (`all`) is the one the default rules give each field mapping all supported
    RDNs, which a parsed SAN type's default rule gives after its code."""
    example = [found.groupdict() for found in
               EXAMPLE_KEY_RE.finditer(guide_corpus.block(corpus, EXAMPLE_LEAD_RE, "principal tags").get("text", ""))]
    prefixes = {key["prefix"] for key in example}
    joins = {key["join"] for key in example}
    if len(prefixes) != 1 or len(joins) != 1 or not {key["field"] for key in example} <= set(mapped):
        raise ValueError("the guide's example tags are not of one prefix and the mapped fields: it was reworded")
    separator = guide_corpus.one(SEPARATOR_RE, said, "how several values of a field are joined").group("separator")
    values = guide_corpus.text(guide_corpus.block(corpus, MULTIPLE_LEAD, "a field of several values")["text"])
    joined = [found.groupdict() for found in
              EXAMPLE_KEY_RE.finditer(guide_corpus.block(corpus, MULTIPLE_TAG_LEAD, "a tag of several values")["text"])]
    if len(joined) != 1:
        raise ValueError("the guide's tag of several values is not one tag: it was reworded")
    of = [part.split("=", 1)[1] for part in values.split(", ") if part.split("=", 1)[0] == joined[0]["rest"]]
    if len(of) < 2 or separator.join(of) != joined[0]["value"]:
        raise ValueError("the guide's tag of several values is not its values joined as it says")
    guide_corpus.one(FIRST_RE, said, "that the first SAN value of a type is mapped")
    guide_corpus.one(PARSED_RE, said, "that a directory name is parsed as RDNs")
    codes = re.split(r",? or |, ", guide_corpus.one(CODES_RE, said, "the SAN type codes").group("codes"))
    san = [field for field, spec in mapped.items() if spec.get("first")]
    typed = san_types(corpus, codes, example, san, labels)
    if sum(code["parsed"] for code in typed) != 1:
        raise ValueError("the guide's example parses no one SAN type code as RDNs: it was reworded")
    join = joins.pop()
    specified = {mapping["certificateField"]: [rule["specifier"] for rule in mapping["mappingRules"]]
                 for mapping in mappings}
    every = {specifier for field, spec in mapped.items() if not spec.get("first")
             for specifier in specified.get(field, [])}
    parsed = next(code["code"] for code in typed if code["parsed"])
    if len(every) != 1 or not all(parsed + join + next(iter(every)) in specified.get(field, []) for field in san):
        raise ValueError("the default rules give no one specifier mapping every RDN: the page changed")
    guide_corpus.one(PATTERN_RE, said, "that a value not matching the session tag pattern is ignored")
    return {"prefix": prefixes.pop(), "join": join, "all": every.pop(), "separator": separator, "sanTypes": typed,
            "unmatchedIgnored": True}


def trusted_identity(corpus: dict, said: list[str], mapped: dict[str, dict], join: str) -> dict:
    """What trusted identity propagation adds to a session: the condition key of each value the guide's table gives
    (`keys`: the TIP Subject, the profile's subject type, the digest of the trust anchor's CA certificate, the trust
    anchor's ARN), the digest's algorithm, the TIP Subject's sources, each a principal tag's key, and the default one,
    and the longest TIP Subject and the pattern of its characters, past which the session is refused, as are a profile
    mapping no rule for the source and a certificate holding no TIP Subject."""
    lead = [statement for statement in corpus["statements"] if statement["text"] == TIP_TABLE_LEAD]
    tables = [table for table in corpus["tables"] for statement in lead
              if (table["page"], table["section"]) == (statement["page"], statement["section"])]
    if len(lead) != 1 or len(tables) != 1:
        raise ValueError("the guide gives no one table of the keys trusted identity propagation adds: it was reworded")
    keys, digest = {}, None
    for row in tables[0]["rows"]:
        named = [(name, match) for name, pattern in TIP_ROWS.items() if len(row) == 2
                 and (match := pattern.match(row[1]))]
        if len(named) != 1 or not row[0].startswith("aws:"):
            raise ValueError(f"a key trusted identity propagation adds reads otherwise: {row!r}")
        keys[named[0][0]] = row[0]
        digest = named[0][1].groupdict().get("digest") or digest
    if set(keys) != set(TIP_ROWS):
        raise ValueError(f"the guide's table of trusted identity propagation keys gives {sorted(keys)}")
    sources, default = [], []
    for item in guide_corpus.led(corpus, TIP_SOURCES_LEAD_RE, "TIP Subject sources")["items"]:
        source = TIP_SOURCE_RE.match(item["text"])
        if source is None or source.group("source").split(join, 1)[0] not in mapped:
            raise ValueError(f"a TIP Subject source reads otherwise: {item['text']!r}")
        sources.append(source.group("source"))
        default += [source.group("source")] if source.group("default") else []
    refusals = guide_corpus.led(corpus, TIP_REFUSALS_LEAD_RE, "cases refusing a session")["items"]
    found = [pattern.match(item["text"]) for pattern, item in zip(TIP_REFUSALS, refusals)]
    if len(refusals) != len(TIP_REFUSALS) or not all(found) or len(default) != 1:
        raise ValueError("the guide's cases refusing a session, or its default TIP Subject source, read otherwise")
    characters = found[-1].group("characters").split(" ")
    return {"keys": keys, "issuerDigest": digest, "sources": sources, "defaultSource": default[0],
            "maxLength": int(found[-1].group("max")),
            "pattern": r"[\p{L}\p{N}\p{Z}" + "".join(re.escape(character) for character in characters) + "]*"}


def build(pages: Mapping[str, str], openssl: tuple[str, str]) -> dict:
    """The vendored file, from the guide's pages and OpenSSL's GENERAL_NAME_print and x509v3.h (`openssl`)."""
    corpus = guide_corpus.corpus(pages)
    said = [statement["text"] for statement in corpus["statements"]]
    mapped = fields(corpus)
    trusted = trust_actions(corpus)
    mappings = attribute_mappings(corpus)
    tags = principal_tags(corpus, said, mapped, mappings, general_names(*openssl))
    return {
        "_source": {
            "pages": [GUIDE + "toc-contents.json", OPENSSL_PRINT, OPENSSL_TYPES],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every page of the IAM Roles Anywhere User Guide, its statements, led lists, code blocks and "
                    "tables copied as they stand (corpus), and what its trust model, attribute mapping and "
                    "CreateSession pages say of the session IAM Roles Anywhere opens: the actions a trust policy "
                    "grants, the request assuming the role, the source identity, the default mapping rules and the "
                    "principal tags, the GeneralName tag of each SAN type code read off the guide's openssl-printed "
                    "certificate, and what trusted identity propagation adds to a session.",
        },
        "principal": guide_corpus.one(PRINCIPAL_RE, said, "the service principal a role trusts").group("principal"),
        "assume": assume(said, trusted),
        "trustActions": trusted,
        "sourceIdentity": source_identity(corpus, said, tags["separator"]),
        "attributeMappings": mappings,
        "fields": mapped,
        "principalTags": tags,
        "trustedIdentity": trusted_identity(corpus, said, mapped, tags["join"]),
        "corpus": corpus,
    }


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[dict[str, str], tuple[str, str]]:
    """Every page of the guide, and OpenSSL's GENERAL_NAME_print and x509v3.h."""
    return guide_corpus.fetch_guide(GUIDE, fetch), (fetch(OPENSSL_PRINT), fetch(OPENSSL_TYPES))


def stale(vendored: Mapping, pages: Mapping[str, str], openssl: tuple[str, str]) -> bool:
    """Whether the guide now gives something other than the vendored file, its date aside."""
    built = build(pages, openssl)
    return any(vendored.get(field) != built[field] for field in FIELDS)


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the guide")
    args = parser.parse_args(argv)
    try:
        pages, openssl = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the IAM Roles Anywhere User Guide or OpenSSL's source ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages, openssl):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the guide does: run "
                  f"tools/aws/fetch_rolesanywhere_guide.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the IAM Roles Anywhere User Guide")
        return 0
    built = build(pages, openssl)
    OUTPUT.write_text(guide_corpus.dumps(built), encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(pages)} pages)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
