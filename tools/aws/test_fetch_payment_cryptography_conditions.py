#!/usr/bin/env python3
"""Tests for fetch_payment_cryptography_conditions.py, on pages in AWS's markup."""
from __future__ import annotations

import json

import pytest

import fetch_payment_cryptography_conditions as f

ALIASES_ROW = "Filters access by aliases associated with a key for the specified operation"
USAGE_ROW = "Filters access by KeyUsage specified in the request or associated with a key for the CreateKey operation"
# The row reads "or the" where others read "for the", as the page has it.
WRAPPING_ROW = ("Filters access by the WrappingKeyIdentifier specified in the request or the ImportKey, and ExportKey "
                "operations")
IMPORT_ROW = ("Filters access by the type of key material being imported [RootCertificatePublicKey, Tr34KeyBlock, "
              "KeyCryptogram] for the ImportKey operation")
REQUEST_ALIAS_ROW = "Filters access by aliases in the request for the specified operation"
DUKPT_ROW = "Filters access by whether the request is to export a DUKPT initial key for the ExportKey operation"
ROWS = {"payment-cryptography:ExportDukptInitialKey": DUKPT_ROW, "payment-cryptography:ImportKeyMaterial": IMPORT_ROW,
        "payment-cryptography:KeyUsage": USAGE_ROW, "payment-cryptography:RequestAlias": REQUEST_ALIAS_ROW,
        "payment-cryptography:ResourceAliases": ALIASES_ROW, "payment-cryptography:WrappingKeyIdentifier": WRAPPING_ROW}
REFERENCE = {
    "ConditionKeys": [{"Name": "aws:TagKeys"},
                      {"Name": "payment-cryptography:ExportDukptInitialKey", "Types": ["Bool"]},
                      {"Name": "payment-cryptography:ImportKeyMaterial"},
                      {"Name": "payment-cryptography:KeyUsage"}, {"Name": "payment-cryptography:RequestAlias"},
                      {"Name": "payment-cryptography:ResourceAliases"},
                      {"Name": "payment-cryptography:WrappingKeyIdentifier"}],
    "Actions": [{"Name": "CreateKey", "ActionConditionKeys": ["aws:TagKeys", "payment-cryptography:KeyUsage"]},
                {"Name": "ExportKey", "ActionConditionKeys": ["payment-cryptography:ExportDukptInitialKey",
                                                             "payment-cryptography:RequestAlias",
                                                             "payment-cryptography:WrappingKeyIdentifier"]},
                {"Name": "ImportKey", "ActionConditionKeys": ["payment-cryptography:ImportKeyMaterial",
                                                             "payment-cryptography:WrappingKeyIdentifier"]},
                {"Name": "ListAliases"}]}
ACCESS = ("You can also allow and deny access to AWS Payment Cryptography key based on their aliases without editing "
          "policies or managing grants.")
# The page breaks its lines inside the sentence.
BROKEN = ACCESS.replace(" policies", "\n    policies")
ALIASES_PAGE = (f"<p>You can use an alias to identify a key.</p><p>{BROKEN} "
                "This feature is part of the service's support for <a href=\"./security.html\">attribute-based access "
                "control</a> (ABAC).</p>")
ABOUT_PAGE = ("<dl><dt>Each alias has a friendly name</dt><dd><p>When you create an alias, you specify the alias name "
              "prefixed by <code class=\"code\">alias/</code>. For instance <code>alias/test_1234</code></p></dd></dl>")


# A sample as the page marks it up: the option's name and the member's in tags of their own.
DUKPT_SAMPLE = ("<pre class=\"programlisting\"><code class=\"nohighlight\"><code class=\"prompt\">$ </code>"
                "<code class=\"userinput\">aws payment-cryptography <b>export-key</b> \\\n"
                "    <code class=\"option\">--export-key-identifier</code> key/tqv5yij6wtxx64pi \\\n"
                "    <code class=\"option\">--export-attributes</code> '"
                "<code class=\"code\">ExportDukptInitialKey</code>=<span>{</span>"
                "<code class=\"code\">KeySerialNumber</code>=12345678901234560001}'</code></code></pre>")
DUKPT_SECTION = ("<h2 id=\"keys-export-ipek\">Export DUKPT Initial Keys (IPEK/IK)</h2><p>We provide a mechanism to "
                 "generate and export these initial keys.</p>")
EXPORT_PAGE = (f"<h1>Export keys</h1><h2 id=\"keys-export-tr31\">Export symmetric keys</h2>{DUKPT_SECTION}"
               f"{DUKPT_SAMPLE}<h2>Export asymmetric (RSA) keys</h2><p>RSA wrap.</p>")


