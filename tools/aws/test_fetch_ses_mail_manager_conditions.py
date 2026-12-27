#!/usr/bin/env python3
"""Tests for fetch_ses_mail_manager_conditions.py, on pages in the markup of SES's developer guide and table of
contents, the Service Reference and the Mail Manager API reference."""
from __future__ import annotations

import json

import pytest

import fetch_ses_mail_manager_conditions as f

PARAGRAPH = ("The principal that creates the ingress endpoint needs <code class=\"code\">ses:CreateIngressPoint</code> "
             "permission for the ingress point resource. You can restrict the selected type, traffic policy, and rule "
             "set with the <code class=\"code\">ses:MailManagerIngressPointType</code>, <code class=\"code\">"
             "ses:MailManagerTrafficPolicyArn</code>, and <code class=\"code\">ses:MailManagerRuleSetArn</code> "
             "condition keys.")
RULE_SET_ARN = "arn:${Partition}:ses:${Region}:${Account}:mailmanager-rule-set/${RuleSetId}"
POLICY_ARN = "arn:${Partition}:ses:${Region}:${Account}:mailmanager-traffic-policy/${TrafficPolicyId}"
CONDITION = {"ses:MailManagerIngressPointType": "OPEN",
             "ses:MailManagerTrafficPolicyArn": "arn:aws:ses:us-east-1:123456789012:mailmanager-traffic-policy/tp-1",
             "ses:MailManagerRuleSetArn": "arn:aws:ses:us-east-1:123456789012:mailmanager-rule-set/rs-1"}


def policy(condition: dict = CONDITION, action: str = "ses:CreateIngressPoint") -> str:
    statement = {"Effect": "Allow", "Action": action, "Resource": "*", "Condition": {"StringEquals": condition}}
    # The guide marks a value to replace inside its example policies.
    return ('<pre class="programlisting"><code class="json">'
            + json.dumps({"Version": "2012-10-17", "Statement": [statement]}).replace(
                "123456789012", '<code class="replaceable">123456789012</code>')
            + "</code></pre>")


def ingress(paragraph: str = PARAGRAPH, example: str | None = None) -> str:
    return f"<html><p>{paragraph}</p>{policy() if example is None else example}</html>"


CONTENTS = json.dumps({"contents": [
    {"title": "Sending", "href": "send-email.html"},
    {"title": "Receiving and routing email", "href": "eb.html", "contents": [
        {"title": "Ingress endpoints", "href": "eb-ingress.html"}, {"title": "Policies", "href": "eb-policies.html"}]}]})


def reference(formats: dict | None = None) -> str:
    def operation(name: str, client: str = "mailmanager") -> dict:
        return {"Name": name, "AuthorizedActions": [{"Name": name, "Service": "ses"}],
                "SDK": [{"Name": client, "Method": name.lower(), "Package": "Boto3"}]}

    resources = formats or {"mailmanager-rule-set": RULE_SET_ARN, "mailmanager-traffic-policy": POLICY_ARN}
    return json.dumps({
        "Name": "ses",
        "Actions": [
            {"Name": "CreateIngressPoint", "Resources": [{"Name": "mailmanager-ingress-point"}],
             "ActionConditionKeys": ["ses:MailManagerRuleSetArn", "ses:MailManagerTrafficPolicyArn"]},
            {"Name": "UpdateIngressPoint", "Resources": [{"Name": "mailmanager-ingress-point"}],
             "ActionConditionKeys": ["ses:MailManagerRuleSetArn", "ses:MailManagerTrafficPolicyArn"]},
            {"Name": "GetIngressPoint", "Resources": [{"Name": "mailmanager-ingress-point"}]},
            {"Name": "SendEmail", "ActionConditionKeys": ["ses:FromAddress"]}],
        "Resources": [{"Name": "mailmanager-ingress-point", "ConditionKeys": ["ses:MailManagerIngressPointType"],
                       "ARNFormats": ["arn:${Partition}:ses:${Region}:${Account}:mailmanager-ingress-point/"
                                      "${IngressPointId}"]},
                      *({"Name": name, "ARNFormats": [arn]} for name, arn in resources.items())],
        "ConditionKeys": [{"Name": "ses:MailManagerIngressPointType", "Types": ["String"]},
                          {"Name": "ses:MailManagerRuleSetArn", "Types": ["ARN"]},
                          {"Name": "ses:MailManagerTrafficPolicyArn", "Types": ["ARN"]},
                          {"Name": "ses:FromAddress", "Types": ["String"]}],
        "Operations": [operation("CreateIngressPoint"), operation("UpdateIngressPoint"), operation("GetIngressPoint"),
                       operation("SendEmail", "sesv2")]})


def parameter(operation: str, name: str, said: str, values: str | None = None) -> str:
    valid = f'<p>Valid Values: <code class="code">{values}</code> </p>' if values else ""
    return (f'<dt id="sesmailmanager-{operation}-request-{name}"><span class="term"> <b> <a href="#">{name}</a> </b>'
            f"</span></dt> <dd> <p>{said}</p> <p>Type: String</p> {valid}<p>Required: Yes</p> </dd>")


RULE_SET = "The identifier of an existing rule set that you attach to an ingress endpoint resource."
TRAFFIC_POLICY = "The identifier of an existing traffic policy that you attach to an ingress endpoint resource."
CREATE = (parameter("CreateIngressPoint", "IngressPointName", "A user friendly name for an ingress endpoint resource.")
          + parameter("CreateIngressPoint", "Type", "The type of the ingress endpoint to create.", "OPEN | AUTH | MTLS")
          + parameter("CreateIngressPoint", "RuleSetId", RULE_SET)
          + parameter("CreateIngressPoint", "TrafficPolicyId", TRAFFIC_POLICY))
