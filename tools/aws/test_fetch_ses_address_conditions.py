#!/usr/bin/env python3
"""Tests for fetch_ses_address_conditions.py, on pages in the markup of SES's developer guide and API references, a
guide page in the shape of AWS's data perimeter examples, an issue in the shape of the published measurement, and a
capture in the shape of AWS's evaluation suite's wire captures."""
from __future__ import annotations

import base64
import json

import pytest

import fetch_ses_address_conditions as f

V1 = "https://docs.aws.amazon.com/ses/latest/APIReference/API_{}.html"
V2 = "https://docs.aws.amazon.com/ses/latest/APIReference-V2/API_{}.html"
ROW = ('<tr><td tabindex="-1"><p><code class="code">{key}</code></p></td><td tabindex="-1"><p>{said}</p></td>'
       '<td tabindex="-1"><p>{apis}</p></td></tr>')
ROWS = [("ses:Recipients", 'Restricts the recipient addresses, which include the To:, "CC", and "BCC" addresses.',
         "SendEmail, SendRawEmail"),
        ("ses:FromAddress", 'Restricts the "From" address.', "SendEmail, SendRawEmail, SendBounce"),
        ("ses:FromDisplayName", 'Restricts the "From" address that is used as the display name.',
         "SendEmail, SendRawEmail"),
        ("ses:FeedbackAddress", 'Restricts the "Return-Path" address, which is the address where bounces and\n '
         "complaints can be sent to you by email feedback forwarding.", "SendEmail, SendRawEmail"),
        ("ses:MultiRegionEndpointId", "Allows you to control what endpoint ID is used when sending email",
         "SendEmail, SendBulkEmail")]
AUTHORIZATION = ("This parameter is used only for sending authorization. It is the ARN of the identity that is associated "
                 "with the sending authorization policy that permits you to use the email address specified in the {} "
                 "parameter.")
V2_MEMBERS = {"Destination": ("An object that contains the recipients of the email message.", "Destination"),
              "FeedbackForwardingEmailAddress": ("The address that you want bounce and complaint notifications to be "
                                                 "sent to.", None),
              "FeedbackForwardingEmailAddressIdentityArn": (AUTHORIZATION.format("FeedbackForwardingEmailAddress"),
                                                            None),
              "FromEmailAddress": ('The email address to use as the "From" address for the email. The address that '
                                   "you specify has to be verified.", None),
              "FromEmailAddressIdentityArn": (AUTHORIZATION.format("FromEmailAddress"), None),
              "ReplyToAddresses": ('The "Reply-to" email addresses for the message.', None)}
DESTINATION = {"BccAddresses": 'An array that contains the email addresses of the "BCC" (blind carbon copy) recipients '
                               "for the email.",
               "CcAddresses": 'An array that contains the email addresses of the "CC" (carbon copy) recipients for the '
                              "email.",
               "ToAddresses": 'An array that contains the email addresses of the "To" recipients for the email.'}
V1_MEMBERS = {"BounceSender": 'The address to use in the "From" header of the bounce message. This must be an identity '
                              "that you have verified with Amazon SES.",
              "BounceSenderArn": AUTHORIZATION.format("BounceSender"),
              "OriginalMessageId": "The message ID of the message to be bounced."}
POLICY = {"Version": "2012-10-17", "Statement": [
    {"Effect": "Allow", "Action": "ses:SendEmail",
     "Resource": ["arn:aws:ses:us-east-1:111122223333:identity/*",
                  "arn:aws:ses:us-east-1:111122223333:configuration-set/default-example_com"],
     "Condition": {"StringEquals": {"ses:ApiVersion": "2"}, "StringLike": {"ses:FromAddress": "*@example.com"}}}]}
CODE = '''import os

import boto3

ses = boto3.client("sesv2", region_name=os.environ["AWS_REGION"])
FROM_ADDRESS = os.environ["SES_FROM_ADDRESS"]


def send_email(to_address):
    return ses.send_email(FromEmailAddress=FROM_ADDRESS, Destination={"ToAddresses": [to_address]})
'''
CONDITIONS = ('<p>This policy grants <code class="code">ses:SendEmail</code> under the following conditions:</p>'
              '<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p>The request uses the SES API '
              'v2. This is the\n <code class="code">ses:ApiVersion</code> condition.</p></li><li class="listitem"><p>'
              'The From address is at your domain. This is the <code class="code">ses:FromAddress</code> condition.'
              "</p></li></ul></div>")
