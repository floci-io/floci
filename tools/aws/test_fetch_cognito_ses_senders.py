#!/usr/bin/env python3
"""Tests for fetch_cognito_ses_senders.py, on a page in the Amazon Cognito developer guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_cognito_ses_senders as f

WHEN = ('<p>Complete this step only if you configure your user pool to <b>Send email with Cognito</b> or set\n '
        '<code class="code">EmailSendingAccount</code> to <code class="code">COGNITO_DEFAULT</code>.</p>')
GLOBAL = ('<p>Your sending authorization policy in the user pool Region must permit the Amazon Cognito service '
          'principal to send email messages. If your <b>User pool\n Region</b> matches at least one value in\n '
          '<b>Amazon SES Region</b>, configure your sending authorization policy with the global service principal '
          'in the following example.</p>')
REGIONAL = ('<p>If your Region is marked as\n <b>Alternate Region</b>, configure your sending authorization policies '
            'with the Regional service principal as in the following example. Replace the example Region identifier '
            '<code class="replaceable">me-central-1</code>\n with the required Region ID as needed.</p>')
OTHER = ('<p>In some of these Regions, Amazon Cognito splits email messages between two alternate Regions. With the '
         'Amazon SES email configuration of <code class="code">DEVELOPER</code> in these Regions, you must use a '
         'verified identity in the <em>first</em>\n listed Region and configure it to trust the Amazon Cognito '
         'service principal in the user pool Region. For example, in a user pool in Middle East (UAE), configure a '
         'verified identity in Europe (Frankfurt) to trust <code class="code">cognito-idp.me-central-1.amazonaws.com'
         '</code>.</p>')
TABLE = ('<div class="table-container" id="ses-regions-table"><table id="d0e2"><thead><tr><th>User pool Region</th>'
         '<th>Region option</th><th>Amazon SES supported Regions</th></tr></thead>'
         '<tr><td><p>US East (N. Virginia)</p></td><td><p>Backwards compatible</p></td>'
         '<td><p>US East (N. Virginia), US West (Oregon),\n Europe (Ireland)</p></td></tr>'
         '<tr><td><p>Middle East (UAE)</p></td><td><p>Alternate Region</p></td>'
         '<td><p>Europe (Frankfurt), Europe (London)<sup><a href="#note">1</a></sup></p></td></tr></table></div>'
         '<p><span id="note" xreflabel="1"></span>\n <sup>1</sup> Used in user pools with the default email\n '
         'configuration. Amazon Cognito distributes email messages among verified identities with the same email '
         'address in each Region. To use a custom <code class="code">FROM</code> address, configure <code class="code">'
         'EmailConfiguration</code> with a <code class="code">SourceArn</code> parameter in the format\n '
         '<code class="code">arn:<code class="replaceable">$<span>{</span>Partition}</code>:ses:*:<code '
         'class="replaceable">$<span>{</span>Account}</code>:identity/<code class="replaceable">$<span>{</span>'
         'IdentityName}</code></code>.</p>')


def policy(principal: str) -> str:
    document = {"Version": "2012-10-17", "Statement": [{
        "Effect": "Allow", "Principal": {"Service": [f"{principal}.amazonaws.com"]},
        "Action": ["SES:SendEmail", "SES:SendRawEmail"],
        "Resource": "arn:aws:ses:us-east-1:111122223333:identity/support@example.com",
        "Condition": {"StringEquals": {"aws:SourceAccount": "111122223333"},
                      "ArnLike": {"aws:SourceArn": "arn:aws:cognito-idp:us-east-1:111122223333:userpool/us-east-1_X"}}}]}
    return f'<pre class="programlisting"><code class="json">{json.dumps(document, indent=2)}</code></pre>'


def page(*parts: str) -> str:
    sections = parts or (TABLE, WHEN, GLOBAL, policy("email.cognito-idp"), REGIONAL, policy("cognito-idp.me-central-1"),
                         OTHER)
    return f'<div id="main-col-body"><h1>Email settings</h1>{"".join(sections)}</div>'


def test_each_principal_is_read_with_the_statement_following_its_sentence():
    built = f.build(page())
    assert built["when"] == {"member": "EmailSendingAccount", "value": "COGNITO_DEFAULT",
                             "sentence": "Complete this step only if you configure your user pool to Send email with "
                                         "Cognito or set EmailSendingAccount to COGNITO_DEFAULT."}
    assert built["global"]["pool"] == "User pool Region"
    assert built["global"]["statement"]["principals"] == ["email.cognito-idp"]
    assert built["regional"]["option"] == "Alternate Region"
    assert built["regional"]["example"] == "me-central-1"
    regional = built["regional"]["statement"]
    assert regional["principals"] == ["cognito-idp.me-central-1"]
    assert regional["actions"] == ["SES:SendEmail", "SES:SendRawEmail"]
    assert regional["resources"] == ["arn:aws:ses:us-east-1:111122223333:identity/support@example.com"]
    assert regional["sourceArns"] == ["arn:aws:cognito-idp:us-east-1:111122223333:userpool/us-east-1_X"]
    assert regional["sourceAccounts"] == ["111122223333"]


def test_the_other_sending_account_is_read_with_its_example():
    other = f.build(page())["other"]
    assert other["value"] == "DEVELOPER"
    assert other["example"] == {
        "pool": "Middle East (UAE)", "ses": "Europe (Frankfurt)", "principal": "cognito-idp.me-central-1",
        "sentence": "For example, in a user pool in Middle East (UAE), configure a verified identity in Europe "
                    "(Frankfurt) to trust cognito-idp.me-central-1.amazonaws.com."}


def test_each_row_of_the_regions_table_is_read_with_the_regions_its_footnote_marks():
    assert f.build(page())["regions"] == [
        {"region": "US East (N. Virginia)", "option": "Backwards compatible",
         "ses": ["US East (N. Virginia)", "US West (Oregon)", "Europe (Ireland)"], "marked": []},
        {"region": "Middle East (UAE)", "option": "Alternate Region", "ses": ["Europe (Frankfurt)", "Europe (London)"],
         "marked": ["Europe (London)"]},
    ]


def test_the_footnote_is_read_with_the_member_and_format_it_names():
    assert f.build(page())["footnote"] == {
        "sentence": "Used in user pools with the default email configuration.",
        "configuration": "EmailConfiguration", "member": "SourceArn",
        "format": "arn:${Partition}:ses:*:${Account}:identity/${IdentityName}",
        "formatSentence": "To use a custom FROM address, configure EmailConfiguration with a SourceArn parameter in "
                          "the format arn:${Partition}:ses:*:${Account}:identity/${IdentityName}."}


def test_a_page_whose_layout_or_wording_changed_is_refused():
    with pytest.raises(ValueError, match="when a user pool needs a sending authorization policy"):
        f.build(page(TABLE, WHEN.replace("Complete this step only", "Complete this step"), GLOBAL,
                     policy("email.cognito-idp"), REGIONAL, policy("cognito-idp.me-central-1"), OTHER))
    with pytest.raises(ValueError, match="the Regional service principal"):
        f.build(page(TABLE, WHEN, GLOBAL, policy("email.cognito-idp"), OTHER))
    with pytest.raises(ValueError, match="gives no policy after the sentence naming the Regional service principal"):
        f.build(page(TABLE, WHEN, GLOBAL, policy("email.cognito-idp"), OTHER, REGIONAL))
    with pytest.raises(ValueError, match="heads its Regions table"):
        f.build(page(TABLE.replace("Region option", "Option"), WHEN, GLOBAL, policy("email.cognito-idp"), REGIONAL,
                     policy("cognito-idp.me-central-1"), OTHER))
    with pytest.raises(ValueError, match="who its Regions are used by"):
        f.build(page(TABLE.replace("in the format", "in the form"), WHEN, GLOBAL, policy("email.cognito-idp"),
                     REGIONAL, policy("cognito-idp.me-central-1"), OTHER))
    with pytest.raises(ValueError, match="is not each a service"):
        f.build(page(TABLE, WHEN, GLOBAL, policy("email.cognito-idp").replace(".amazonaws.com", ""), REGIONAL,
                     policy("cognito-idp.me-central-1"), OTHER))


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(page())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(TABLE.replace("Europe (London)", "Europe (Paris)"), WHEN, GLOBAL,
                                  policy("email.cognito-idp"), REGIONAL, policy("cognito-idp.me-central-1"), OTHER))