def pages(rows: dict[str, str] = ROWS, aliases: str = ALIASES_PAGE, about: str = ABOUT_PAGE,
          reference: dict = REFERENCE, export: str = EXPORT_PAGE) -> dict[str, str]:
    return {
        # The page's table of actions names other actions in its first cells too.
        f.KEYS_PAGE: "<table><tr><td><a>payment-cryptography:GetKey</a></td><td></td></tr></table><table>"
                     + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>String</td></tr>"
                               for key, row in rows.items()) + "</table>",
        f.REFERENCE: json.dumps(reference),
        f.ALIASES_PAGE: aliases,
        f.ABOUT_PAGE: about,
        f.EXPORT_PAGE: export}


def test_a_key_of_what_is_associated_with_a_key_holds_the_name_of_each():
    # A row naming what a request specifies, or is associated with a key, is no such key.
    assert f.build(pages())["associations"] == [
        {"key": "payment-cryptography:ResourceAliases", "plural": "aliases", "kind": "alias", "held": "name",
         "row": ALIASES_ROW, "access": ACCESS,
         "sentence": "When you create an alias, you specify the alias name prefixed by alias/."}]


@pytest.mark.parametrize("row", [
    "Filters access by aliases associated with the key for the specified operation",
    "Filters access by the tags associated with a key"])
def test_a_row_naming_what_is_associated_with_something_in_other_words_is_refused(row):
    with pytest.raises(ValueError, match="in words it does not read: its wording changed"):
        f.build(pages({**ROWS, "payment-cryptography:ResourceAliases": row}))


def test_no_key_of_what_is_associated_with_a_key_is_refused():
    with pytest.raises(ValueError, match="gives no key what is associated with a key"):
        f.build(pages({**ROWS, "payment-cryptography:ResourceAliases": "Filters access by the alias in the request"}))


def test_a_key_the_reference_lists_with_no_row_is_refused():
    with pytest.raises(ValueError, match="has no row for payment-cryptography:ResourceAliases"):
        f.build(pages({key: row for key, row in ROWS.items() if key != "payment-cryptography:ResourceAliases"}))
    with pytest.raises(ValueError, match="has no row for payment-cryptography:WrappingKeyIdentifier"):
        f.build(pages({key: row for key, row in ROWS.items() if key != "payment-cryptography:WrappingKeyIdentifier"}))


def test_a_key_a_request_carries_is_read_from_the_member_its_row_names_or_as_the_names_it_brackets():
    built = f.build(pages())
    # A row naming no member of the request, as RequestAlias's, gives no such key, and is written apart.
    assert built["unread"] == [{"key": "payment-cryptography:RequestAlias", "row": REQUEST_ALIAS_ROW}]
    assert built["keys"][1:] == [
        {"key": "payment-cryptography:ImportKeyMaterial",
         "names": ["RootCertificatePublicKey", "Tr34KeyBlock", "KeyCryptogram"], "operations": ["ImportKey"],
         "row": IMPORT_ROW},
        {"key": "payment-cryptography:KeyUsage", "member": "KeyUsage", "operations": ["CreateKey"], "row": USAGE_ROW},
        {"key": "payment-cryptography:WrappingKeyIdentifier", "member": "WrappingKeyIdentifier",
         "operations": ["ExportKey", "ImportKey"], "row": WRAPPING_ROW}]


def test_a_key_of_whether_the_request_does_something_is_true_where_it_has_the_member_the_guide_s_sample_does():
    assert f.build(pages())["keys"][0] == {
        "key": "payment-cryptography:ExportDukptInitialKey", "names": ["ExportDukptInitialKey"],
        "given": "ExportDukptInitialKey", "value": "true", "operations": ["ExportKey"], "row": DUKPT_ROW,
        "heading": "Export DUKPT Initial Keys (IPEK/IK)",
        "sample": "--export-attributes 'ExportDukptInitialKey={KeySerialNumber=12345678901234560001}'"}


def test_a_row_saying_whether_the_request_does_something_no_section_is_headed_as_names_no_member():
    row = "Filters access by whether the request is to import a root certificate for the ImportKey operation"
    assert f.build(pages({**ROWS, "payment-cryptography:RequestAlias": row}))["unread"] == [
        {"key": "payment-cryptography:RequestAlias", "row": row}]
    assert f.build(pages(export=EXPORT_PAGE.replace("Export DUKPT Initial Keys", "Export DUKPT keys")))["unread"][0] \
        == {"key": "payment-cryptography:ExportDukptInitialKey", "row": DUKPT_ROW}