DEFAULTED = ('<p>The function calls the <code class="code">SendEmail</code> operation of the SES API\n v2. This '
             'request omits <code class="code">ConfigurationSetName</code>, so SES uses the\n sending identity\'s '
             "default configuration set.</p><p>The policy lists the configuration set because SES checks permission "
             "for it on every send from your domain, even though your code doesn't name it.</p>")
APPLIED = ("<p>A default configuration set automatically applies its rules to all messages that you send from the\n "
           "email identity associated with that configuration set. You can apply default configuration sets to both "
           "email address and domain identities.</p>")
INCLUDED = ('<p>The execution role must trust the SES service principal and allow '
            '<code class="code">ses:SendEmail</code> and <code class="code">ses:SendRawEmail</code> for the\n '
            "sending identity. Include the configuration-set resource when the sending identity uses a default "
            "configuration set.</p>")
SAMPLE = ("# Amazon SES v2\n\n## Data perimeter controls\n\nIntro.\n\n## Email sending\n\n"
          "[SendEmail](https://docs.aws.amazon.com/ses/latest/APIReference-V2/API_SendEmail.html) allows you to "
          "specify an email address as the value for the `Destination` request parameter. Consider implementing "
          "`ses:Recipients` in an SCP to restrict who can receive email.\n")
SENDING = ('<p><b>If the <code class="code">Action</code> element only permits access to\n email-sending APIs (that '
           'is, <code class="code">ses:SendEmail</code> and/or\n <code class="code">ses:SendRawEmail</code>):</b></p>'
           '<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p>To allow the user to send from '
           'any identity in your AWS account, set\n <code class="code">Resource</code> to *</p></li><li '
           'class="listitem"><p>To restrict the identities that a user is allowed to send from, set\n <code '
           'class="code">Resource</code> to the ARNs of the identities that you are\n permitting the user to use.</p>'
           '</li></ul></div>')
RAW_FROM = {"in": "RawMessage.Data", "names": ["From"], "instances": "first"}
EMULATED = {"keys": [
    {"key": "ses:Recipients", "form": "addrSpec",
     "request": {"SendEmail": {"paths": ["Destination.ToAddresses"]}, "SendRawEmail": {
         "paths": ["Destinations"], "headers": {"in": "RawMessage.Data", "names": ["To", "Cc", "Bcc"],
                                                "instances": "every"}}}},
    {"key": "ses:FromAddress", "form": "addrSpec",
     "request": {"SendEmail": {"paths": ["Source"]}, "SendRawEmail": {"paths": ["Source"], "headers": RAW_FROM}}},
    {"key": "ses:FromDisplayName", "form": "displayName",
     "request": {"SendEmail": {"paths": ["Source"]}, "SendRawEmail": {"paths": ["Source"], "headers": RAW_FROM}}},
    {"key": "ses:FeedbackAddress", "form": "addrSpec",
     "request": {"SendEmail": {"paths": ["ReturnPath"]}, "SendRawEmail": {"paths": ["ReturnPath"]}}}]}


def structure(*members: str) -> dict:
    return {"type": "structure", "members": {member: {"shape": "String"} for member in members}}


MODELS = {"ses": {"operations": {"SendEmail": {"input": {"shape": "SendEmailRequest"}},
                                 "SendRawEmail": {"input": {"shape": "SendRawEmailRequest"}},
                                 "SendBounce": {"input": {"shape": "SendBounceRequest"}}},
                  "shapes": {"SendEmailRequest": structure("Source"), "SendRawEmailRequest": structure("Source"),
                             "SendBounceRequest": structure(*V1_MEMBERS)}},
          "sesv2": {"operations": {"SendEmail": {"input": {"shape": "SendEmailRequest"}},
                                   "GetEmailIdentity": {"input": {"shape": "GetEmailIdentityRequest"},
                                                        "output": {"shape": "GetEmailIdentityResponse"}}},
                    "shapes": {"SendEmailRequest": {"type": "structure", "members": {
                        **structure(*V2_MEMBERS, "ConfigurationSetName")["members"],
                        "Content": {"shape": "EmailContent"}}},
                               "EmailContent": {"type": "structure", "members": {"Raw": {"shape": "RawMessage"}}},
                               "RawMessage": {"type": "structure", "members": {"Data": {"shape": "RawMessageData"}}},
                               "RawMessageData": {"type": "blob"},
                               "GetEmailIdentityRequest": structure("EmailIdentity"),
                               "GetEmailIdentityResponse": structure("ConfigurationSetName")}}}


