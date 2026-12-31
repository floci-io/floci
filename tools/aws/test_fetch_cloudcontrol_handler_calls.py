"""Tests for fetch_cloudcontrol_handler_calls.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import re

import pytest

import fetch_cloudcontrol_handler_calls as f
from test_fetch_access_denied_forms import COMMIT, archive

HEAD = '''
/// The `TypeName`: "{" in a comment is no brace.
pub const TYPE_NAME: &str = "AWS::Test::Thing";
const DESCRIBE_CALL: &str = "test:DescribeThings";
const SDK_CLIENT: &str = "Test";
'''
CALLS = '''
    fn handler_calls(&self, operation: &str) -> &'static [&'static str] {
        // The write, which create and update both make.
        const WRITE: &[&str] = &["test:PutThing"];
        const DESCRIBE: &[&str] = &[DESCRIBE_CALL];
        match operation {
            crate::state::OPERATION_CREATE | crate::state::OPERATION_UPDATE => WRITE,
            crate::state::ACTION_READ => DESCRIBE,
            _ => &[],
        }
    }
'''
CLIENT = '''
    fn relayed_client(&self) -> Option<&'static str> {
        Some(SDK_CLIENT)
    }
'''
ACCOUNT = '''
    fn withheld_call_account(&self, sentence: &str) -> Option<String> {
        Some(relayed_refusal_message(
            sentence,
            RelayedCall::once(SDK_CLIENT, crate::state::HANDLER_REFUSED_CALL_STATUS),
        ))
    }
'''

# The emulator's sentences, as its sources write them.
NATIVE = r'''
pub fn downstream_failure(call: &str) -> String {
    let operation = call.rsplit_once(':').map_or(call, |(_, operation)| operation);
    format!("Error occurred during operation '{operation}'.")
}

pub fn denied_call(call: &str) -> String {
    format!("Access denied for operation '{call}'.")
}

pub const HANDLER_ERROR_INVALID_REQUEST: &str = "InvalidRequest";
pub const HANDLER_ERROR_GENERAL_SERVICE_EXCEPTION: &str = "GeneralServiceException";
pub const HANDLER_ERROR_ACCESS_DENIED: &str = "AccessDenied";
'''
STATE = r'''
pub const STATUS_FAILED: &str = "FAILED";

/// A fresh token: "a random UUID".
pub fn mint_token() -> String {
    ::uuid::Uuid::new_v4().hyphenated().to_string()
}
const HANDLER_REFUSED_CALL_STATUS: u16 = 400;
const HANDLER_DENIED_CALL_STATUS: u16 = 403;

impl EffectFailure {
    fn of_withheld_call(withheld: native::WithheldCall, provider: &dyn NativeResourceProvider,
                        operation: &str) -> Self {
        if operation == OPERATION_CREATE {
            return Self::Owning {
                code: native::HANDLER_ERROR_ACCESS_DENIED,
                detail: match provider.relayed_client() {
                    Some(client) => relayed_refusal_message(
                        withheld.refusal(),
                        RelayedCall::once(client, HANDLER_DENIED_CALL_STATUS),
                    ),
                    None => native::downstream_failure(withheld.call()),
                },
            };
        }
        Self::Owning {
            code: native::HANDLER_ERROR_GENERAL_SERVICE_EXCEPTION,
            detail: native::downstream_failure(withheld.call()),
        }
    }
}

pub fn withheld_read_refusal(type_name: &str, withheld: &native::WithheldCall) -> String {
    handler_failure_message(
        type_name,
        &native::denied_call(withheld.call()),
        native::HANDLER_ERROR_ACCESS_DENIED,
        &mint_token(),
    )
}

pub fn withheld_listing_refusal(type_name: &str, provider: &dyn native::NativeResourceProvider,
                                withheld: &native::WithheldCall) -> String {
    let detail = provider
        .withheld_call_account(withheld.refusal())
        .unwrap_or_else(|| native::downstream_failure(withheld.call()));
    handler_failure_message(type_name, &detail, native::HANDLER_ERROR_INVALID_REQUEST, &mint_token())
}

pub fn handler_failure_message(type_name: &str, detail: &str, handler_error_code: &str, token: &str) -> String {
    format!(
        "{type_name} Handler returned status {STATUS_FAILED}: {detail} \
         (HandlerErrorCode: {handler_error_code}, RequestToken: {token})"
    )
}
'''
RELAYED = r'''
impl<'a> RelayedCall<'a> {
    pub fn once(service: &'a str, status: u16) -> Self {
        Self { service, status, attempts: 1 }
    }
}

pub fn relay_envelope(call: RelayedCall<'_>) -> String {
    relay_envelope_of(call, &new_request_id())
}

pub fn relay_envelope_of(call: RelayedCall<'_>, request_id: &str) -> String {
    format!("{} (SDK Attempt Count: {})", relay_detail_of(call, request_id), call.attempts)
}

pub fn relay_detail_of(call: RelayedCall<'_>, request_id: &str) -> String {
    let RelayedCall { service, status, .. } = call;
    format!(" (Service: {service}, Status Code: {status}, Request ID: {request_id})")
}

pub fn relayed_refusal_message(reason: &str, call: RelayedCall<'_>) -> String {
    format!("{reason}{}", relay_envelope(call))
}
'''

GET_RESOURCE = r'''
            if let Some(withheld) = native.roles().refusal(input.role_arn.as_deref(), provider) {
                return Err(crate::scaffolded::Scaffolded::access_denied(
                    crate::state::withheld_read_refusal(&input.type_name, &withheld),
                ));
            }
'''
LIST_RESOURCES = r'''
//! * `InvalidRequestException` (HTTP 400) — The resource handler has returned that invalid
//!   input from the user has generated a generic exception.
//! * `TypeNotFoundException` (HTTP 404) — The specified extension doesn't exist.
            if let Some(withheld) = native.roles().listing_refusal(input.role_arn.as_deref(), provider, &region) {
                return Err(ListResourcesErrorModeled::InvalidRequestException(
                    InvalidRequestException {
                        message: Some(crate::state::withheld_listing_refusal(
                            &input.type_name,
                            provider,
                            &withheld,
                        )),
                    },
                )
                .into());
            }
'''
SCAFFOLDED = r'''
pub const ACCESS_DENIED_CODE: &str = "AccessDeniedException";
pub const ACCESS_DENIED_STATUS: u16 = 403;
const MODELLED_NOT_FOUND_STATUS: u16 = 404;
const MODELLED_UNSUPPORTED_ACTION_STATUS: u16 = 405;
const CLIENT_FAULT_WIRE_STATUS: u16 = 400;

fn wire_status(modelled: u16) -> u16 {
    if modelled == MODELLED_NOT_FOUND_STATUS || modelled == MODELLED_UNSUPPORTED_ACTION_STATUS {
        CLIENT_FAULT_WIRE_STATUS
    } else {
        modelled
    }
}

impl<E> Scaffolded<E> {
    pub fn access_denied(message: impl Into<String>) -> Self {
        Self::AccessDenied(AccessDeniedException::new(message))
    }
}

impl<E: ModeledError> ScaffoldedError for Scaffolded<E> {
    fn shape_name(&self) -> &'static str {
        match self {
            Self::NotImplemented(_) => "NotImplemented",
            Self::Modeled(e) => e.shape_name(),
            Self::AccessDenied(_) => ACCESS_DENIED_CODE,
        }
    }

    fn http_status(&self) -> u16 {
        match self {
            Self::NotImplemented(_) => 501,
            Self::Modeled(e) => wire_status(e.http_status()),
            Self::AccessDenied(_) => ACCESS_DENIED_STATUS,
        }
    }
}
'''


ROLE_CHECK = '''
from botocore.exceptions import ClientError

_DENIED_PREFIX = "Unable to assume role "
_DENIED_SUFFIX = (
    ": the role is either invalid"
    " or does not grant CloudFormation permission to assume it"
)


def run(ctx):
    try:
        accepted = _create_group(cc, refused_group, wrong_arn)
    except ClientError as exc:
        got = (exc.response["Error"]["Code"], exc.response["Error"].get("Message"))
    code, message = got
    assert code == "AccessDeniedException", (
        f"CreateResource answered {code!r}"
    )
    assert message.startswith(_DENIED_PREFIX) and message.endswith(_DENIED_SUFFIX), (
        f"the refusal message does not read '{_DENIED_PREFIX}<role ARN>{_DENIED_SUFFIX}'"
    )
'''
NOT_FOUND_CHECK = '''
def run(ctx):
    code, message = exc.response["Error"]["Code"], exc.response["Error"].get("Message", "")
    assert code == "ResourceNotFoundException", f"answered {code!r}"
    not_found_prefix = (
        f"{STREAM_TYPE} Handler returned status FAILED: with identifier '{primary}' was not found. (RequestToken: "
    )
    assert message.startswith(not_found_prefix) and message.endswith(")"), (
        f"GetResource on the deleted stream answered the message {message!r}"
    )
'''
ROLE_PATH = "behavioral/cloudcontrol__logs/check_role.py"
SUITE_READ = {"commit": COMMIT, "refusals": f.role_refusals(ROLE_PATH, ROLE_CHECK)}


ROLE_PERMISSIONS = '''
// impl NativeResourceProvider for Nothing {}
/// The session, "minted for the request".
fn session_name() -> String {
    crate::state::mint_token()
}
'''


def provider(body: str, type_name: str = "TYPE_NAME") -> str:
    return (HEAD + "impl NativeResourceProvider for ThingProvider {\n    fn type_name(&self) -> &'static str {\n"
            f"        {type_name}\n    }}\n{body}}}\n")


def pages(source: str) -> dict:
    return {
        f.PROVIDERS: "mod things;\npub mod role_permissions;\n" + NATIVE,
        f.STATE: STATE,
        f.RELAYED: RELAYED,
        f.GET_RESOURCE: GET_RESOURCE,
        f.LIST_RESOURCES: LIST_RESOURCES,
        f.SCAFFOLDED: SCAFFOLDED,
        f.ARCHIVE: SUITE_READ,
        f.RAW + "native/things.rs": source,
        f.RAW + "native/role_permissions.rs": ROLE_PERMISSIONS,
        f.ARCHIVE_URL: '[{"typeName": "AWS::Test::Thing", "primaryIdentifier": ["/properties/Name"], '
                       '"properties": {"Name": {}, "Size": {}, "Arn": {}}, "readOnlyProperties": ["/properties/Arn"], '
                       '"required": ["Size"]}]',
    }


def test_each_operation_has_its_calls_and_the_type_the_properties_a_request_may_set():
    built = f.build(pages(provider(CALLS)).__getitem__)

    assert built["types"] == {"AWS::Test::Thing": {
        "calls": {"create": ["test:PutThing"], "update": ["test:PutThing"], "read": ["test:DescribeThings"]},
        "identifier": ["Name"], "properties": ["Name", "Size"], "required": ["Size"]}}
    assert built["unread"] == []


def test_each_refusal_sentence_is_what_its_function_returns():
    assert f.build(pages(provider(CALLS)).__getitem__)["refusals"] == {
        "downstreamFailure": "Error occurred during operation '{operation}'.",
        "deniedCall": "Access denied for operation '{call}'.",
        "handlerFailure": "{type_name} Handler returned status FAILED: {detail} (HandlerErrorCode: "
                          "{handler_error_code}, RequestToken: {token})",
        "relayed": "{reason} (Service: {service}, Status Code: {status}, Request ID: {request_id}) (SDK Attempt "
                   "Count: {attempts})",
        "deniedCallStatus": 403,
        "relayedAttempts": 1,
        "createCode": "AccessDenied",
        "failedCallCode": "GeneralServiceException",
        "readCode": "AccessDenied",
        "listingCode": "InvalidRequest",
        "readError": "AccessDeniedException",
        "readStatus": 403,
        "listingError": "InvalidRequestException",
        "listingStatus": 400,
        "mintedSession": True,
        "unassumableRole": {
            "error": "AccessDeniedException", "status": 403,
            "message": "Unable to assume role {role_ARN}: the role is either invalid or does not grant CloudFormation "
                       "permission to assume it",
            "checks": [ROLE_PATH]}}


def test_each_cloud_control_check_recording_a_refusal_with_a_place_is_read_and_others_are_not():
    suite = f.suite_refusals(archive({
        ROLE_PATH: ROLE_CHECK,
        "behavioral/cloudcontrol__cloudformation__logs/check_gone.py": NOT_FOUND_CHECK,
        "behavioral/fis/check_role.py": ROLE_CHECK,
        "behavioral/cloudcontrol__logs/check_none.py": "def run(ctx):\n    pass\n"}))

    assert suite == {"commit": COMMIT, "refusals": SUITE_READ["refusals"]}
    assert suite["refusals"] == [{"check": ROLE_PATH, "error": "AccessDeniedException",
                                  "message": "Unable to assume role {role_ARN}: the role is either invalid or does "
                                             "not grant CloudFormation permission to assume it"}]


@pytest.mark.parametrize("page, written, instead", [
    ("native/role_permissions.rs", "crate::state::mint_token()", '"AWSCloudControl".to_string()'),
    ("state.rs", "Uuid::new_v4()", "Uuid::now_v7()"),
])
def test_a_session_named_another_way_fails_the_read(page, written, instead):
    read = pages(provider(CALLS))
    url = f.STATE if page == "state.rs" else f.RAW + page
    assert written in read[url]
    read[url] = read[url].replace(written, instead)

    with pytest.raises(ValueError, match="session"):
        f.build(read.__getitem__)


def test_checks_recording_the_refusal_two_ways_fail_the_read():
    other = ROLE_CHECK.replace("_DENIED_PREFIX = \"Unable", "_DENIED_PREFIX = \"Could not")
    read = pages(provider(CALLS))
    read[f.ARCHIVE] = {"commit": COMMIT, "refusals": SUITE_READ["refusals"] + f.role_refusals("b/check_x.py", other)}

    with pytest.raises(ValueError, match="2 ways"):
        f.build(read.__getitem__)


def test_no_check_recording_the_refusal_fails_the_read():
    read = pages(provider(CALLS))
    read[f.ARCHIVE] = {"commit": COMMIT, "refusals": []}

    with pytest.raises(ValueError, match="0 ways"):
        f.build(read.__getitem__)


def test_a_refusal_under_an_error_the_scaffold_gives_no_status_of_fails_the_read():
    read = pages(provider(CALLS))
    read[f.ARCHIVE] = {"commit": COMMIT, "refusals": f.role_refusals(
        ROLE_PATH, ROLE_CHECK.replace('code == "AccessDeniedException"', 'code == "ForbiddenException"'))}

    with pytest.raises(ValueError, match="ForbiddenException"):
        f.build(read.__getitem__)


@pytest.mark.parametrize("written, instead, match", [
    ('assert code == "AccessDeniedException"', 'assert code in ("AccessDeniedException", "Denied")', "0 strings"),
    ('assert code == "AccessDeniedException"', 'assert code == "Denied"\n    assert code == "AccessDeniedException"',
     "2 strings"),
    ("message.startswith(_DENIED_PREFIX)", "message.startswith(prefix_of(exc))", "does not read"),
])
def test_a_recorded_refusal_written_another_way_fails_rather_than_go_missing(written, instead, match):
    assert written in ROLE_CHECK

    with pytest.raises(ValueError, match=match):
        f.role_refusals(ROLE_PATH, ROLE_CHECK.replace(written, instead))


def test_a_listing_error_the_scaffold_answers_at_another_status_is_read_at_that_one():
    read = pages(provider(CALLS))
    read[f.LIST_RESOURCES] = (read[f.LIST_RESOURCES]
                              .replace("ErrorModeled::InvalidRequestException(", "ErrorModeled::TypeNotFoundException(")
                              .replace(" InvalidRequestException {", " TypeNotFoundException {"))

    refusals = f.build(read.__getitem__)["refusals"]

    assert (refusals["listingError"], refusals["listingStatus"]) == ("TypeNotFoundException", 400)


@pytest.mark.parametrize("page, written, instead", [
    ("native", "let operation = call.rsplit_once(':')", "let operation = call.split(':').last()"),
    ("native", "format!(\"Access denied for operation '{call}'.\")", "self.denied.clone()"),
    ("state", "RelayedCall::once(client, HANDLER_DENIED_CALL_STATUS)", "RelayedCall::retried(client)"),
    ("state", "{detail} \\\n", "{detail}\\n"),
    ("relayed", "call.attempts", "call.attempts + 1"),
    ("relayed", "relay_envelope_of(call, &new_request_id())", "envelope::of(call)"),
    ("state", "if operation == OPERATION_CREATE", "if self.creates()"),
    ("state", "code: native::HANDLER_ERROR_GENERAL_SERVICE_EXCEPTION", "code: self.code()"),
    ("state", "native::HANDLER_ERROR_INVALID_REQUEST, &mint_token()", "INVALID, &mint_token()"),
    ("state", ".withheld_call_account(withheld.refusal())", ".account()"),
    ("native", 'HANDLER_ERROR_ACCESS_DENIED: &str = "AccessDenied"', 'ACCESS_DENIED: &str = "AccessDenied"'),
    ("get", "Scaffolded::access_denied(", "Scaffolded::forbidden("),
    ("list", "ListResourcesErrorModeled::InvalidRequestException(", "ListResourcesErrorModeled::Other("),
    ("list", "`InvalidRequestException` (HTTP 400)", "`InvalidRequestException`"),
    ("scaffolded", "Self::AccessDenied(_) => ACCESS_DENIED_STATUS", "Self::AccessDenied(_) => 403"),
    ("scaffolded", "Self::Modeled(e) => wire_status(e.http_status())", "Self::Modeled(e) => e.http_status()"),
])
def test_a_sentence_written_another_way_fails_rather_than_go_missing(page, written, instead):
    read = pages(provider(CALLS))
    url = {"native": f.PROVIDERS, "state": f.STATE, "relayed": f.RELAYED, "get": f.GET_RESOURCE,
           "list": f.LIST_RESOURCES, "scaffolded": f.SCAFFOLDED}[page]
    assert written in read[url], written
    read[url] = read[url].replace(written, instead)

    with pytest.raises(ValueError):
        f.build(read.__getitem__)


def providers(source: str, **constants: dict) -> tuple[dict, list]:
    own = dict(re.findall(r'const (\w+): &str = "([^"]*)";', source))
    return f.providers("things", source, {"things": own, **constants}, {"HANDLER_REFUSED_CALL_STATUS": "400"})


def test_a_relayed_client_is_recorded():
    found, _ = providers(provider(CALLS + CLIENT))

    assert found["AWS::Test::Thing"]["client"] == "Test"


def test_the_account_a_provider_gives_of_a_withheld_call_is_recorded_with_a_constant_another_module_holds():
    source = provider(CALLS + ACCOUNT).replace('const SDK_CLIENT: &str = "Test";',
                                               "use super::others::SDK_CLIENT;")

    found, _ = providers(source, others={"SDK_CLIENT": "TestLogs"})

    assert found["AWS::Test::Thing"]["account"] == {"client": "TestLogs", "status": 400}


def test_an_account_written_another_way_fails_rather_than_go_missing():
    with pytest.raises(ValueError):
        providers(provider(CALLS + ACCOUNT.replace("RelayedCall::once", "RelayedCall::retried")))


def test_a_provider_whose_type_is_no_constant_is_unread():
    assert providers(provider(CALLS, "self.kind.type_name()")) == ({}, ["things.rs ThingProvider"])


def test_a_provider_publishing_no_call_is_left_out():
    assert providers(provider("")) == ({}, [])


@pytest.mark.parametrize("written, instead", [
    ("OPERATION_CREATE | crate::state::OPERATION_UPDATE => WRITE", "OPERATION_CREATE => self.calls()"),
    ('&["test:PutThing"]', '&["PutThing"]'),
    ("match operation", "calls_of"),
])
def test_calls_given_another_way_fail_rather_than_go_missing(written, instead):
    source = provider(CALLS.replace(written, instead))

    with pytest.raises(ValueError):
        providers(source)


def test_a_nested_primary_identifier_is_refused():
    with pytest.raises(ValueError):
        f.top_level("AWS::Test::Thing", ["/properties/Settings/Name"])


def test_no_provider_at_all_fails():
    with pytest.raises(ValueError):
        f.build(pages("").__getitem__)


def test_an_unreadable_source_is_told_apart_from_a_stale_file():
    def unreadable(url):
        raise OSError("offline")

    assert f.main(["--verify"], fetch=unreadable) == 2
