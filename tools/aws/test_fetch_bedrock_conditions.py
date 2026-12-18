#!/usr/bin/env python3
"""Tests for fetch_bedrock_conditions.py, on pages in the Service Authorization Reference's, the Amazon Bedrock user
guide's and its API reference's markup."""
from __future__ import annotations

import pytest

import fetch_bedrock_conditions as f

ROW = "Filters access by the specified Data Retention Mode"
CONTROLS = ('The <code class="code">bedrock-mantle:DataRetentionMode</code> and <code class="code">'
            'bedrock:DataRetentionMode</code> condition keys control which mode can be set, not where Amazon Bedrock '
            "stores retained inputs and outputs.")
CONTAINS = ('The <code class="code">bedrock:TrustedAccessProgramOptIn</code> condition key contains the\n'
            'requested value, which is <code class="code">enabled</code>, <code class="code">disabled</code>, or\n'
            '<code class="code">inherit</code>. Use it to control who can opt in while allowing anyone to opt out.')
MODES = "default | none | aws_review | provider_data_share | inherit"
OPT_INS = "inherit | enabled | disabled"


def row(first: str, second: str) -> str:
    return f'<tr><td><a id="key-{first}">{first}</a></td><td><p>{second}</p></td><td>String</td></tr>'


def keys_table(rows: str) -> str:
    """The Service Authorization Reference's table of condition keys, of the rows given."""
    return f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{rows}</table>"


def sar(retention: str = ROW) -> str:
    return keys_table(row("bedrock:DataRetentionMode", retention)
                      + row("bedrock:TrustedAccessProgramOptIn", "Filters access by the requested trusted access "
                                                                 "program opt-in preference"))


def policy(actions: list[str], key: str = "bedrock:DataRetentionMode") -> str:
    listed = ", ".join(f'"{action}"' for action in actions)
    return ('<pre class="programlisting"><div class="code-btn-container"></div><code class="json "><span>{</span>\n'
            f'  "Effect": "Deny", "Action": [{listed}], "Resource": "*",\n'
            f'  "Condition": <span>{{</span> "StringNotEquals": <span>{{</span> "{key}": "none" }} }}\n'
            "}</code></pre>")


def retention(controls: str = CONTROLS, examples: str | None = None) -> str:
    if examples is None:
        examples = (policy(["bedrock-mantle:PutAccountDataRetention"], "bedrock-mantle:DataRetentionMode")
                    + policy(["bedrock:PutAccountDataRetention", "bedrock:CreateProject"]))
    return f"<p>Enforcing retention policy with IAM</p>{examples}<p>{controls}</p>"


def operation_row(operation: str, keys: str, href: str | None = None) -> str:
    href = href or f"{f.API}API_{operation}.html"
    return (f'<tr><td tabindex="-1"><a href="{href}">{operation}</a></td><td tabindex="-1">Program</td>'
            f'<td tabindex="-1">{keys}</td></tr>')


def programs(contains: str = CONTAINS, rows: str | None = None) -> str:
    if rows is None:
        rows = (operation_row("GetTrustedAccessProgram", "bedrock:Provider")
                + operation_row("PutTrustedAccessProgramAccountEnrollment",
                                "bedrock:Provider, bedrock:TrustedAccessProgramOptIn"))
    return ('<table id="d0e3"><thead><tr><th>Operation</th><th>Resources</th><th>Condition keys</th></tr></thead>'
            f"{rows}</table><p>{contains}</p>")


def member(operation: str, name: str, said: str, more: str = "<p>Type: String</p>") -> str:
    return (f'<dt id="bedrock-{operation}-request-{name}"><span class="term"><b>{name}</b></span></dt>\n'
            f"<dd><p>{said}</p>{more}<p>Required: Yes</p></dd>")


def values(listed: str) -> str:
    return f'<p>Type: String</p><p>Valid Values: <code class="code">{listed}</code>\n</p>'


def object_member(object_: str, name: str, said: str) -> str:
    return (f'<dt id="bedrock-Type-{object_}-{name}"><span class="term"><b>{name}</b></span></dt>\n'
            f"<dd><p>{said}</p>{values(MODES)}</dd>")