@pytest.fixture(autouse=True)
def emulated(tmp_path, monkeypatch):
    source = tmp_path / "ses-sending-conditions.json"
    source.write_text(json.dumps(EMULATED))
    monkeypatch.setattr(f, "EMULATOR_SOURCE", source)
    monkeypatch.setattr(f, "botocore_models", lambda: (MODELS, "botocore test"))


def page(content: str) -> str:
    return f'<html><div id="main-col-body">{content}<div id="js_error_message"></div></html>'


def access(rows: list[tuple] | None = None, sending: str = SENDING) -> str:
    cells = "".join(f"<th><p>{column}</p></th>" for column in ("Condition Key", "Description", "API"))
    body = "".join(ROW.format(key=key, said=said, apis=", ".join(f'<code class="code">{api}</code>'
                                                                 for api in apis.split(", ")))
                   for key, said, apis in (ROWS if rows is None else rows))
    return page(f'{sending}<table id="d0e1"><thead><tr>{cells}</tr></thead>{body}</table>')


def v2_member(prefix: str, name: str, said: str, linked: str | None) -> str:
    kind = f'Type: <a href="./API_{linked}.html">{linked}</a> object' if linked else "Type: String"
    return f'<dt id="{prefix}-{name}"><span>{name}</span></dt><dd><p>{said}</p><p>{kind}</p></dd>'


def send_email(members: dict | None = None) -> str:
    return "<html><dl>" + "".join(v2_member("SES-SendEmail-request", name, said, linked)
                                  for name, (said, linked) in (members or V2_MEMBERS).items()) + "</dl></html>"


def destination(members: dict | None = None) -> str:
    return "<html><dl>" + "".join(v2_member("SES-Type-Destination", name, said, None)
                                  for name, said in (members or DESTINATION).items()) + "</dl></html>"


def send_bounce(members: dict | None = None) -> str:
    listed = "".join(f'<dt><span class="term"><b>{name}</b></span></dt><dd><p>{said}</p><p>Type: String</p></dd>'
                     for name, said in (members or V1_MEMBERS).items())
    return (f'<html><h2 id="API_SendBounce_RequestParameters">Request Parameters</h2><dl>{listed}</dl>'
            f'<h2 id="API_SendBounce_ResponseElements">Response Elements</h2></html>')


def transactional(conditions: str = CONDITIONS, code: str = CODE, policy: dict | None = None,
                  defaulted: str = DEFAULTED) -> str:
    shown = json.dumps(policy or POLICY)
    return page(f'{defaulted}{conditions}<pre class="programlisting"><div class="code-btn-container"></div><!--DEBUG: cli (json)-->'
                f'<code class="json ">{shown}</code></pre><pre class="programlisting"><div class="code-btn-container">'
                f'</div><!--DEBUG: cli (python)--><code class="python ">{code}</code></pre>')


MEASURING = '''import boto3

def client(svc, key, secret="test"):
    return boto3.client(svc, aws_access_key_id=key, aws_secret_access_key=secret)

def send(policy, label, sender=good, to=(SIMULATOR,), v1=False, **more):
    key, secret = users[policy]
    try:
        if v1:
            client("ses", key, secret).send_email(Source=sender, Destination={"ToAddresses": list(to)}, Message=M)
        else:
            client("sesv2", key, secret).send_email(FromEmailAddress=sender, Destination={"ToAddresses": list(to)},
                                                   Content={"Simple": M}, **more)
    except Exception as e:
        print(e)

'''
# Each call of the measurement: its policy, its label, what the call adds to `send`, and the resource AWS refuses it
# on, None where it passes.
SENDS = [("FromAddress", "From noreply@", "", None),
         ("FromAddress", "From other@", ", sender=other", "identity/other@example.com"),
         ("Recipients", "To another address", ", to=(SIMULATOR, someone)", "identity/someone@example.com"),
         ("ApiVersion", "SES v1 SendEmail", ", v1=True", "identity/noreply@example.com")]


def issue(sends: list[tuple] | None = None) -> str:
    made = SENDS if sends is None else sends
    code = MEASURING + "".join(f'send("{policy}", "{label}"{given})\n' for policy, label, given, _ in made)
    lines = []
    for index, (policy, label, given, refused) in enumerate(made):
        answer = "400 MessageRejected: Email address is not verified."
        if refused is not None:
            answer = (f"403 {'AccessDenied' if 'v1=True' in given else 'AccessDeniedException'}: User "
                      f"'arn:aws:iam::111122223333:user/sender{index}' is not authorized to perform 'ses:SendEmail' "
                      f"on resource 'arn:aws:ses:eu-north-1:111122223333:{refused}'")
        lines.append(f"{policy:24} {label:44} : {answer}\n")
    return json.dumps({"body": f"### Reproduction steps\n\n```python\n{code}```\n\n### Expected behavior\n\nAs on "
                               f"AWS: a call that passes authorization answers `MessageRejected`.\n\nCaptured on AWS "
                               f"on 10 Dec 2026 (eu-north-1), the same calls by IAM users of one account:\n\n```\n"
                               f"{''.join(lines)}```\n"})


