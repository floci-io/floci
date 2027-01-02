#!/usr/bin/env python3
"""Tests for fetch_lambda_permissions.py, on pages in the AWS Lambda Developer Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_lambda_permissions as f

ASKS = ("<p>Make sure that you have permission to call the <code>GetLayerVersion</code> API on the\n"
        " layer version. For Event Functions in your AWS account, you must have this permission in\n"
        " your <a href=\"#\">user policy</a>. To use a layer in another account, the owner of that account must "
        "grant your account permission in a resource-based policy.</p>")

ALIAS = ('<li class="listitem">\n <p><code class="code">lambda:AssociateRuntimeAlias</code> \u2013 Lets the caller '
         'configure a function to use a runtime alias. The resource is the alias ARN.</p>\n </li>')
VERSION = ('<li class="listitem">\n <p><code class="code">lambda:AssociateRuntimeVersion</code> \u2013 Lets the caller '
           'set a function to a specific runtime version by using the <a href="./cmr-using.html#cmr-using-pin">Manual '
           'runtime update mode</a>. The resource is the runtime version ARN.</p>\n </li>')
ON_ALIAS = ('<li class="listitem">\n <p><code class="code">CreateFunction</code> or <code class="code">'
            'UpdateFunctionConfiguration</code>, with a runtime alias in the function\'s runtime configuration</p>\n'
            ' </li>')
ON_VERSION = ('<li class="listitem">\n <p><code class="code">PutRuntimeManagementConfig</code>, to set a function to a '
              'specific runtime version</p>\n </li>')
ACCOUNTS = ('<li class="listitem"><p><b>Same account</b> \u2013 If the function and the runtime are in the same '
            'account, either policy must allow the actions.</p></li>')


REFERENCING = ('<p>When making Lambda API calls, users can specify a version or alias by passing a version ARN or '
               'alias ARN in the\n <a href="#">GetFunction</a> <code class="code">FunctionName</code> parameter, or '
               'by setting a value in the <a href="#">GetFunction</a>\n <code class="code">Qualifier</code> '
               'parameter.</p>')
INVOKE = ('<tr>\n <td tabindex="-1">\n <p><a href="#">AddPermission</a></p>\n <p><a href="#">Invoke</a> (<b>Permission:'
          '</b>\n <code class="code">lambda:InvokeFunction</code>)</p>\n </td>\n <td tabindex="-1">\n <p>Function '
          'version</p>\n <p>Function alias</p>\n </td>\n <td tabindex="-1">\n <p>N/A</p>\n </td>\n </tr>')
CONFIGURATION = ('<tr>\n <td tabindex="-1">\n <p><a href="#">UpdateFunctionConfiguration</a></p>\n </td>\n <td '
                 'tabindex="-1">\n <p>N/A</p>\n </td>\n <td tabindex="-1">\n <p><code class="code">'
                 'lambda:CodeSigningConfigArn</code></p>\n </td>\n </tr>')
EXCEPTIONS = ('<table id="d0e1"><thead><tr><th>API action</th><th>IAM action</th></tr></thead><tr><td><a href="#">'
              'Invoke</a></td><td><code class="code">lambda:InvokeFunction</code></td></tr></table>')


def policies(rows: tuple[str, ...] = (INVOKE, CONFIGURATION)) -> str:
    return ('<div id="main-col-body"><h1>Fine-tuning policies</h1>'
            f'<h2 id="function-resources">Referencing functions</h2>{REFERENCING}'
            f'<h2 id="permissions-resources">Supported IAM actions</h2>{EXCEPTIONS}'
            '<div class="table-container"><div class="table-contents"><table id="d0e2"><thead>\n <tr>\n '
            '<th>Action</th>\n <th>Resource</th>\n <th>Condition</th>\n </tr>\n </thead>'
            f'{"".join(rows)}</table></div></div></div><div class="prev-next"></div>')


DURABLE = ('<p>Lambda authorizes the <code class="code">lambda:ListDurableExecutionsByFunction</code>, '
           '<code class="code">lambda:StopDurableExecutionsByFunction</code>, and '
           '<code class="code">lambda:ListDurableExecutionJobs</code> actions against the function ARN from the '
           'request, not a durable execution ARN. The following rules apply to ARN matching:</p>\n '
           '<div class="itemizedlist">\n <ul class="itemizedlist"><li class="listitem"><p>A policy that grants the '
           'unqualified function ARN matches only requests that use the unqualified function name.</p></li>'
           '<li class="listitem"><p>A policy that grants a qualified ARN matches only requests that use a qualified '
           'function name.</p></li></ul></div>')


WEB_CODE = ('<div id="main-col-body"><h1 id="web-functions-code-s3">Code in Amazon S3</h1>'
            '<h3 id="web-functions-code-s3-bucket-policy">Bucket policy for Lambda</h3>'
            '<p>The bucket policy must grant the Lambda service principal (<code class="code">lambda.amazonaws.com'
            '</code>) <code class="code">s3:GetObject</code> and <code class="code">s3:GetObjectVersion</code> '
            'permissions. Scope the policy with an <code class="code">aws:SourceArn</code> condition.</p>'
            '<p>If the object is encrypted with an AWS KMS key (SSE-KMS), the key policy must also allow '
            '<code class="code">lambda.amazonaws.com</code> to call <code class="code">kms:Decrypt</code> on that key. '
            "Lambda checks the service principal's access when you create the revision and rejects the request if "
            'access is missing.</p></div><div class="prev-next"></div>')


def guide(durable: str = DURABLE, web_code: str = WEB_CODE) -> dict[str, str]:
    return {f.GUIDE + "durable.html": '<div id="main-col-body"><h1 id="durable">Durable functions</h1>'
                                      '<p>Durable functions checkpoint.</p>'
                                      '<h2 id="durable-execution-resources">Referencing durable executions</h2>'
                                      f'{durable}<p>Grant <code>lambda:GetDurableExecution</code> on it.</p>'
                                      '</div><div class="prev-next"></div>',
            f.GUIDE + "web-functions-code-s3.html": web_code}


def page(*paragraphs: str) -> str:
    return (f'<div id="main-col-body"><h1>Adding layers</h1><p>You can add layers.</p>{"".join(paragraphs)}'
            f'<h2>Finding layer information</h2></div><div class="prev-next"></div>')


def runtimes(actions: tuple[str, ...] = (ALIAS, VERSION), requests: tuple[str, ...] = (ON_ALIAS, ON_VERSION)) -> str:
    return ('<div id="main-col-body"><h1>Permissions and access control</h1><p>Runtimes are shared.</p>'
            '<h2 id="cmr-permissions-how">How access to customer-managed runtimes works</h2>'
            '<p>To configure a Lambda Event Function to use a customer-managed runtime, the caller needs permission '
            'for one of the following IAM actions:</p>'
            f'<div class="itemizedlist"><ul class="itemizedlist">{"".join(actions)}</ul></div>'
            "<p>These actions don't correspond to API operations. Instead, Lambda checks them when a principal makes "
            'one of the following requests:</p>'
            f'<div class="itemizedlist"><ul class="itemizedlist">{"".join(requests)}</ul></div>'
            '<p>How Lambda checks these actions depends on whether the function and the runtime are in the same '
            'account:</p>'
            f'<div class="itemizedlist"><ul class="itemizedlist">{ACCOUNTS}</ul></div>'
            '<h2 id="cmr-permissions-sharing">Sharing a customer-managed runtime</h2>'
            '<ul><li><p><code>lambda:GetRuntime</code> \u2013 Lets the caller read a runtime.</p></li></ul>'
            '</div><div class="prev-next"></div>')


def test_the_sentence_asking_for_permission_to_call_an_api_is_read_with_its_action_and_resource():
    built = f.build(page(ASKS), runtimes(), policies(), guide())
    assert built["apiPermissions"][0] == {
        "paragraph": "Make sure that you have permission to call the GetLayerVersion API on the layer version. For "
                     "Event Functions in your AWS account, you must have this permission in your user policy. To use "
                     "a layer in another account, the owner of that account must grant your account permission in a "
                     "resource-based policy.",
        "sentence": "Make sure that you have permission to call the GetLayerVersion API on the layer version.",
        "action": "lambda:GetLayerVersion", "on": "layer version"}


def test_each_runtime_action_is_read_with_its_resource_and_the_requests_naming_it():
    built = f.build(page(ASKS), runtimes(), policies(), guide())
    assert built["apiPermissions"][1:] == [
        {"paragraph": "lambda:AssociateRuntimeAlias \u2013 Lets the caller configure a function to use a runtime "
                      "alias. The resource is the alias ARN.",
         "sentence": "CreateFunction or UpdateFunctionConfiguration, with a runtime alias in the function's runtime "
                     "configuration",
         "action": "lambda:AssociateRuntimeAlias", "on": "alias",
         "operations": ["CreateFunction", "UpdateFunctionConfiguration"]},
        {"paragraph": "lambda:AssociateRuntimeVersion \u2013 Lets the caller set a function to a specific runtime "
                      "version by using the Manual runtime update mode. The resource is the runtime version ARN.",
         "sentence": "PutRuntimeManagementConfig, to set a function to a specific runtime version",
         "action": "lambda:AssociateRuntimeVersion", "on": "runtime version",
         "operations": ["PutRuntimeManagementConfig"]}]


def test_an_item_whose_tag_changed_is_still_read():
    changed = runtimes(actions=(ALIAS, VERSION.replace('<li class="listitem">', '<li class="listitem" id="v">')))
    assert (f.build(page(ASKS), changed, policies(), guide())["apiPermissions"]
            == f.build(page(ASKS), runtimes(), policies(), guide())["apiPermissions"])


def test_a_page_whose_layout_or_wording_changed_is_refused():
    with pytest.raises(ValueError, match="asks for permission to call no API"):
        f.build(page("<p>Layers are versioned.</p>"), runtimes(), policies(), guide())
    # A sentence asking for an API AWS rewords is refused rather than dropping its action.
    with pytest.raises(ValueError, match="in no wording it used"):
        f.build(page(ASKS.replace("Make sure that you have", "You need")), runtimes(), policies(), guide())


@pytest.mark.parametrize("changed, message", [
    (runtimes().replace('id="cmr-permissions-how"', 'id="cmr-access"'), "no section on how access"),
    (runtimes(actions=(ALIAS, VERSION.replace("The resource is the", "It acts on the"))),
     "whose resource it gives in no wording"),
    (runtimes(requests=(ON_ALIAS, ON_VERSION.replace("</code>, to", "</code> to"))), "a request it checks"),
    (runtimes(requests=(ON_ALIAS,)), "on no request naming"),
    # A request naming no action's resource fails the build, beside requests that still pair with each action.
    (runtimes(requests=(ON_ALIAS, ON_VERSION.replace("runtime version", "runtime"))), "resources of no action"),
    (runtimes(requests=(ON_ALIAS, ON_VERSION, ON_VERSION.replace("PutRuntimeManagementConfig", "DeleteFunction")
                        .replace("to set a function to a specific runtime version", "to delete a function"))),
     "resources of no action"),
    (runtimes(requests=(ON_ALIAS, ON_VERSION.replace("runtime version", "runtime version alias"))),
     "names the resources of"),
    (runtimes().replace("</li></ul></div><p>How", "</ul></div><p>How"), "an item it does not close"),
    (runtimes().replace("checks them when a principal makes", "checks them on"), "no actions or no requests"),
])
def test_a_runtimes_page_whose_layout_or_wording_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(page(ASKS), changed, policies(), guide())


def fetched(asks: str = ASKS, runtimes_page: str | None = None, policies_page: str | None = None,
            durable: str = DURABLE) -> dict[str, str]:
    """The pages `fetch_all` gives by URL, as the shared verifier passes them to `stale`."""
    pages = {f.PAGE: page(asks), f.RUNTIMES_PAGE: runtimes_page or runtimes(),
             f.POLICIES_PAGE: policies_page or policies(), **guide(durable),
             f.TOC_PAGE: json.dumps({"contents": [{"href": "durable.html"}, {"href": "web-functions-code-s3.html"}]})}
    return f.fetch_all(fetch=pages.__getitem__)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(page(ASKS), runtimes(), policies(), guide())
    assert not f.stale(vendored, fetched())
    assert f.stale(vendored, fetched(asks=ASKS.replace("on the\n layer version", "on the\n layer")))
    renamed = ON_VERSION.replace("PutRuntimeManagementConfig", "PutRuntimeVersionConfig")
    assert f.stale(vendored, fetched(runtimes_page=runtimes(requests=(ON_ALIAS, renamed))))
    assert f.stale(vendored, fetched(policies_page=policies(rows=(INVOKE.replace("Function alias", "Function"),))))
    assert f.stale(vendored, fetched(durable=DURABLE.replace("Stop", "Halt")))


def test_verify_reads_every_page(tmp_path, monkeypatch, capsys):
    pages = {f.PAGE: page(ASKS), f.RUNTIMES_PAGE: runtimes(), f.POLICIES_PAGE: policies(), **guide(),
             f.TOC_PAGE: json.dumps({"contents": [{"href": "durable.html"}, {"href": "web-functions-code-s3.html"}]})}
    output = tmp_path / "lambda-permissions.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=pages.__getitem__) == 0
    assert f.main(["--verify"], fetch=pages.__getitem__) == 0
    pages[f.RUNTIMES_PAGE] = runtimes(requests=(ON_ALIAS, ON_VERSION.replace("PutRuntimeManagementConfig",
                                                                             "PutRuntimeVersionConfig")))
    assert f.main(["--verify"], fetch=pages.__getitem__) == 1
    assert "no longer matches the AWS Lambda Developer Guide" in capsys.readouterr().err

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the AWS Lambda Developer Guide" in capsys.readouterr().err


def test_each_row_of_the_table_is_read_with_its_operations_the_permissions_it_names_and_resources():
    # The table names a permission for Invoke alone (lambda:InvokeFunction), and the page lists operations whose
    # permission is not their name (GetLayerVersionByArn is lambda:GetLayerVersion), so an operation the row names no
    # permission for is vendored without one.
    built = f.build(page(ASKS), runtimes(), policies(), guide())
    assert built["qualifiedResources"] == [
        {"row": "AddPermission Invoke (Permission: lambda:InvokeFunction) Function version Function alias N/A",
         "operations": [{"operation": "AddPermission"}, {"operation": "Invoke", "action": "lambda:InvokeFunction"}],
         "resources": ["Function version", "Function alias"]},
        {"row": "UpdateFunctionConfiguration N/A lambda:CodeSigningConfigArn",
         "operations": [{"operation": "UpdateFunctionConfiguration"}], "resources": []}]


def test_the_vendored_table_gives_an_operation_a_permission_only_where_its_row_names_one():
    vendored = json.loads(f.OUTPUT.read_text())
    for row in vendored["qualifiedResources"]:
        for listed in row["operations"]:
            named = f"{listed['operation']} (Permission: {listed['action']})" if "action" in listed else None
            assert (named in row["row"]) if named else f"{listed['operation']} (Permission:" not in row["row"], listed


def test_the_paragraph_naming_the_members_a_request_gives_a_version_or_alias_in_is_read_with_them():
    assert f.build(page(ASKS), runtimes(), policies(), guide())["qualifiedBy"] == {
        "paragraph": "When making Lambda API calls, users can specify a version or alias by passing a version ARN or "
                     "alias ARN in the GetFunction FunctionName parameter, or by setting a value in the GetFunction "
                     "Qualifier parameter.",
        "named": "FunctionName", "qualifier": "Qualifier"}


@pytest.mark.parametrize("changed, message", [
    (policies().replace("<th>Condition</th>", "<th>Conditions</th>"), "tables headed"),
    (policies().replace(REFERENCING, ""), "in 0 times"),
    (policies().replace(REFERENCING, REFERENCING * 2), "in 2 times"),
    (policies().replace("or by setting", "and by setting"), "in 0 times"),
    (policies(rows=()), "a table of no rows"),
    (policies(rows=(INVOKE.replace("<p>N/A</p>\n </td>\n ", ""),)), "a row of 2 cells"),
    (policies(rows=(INVOKE.replace("(<b>Permission:", "(<b>Requires:"),)), "in no wording it used"),
    (policies(rows=(INVOKE.replace("Function alias", "Alias"),)), "in no wording it used"),
    (policies(rows=(INVOKE.replace("<p>Function alias</p>", "Function alias"),)), "text outside its paragraphs"),
])
def test_a_policies_page_whose_layout_or_wording_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(page(ASKS), runtimes(), changed, guide())


def test_every_paragraph_naming_an_action_is_vendored_with_its_section_and_the_list_it_leads_into():
    statements = f.build(page(ASKS), runtimes(), policies(), guide())["statements"]
    listed = ["lambda:ListDurableExecutionsByFunction", "lambda:StopDurableExecutionsByFunction",
              "lambda:ListDurableExecutionJobs"]
    assert [(entry["section"], entry["actions"], len(entry.get("items", []))) for entry in statements] == [
        ("durable-execution-resources", listed, 2), ("durable-execution-resources", ["lambda:GetDurableExecution"], 0)]
    assert statements[0]["page"] == f.GUIDE + "durable.html"
    assert statements[0]["title"] == "Referencing durable executions"


def test_the_actions_authorized_against_the_request_s_function_are_read_with_their_rules():
    assert f.build(page(ASKS), runtimes(), policies(), guide())["requestFunctionArn"] == [{
        "page": f.GUIDE + "durable.html",
        "text": "Lambda authorizes the lambda:ListDurableExecutionsByFunction, lambda:StopDurableExecutionsByFunction, "
                "and lambda:ListDurableExecutionJobs actions against the function ARN from the request, not a durable "
                "execution ARN. The following rules apply to ARN matching:",
        "actions": ["lambda:ListDurableExecutionsByFunction", "lambda:StopDurableExecutionsByFunction",
                    "lambda:ListDurableExecutionJobs"],
        "rules": ["A policy that grants the unqualified function ARN matches only requests that use the unqualified "
                  "function name.",
                  "A policy that grants a qualified ARN matches only requests that use a qualified function name."]}]


@pytest.mark.parametrize("changed, message", [
    (DURABLE.replace("against the function ARN", "on the function ARN"), "which actions Lambda authorizes"),
    (DURABLE.replace(", and ", ", plus "), "in a wording it did not use"),
    (DURABLE.split("<div")[0].replace(":</p>", ".</p>"), "in a wording it did not use"),
    ("", "which actions Lambda authorizes"),
])
def test_a_guide_whose_request_function_statement_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(page(ASKS), runtimes(), policies(), guide(changed))


def test_what_lambda_must_be_granted_on_a_revisions_code_is_read_with_its_principal_and_actions():
    built = f.build(page(ASKS), runtimes(), policies(), guide())

    assert built["webFunctionCode"] == {
        "page": f.GUIDE + "web-functions-code-s3.html",
        "sentence": "The bucket policy must grant the Lambda service principal (lambda.amazonaws.com) s3:GetObject and "
                    "s3:GetObjectVersion permissions.",
        "checked": f.WEB_CODE_CHECKED, "principal": "lambda.amazonaws.com",
        "actions": ["s3:GetObject", "s3:GetObjectVersion"]}
    assert f.GUIDE + "durable.html" in [statement["page"] for statement in built["corpus"]["statements"]]


@pytest.mark.parametrize("said, reworded", [
    ("The bucket policy must grant", "The bucket policy should grant"),
    ('<code class="code">s3:GetObject</code> and', "s3:GetObject and"),
    ("Lambda checks the service principal's access when you create the revision",
     "Lambda checks the access when you create the revision"),
])
def test_a_guide_saying_what_lambda_must_be_granted_on_code_otherwise_is_refused(said, reworded):
    assert said in WEB_CODE
    with pytest.raises(ValueError):
        f.build(page(ASKS), runtimes(), policies(), guide(web_code=WEB_CODE.replace(said, reworded)))