@pytest.mark.parametrize("export, problem", [
    # The section's sample carries another member, or the member in a sample of another operation.
    (EXPORT_PAGE.replace("ExportDukptInitialKey</code>", "ExportAttributes</code>"), "has 0 samples of ExportKey"),
    (EXPORT_PAGE.replace("<b>export-key</b>", "<b>import-key</b>"), "has 0 samples of ExportKey"),
    (EXPORT_PAGE.replace(DUKPT_SAMPLE, DUKPT_SAMPLE * 2), "has 2 samples of ExportKey"),
    (EXPORT_PAGE + DUKPT_SECTION, "has 2 sections headed as export dukpt initial keys")])
def test_a_page_not_showing_the_member_once_in_the_one_section_of_doing_it_is_refused(export, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(pages(export=export))


def test_a_key_of_whether_the_request_does_something_of_another_type_or_operation_is_refused():
    typed = {**REFERENCE, "ConditionKeys": [
        {**entry, "Types": ["String"]} if entry["Name"] == "payment-cryptography:ExportDukptInitialKey" else entry
        for entry in REFERENCE["ConditionKeys"]]}
    with pytest.raises(ValueError, match=r"type \['String'\], not Bool"):
        f.build(pages(reference=typed))
    with pytest.raises(ValueError, match="gives payment-cryptography:ExportDukptInitialKey on ImportKey, where"):
        f.build(pages({**ROWS, "payment-cryptography:ExportDukptInitialKey": DUKPT_ROW.replace("ExportKey",
                                                                                              "ImportKey")}))


@pytest.mark.parametrize("row", [
    "Filters access by the WrappingKeyIdentifier specified in the request",
    "Filters access by the WrappingKeyIdentifier specified in the request on the ImportKey operation",
    "Filters access by the WrappingKeyIdentifier supplied in the request for the ImportKey, and ExportKey operations",
    "Filters access by the type of key material being imported [Tr34KeyBlock] for ImportKey"])
def test_a_row_naming_what_a_request_carries_in_other_words_is_refused(row):
    with pytest.raises(ValueError, match="what the request carries in words it does not read"):
        f.build(pages({**ROWS, "payment-cryptography:WrappingKeyIdentifier": row}))


def test_a_row_naming_operations_other_than_the_references_is_refused():
    row = "Filters access by the WrappingKeyIdentifier specified in the request for the ImportKey operation"
    with pytest.raises(ValueError, match="on ImportKey, where the Service Reference lists it on ExportKey, ImportKey"):
        f.build(pages({**ROWS, "payment-cryptography:WrappingKeyIdentifier": row}))


def test_no_key_a_request_carries_is_refused():
    reference = {**REFERENCE, "Actions": [{"Name": "ExportKey",
                                           "ActionConditionKeys": ["payment-cryptography:RequestAlias"]}]}
    with pytest.raises(ValueError, match="gives no key a member of the request"):
        f.build(pages(reference=reference))


def test_pages_not_saying_once_that_access_is_decided_on_them_or_what_one_is_named_by_are_refused():
    with pytest.raises(ValueError, match="does not say once that access is decided on the aliases"):
        f.build(pages(aliases=ALIASES_PAGE.replace("their aliases", "their tags")))
    with pytest.raises(ValueError, match="does not say once that access is decided on the aliases"):
        f.build(pages(aliases=ALIASES_PAGE + ALIASES_PAGE))
    with pytest.raises(ValueError, match="does not say once what each of the aliases"):
        f.build(pages(about=ABOUT_PAGE.replace("the alias name", "the alias identifier")))
    with pytest.raises(ValueError, match="does not say once what each of the aliases"):
        f.build(pages(about=ABOUT_PAGE + ABOUT_PAGE))


def test_main_writes_the_file_and_verify_refuses_a_page_that_moved(tmp_path, monkeypatch):
    output = tmp_path / "payment-cryptography-condition-keys.json"
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f, "build", lambda given: {"_source": {}, "associations": given[f.KEYS_PAGE], "keys": []})
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1


def test_main_reports_a_page_it_could_not_read():
    def unreachable(url: str) -> str:
        raise OSError("unreachable")

    assert f.main([], unreachable) == 2


def test_the_pages_are_taken_one_by_one_as_the_generator_gives_them():
    given = pages()
    vendored = f.build(given)
    assert f.fetch_all(given.__getitem__) == tuple(given[page] for page in f.PAGES)
    assert not f.stale(vendored, *(given[page] for page in f.PAGES))
    assert f.stale({**vendored, "associations": []}, *(given[page] for page in f.PAGES))
    assert f.stale({**vendored, "keys": vendored["keys"][1:]}, *(given[page] for page in f.PAGES))
    assert f.stale({**vendored, "unread": []}, *(given[page] for page in f.PAGES))