SENDER = "probe-rawhdr@example.com"
UNVERIFIED = "Email address is not verified. The following identities failed the check in region US-WEST-2: {}"
STEPS = [({"Destination": {"ToAddresses": ["success@simulator.amazonses.com"]}},
          "To: success@simulator.amazonses.com\r\nSubject: p", "Missing required header 'From'."),
         ({}, f"From: {SENDER}\r\nSubject: p", "Missing required header 'To'."),
         ({"Destination": {"ToAddresses": ["success@simulator.amazonses.com"]}},
          f"From: {SENDER}\r\nFrom: other@example.com\r\nSubject: p", "There can be only one From address."),
         ({}, f"From: {SENDER}\r\nTo: success@simulator.amazonses.com\r\nSubject: p", UNVERIFIED.format(SENDER)),
         ({"FromEmailAddress": "{{sender}}@example.com",
           "Destination": {"ToAddresses": ["success@simulator.amazonses.com"]}},
          f"From: {SENDER}\r\nSubject: p", UNVERIFIED.format("{{sender}}@example.com"))]
TASK = "SendEmail Raw content takes its sender and recipients from the MIME headers when the request omits them."


def capture(steps: list[tuple] | None = None) -> str:
    return json.dumps({"id": "sesv2-send-email-raw-message-header-resolution", "task": TASK, "steps": [
        {"index": index, "service": "sesv2", "operation": "SendEmail",
         "input": {"method": "POST", "path": "/v2/email/outbound-emails", "body": {
             **given, "Content": {"Raw": {"Data": base64.b64encode((message + "\r\n\r\nbody").encode()).decode()}}}},
         "output": {"status": 400, "body": {"message": answer}}}
        for index, (given, message, answer) in enumerate(STEPS if steps is None else steps, start=1)]})


def pages(**replaced) -> dict[str, str]:
    found = {f.ACCESS: access(), f.TRANSACTIONAL: transactional(), f.SAMPLES: SAMPLE, f.ISSUE: issue(),
             f.MANAGING: page(APPLIED), f.MAIL_MANAGER: page(INCLUDED), f.CAPTURE: capture(),
             V2.format("SendEmail"): send_email(), V2.format("Destination"): destination(),
             V1.format("SendBounce"): send_bounce()}
    found.update(replaced)
    return found


def build(read: dict[str, str]) -> dict:
    return f.build(read.__getitem__, MODELS, "botocore test")


def test_each_address_is_read_from_the_member_the_reference_gives_it_on_the_apis_the_emulator_does_not_read_it_on():
    built = build(pages())
    from_line = {"in": "Content.Raw.Data", "names": ["From"], "instances": "first"}
    assert [(entry["key"], entry["client"], entry["form"], entry["request"]) for entry in built["keys"]] == [
        ("ses:FeedbackAddress", "sesv2", "addrSpec", {"SendEmail": {"paths": ["FeedbackForwardingEmailAddress"]}}),
        ("ses:FromAddress", "ses", "addrSpec", {"SendBounce": {"paths": ["BounceSender"]}}),
        ("ses:FromAddress", "sesv2", "addrSpec", {"SendEmail": {"paths": ["FromEmailAddress"], "headers": from_line}}),
        ("ses:FromDisplayName", "sesv2", "displayName", {"SendEmail": {"paths": ["FromEmailAddress"],
                                                                       "headers": from_line}}),
        ("ses:Recipients", "sesv2", "addrSpec", {"SendEmail": {"paths": [
            "Destination.ToAddresses", "Destination.CcAddresses", "Destination.BccAddresses"], "headers": {
            "in": "Content.Raw.Data", "names": ["To", "Cc", "Bcc"], "instances": "every"}}})]
    recipients = built["keys"][-1]["sentences"]["SendEmail"]
    assert recipients["Destination"] == V2_MEMBERS["Destination"][0]
    assert recipients["Destination.CcAddresses"] == DESTINATION["CcAddresses"]
    assert [row["key"] for row in built["rows"]] == [key for key, _, _ in ROWS]