UPDATE = (parameter("UpdateIngressPoint", "IngressPointId", "The identifier for the ingress endpoint you want to update.")
          + parameter("UpdateIngressPoint", "RuleSetId", RULE_SET)
          + parameter("UpdateIngressPoint", "TrafficPolicyId", TRAFFIC_POLICY))
GET = parameter("GetIngressPoint", "IngressPointId", "The identifier of an ingress endpoint.")


def pages(**changed) -> dict[str, str]:
    read = {f.CONTENTS: CONTENTS, f.REFERENCE: reference(), f.GUIDE + "eb.html": "<p>Receiving and routing.</p>",
            f.GUIDE + "eb-ingress.html": ingress(), f.GUIDE + "eb-policies.html": "<p>Permission policies.</p>",
            f.API.format("CreateIngressPoint"): CREATE, f.API.format("UpdateIngressPoint"): UPDATE,
            f.API.format("GetIngressPoint"): GET}
    for name, page in changed.items():
        read[{"contents": f.CONTENTS, "reference": f.REFERENCE, "ingress": f.GUIDE + "eb-ingress.html",
              "create": f.API.format("CreateIngressPoint")}[name]] = page
    return read


def built(**changed) -> list[dict]:
    return f.build(pages(**changed).__getitem__)["keys"]


def test_each_key_the_guide_pairs_with_words_is_read_from_the_member_of_those_words():
    keys = {entry["key"]: entry for entry in built()}
    assert sorted(keys) == ["ses:MailManagerIngressPointType", "ses:MailManagerRuleSetArn",
                            "ses:MailManagerTrafficPolicyArn"]
    assert keys["ses:MailManagerIngressPointType"] == {
        "key": "ses:MailManagerIngressPointType", "words": "selected type", "operations": ["CreateIngressPoint"],
        "member": "Type", "paragraph": f.text(PARAGRAPH), "page": f.GUIDE + "eb-ingress.html", "example": "OPEN",
        "memberSentences": {"CreateIngressPoint": "The type of the ingress endpoint to create."}}
    assert keys["ses:MailManagerTrafficPolicyArn"] == {
        "key": "ses:MailManagerTrafficPolicyArn", "words": "traffic policy",
        "operations": ["CreateIngressPoint", "UpdateIngressPoint"], "member": "TrafficPolicyId",
        "paragraph": f.text(PARAGRAPH), "page": f.GUIDE + "eb-ingress.html",
        "example": CONDITION["ses:MailManagerTrafficPolicyArn"],
        "memberSentences": {"CreateIngressPoint": TRAFFIC_POLICY, "UpdateIngressPoint": TRAFFIC_POLICY},
        "type": "mailmanager-traffic-policy", "arn": POLICY_ARN}
    assert keys["ses:MailManagerRuleSetArn"]["member"] == "RuleSetId"
    assert keys["ses:MailManagerRuleSetArn"]["type"] == "mailmanager-rule-set"


def test_the_pages_read_are_the_sections_and_those_of_the_operations_taking_a_paired_key():
    read = pages()
    fetched = f.read_all(read.__getitem__)
    assert set(fetched) == set(read)
    assert f.API.format("SendEmail") not in fetched


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="lists no eb.html"):
        built(contents=json.dumps({"contents": []}))
    with pytest.raises(ValueError, match="not one key to each"):
        built(ingress=ingress(PARAGRAPH.replace("selected type, ", "")))
    with pytest.raises(ValueError, match="gives ses:MailManagerRuleSetArn no value"):
        built(ingress=ingress(example=policy({key: value for key, value in CONDITION.items()
                                              if key != "ses:MailManagerRuleSetArn"})))
    with pytest.raises(ValueError, match="which Type does not take"):
        built(ingress=ingress(example=policy({**CONDITION, "ses:MailManagerIngressPointType": "CLOSED"})))
    with pytest.raises(ValueError, match="no ARN of mailmanager-rule-set"):
        built(ingress=ingress(example=policy({**CONDITION, "ses:MailManagerRuleSetArn": "rs-1"})))
    with pytest.raises(ValueError, match="gives no member of ses:MailManagerTrafficPolicyArn's 'traffic policy'"):
        built(create=CREATE.replace(TRAFFIC_POLICY, "The policy the endpoint filters with."))
    with pytest.raises(ValueError, match="2 resource types whose ARN ends in /\\$\\{RuleSetId}"):
        built(reference=reference({"mailmanager-rule-set": RULE_SET_ARN, "mailmanager-traffic-policy": POLICY_ARN,
                                   "other-rule-set": RULE_SET_ARN.replace("mailmanager-rule-set", "other")}))
    with pytest.raises(ValueError, match="pairs what an operation's permission restricts"):
        built(ingress="<p>The principal needs no keys.</p>")


def test_the_file_is_stale_when_the_pages_say_something_else():
    read = pages()
    vendored = f.build(read.__getitem__)
    assert not f.stale(vendored, CONTENTS, reference(), read.__getitem__)
    changed = {**read, f.API.format("UpdateIngressPoint"): UPDATE.replace(RULE_SET, "The rule set to use.")}
    assert f.stale(vendored, CONTENTS, reference(), changed.__getitem__)
