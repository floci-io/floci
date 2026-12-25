#!/usr/bin/env python3
"""Tests for fetch_ses_sending_conditions.py, on sources in the layout of AWS's emulator of SES and evaluation suite."""
from __future__ import annotations

import io
import json

import pytest

import fetch_ses_sending_conditions as f

AUTHORIZATION = '''//! The RESOURCE a send is judged against is the identity the message is sent FROM.

/// The condition key naming the address a message is sent FROM.
pub const FROM_ADDRESS_KEY: &str = "ses:FromAddress";
pub const FROM_DISPLAY_NAME_KEY: &str = "ses:FromDisplayName";
pub const RECIPIENTS_KEY: &str = "ses:Recipients";
pub const FEEDBACK_ADDRESS_KEY: &str = "ses:FeedbackAddress";
/// Not a key: `const OTHER_KEY: &str = "ses:Other";` in a comment is not read.
pub const ACTION_PREFIX: &str = "ses";
const IDENTITY_RESOURCE_TYPE: &str = "identity";

pub const SENDING_CONDITION_KEYS: &[&str] = &[
    FROM_ADDRESS_KEY,
    FROM_DISPLAY_NAME_KEY,
    RECIPIENTS_KEY,
    FEEDBACK_ADDRESS_KEY,
];

#[derive(Debug, Clone, Default)]
pub struct SendingRequest {
    pub from_address: String,
    pub from_display_name: Option<String>,
    pub recipients: Vec<String>,
    pub feedback_address: Option<String>,
}

impl SendingRequest {
    /// Built as `SendingRequest::new(input.other, …)` would be in a comment, which is not read.
    #[must_use]
    pub fn new(source: &str, recipients: &[String], return_path: Option<&str>) -> Self {
        Self {
            from_address: crate::state::addr_spec(source).to_string(),
            from_display_name: display_name(source),
            recipients: recipients
                .iter()
                .map(|recipient| crate::state::addr_spec(recipient).to_string())
                .collect(),
            feedback_address: return_path
                .map(|address| crate::state::addr_spec(address).to_string()),
        }
    }

    fn condition_context(&self) -> Vec<(String, String)> {
        let mut carried = vec![(FROM_ADDRESS_KEY.to_string(), self.from_address.clone())];
        if let Some(display_name) = &self.from_display_name {
            carried.push((FROM_DISPLAY_NAME_KEY.to_string(), display_name.clone()));
        }
        for recipient in &self.recipients {
            carried.push((RECIPIENTS_KEY.to_string(), recipient.clone()));
        }
        if let Some(feedback_address) = &self.feedback_address {
            carried.push((FEEDBACK_ADDRESS_KEY.to_string(), feedback_address.clone()));
        }
        carried
    }
}

fn display_name(value: &str) -> Option<String> {
    let parsed = ::mailparse::addrparse(value).ok()?;
    parsed.iter().find_map(|entry| match entry {
        ::mailparse::MailAddr::Single(single) => single.display_name.clone(),
        ::mailparse::MailAddr::Group(_) => None,
    })
}

pub fn authorize_send<Eng: Send + Sync + 'static, E>(
    engine: &Eng,
    operation: &str,
    region: &str,
    send: &SendingRequest,
) -> Result<(), E> {
    let action = format!("{ACTION_PREFIX}:{operation}");
    let resource = identity_arn(region, &send.from_address);
    Ok(())
}

#[must_use]
pub fn identity_arn(region: &str, from_address: &str) -> String {
    ::engine::emulator_arn(
        ACTION_PREFIX,
        region,
        &format!("{IDENTITY_RESOURCE_TYPE}/{from_address}"),
    )
}
'''

STATE = '''/// The addr-spec of a `Source`/recipient value.
pub fn addr_spec(value: &str) -> &str {
    ::service_common::ses_identities::addr_spec(value)
}

/// Every recipient of a `Destination`, To: then CC: then BCC:, in request order.
pub fn destination_recipients(destination: &crate::ops::types::Destination) -> Vec<String> {
    [
        destination.to_addresses.as_ref(),
        destination.cc_addresses.as_ref(),
        destination.bcc_addresses.as_ref(),
    ]
    .into_iter()
    .flatten()
    .flatten()
    .cloned()
    .collect()
}
'''