def test_the_pages_naming_a_member_a_key_restricts_are_kept_with_it():
    stated = build(pages())["stated"]
    assert [(each["key"], each["client"], each["operation"], each["member"]) for each in stated] == [
        ("ses:FromAddress", "sesv2", "SendEmail", "FromEmailAddress"),
        ("ses:Recipients", "sesv2", "SendEmail", "Destination")]
    assert stated[0]["sentence"] == "The From address is at your domain. This is the ses:FromAddress condition."
    assert stated[0]["action"] == "ses:SendEmail"
    assert stated[1]["sentence"] == ("SendEmail allows you to specify an email address as the value for the "
                                     "`Destination` request parameter.")


def test_a_send_leaving_a_member_out_records_the_default_its_identity_uses_by_the_type_its_policy_lists():
    assert build(pages())["defaults"] == [{
        "operation": "SendEmail", "member": "ConfigurationSetName", "type": "configuration-set",
        "action": "ses:SendEmail", "client": "sesv2", "method": "send_email",
        "sentences": ["The function calls the SendEmail operation of the SES API v2. This request omits "
                      "ConfigurationSetName, so SES uses the sending identity's default configuration set.",
                      "The policy lists the configuration set because SES checks permission for it on every send "
                      "from your domain, even though your code doesn't name it."]}]


def test_the_sentences_saying_a_default_applies_to_all_sent_from_the_identity_are_kept_with_the_actions_named():
    assert build(pages())["applied"] == [
        {"page": f.MANAGING, "type": "configuration-set",
         "sentence": "A default configuration set automatically applies its rules to all messages that you send from "
                     "the email identity associated with that configuration set."},
        {"page": f.MAIL_MANAGER, "type": "configuration-set",
         "sentence": "The execution role must trust the SES service principal and allow ses:SendEmail and "
                     "ses:SendRawEmail for the sending identity. Include the configuration-set resource when the "
                     "sending identity uses a default configuration set.",
         "actions": ["ses:SendEmail", "ses:SendRawEmail"]}]


@pytest.mark.parametrize("url", [f.MANAGING, f.MAIL_MANAGER])
def test_a_page_saying_not_that_a_default_applies_to_all_sent_from_the_identity_is_refused(url):
    with pytest.raises(ValueError, match="says not what the sending identity uses by default applies"):
        build(pages(**{url: page("<p>Configuration sets are groups of rules.</p>")}))


@pytest.mark.parametrize("url,said", [
    (f.MANAGING, APPLIED.replace("configuration set", "dedicated pool")),
    (f.MAIL_MANAGER, INCLUDED.replace("configuration-set resource", "template resource"))])
def test_a_default_applied_to_all_sent_that_no_send_uses_is_refused(url, said):
    with pytest.raises(ValueError, match="which .* says no send uses"):
        build(pages(**{url: page(said)}))


def test_a_default_the_send_names_its_member_for_is_refused():
    code = CODE.replace("FromEmailAddress=FROM_ADDRESS,", 'FromEmailAddress=FROM_ADDRESS, ConfigurationSetName="set",')
    with pytest.raises(ValueError, match="its code names ConfigurationSetName"):
        build(pages(**{f.TRANSACTIONAL: transactional(code=code)}))


def test_a_default_its_policy_lists_no_resource_of_is_refused():
    policy = {"Version": "2012-10-17", "Statement": [{**POLICY["Statement"][0], "Resource": "*"}]}
    with pytest.raises(ValueError, match="its policy does not list one"):
        build(pages(**{f.TRANSACTIONAL: transactional(policy=policy)}))


def test_a_default_the_page_says_not_that_ses_checks_is_refused():
    with pytest.raises(ValueError, match="it says not that SES checks it"):
        build(pages(**{f.TRANSACTIONAL: transactional(defaulted=DEFAULTED.split("<p>The policy")[0])}))


def test_a_page_saying_no_send_uses_a_default_is_refused():
    with pytest.raises(ValueError, match="says no send uses what its identity uses by default"):
        build(pages(**{f.TRANSACTIONAL: transactional(defaulted="")}))


def test_a_default_no_operation_answers_is_refused():
    models = {**MODELS, "sesv2": {**MODELS["sesv2"], "operations": {
        "SendEmail": MODELS["sesv2"]["operations"]["SendEmail"]}}}
    with pytest.raises(ValueError, match="answers it on no operation"):
        f.build(pages().__getitem__, models, "botocore test")