API_FIXTURES = {
    "PutAccountDataRetention": member("PutAccountDataRetention", "mode",
                                      "The data retention mode to set for the account.", values(MODES)),
    "CreateProject": (member("CreateProject", "name", "The project's name.")
                      + member("CreateProject", "dataRetention", "The project's data-retention mode. If you omit "
                                                                 "this field, Amazon Bedrock sets the mode to inherit.",
                               '<p>Type: <a href="./API_ProjectDataRetention.html">ProjectDataRetention</a> '
                               "object</p>")),
    "ProjectDataRetention": object_member("ProjectDataRetention", "mode", "The project's data retention mode."),
    "PutTrustedAccessProgramAccountEnrollment": (
        member("PutTrustedAccessProgramAccountEnrollment", "uri-programIdentifier",
               "The identifier of the trusted access program.")
        + member("PutTrustedAccessProgramAccountEnrollment", "optIn", "The enrollment preference to store.",
                 values(OPT_INS))),
}


def pages(sar_page: str | None = None, retention_page: str | None = None, programs_page: str | None = None,
          **api: str):
    read = {f.PAGE: sar() if sar_page is None else sar_page,
            f.RETENTION_PAGE: retention() if retention_page is None else retention_page,
            f.PROGRAMS_PAGE: programs() if programs_page is None else programs_page}
    read.update({f"{f.API}API_{name}.html": page for name, page in {**API_FIXTURES, **api}.items()})
    return read.__getitem__


def test_each_operation_is_given_the_path_of_the_member_its_key_holds():
    keys = f.build(pages())["keys"]
    assert [(entry["key"], entry["operation"], entry["path"]) for entry in keys] == [
        ("bedrock:DataRetentionMode", "CreateProject", "dataRetention.mode"),
        ("bedrock:DataRetentionMode", "PutAccountDataRetention", "mode"),
        ("bedrock:TrustedAccessProgramOptIn", "PutTrustedAccessProgramAccountEnrollment", "optIn")]
    assert keys[0]["row"] == ROW
    assert keys[0]["sentence"].startswith("The bedrock-mantle:DataRetentionMode and bedrock:DataRetentionMode "
                                          "condition keys control which mode can be set")
    assert keys[0]["memberSentences"] == [
        "The project's data-retention mode. If you omit this field, Amazon Bedrock sets the mode to inherit.",
        "The project's data retention mode."]
    assert keys[2]["values"] == ["enabled", "disabled", "inherit"]
    assert keys[2]["memberSentences"] == ["The enrollment preference to store."]


def test_another_namespaces_example_names_no_operation_of_the_key():
    # The bedrock-mantle example's PutAccountDataRetention is not bedrock's, and no other example names the key.
    keys = f.build(pages(retention_page=retention(examples=policy(["bedrock:PutAccountDataRetention"]))))["keys"]
    assert [entry["operation"] for entry in keys if entry["key"] == "bedrock:DataRetentionMode"] == [
        "PutAccountDataRetention"]


def test_a_page_saying_it_in_other_words_is_refused():
    with pytest.raises(ValueError, match="what a key controls in no wording"):
        f.build(pages(retention_page=retention(CONTROLS.replace("which mode can be set", "the mode"))))
    with pytest.raises(ValueError, match="no key controlling which value can be set"):
        f.build(pages(retention_page=retention("Nothing here.")))
    with pytest.raises(ValueError, match="not the specified mode a request sets"):
        f.build(pages(sar(retention="Filters access by the Data Retention Mode")))
    with pytest.raises(ValueError, match="no example policy naming bedrock:DataRetentionMode"):
        f.build(pages(retention_page=retention(examples="")))
    with pytest.raises(ValueError, match="is no policy statement"):
        broken = policy(["bedrock:CreateProject"]).replace('"Effect"', "Effect")
        f.build(pages(retention_page=retention(examples=broken)))
    with pytest.raises(ValueError, match="the requested value in no wording"):
        f.build(pages(programs_page=programs(CONTAINS.replace("which is", "one of"))))
    with pytest.raises(ValueError, match="no key the requested value"):
        f.build(pages(programs_page=programs("Nothing here.")))
    with pytest.raises(ValueError, match="to no operation in its table"):
        f.build(pages(programs_page=programs(rows=operation_row("GetTrustedAccessProgram", "bedrock:Provider"))))
    with pytest.raises(ValueError, match="links no API reference page of that name"):
        f.build(pages(programs_page=programs(rows=operation_row(
            "PutTrustedAccessProgramAccountEnrollment", "bedrock:TrustedAccessProgramOptIn",
            f"{f.API}API_GetTrustedAccessProgram.html"))))


