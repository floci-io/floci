"""The Airflow roles of an MWAA environment's policies are copied from the user guide, with drift refused."""
import json

import pytest

import fetch_mwaa_airflow_roles as f

SENTENCE = ("Specify the Admin, Op, User, Viewer or the Public role in {airflow-role} to customize your level of access "
            "for the web token.")
ONE_OR_MORE = ("Amazon MWAA manages access to your environment by mapping your IAM principals to one or more of Apache "
               "Airflow's default roles.")
REMOVED = ("Any of the 5 default roles (such as Admin) not authorized by IAM which are added using the Apache Airflow UI "
           "will be removed on next user log-in.")
ARN = "arn:aws:airflow:us-east-1:111122223333:role/{your-environment-name}/{airflow-role}"


def policy_page(sentence=SENTENCE, action="airflow:CreateWebLoginToken", resource=ARN):
    policy = json.dumps({"Version": "2012-10-17", "Statement": [
        {"Effect": "Allow", "Action": action, "Resource": [resource]}]}, indent=4)
    marked = sentence.replace("{airflow-role}", '<code class="code"><span>{</span>airflow-role}</code>')
    return (f"<p>A user may need access to the UI. {marked} Read more in the Airflow guide.</p>"
            f'<pre class="programlisting"><code class="json">{policy}</code></pre>'
            '<p>Another policy.</p><pre><code>{"Statement": []}</code></pre>')


def mapping_page(mapped=ONE_OR_MORE, removed=REMOVED):
    return f"<h2>Overview</h2><p>{mapped}</p><p><b>Note</b> {removed}</p>"


def test_copies_the_roles_with_the_policy_after_them_and_the_sentences_on_having_one_or_more():
    built = f.build(policy_page(), policy_page(action=["airflow:InvokeRestApi", "airflow:CreateWebLoginToken"]),
                    mapping_page())
    assert built["entries"] == [
        {"page": page, "sentence": SENTENCE, "placeholder": "{airflow-role}",
         "values": ["Admin", "Op", "User", "Viewer", "Public"], "actions": actions, "resource": ARN}
        for page, actions in zip(f.POLICY_PAGES, (["airflow:CreateWebLoginToken"],
                                                  ["airflow:CreateWebLoginToken", "airflow:InvokeRestApi"]))]
    assert (built["oneOrMore"], built["removed"]) == (ONE_OR_MORE, REMOVED)


@pytest.mark.parametrize("pages, refusal", [
    ((policy_page("Choose a role."), policy_page(), mapping_page()), "no longer gives the roles of a policy"),
    ((policy_page(resource="*"), policy_page(), mapping_page()), "no longer follows its sentence"),
    ((policy_page(), policy_page(), mapping_page(mapped="A principal has a role.")), "no longer says a principal"),
    ((policy_page(), policy_page(), mapping_page(removed="Roles stay.")), "no longer says a principal"),
    ((policy_page(SENTENCE.replace("Op, ", "")), policy_page(), mapping_page()), "counts 5 default roles"),
])
def test_a_changed_page_is_refused(pages, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(*pages)


def test_drift_is_detected_and_the_date_changes_nothing():
    pages = (policy_page(), policy_page(), mapping_page())
    original = f.build(*pages)
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, *pages)
    assert f.stale(original, policy_page(SENTENCE.replace("Op", "Operator")), *pages[1:])
