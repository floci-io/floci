"""Tests for fetch_mwaa_airflow_access.py, on pages in the layout of the MWAA user guide's."""
import json

import pytest

import fetch_mwaa_airflow_access as f

ROWS = (("airflow:ResourceType", "String", "The type. Supported values: <code>DAG</code>,\n <code>AssetAlias</code>."),
        ("airflow:DagAccessEntity", "String", "Only applies when <code>airflow:ResourceType</code> is <code>DAG</code>. "
         "Supported values for Apache Airflow 3.3.1: <code>RUN</code>, <code>XCOM</code>. These may change."),
        ("airflow:TeamNames", "ArrayOfString", "The groups. Use <code>ForAnyValue:StringEquals</code> on this key."))
OPTIONAL = ("Optional elements, such as <code>ResourceId</code>, <code>DagAccessEntity</code>, and <code>TeamNames"
            "</code>, appear only when the check includes them.")


def table(rows=ROWS, action="airflow:AccessAirflowResource"):
    body = "".join("<tr>" + "".join(f'<td tabindex="-1">{cell}</td>' for cell in row) + "</tr>" for row in rows)
    return (f'<table id="d0e1"><caption>Supported condition keys for <code class="code">{action}</code></caption>'
            f"<thead><tr><th>Condition key</th></tr></thead>{body}</table>")


def example(record):
    shown = json.dumps(record, indent=1).replace("{", "<span>{</span>").replace("my-env", "<code>my-env</code>")
    return f'<pre class="programlisting"><div>Copy</div><!--DEBUG: cli (json)--><code class="json ">{shown}</code></pre>'


def records(action="airflow:AccessAirflowResource", optional=OPTIONAL, allowed=None):
    members = {"Name": "my-env", "ResourceType": "DAG", "TeamNames": ["data"]}
    message = f"User: arn is not authorized to perform: {action} on resource: arn because no policy allows it"
    return ("<pre><code>{ ($.eventName = \"CheckAuthorization\") }</code></pre>"
            + example({"eventName": "CheckAuthorization", "requestParameters": allowed or {**members, "ResourceId": "d"},
                       "responseElements": {"Decision": "ALLOW"}})
            + example({"eventName": "CheckAuthorization", "errorCode": "AccessDenied", "requestParameters": members,
                       "responseElements": {"message": message}})
            + example({"eventName": "CreateEnvironment", "errorCode": "AccessDenied", "requestParameters": {"Tags": ""},
                       "responseElements": None}) + f"<p>{optional}</p>")


def test_copies_the_check_and_the_values_of_each_key():
    built = f.build(table(), records())
    assert {field: built[field] for field in ("operation", "action", "parameters", "lists", "optional")} == {
        "operation": "CheckAuthorization", "action": "airflow:AccessAirflowResource",
        "parameters": ["Name", "ResourceType", "TeamNames", "ResourceId", "DagAccessEntity"], "lists": ["TeamNames"],
        "optional": ["ResourceId", "DagAccessEntity", "TeamNames"]}
    assert [(key["key"], key["type"], key.get("values")) for key in built["keys"]] == [
        ("airflow:ResourceType", "String", ["DAG", "AssetAlias"]),
        ("airflow:DagAccessEntity", "String", ["RUN", "XCOM"]), ("airflow:TeamNames", "ArrayOfString", None)]


@pytest.mark.parametrize("page, shown, refusal", [
    ("<p>None.</p>", records(), "has 0 tables"),
    (table(rows=[ROWS[0][:2]]), records(), "a condition key 2 cells"),
    (table(rows=ROWS[2:]), records(), "no condition key the values"),
    (table(action="airflow:Other"), records(), "gives the condition keys of airflow:Other"),
    (table(rows=(*ROWS, ("airflow:New", "String", "New."))), records(), "no member for airflow:New"),
    (table(), "<pre><code>{}</code></pre>", "shows 0 operations"),
    (table(), records(optional="Elements vary."), "what a check may leave out"),
])
def test_a_changed_page_is_refused(page, shown, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(page, shown)


def test_drift_is_detected_and_the_date_changes_nothing():
    vendored = f.build(table(), records())
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, table(), records())
    assert f.stale(vendored, table(rows=ROWS[:2]), records())
    assert f.stale(vendored, table(), records(allowed={"Name": "my-env", "Method": "GET"}))