SEND_EMAIL = '''fn validate_request(input: &SendEmailInput, destinations: &[String]) -> Result<(), E> {
    Ok(())
}

impl Operation for SendEmail {
    async fn handle(&self, input: SendEmailInput) -> Result<Self::Output, Self::Error> {
        let source = crate::state::addr_spec(&input.source).to_string();
        let destinations = crate::state::destination_recipients(&input.destination);
        // Authorization: `SendingRequest::new(&input.other, …)` in a comment is not read.
        crate::service::authorization::authorize_send(
            &*self.engine,
            Self::NAME,
            &region,
            &crate::service::authorization::SendingRequest::new(
                &input.source,
                &destinations,
                input.return_path.as_deref(),
            ),
        )?;
        Ok(output)
    }
}
'''

SEND_BULK = '''impl Operation for SendBulkTemplatedEmail {
    async fn handle(&self, input: SendBulkTemplatedEmailInput) -> Result<Self::Output, Self::Error> {
        let all_recipients: Vec<String> = input
            .destinations
            .iter()
            .flat_map(|bulk_destination| {
                crate::state::destination_recipients(&bulk_destination.destination)
            })
            .collect();
        crate::service::authorization::authorize_send(
            &*self.engine,
            Self::NAME,
            &region,
            &crate::service::authorization::SendingRequest::new(
                &input.source,
                &all_recipients,
                input.return_path.as_deref(),
            ),
        )?;
        Ok(output)
    }
}
'''

SEND_RAW = '''const FROM_HEADER: &str = "From";
const RETURN_PATH_HEADER: &str = "Return-Path";
const RECIPIENT_HEADERS: [&str; 3] = ["To", "Cc", "Bcc"];

impl Operation for SendRawEmail {
    async fn handle(&self, input: SendRawEmailInput) -> Result<Self::Output, Self::Error> {
        let raw = input.raw_message.data.as_slice();
        let Ok(message) = ::mailparse::parse_mail(raw) else {
            return Err(rejected("Message is not a MIME message".to_string()));
        };
        let headers = message.headers.as_slice();
        let from_header = ::mailparse::MailHeaderMap::get_first_value(headers, FROM_HEADER);
        let mut destinations: Vec<String> = input
            .destinations
            .as_deref()
            .unwrap_or_default()
            .iter()
            .map(|address| crate::state::addr_spec(address).to_string())
            .collect();
        if destinations.is_empty() {
            for header in RECIPIENT_HEADERS {
                for value in ::mailparse::MailHeaderMap::get_all_values(headers, header) {
                    destinations.extend(header_addresses(&value).unwrap_or_default());
                }
            }
        }
        let return_path = ::mailparse::MailHeaderMap::get_first_value(headers, RETURN_PATH_HEADER);
        crate::service::authorization::authorize_send(
            &*self.engine,
            Self::NAME,
            &region,
            &crate::service::authorization::SendingRequest::new(
                input
                    .source
                    .as_deref()
                    .unwrap_or(from_header.as_deref().unwrap_or_default()),
                &destinations,
                return_path.as_deref(),
            ),
        )?;
        Ok(output)
    }
}
'''

LIST_IDENTITIES = '''impl Operation for ListIdentities {
    async fn handle(&self, input: ListIdentitiesInput) -> Result<Self::Output, Self::Error> {
        Ok(output)
    }
}
'''