def test_a_v2_send_naming_no_identity_arn_is_checked_on_the_identity_of_its_from_address():
    built = build(pages())
    assert built["identity"] == {"type": "identity", "key": "ses:FromAddress"}
    assert built["sending"]["actions"] == ["ses:SendEmail", "ses:SendRawEmail"]
    assert built["sending"]["sentences"][1] == ("To restrict the identities that a user is allowed to send from, set "
                                                "Resource to the ARNs of the identities that you are permitting the "
                                                "user to use.")
    measured_ = built["measured"]
    assert (measured_["client"], measured_["operation"], measured_["member"], measured_["action"],
            measured_["type"]) == ("sesv2", "SendEmail", "FromEmailAddress", "ses:SendEmail", "identity")
    assert [(call["policy"], call["label"]) for call in measured_["calls"]] == [
        ("FromAddress", "From other@"), ("Recipients", "To another address")]
    assert measured_["calls"][0]["refusal"].endswith("identity/other@example.com'")


def test_a_send_naming_an_identity_arn_is_not_read_for_the_resource_it_is_refused_on():
    named = ("FromAddress", "From other@ by its ARN", ', sender=other, FromEmailAddressIdentityArn="arn"', "other/x")
    assert [call["label"] for call in build(pages(**{f.ISSUE: issue([*SENDS, named])}))["measured"]["calls"]] == [
        "From other@", "To another address"]


def test_a_key_the_emulator_does_not_read_is_not_read_here():
    assert "ses:MultiRegionEndpointId" not in {entry["key"] for entry in build(pages())["keys"]}


def test_a_member_used_only_for_sending_authorization_is_not_the_address():
    quoting = {**V2_MEMBERS, "FromEmailAddressIdentityArn": (AUTHORIZATION.format('"From" address'), None)}
    built = build(pages(**{V2.format("SendEmail"): send_email(quoting)}))
    assert built["keys"][2]["request"]["SendEmail"]["paths"] == ["FromEmailAddress"]


def test_two_members_quoting_the_address_are_refused():
    twice = {**V2_MEMBERS, "ReplyToAddresses": ('The "From" address to reply to.', None)}
    with pytest.raises(ValueError, match='has 2 members of the "From" address'):
        build(pages(**{V2.format("SendEmail"): send_email(twice)}))


def test_an_address_no_member_carries_is_refused():
    without = {name: each for name, each in V2_MEMBERS.items() if name != "FeedbackForwardingEmailAddress"}
    with pytest.raises(ValueError, match='has 0 members of the "Return-Path" address'):
        build(pages(**{V2.format("SendEmail"): send_email(without)}))


def test_a_recipient_the_type_gives_no_member_of_is_refused():
    without = {name: said for name, said in DESTINATION.items() if name != "CcAddresses"}
    with pytest.raises(ValueError, match='has 0 members of the "CC" recipients'):
        build(pages(**{V2.format("Destination"): destination(without)}))


def test_a_request_with_no_member_holding_the_recipients_is_refused():
    reworded = {**V2_MEMBERS, "Destination": ("The recipients.", "Destination")}
    with pytest.raises(ValueError, match="has 0 members holding the recipients"):
        build(pages(**{V2.format("SendEmail"): send_email(reworded)}))


def test_a_row_naming_no_quoted_address_is_refused():
    rows = [(key, said.replace('"From"', "From") if key == "ses:FromAddress" else said, apis)
            for key, said, apis in ROWS]
    with pytest.raises(ValueError, match="no quoted address"):
        build(pages(**{f.ACCESS: access(rows)}))


def test_a_member_the_model_does_not_have_is_refused():
    models = json.loads(json.dumps(MODELS))
    del models["ses"]["shapes"]["SendBounceRequest"]["members"]["BounceSender"]
    with pytest.raises(ValueError, match="botocore's ses model gives SendBounce no BounceSender"):
        f.build(pages().__getitem__, models, "botocore test")


def test_a_reference_page_listing_no_request_member_is_refused():
    with pytest.raises(ValueError, match="the ses API reference gives SendBounce no request members"):
        build(pages(**{V1.format("SendBounce"): "<html></html>"}))


def test_a_send_giving_the_address_by_a_member_not_read_for_it_is_refused():
    code = CODE.replace("FromEmailAddress=FROM_ADDRESS", "ReplyToAddresses=FROM_ADDRESS")
    with pytest.raises(ValueError, match="ses:FromAddress is said of the sesv2 SendEmail's ReplyToAddresses"):
        build(pages(**{f.TRANSACTIONAL: transactional(code=code)}))


