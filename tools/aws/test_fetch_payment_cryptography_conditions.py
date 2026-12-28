#!/usr/bin/env python3
"""Tests for fetch_payment_cryptography_conditions.py, on pages in AWS's markup."""
from __future__ import annotations

import json

import pytest

import fetch_payment_cryptography_conditions as f

ALIASES_ROW = "Filters access by aliases associated with a key for the specified operation"
USAGE_ROW = "Filters access by KeyUsage specified in the request or associated with a key for the CreateKey operation"
ROWS = {"payment-cryptography:KeyUsage": USAGE_ROW, "payment-cryptography:ResourceAliases": ALIASES_ROW}
REFERENCE = {"ConditionKeys": [{"Name": "aws:TagKeys"}, {"Name": "payment-cryptography:KeyUsage"},
                               {"Name": "payment-cryptography:ResourceAliases"}]}
ACCESS = ("You can also allow and deny access to AWS Payment Cryptography key based on their aliases without editing "
          "policies or managing grants.")
# The page breaks its lines inside the sentence.
BROKEN = ACCESS.replace(" policies", "\n    policies")
ALIASES_PAGE = (f"<p>You can use an alias to identify a key.</p><p>{BROKEN} "
                "This feature is part of the service's support for <a href=\"./security.html\">attribute-based access "
                "control</a> (ABAC).</p>")
ABOUT_PAGE = ("<dl><dt>Each alias has a friendly name</dt><dd><p>When you create an alias, you specify the alias name "
              "prefixed by <code class=\"code\">alias/</code>. For instance <code>alias/test_1234</code></p></dd></dl>")


def pages(rows: dict[str, str] = ROWS, aliases: str = ALIASES_PAGE, about: str = ABOUT_PAGE) -> dict[str, str]:
    return {
        # The page's table of actions names other actions in its first cells too.
        f.KEYS_PAGE: "<table><tr><td><a>payment-cryptography:GetKey</a></td><td></td></tr></table><table>"
                     + "".join(f"<tr><td><a>{key}</a></td><td>{row}</td><td>String</td></tr>"
                               for key, row in rows.items()) + "</table>",
        f.REFERENCE: json.dumps(REFERENCE),
        f.ALIASES_PAGE: aliases,
        f.ABOUT_PAGE: about}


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
        f.build(pages({"payment-cryptography:KeyUsage": USAGE_ROW}))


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
    monkeypatch.setattr(f, "build", lambda given: {"_source": {}, "associations": given[f.KEYS_PAGE]})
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