CHECK = '''"""iam-from-address-condition-gates-a-real-signed-send."""
CHECK = "iam-from-address-condition-gates-a-real-signed-send"


def _client_error(fn) -> dict:
    return fn()


def run(ctx) -> None:
    """A From address outside the caller's `ses:FromAddress` condition gets AccessDenied; a named
    one reaches the identity gate (MessageRejected).
    """
    account = ctx.client("sts").get_caller_identity()["Account"]
    allowed = "allowed@example.com"
    denied = "denied@example.com"
    user_arn = "arn:aws:iam::123456789012:user/u"
    as_user = ctx.client("ses")

    def _send_from(source: str) -> dict:
        return _client_error(
            lambda: as_user.send_email(
                Source=source,
                Destination={"ToAddresses": ["success@simulator.amazonses.com"]},
            )
        )

    allowed_err = _send_from(allowed)
    denied_errs = [_send_from(denied) for _ in range(3)]
    expected_denied_msg = (
        f"User '{user_arn}' is not authorized to perform 'ses:SendEmail' on resource "
        f"'arn:aws:ses:{ctx.region}:{account}:identity/{denied}'"
    )
'''


def structure(**members: str) -> dict:
    return {"type": "structure", "members": {name: {"shape": shape} for name, shape in members.items()}}


MODEL = {
    "metadata": {"protocol": "query"},
    "operations": {
        "SendEmail": {"input": {"shape": "SendEmailRequest"}},
        "SendBulkTemplatedEmail": {"input": {"shape": "SendBulkTemplatedEmailRequest"}},
        "SendRawEmail": {"input": {"shape": "SendRawEmailRequest"}},
        "ListIdentities": {"input": {"shape": "ListIdentitiesRequest"}},
    },
    "shapes": {
        "Address": {"type": "string"},
        "AddressList": {"type": "list", "member": {"shape": "Address"}},
        "Destination": structure(ToAddresses="AddressList", CcAddresses="AddressList", BccAddresses="AddressList"),
        "BulkEmailDestination": structure(Destination="Destination"),
        "BulkEmailDestinationList": {"type": "list", "member": {"shape": "BulkEmailDestination"}},
        "RawMessage": structure(Data="Address"),
        "SendEmailRequest": structure(Source="Address", Destination="Destination", ReturnPath="Address",
                                      SourceArn="Address", ReturnPathArn="Address"),
        "SendBulkTemplatedEmailRequest": structure(Source="Address", Destinations="BulkEmailDestinationList",
                                                  ReturnPath="Address"),
        "SendRawEmailRequest": structure(Source="Address", Destinations="AddressList", RawMessage="RawMessage",
                                         FromArn="Address", SourceArn="Address"),
        "ListIdentitiesRequest": structure(IdentityType="Address"),
    },
}

HANDLERS = {"send_email.rs": SEND_EMAIL, "send_bulk_templated_email.rs": SEND_BULK, "send_raw_email.rs": SEND_RAW,
            "list_identities.rs": LIST_IDENTITIES}


def served(authorization: str = AUTHORIZATION, state: str = STATE, check: str = CHECK, **handlers: str):
    files = {**HANDLERS, **{name.replace("__", ".") : text for name, text in handlers.items()}}
    listing = json.dumps([{"name": name, "type": "file"} for name in files]
                         + [{"name": "mod.rs", "type": "file"}, {"name": "types", "type": "dir"}])
    pages = {f.LISTING: listing, f.AUTHORIZATION: authorization, f.STATE: state, f.CHECK: check,
             **{f.RAW + "ops/" + name: text for name, text in files.items()}}
    return pages.__getitem__


def built(fetch) -> dict:
    return f.build(fetch, MODEL, "botocore test")


def request(document: dict, key: str) -> dict:
    return next(entry for entry in document["keys"] if entry["key"] == key)["request"]