def test_a_sample_naming_a_member_not_read_for_its_key_is_refused():
    with pytest.raises(ValueError, match="ses:Recipients is said of the sesv2 SendEmail's ReplyToAddresses"):
        build(pages(**{f.SAMPLES: SAMPLE.replace("`Destination`", "`ReplyToAddresses`")}))


def test_a_transactional_page_granting_no_action_under_the_key_is_refused():
    policy = {"Version": "2012-10-17", "Statement": [{**POLICY["Statement"][0], "Condition": {}}]}
    with pytest.raises(ValueError, match="grants \\[\\] under ses:FromAddress"):
        build(pages(**{f.TRANSACTIONAL: transactional(policy=policy)}))


def test_a_transactional_page_naming_no_key_is_refused():
    with pytest.raises(ValueError, match="says no key is a condition of its policy"):
        build(pages(**{f.TRANSACTIONAL: transactional(conditions="<p>No conditions.</p>")}))


def test_a_refusal_on_an_action_other_than_an_email_sending_one_is_refused():
    other = issue().replace("'ses:SendEmail' on resource 'arn:aws:ses:eu-north-1:111122223333:identity/other@",
                            "'ses:SendBounce' on resource 'arn:aws:ses:eu-north-1:111122223333:identity/other@")
    with pytest.raises(ValueError, match="refuses 'FromAddress' From other@ ses:SendBounce .* not an email-sending"):
        build(pages(**{f.ISSUE: other}))


def test_refusals_on_two_types_are_refused():
    sends = [*SENDS[:2], (*SENDS[2][:3], "configuration-set/default"), SENDS[3]]
    with pytest.raises(ValueError, match="refuses no sesv2 send naming no identity ARN by one API, on one action and "
                                         "one type"):
        build(pages(**{f.ISSUE: issue(sends)}))


def test_a_measurement_refusing_no_v2_send_is_refused():
    with pytest.raises(ValueError, match="refuses no sesv2 send naming no identity ARN"):
        build(pages(**{f.ISSUE: issue([SENDS[0], SENDS[3]])}))


def test_an_access_page_not_saying_a_policy_restricts_the_identities_sent_from_is_refused():
    reworded = SENDING.replace("To restrict the identities", "To limit the identities")
    with pytest.raises(ValueError, match="0 sentences saying what restricts the identities a user sends from"):
        build(pages(**{f.ACCESS: access(sending=reworded)}))


def test_each_refusal_the_measurement_records_is_given_with_its_api_and_page():
    vendored = {"measured": {"client": "sesv2", "page": "https://example/capture.json", "calls": [
        {"label": "a", "type": "SendEmail", "refusal": "User 'x' is not authorized to perform 'ses:SendEmail'"},
        {"label": "b", "type": "SendEmail", "refusal": "User 'y' is not authorized to perform 'ses:SendEmail'"}]}}
    assert f.refusals(vendored) == [
        {"api": "sesv2", "page": "https://example/capture.json",
         "message": "User 'x' is not authorized to perform 'ses:SendEmail'"},
        {"api": "sesv2", "page": "https://example/capture.json",
         "message": "User 'y' is not authorized to perform 'ses:SendEmail'"}]


def test_read_all_reads_the_reference_page_of_each_api_read_and_of_each_type_its_request_links():
    read = pages()
    assert set(f.read_all(read.__getitem__)) == set(read)


def test_stale_compares_what_the_pages_give_now(monkeypatch):
    read = pages()
    vendored = build(read)
    given = (read[f.ACCESS], read[f.TRANSACTIONAL], read[f.SAMPLES], read[f.ISSUE], read[f.MANAGING],
             read[f.MAIL_MANAGER], read[f.CAPTURE])
    assert not f.stale(vendored, *given, fetch=read.__getitem__)
    reworded = {**read, V2.format("Destination"): destination({**DESTINATION, "CcAddresses": DESTINATION[
        "CcAddresses"].replace("carbon copy", "courtesy copy")})}
    assert f.stale(vendored, *given, fetch=reworded.__getitem__)
    undefaulted = (read[f.ACCESS], transactional(defaulted=DEFAULTED.replace("ConfigurationSetName", "TenantName")),
                   read[f.SAMPLES], read[f.ISSUE], read[f.MANAGING], read[f.MAIL_MANAGER], read[f.CAPTURE])
    models = {**MODELS, "sesv2": {**MODELS["sesv2"], "shapes": {
        **MODELS["sesv2"]["shapes"], "SendEmailRequest": {"type": "structure", "members": {
            **structure(*V2_MEMBERS, "ConfigurationSetName", "TenantName")["members"],
            "Content": {"shape": "EmailContent"}}},
        "GetEmailIdentityResponse": structure("ConfigurationSetName", "TenantName")}}}
    monkeypatch.setattr(f, "botocore_models", lambda: (models, "botocore test"))
    assert f.stale(vendored, *undefaulted, fetch=read.__getitem__)
    monkeypatch.setattr(f, "botocore_models", lambda: (MODELS, "botocore test"))
    unnamed = (*given[:5], page(INCLUDED.replace(' and <code class="code">ses:SendRawEmail</code>', "")), given[6])
    assert f.stale(vendored, *unnamed, fetch=read.__getitem__)
    unrefused = (*given[:6], capture([step for step in STEPS if "'To'" not in step[2]]))
    assert f.stale(vendored, *unrefused, fetch=read.__getitem__)