def test_a_request_with_not_one_member_of_the_words_or_values_is_refused():
    with pytest.raises(ValueError, match="0 members of PutAccountDataRetention's request as the Data Retention Mode"):
        f.build(pages(PutAccountDataRetention=member("PutAccountDataRetention", "mode", "The mode to set.")))
    with pytest.raises(ValueError, match="0 members of CreateProject's request within dataRetention"):
        f.build(pages(ProjectDataRetention=object_member("ProjectDataRetention", "mode", "The project's mode.")))
    two = API_FIXTURES["PutAccountDataRetention"] + member(
        "PutAccountDataRetention", "previousMode", "The data retention mode it replaces.")
    with pytest.raises(ValueError, match="2 members of PutAccountDataRetention's request"):
        f.build(pages(PutAccountDataRetention=two))
    with pytest.raises(ValueError, match="0 members of PutTrustedAccessProgramAccountEnrollment's request the values"):
        f.build(pages(PutTrustedAccessProgramAccountEnrollment=member(
            "PutTrustedAccessProgramAccountEnrollment", "optIn", "The enrollment preference to store.",
            values("enabled | disabled"))))
    with pytest.raises(ValueError, match="gives no request member of PutAccountDataRetention"):
        f.build(pages(PutAccountDataRetention=""))


def test_an_operation_or_object_whose_page_is_not_read_is_refused():
    with pytest.raises(ValueError, match="names DeleteProject, whose API reference page .* add it to API_PAGES"):
        f.build(pages(retention_page=retention(examples=policy(["bedrock:DeleteProject"]))))
    other = API_FIXTURES["CreateProject"].replace("ProjectDataRetention", "ProjectSettings")
    with pytest.raises(ValueError, match="is a ProjectSettings, whose API reference page .* add it to API_PAGES"):
        f.build(pages(CreateProject=other))


def test_an_example_policy_of_several_statements_names_the_operations_of_those_conditioned_on_the_key():
    statements = ('<pre class="programlisting"><code class="json ">{"Version": "2012-10-17", "Statement": ['
                  '{"Effect": "Allow", "Action": "bedrock:GetAccountDataRetention", "Resource": "*"}, '
                  '{"Effect": "Deny", "Action": ["bedrock:PutAccountDataRetention"], "Resource": "*", '
                  '"Condition": {"StringNotEquals": {"bedrock:DataRetentionMode": "none"}}}]}</code></pre>')
    keys = f.build(pages(retention_page=retention(examples=statements)))["keys"]
    assert [entry["operation"] for entry in keys if entry["key"] == "bedrock:DataRetentionMode"] == [
        "PutAccountDataRetention"]


def test_the_file_is_stale_when_the_pages_say_something_else():
    read = pages()
    vendored = f.build(read)
    fixtures = {f"{f.API}API_{name}.html": page for name, page in API_FIXTURES.items()}
    current = [read(url) if url in (f.PAGE, f.RETENTION_PAGE, f.PROGRAMS_PAGE) else fixtures.get(url, "")
               for url in f.PAGES]
    assert not f.stale(vendored, *current)
    changed = list(current)
    changed[f.PAGES.index(f"{f.API}API_PutTrustedAccessProgramAccountEnrollment.html")] = member(
        "PutTrustedAccessProgramAccountEnrollment", "preference", "The enrollment preference to store.",
        values(OPT_INS))
    assert f.stale(vendored, *changed)