def test_each_key_is_read_from_the_members_and_header_lines_each_send_passes_for_it():
    document = built(served())
    assert [(entry["key"], entry["form"]) for entry in document["keys"]] == [
        ("ses:FeedbackAddress", "addrSpec"), ("ses:FromAddress", "addrSpec"), ("ses:FromDisplayName", "displayName"),
        ("ses:Recipients", "addrSpec")]
    assert request(document, "ses:FromAddress") == {
        "SendBulkTemplatedEmail": {"paths": ["Source"]},
        "SendEmail": {"paths": ["Source"]},
        "SendRawEmail": {"paths": ["Source"],
                         "headers": {"in": "RawMessage.Data", "names": ["From"], "instances": "first"}},
    }
    assert request(document, "ses:FromDisplayName") == request(document, "ses:FromAddress")
    assert request(document, "ses:Recipients") == {
        "SendBulkTemplatedEmail": {"paths": ["Destinations.*.Destination.ToAddresses",
                                             "Destinations.*.Destination.CcAddresses",
                                             "Destinations.*.Destination.BccAddresses"]},
        "SendEmail": {"paths": ["Destination.ToAddresses", "Destination.CcAddresses", "Destination.BccAddresses"]},
        "SendRawEmail": {"paths": ["Destinations"],
                         "headers": {"in": "RawMessage.Data", "names": ["To", "Cc", "Bcc"], "instances": "every"}},
    }
    assert request(document, "ses:FeedbackAddress") == {
        "SendBulkTemplatedEmail": {"paths": ["ReturnPath"]},
        "SendEmail": {"paths": ["ReturnPath"]},
        "SendRawEmail": {"headers": {"in": "RawMessage.Data", "names": ["Return-Path"], "instances": "first"}},
    }


def test_the_identity_a_send_is_judged_on_is_named_by_the_from_address_as_the_suite_records():
    document = built(served())
    assert document["identity"] == {"type": "identity", "key": "ses:FromAddress"}
    measured = document["measured"]
    assert (measured["key"], measured["operation"], measured["member"], measured["action"], measured["type"]) == (
        "ses:FromAddress", "SendEmail", "Source", "ses:SendEmail", "identity")
    assert measured["refusal"] == ("User '{user_arn}' is not authorized to perform 'ses:SendEmail' on resource "
                                   "'arn:aws:ses:{ctx.region}:{account}:identity/{denied}'")


def test_a_handler_passing_no_send_to_the_authorization_is_not_read():
    document = built(served())
    assert all("ListIdentities" not in entry["request"] for entry in document["keys"])


@pytest.mark.parametrize("before, after", [
    # A value the handler passes that this reading does not read.
    ("                &input.source,\n                &destinations,",
     "                input.source.trim(),\n                &destinations,"),
    # A variable read otherwise.
    ("let destinations = crate::state::destination_recipients(&input.destination);",
     "let destinations = input.destination.everyone();"),
    # A second send authorized.
    ("        Ok(output)\n", "        crate::service::authorization::authorize_send(x)?;\n        Ok(output)\n"),
])
def test_a_handler_written_otherwise_is_refused(before, after):
    assert before in SEND_EMAIL
    with pytest.raises(ValueError):
        built(served(send_email__rs=SEND_EMAIL.replace(before, after)))


@pytest.mark.parametrize("before, after", [
    # A key the request is not said to model.
    ("    FEEDBACK_ADDRESS_KEY,\n];", "];"),
    # A value taken otherwise.
    ("from_display_name: display_name(source),", "from_display_name: Some(source.to_string()),"),
    # A key given a value of no field.
    ("(RECIPIENTS_KEY.to_string(), recipient.clone())", "(RECIPIENTS_KEY.to_string(), other.clone())"),
    # A resource of no key's value.
    ("identity_arn(region, &send.from_address)", "identity_arn(region, &send.source_arn)"),
    # A resource built otherwise.
    ('&format!("{IDENTITY_RESOURCE_TYPE}/{from_address}")', '&format!("{IDENTITY_RESOURCE_TYPE}/x")'),
    # A display name read otherwise.
    ("single.display_name.clone()", "single.addr.clone()"),
])
def test_an_authorization_written_otherwise_is_refused(before, after):
    assert before in AUTHORIZATION
    with pytest.raises(ValueError):
        built(served(authorization=AUTHORIZATION.replace(before, after)))