def test_a_v2_raw_message_stands_in_with_the_lines_the_emulator_reads_for_the_members_the_capture_shows_it_does():
    built = build(pages())
    assert built["raw"]["in"] == "Content.Raw.Data"
    assert built["raw"]["task"] == TASK
    assert [(each["line"], each["members"], each["keys"], each["refused"], each["passed"])
            for each in built["raw"]["lines"]] == [
        ("From", ["FromEmailAddress"], ["ses:FromAddress", "ses:FromDisplayName"], 1, [3, 4]),
        ("To", ["Destination"], ["ses:Recipients"], 2, [4])]
    assert [step["answer"] for step in built["raw"]["steps"]] == [answer for _, _, answer in STEPS]
    assert "headers" not in built["keys"][0]["request"]["SendEmail"]


def test_a_capture_refusing_no_send_for_a_line_it_lacks_is_refused():
    with pytest.raises(ValueError, match="refuses no raw send for a header line its message lacks"):
        build(pages(**{f.CAPTURE: capture([step for step in STEPS if "Missing" not in step[2]])}))


def test_a_capture_sending_another_operation_too_is_refused():
    other = json.loads(capture())
    other["steps"][0]["operation"] = "SendBulkEmail"
    with pytest.raises(ValueError, match="sends 2 operations, not one botocore models"):
        build(pages(**{f.CAPTURE: json.dumps(other)}))


def test_a_line_no_send_leaving_its_member_out_gets_past_is_refused():
    with pytest.raises(ValueError, match="refuses step 2 for no 'To' line"):
        build(pages(**{f.CAPTURE: capture([step for step in STEPS if step[2] != UNVERIFIED.format(SENDER)])}))


def test_a_line_no_row_names_is_refused():
    steps = [(given, message, "Missing required header 'Subject'.") if index == 0 else (given, message, answer)
             for index, (given, message, answer) in enumerate(STEPS)]
    with pytest.raises(ValueError, match="refuses step 1 for no 'Subject' line"):
        build(pages(**{f.CAPTURE: capture(steps)}))


def test_a_line_the_emulator_reads_the_key_from_none_of_is_refused(tmp_path, monkeypatch):
    emulated = json.loads(json.dumps(EMULATED))
    del emulated["keys"][0]["request"]["SendRawEmail"]["headers"]
    source = tmp_path / "unheaded.json"
    source.write_text(json.dumps(emulated))
    monkeypatch.setattr(f, "EMULATOR_SOURCE", source)
    with pytest.raises(ValueError, match="reads ses:Recipients in a raw message from no 'To' line"):
        build(pages())


def test_a_line_refused_twice_that_the_emulator_reads_every_one_of_is_refused(tmp_path, monkeypatch):
    emulated = json.loads(json.dumps(EMULATED))
    for entry in emulated["keys"][1:3]:
        entry["request"]["SendRawEmail"]["headers"] = {**RAW_FROM, "instances": "every"}
    source = tmp_path / "every.json"
    source.write_text(json.dumps(emulated))
    monkeypatch.setattr(f, "EMULATOR_SOURCE", source)
    with pytest.raises(ValueError, match="refuses two 'From' lines, which AWS's emulator reads every one of"):
        build(pages())


@pytest.mark.parametrize("index,named", [(3, "other@example.com"), (4, SENDER)])
def test_a_sender_refusal_naming_another_address_than_the_line_or_member_is_refused(index, named):
    steps = [(given, message, UNVERIFIED.format(named)) if at == index else (given, message, answer)
             for at, (given, message, answer) in enumerate(STEPS)]
    with pytest.raises(ValueError, match=f"refuses step {index + 1} naming"):
        build(pages(**{f.CAPTURE: capture(steps)}))