def test_recipients_read_otherwise_are_refused():
    with pytest.raises(ValueError):
        built(served(state=STATE.replace(".flatten()\n    .flatten()", ".flatten()")))


@pytest.mark.parametrize("before, after", [
    ("`ses:FromAddress` condition gets AccessDenied", "`ses:Recipients` condition gets AccessDenied"),
    ("Source=source,", "ReturnPath=source,\n                Source=allowed,"),
    (":identity/{denied}'", ":configuration-set/{denied}'"),
    ("'ses:SendEmail' on resource", "'ses:SendRawEmail' on resource"),
    ("not authorized to perform", "not permitted to perform"),
])
def test_a_suite_check_recording_something_else_is_refused(before, after):
    assert before in CHECK
    with pytest.raises(ValueError):
        built(served(check=CHECK.replace(before, after)))


def test_a_handler_of_no_operation_of_the_model_is_refused():
    with pytest.raises(ValueError):
        built(served(send_mystery_email__rs=SEND_EMAIL))


def test_a_rust_name_matching_no_member_is_refused():
    with pytest.raises(ValueError):
        f.spelled(MODEL, "SendEmail", "destination.reply_to_addresses")


def test_a_listing_that_is_no_list_of_files_is_refused():
    with pytest.raises(ValueError):
        f.handler_files(json.dumps({"message": "API rate limit exceeded"}))


def test_a_comment_or_a_string_is_never_read_as_code():
    code = f.masked('let a = "SendingRequest::new(x)"; // SendingRequest::new(y)\nlet b = \'(\';')
    assert "SendingRequest" not in code
    assert len(code) == len('let a = "SendingRequest::new(x)"; // SendingRequest::new(y)\nlet b = \'(\';')
    assert f.closing("f(a, (b), [c])", 1) == 13


def test_main_writes_the_file_and_verify_tells_a_changed_source(tmp_path, monkeypatch, capsys):
    written = tmp_path / "ses-sending-conditions.json"
    monkeypatch.setattr(f, "OUTPUT", written)
    monkeypatch.setattr(f, "resolve_botocore_data", lambda explicit: (tmp_path, "botocore test"))
    monkeypatch.setattr(f, "load_model", lambda data, model: MODEL)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    pages = served()
    assert f.main([], fetch=pages) == 0
    assert json.loads(written.read_text())["identity"] == {"type": "identity", "key": "ses:FromAddress"}
    assert f.main(["--verify"], fetch=pages) == 0
    without_bcc = STATE.replace("        destination.bcc_addresses.as_ref(),\n", "")
    assert f.main(["--verify"], fetch=served(state=without_bcc)) == 1
    assert "no longer matches" in capsys.readouterr().err


def test_stale_reads_the_handlers_the_listing_names(monkeypatch):
    monkeypatch.setattr(f, "resolve_botocore_data", lambda explicit: (None, "botocore test"))
    monkeypatch.setattr(f, "load_model", lambda data, model: MODEL)
    pages = served()
    vendored = f.build(pages, MODEL, "botocore test")
    assert not f.stale(vendored, *(pages(url) for url in f.PAGES), fetch=pages)
    changed = served(send_raw_email__rs=SEND_RAW.replace('const FROM_HEADER: &str = "From";',
                                                         'const FROM_HEADER: &str = "Sender";'))
    assert f.stale(vendored, *(changed(url) for url in f.PAGES), fetch=changed)


def test_the_token_goes_with_the_listing_and_with_no_source_file(monkeypatch):
    sent = {}

    def answer(request, timeout):
        sent[request.full_url] = request.get_header("Authorization")
        return io.BytesIO(b"text")

    monkeypatch.setenv("GITHUB_TOKEN", "t0ken")
    monkeypatch.setattr(f.fetch_smithy_required_actions._OPENER, "open", answer)
    assert [f.fetch_url(url) for url in (f.LISTING, f.STATE)] == ["text", "text"]
    assert sent == {f.LISTING: "Bearer t0ken", f.STATE: None}
