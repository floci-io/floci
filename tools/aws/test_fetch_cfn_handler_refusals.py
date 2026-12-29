"""Tests for fetch_cfn_handler_refusals.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import pytest

import fetch_cfn_handler_refusals as f
from fetch_access_denied_forms import ARCHIVE

SERVICE_ROLE = '''
/// The session a handler's calls are made under.
const SESSION_NAME: &str = "AWSCloudFormation";
/// The class an unauthorized call is reported under.
pub const ACCESS_DENIED: &str = "AccessDenied";
'''
ROLE_TRUST = r'''
pub fn role_trust_refusal(role_arn: &str, iam: &IamState) -> Option<String> {
    if !names_an_iam_role(role_arn) {
        return Some(unassumable_role(role_arn));
    }
    let role = iam.roles.values().find(|role| role.arn == role_arn)?;
    match admits_service_principal(document, SERVICE_PRINCIPAL) {
        None | Some(true) => None,
        Some(false) => Some(unassumable_role(role_arn)),
    }
}

/// The `ValidationError` message: "{" in a comment is no brace.
pub fn unassumable_role(role_arn: &str) -> String {
    format!("Role {role_arn} is invalid or cannot be assumed")
}

pub fn refuse_unassumable_role<Eng: Send + Sync + 'static, E>(
    engine: &Eng,
    role_arn: Option<&str>,
) -> Result<(), crate::scaffolded::Scaffolded<E>> {
    if !names_an_iam_role(role_arn) {
        return Err(crate::scaffolded::Scaffolded::validation_error(
            unassumable_role(role_arn),
        ));
    }
    match role_trust_refusal(role_arn, &iam.lock()) {
        Some(message) => Err(crate::scaffolded::Scaffolded::validation_error(message)),
        None => Ok(()),
    }
}
'''
PASS_ROLE = r'''
use super::calling_principal::Caller;

/// The IAM action handing a role to a service asks for.
pub const PASS_ROLE: &str = "iam:PassRole";

const MAX_PROPERTY_DEPTH: usize = 8;

pub fn principal_of<Eng: Send + Sync + 'static>(
    engine: &Eng,
    ctx: &::smithy_server_runtime::OperationContext<'_>,
    role_arn: Option<&str>,
) -> Arc<Caller> {
    match role_arn {
        // A `Caller` that names nobody.
        Some(_) => Arc::new(Caller::default()),
        None => Arc::new(Caller::of(engine, ctx)),
    }
}

pub fn refusal(properties: &Value) -> Option<super::provisioning::Refusal> {
    let principal = PRINCIPAL.try_with(Arc::clone).ok()?;
    passed_roles(properties)
        .into_iter()
        .find_map(|role| principal.unauthorized_message(PASS_ROLE, &role))
        .map(|message| super::provisioning::Refusal {
            code: super::service_role::ACCESS_DENIED.to_string(),
            message,
        })
}

pub fn passed_roles(properties: &Value) -> Vec<String> {
    let mut found = Vec::new();
    collect_roles(properties, 0, &mut found);
    found
}

fn collect_roles(value: &Value, depth: usize, found: &mut Vec<String>) {
    if depth > MAX_PROPERTY_DEPTH {
        return;
    }
    match value {
        Value::Object(members) => {
            for (name, member) in members {
                if let Some(role) = member.as_str() {
                    if names_a_role(name)
                        && ::service_common::arn::IAM_ROLE.admits(role)
                        && !found.iter().any(|held| held == role)
                    {
                        found.push(role.to_string());
                    }
                }
                collect_roles(member, depth + 1, found);
            }
        }
        Value::Array(items) => {
            for item in items {
                collect_roles(item, depth + 1, found);
            }
        }
        _ => {}
    }
}

/// `Role`, `ServiceRole`, with or without the `Arn` suffix.
fn names_a_role(name: &str) -> bool {
    let stem = name
        .strip_suffix("Arn")
        .or_else(|| name.strip_suffix("ARN"))
        .unwrap_or(name);
    stem.ends_with("Role")
}
'''
PROVISIONING = '''
mod sdk_diagnostics;
pub(in crate::state) use sdk_diagnostics::*;
'''
OWNER = r'''
use super::*;

impl Owner {
    pub(super) fn reported_by_a_resource_provider(self) -> bool {
        !matches!(
            self,
            Self::NestedStack
                | Self::ElbListenerCertificate
                | Self::Builtin(Provisioner::AccessAnalyzerResource(_))
        )
    }

    pub(super) fn reports_a_refusal_through_a_provider(self, code: &str) -> bool {
        if matches!(self, Self::Builtin(Provisioner::AccessAnalyzerResource(_))) {
            return code == super::HANDLER_ERROR_ALREADY_EXISTS;
        }
        self.reported_by_a_resource_provider()
    }
}

pub(in crate::state) fn owner_for(resource_type: &str) -> Option<Owner> {
    if resource_type == nested_stack::CLOUDFORMATION_STACK {
        return Some(Owner::NestedStack);
    }
    if resource_type == elbv2_listener_certificate::ELB_LISTENER_CERTIFICATE {
        return Some(Owner::ElbListenerCertificate);
    }
    provisioner_for(resource_type).map(Owner::Builtin)
}
'''
PROVISIONER_FOR = r'''
use super::*;

pub(crate) fn provisioner_for(resource_type: &str) -> Option<Provisioner> {
    match resource_type {
        access_analyzer::ACCESSANALYZER_ANALYZER | access_analyzer::ACCESSANALYZER_ARCHIVE_RULE => {
            access_analyzer_provisioner_for(resource_type).map(Provisioner::AccessAnalyzerResource)
        }
        _ => None,
    }
}
'''
NESTED_STACK = '''
pub(super) const CLOUDFORMATION_STACK: &str = "AWS::CloudFormation::Stack";
'''
LISTENER_CERTIFICATE = '''
pub(super) const ELB_LISTENER_CERTIFICATE: &str =
    "AWS::ElasticLoadBalancingV2::ListenerCertificate";
'''
ACCESS_ANALYZER = '''
pub(in crate::state) const ACCESSANALYZER_ANALYZER: &str = "AWS::AccessAnalyzer::Analyzer";
pub(in crate::state) const ACCESSANALYZER_ARCHIVE_RULE: &str = "AWS::AccessAnalyzer::ArchiveRule";
'''
COMMON_ARN = '''
/// An IAM role a service assumes.
pub const IAM_ROLE: Requirement = Requirement {
    vendor: "iam",
    resource_type: Some("role"),
    label: "an IAM role",
};
'''
RECONCILE = r'''
fn update_walk() {
                let applied = match owner_for(&resource.resource_type) {
                    Some(provisioner) => {
                        match crate::state::pass_role::refusal(&deployed_properties) {
                            Some(refused) => Err(refused),
                            None => Box::pin(crate::state::service_role::on_resource(
                                crate::state::service_role::target_of(&resource),
                                provisioner.update(
                                    ctx,
}

fn create_walk() {
                match crate::state::pass_role::refusal(&asked.properties) {
                    Some(refused) => Err(refused),
                    None => Box::pin(crate::state::service_role::on_resource(
                        crate::state::service_role::target_of(&asked),
                        provisioner.create(ctx, region, &asked, &tags, &stack.capabilities),
                    ))
}
'''
SCAFFOLDED = r'''
impl<E> Scaffolded<E> {
    pub fn validation_error(message: impl Into<String>) -> Self {
        Self::ValidationError(ValidationException::new(message))
    }
}

impl<E: ModeledError> ScaffoldedError for Scaffolded<E> {
    fn http_status(&self) -> u16 {
        match self {
            Self::NotImplemented(_) => 501,
            Self::Modeled(e) => e.http_status(),
            Self::ValidationError(_) | Self::ValidationException(_) => 400,
        }
    }

    fn query_error_code(&self) -> Option<&'static str> {
        match self {
            Self::NotImplemented(_) => None,
            Self::Modeled(e) => e.query_error_code(),
            Self::ValidationError(_) => Some("ValidationError"),
            Self::ValidationException(_) => None,
        }
    }
}
'''
DIAGNOSTICS = r'''
use super::*;

pub(in crate::state) const HANDLER_ERROR_ALREADY_EXISTS: &str = "AlreadyExists";

pub(super) const SDK_SERVICE_NAMES: &[(&str, &str, SdkDiagnostic)] = &[
    ("sqs", "Sqs", SdkDiagnostic::Attempts),
    ("logs", "CloudWatchLogs", SdkDiagnostic::EnvelopeOnRefusedRequest),
    ("monitoring", "AmazonCloudWatch", SdkDiagnostic::Proxied),
];
const SDK_SHARED_NAME_SERVICES: &[(&str, &str, &str, SdkDiagnostic)] = &[
    (SEARCH_SIGNING_NAME, "CreateDomain", SEARCH_SDK_NAME, SdkDiagnostic::Operation),
];
const SEARCH_SIGNING_NAME: &str =
    "es";
const SEARCH_SDK_NAME: &str = "OpenSearch";
const SDK_SHARED_NAME_PREFIXES: &[(&str, &str, &str, SdkDiagnostic)] = &[
    ("execute-api", "/v2/", "ApiGatewayV2", SdkDiagnostic::Envelope),
];
const SDK_SURFACE_PROVIDERS: &[(&str, &str, &str, &str, SdkDiagnostic)] = &[];
const SDK_PROVIDER_SHAPES: &[(&str, &str, SdkDiagnostic)] = &[
    ("monitoring", CLOUDWATCH_PUT_METRIC_ALARM, SdkDiagnostic::Attempts),
];
const SDK_PROVIDER_SERVICE_NAMES: &[(&str, &str, &str)] = &[
    ("monitoring", CLOUDWATCH_PUT_METRIC_ALARM, "CloudWatch"),
];
const CLOUDWATCH_PUT_METRIC_ALARM: &str = "PutMetricAlarm";

pub(super) enum SdkDiagnostic {
    Attempts,
    Operation,
    Envelope,
    EnvelopeOnRefusedRequest,
    Proxied,
}

pub(super) const SDK_EXTENDED_REQUEST_ID_SERVICES: &[&str] = &["s3", "kinesis"];
pub(super) const SDK_SHORT_REQUEST_ID_SERVICES: &[&str] = &["s3"];
pub(super) const SDK_SHORT_REQUEST_ID_CHARACTERS: usize = 16;
pub(super) const SDK_EXTENDED_REQUEST_ID_CHARACTERS: usize = 64;

pub(super) fn sdk_request_ids(signing_name: &str) -> String {
    if !SDK_EXTENDED_REQUEST_ID_SERVICES.contains(&signing_name) {
        return format!("Request ID: {}", crate::state::new_request_id());
    }
    format!(
        "Request ID: {request_id}, Extended Request ID: {}",
        crate::state::new_identifier_digits("sdk-extended-request", SDK_EXTENDED_REQUEST_ID_CHARACTERS),
    )
}

pub(super) fn sdk_diagnostic_as(
    sdk_service: Option<&str>,
    signing_name: &str,
    operation: Option<&str>,
    status: u16,
    code: &str,
) -> Option<String> {
    let envelope = || {
        format!(
            "(Service: {service}, Status Code: {status}, {})",
            sdk_request_ids(signing_name),
        )
    };
    match shape {
        SdkDiagnostic::Attempts => Some(format!(
            "{} (SDK Attempt Count: {})",
            envelope(),
            sdk_attempt_count(code),
        )),
        SdkDiagnostic::Operation => operation.map(|operation| {
            format!(
                "(Service: {service}; Operation: {operation}; Status Code: {status}; \
                 Error Code: {code}; {})",
                sdk_request_ids(signing_name),
            )
        }),
        SdkDiagnostic::Envelope => Some(envelope()),
        SdkDiagnostic::EnvelopeOnRefusedRequest => {
            (handler_error_code(code) == HANDLER_ERROR_INVALID_REQUEST).then(envelope)
        }
        SdkDiagnostic::Proxied => Some(format!(
            "(Service: {service}; Status Code: {status}; Error Code: {code}; {}; \
             Proxy: {SDK_DIRECT_CALL_PROXY})",
            sdk_request_ids(signing_name),
        )),
    }
}

pub(super) const SDK_DIRECT_CALL_PROXY: &str = "null";
pub(super) const SDK_RETRIED_ATTEMPTS: u32 = 3;
pub(super) const SDK_SINGLE_ATTEMPT: u32 = 1;
pub(super) const SDK_RETRIED_CLASSES: [&str; 1] =
    [HANDLER_ERROR_THROTTLING];

pub(super) const HANDLER_ERROR_CLASSES: &[(&str, &[&str])] = &[
    (HANDLER_ERROR_ACCESS_DENIED, &["AccessDenied", "Forbidden"]),
    (HANDLER_ERROR_THROTTLING, &["Throttl"]),
];
pub(crate) const HANDLER_ERROR_ACCESS_DENIED: &str = "AccessDenied";
pub(crate) const HANDLER_ERROR_THROTTLING: &str = "Throttling";
pub(crate) const HANDLER_ERROR_INVALID_REQUEST: &str = "InvalidRequest";

pub(in crate::state) fn handler_error_code(code: &str) -> &'static str {
    HANDLER_ERROR_CLASSES
        .iter()
        .find(|(_, fragments)| fragments.iter().any(|fragment| code.contains(fragment)))
        .map_or(HANDLER_ERROR_INVALID_REQUEST, |(class, _)| class)
}

fn quoted_provider_message(message: &str, token: &str, class: &str) -> String {
    format!(
        "{} (RequestToken: {token}, HandlerErrorCode: {class})",
        handler_returned_message(message),
    )
}

fn handler_returned_message(message: &str) -> String {
    format!("Resource handler returned message: \"{message}\"")
}

pub(super) fn denied_by_the_service_role(signing_name: &str, operation: Option<&str>) -> Option<Refusal> {
    Some(Refusal {
        message: sdk_message(signing_name, UNAUTHORIZED_STATUS, UNAUTHORIZED_CODE, &message),
    })
}
const UNAUTHORIZED_STATUS: u16 = 403;
const UNAUTHORIZED_CODE: &str = "AccessDeniedException";
'''
TAGGING = r'''
pub(super) const UNAUTHORIZED_TAGGING_OPERATION: &str = "UnauthorizedTaggingOperation";
const TAGGING_PERMISSION_GUIDANCE: &str = "Encountered a permissions error performing a \
     tagging operation.";

pub(super) fn tagging_permission_message(nested: &str) -> String {
    format!("{TAGGING_PERMISSION_GUIDANCE} {nested}")
}

const TAG_WRITING_VERBS: &[&str] = &[
    "Add", "Remove",
];

pub(super) fn applies_tags(operation: &str) -> bool {
    if let Some(resource) = operation
        .strip_prefix("Untag")
        .or_else(|| operation.strip_prefix("Tag"))
    {
        return resource.starts_with(|first: char| first.is_ascii_uppercase());
    }
    TAG_WRITING_VERBS
        .iter()
        .any(|verb| operation.strip_prefix(verb).is_some_and(|rest| rest.starts_with("Tags")))
}
'''
SQS_CHECK = ('Resource handler returned message: "User: arn:aws:sts::<account>:assumed-role/r/<session> is not '
             'authorized to perform: sqs:createqueue on resource: q because no identity-based policy allows the '
             'sqs:createqueue action \\(Service: Sqs, Status Code: 403, Request ID: [0-9a-f-]{36}\\) '
             '\\(SDK Attempt Count: \\d+\\)" \\(RequestToken: [0-9a-f-]{36}, HandlerErrorCode: AccessDenied\\)')
LOGS_CHECK = ('is not authorized to perform: logs:CreateLogGroup on resource: g because no identity-based policy '
              'allows the logs:CreateLogGroup action (Service: CloudWatchLogs, Status Code: 400, Request ID: <id>) '
              '(SDK Attempt Count: <n>)"')


# The emulator's Smithy model's operations, with the members of their input, and the handler of each.
OPERATIONS = {"CreateStack": ["StackName", "RoleARN"], "CreateStackSet": ["StackSetName", "AdministrationRoleARN"],
              "DescribeStacks": ["StackName"]}


def smithy(modelled: dict[str, list[str]]) -> str:
    """A Smithy model of one service with `modelled`'s operations, each taking an input of its members."""
    namespace = "com.amazonaws.cloudformation#"
    shapes = {namespace + "CloudFormation": {"type": "service", "operations": [
        {"target": namespace + name} for name in modelled]}}
    for name, members in modelled.items():
        shapes[namespace + name] = {"type": "operation", "input": {"target": namespace + name + "Input"}}
        shapes[namespace + name + "Input"] = {"type": "structure", "members": {
            member: {"target": "smithy.api#String"} for member in members}}
    return json.dumps({"smithy": "2.0", "shapes": shapes})
CREATE_STACK = """
    async fn create_stack(&self, input: CreateStackInput) -> Result<CreateStackOutput, Error> {
        // Refused the way refuse_unassumable_role(input.stack_name) words it.
        crate::state::refuse_unassumable_role(&*self.engine, input.role_arn.as_deref())?;
        let now = ::std::time::SystemTime::now();
    }
"""
CREATE_STACK_SET = """
    async fn create_stack_set(&self, input: CreateStackSetInput) -> Result<CreateStackSetOutput, Error> {
        crate::state::refuse_unassumable_role(
            &*self.engine,
            input.administration_role_arn.as_deref(),
        )?;
    }
"""
DESCRIBE_STACKS = """
    async fn describe_stacks(&self, input: DescribeStacksInput) -> Result<DescribeStacksOutput, Error> {
        let stacks = crate::state::stacks(&*self.engine);
    }
"""


def pages(quoted: dict[str, list[str]] | None = None, **replaced: str) -> dict:
    modules = {f.url(f.SERVICE_ROLE): SERVICE_ROLE, f.url(f.DIAGNOSTICS): DIAGNOSTICS, f.url(f.TAGGING): TAGGING,
               f.url(f.ROLE_TRUST): ROLE_TRUST, f.SCAFFOLDED: SCAFFOLDED, f.url(f.PASS_ROLE): PASS_ROLE,
               f.url(f.RECONCILE): RECONCILE, f.COMMON_ARN: COMMON_ARN, f.url(("provisioning",)): PROVISIONING,
               f.url(f.OWNER): OWNER, f.url(f.PROVISIONER_FOR): PROVISIONER_FOR,
               f.url(("provisioning", "nested_stack")): NESTED_STACK,
               f.url(("provisioning", "elbv2_listener_certificate")): LISTENER_CERTIFICATE,
               f.url(("provisioner", "access_analyzer")): ACCESS_ANALYZER,
               f.OPS + "create_stack.rs": CREATE_STACK, f.OPS + "create_stack_set.rs": CREATE_STACK_SET,
               f.OPS + "describe_stacks.rs": DESCRIBE_STACKS, f.MODEL: smithy(OPERATIONS)}
    named = {"scaffolded": f.SCAFFOLDED, "common_arn": f.COMMON_ARN, "create_stack": f.OPS + "create_stack.rs",
             "model": f.MODEL}
    modules.update({named.get(module) or f.url(tuple(module.split("/"))): source
                    for module, source in replaced.items()})
    modules[ARCHIVE] = {"commit": "abc123", "quoted": quoted if quoted is not None else {
        "behavioral/sqs/check_a.py": [SQS_CHECK], "behavioral/logs/check_b.py": [LOGS_CHECK]}}
    return modules


def built(quoted=None, **replaced) -> dict:
    return f.build(pages(quoted, **replaced).__getitem__)


def test_every_table_is_read_with_each_constant_resolved_to_its_value():
    result = built()
    assert result["sessionName"] == "AWSCloudFormation"
    assert result["unauthorized"] == {"status": 403, "code": "AccessDeniedException"}
    assert result["services"]["sqs"] == {"name": "Sqs", "shape": "Attempts"}
    assert result["sharedNames"] == [
        {"signingName": "es", "operation": "CreateDomain", "name": "OpenSearch", "shape": "Operation"}]
    assert result["sharedPrefixes"] == [
        {"signingName": "execute-api", "uriPrefix": "/v2/", "name": "ApiGatewayV2", "shape": "Envelope"}]
    assert result["surfaceProviders"] == []
    assert result["providerShapes"] == [
        {"signingName": "monitoring", "operation": "PutMetricAlarm", "shape": "Attempts"}]
    assert result["providerNames"] == [
        {"signingName": "monitoring", "operation": "PutMetricAlarm", "name": "CloudWatch"}]
    assert result["attempts"] == {"retried": 3, "single": 1, "retriedClasses": ["Throttling"]}
    assert result["handlerErrorClasses"] == [{"class": "AccessDenied", "fragments": ["AccessDenied", "Forbidden"]},
                                             {"class": "Throttling", "fragments": ["Throttl"]}]
    assert result["defaultClass"] == "InvalidRequest"
    assert result["unassumableRole"] == {"message": "Role {role_arn} is invalid or cannot be assumed",
                                         "code": "ValidationError", "status": 400,
                                         "members": {"CreateStack": "RoleARN",
                                                     "CreateStackSet": "AdministrationRoleARN"}}
    assert result["passRole"] == {"action": "iam:PassRole", "suffixes": ["Arn", "ARN"], "stem": "Role", "fromDepth": 0,
                                  "maxDepth": 8,
                                  "roleArn": {"vendor": "iam", "type": "role"}, "asCaller": True,
                                  "handlers": ["create", "update"], "code": "AccessDenied"}


@pytest.mark.parametrize("module, written, instead", [
    ("pass_role", 'stem.ends_with("Role")', 'stem.contains("Role")'),
    ("pass_role", "if depth > MAX_PROPERTY_DEPTH {", "if depth > 3 {"),
    ("pass_role", "collect_roles(item, depth + 1, found);", "collect_roles(item, depth, found);"),
    ("pass_role", "collect_roles(properties, 0, &mut found);", "collect_roles(properties, 0, &mut found).sort();"),
    ("pass_role", "Some(_) => Arc::new(Caller::default())", "Some(role) => Arc::new(Caller::assuming(role))"),
    ("pass_role", "::service_common::arn::IAM_ROLE.admits(role)", "role.starts_with(\"arn:\")"),
    ("common_arn", 'resource_type: Some("role"),', "resource_type: None,"),
    ("common_arn", "pub const IAM_ROLE:", "pub const IAM_ROLE_OR_USER:"),
    ("pass_role", "super::service_role::ACCESS_DENIED", "\"Denied\""),
    ("provisioning/reconcile", "match crate::state::pass_role::refusal(&deployed_properties) {",
     "match crate::state::type_policy::refusal(&deployed_properties) {"),
])
def test_a_passed_role_read_another_way_fails_the_read(module, written, instead):
    source = {"pass_role": PASS_ROLE, "provisioning/reconcile": RECONCILE, "common_arn": COMMON_ARN}[module]
    assert written in source, written
    changed = source.replace(written, instead)
    if module == "provisioning/reconcile":
        changed = changed.replace("match crate::state::pass_role::refusal(&asked.properties) {",
                                  "match crate::state::type_policy::refusal(&asked.properties) {")

    with pytest.raises(f.Unresolved):
        built(**{module: changed})


def test_the_types_reported_in_cloudformations_own_words_are_read_with_the_codes_still_quoted():
    assert built()["ownWords"] == {"AWS::AccessAnalyzer::Analyzer": ["AlreadyExists"],
                                   "AWS::AccessAnalyzer::ArchiveRule": ["AlreadyExists"],
                                   "AWS::CloudFormation::Stack": [],
                                   "AWS::ElasticLoadBalancingV2::ListenerCertificate": []}


@pytest.mark.parametrize("written, instead", [
    ("return Some(Owner::NestedStack);", "return Some(Owner::Nested);"),
    ("!matches!(", "matches!("),
    ("        self.reported_by_a_resource_provider()\n", "        true\n"),
    ("if matches!(self, Self::Builtin(Provisioner::AccessAnalyzerResource(_))) {",
     "if matches!(self, Self::Builtin(Provisioner::Other(_))) {"),
    ("use super::*;", "use super::owner_for;"),
])
def test_an_own_words_type_read_another_way_fails_the_read(written, instead):
    assert written in OWNER, written

    with pytest.raises(f.Unresolved):
        built(**{"provisioning/owner": OWNER.replace(written, instead, 1)})


def test_a_type_no_provisioner_arm_resolves_fails_the_read():
    with pytest.raises(f.Unresolved):
        built(**{"provisioner/provisioner_for": PROVISIONER_FOR.replace(".map(Provisioner::AccessAnalyzerResource)",
                                                                        ".map(Provisioner::Analyzer)")})


def test_each_handler_the_walk_asks_for_a_passed_role_before_is_read():
    only_create = RECONCILE.replace("match crate::state::pass_role::refusal(&deployed_properties) {",
                                    "match crate::state::type_policy::refusal(&deployed_properties) {")

    assert built(**{"provisioning/reconcile": only_create})["passRole"]["handlers"] == ["create"]


@pytest.mark.parametrize("module, written, instead", [
    ("service_role_trust", "Some(false) => Some(unassumable_role(role_arn))", 'Some(false) => Some("no".into())'),
    ("service_role_trust", "validation_error(message)", "validation_error(format!(\"{message}!\"))"),
    ("service_role_trust", "Role {role_arn} is invalid", "Role {arn} is invalid"),
    ("scaffolded", 'Self::ValidationError(_) => Some("ValidationError")', "Self::ValidationError(_) => code()"),
    ("scaffolded", "Self::ValidationException(_) => 400", "Self::ValidationException(_) => status()"),
])
def test_a_role_refusal_written_another_way_fails_the_read(module, written, instead):
    source = {"service_role_trust": ROLE_TRUST, "scaffolded": SCAFFOLDED}[module]
    assert written in source, written

    with pytest.raises(f.Unresolved):
        built(**{module: source.replace(written, instead)})


@pytest.mark.parametrize("module, written, instead", [
    ("create_stack", "input.role_arn.as_deref()", "role.as_deref()"),
    ("create_stack", "input.role_arn.as_deref()", "input.role.as_deref()"),
    ("create_stack", "let now", "crate::state::refuse_unassumable_role(&*self.engine, input.stack_name.as_deref())?;"
                                "\n        let now"),
])
def test_an_operation_refusing_a_role_other_than_as_one_member_of_its_input_fails_the_read(module, written, instead):
    assert written in CREATE_STACK, written

    with pytest.raises(f.Unresolved):
        built(**{module: CREATE_STACK.replace(written, instead)})


def test_a_model_no_handler_of_which_refuses_a_role_fails_the_read():
    with pytest.raises(f.Unresolved):
        built(model=smithy({"DescribeStacks": ["StackName"]}))


def test_a_model_of_two_services_fails_the_read():
    two = json.loads(smithy(OPERATIONS))
    two["shapes"]["com.amazonaws.cloudformation#Other"] = {"type": "service", "operations": []}
    with pytest.raises(f.Unresolved, match="2 services"):
        built(model=json.dumps(two))


def test_each_shape_is_worded_as_its_arm_formats_it():
    shapes = built()["shapes"]
    assert shapes["envelope"] == {"template": "(Service: {service}, Status Code: {status}, {ids})"}
    assert shapes["Attempts"] == {"template": "{envelope} (SDK Attempt Count: {attempts})"}
    assert shapes["Operation"] == {"template": "(Service: {service}; Operation: {operation}; Status Code: {status}; "
                                               "Error Code: {code}; {ids})", "needsOperation": True}
    assert shapes["Envelope"] == {"template": "{envelope}"}
    assert shapes["EnvelopeOnRefusedRequest"] == {"template": "{envelope}", "onlyClass": "InvalidRequest"}
    assert shapes["Proxied"] == {"template": "(Service: {service}; Status Code: {status}; Error Code: {code}; {ids};"
                                             " Proxy: null)"}


def test_the_request_ids_the_report_and_the_tagging_wrapper_are_read():
    result = built()
    assert result["requestIds"] == {
        "one": "Request ID: {request_id}", "extended": "Request ID: {request_id}, Extended Request ID: {extended}",
        "extendedServices": ["s3", "kinesis"], "shortServices": ["s3"], "shortCharacters": 16,
        "extendedCharacters": 64}
    assert result["report"] == {"envelope": "{quoted} (RequestToken: {token}, HandlerErrorCode: {class})",
                                "quoted": 'Resource handler returned message: "{message}"'}
    assert result["tagging"] == {
        "class": "UnauthorizedTaggingOperation",
        "message": "Encountered a permissions error performing a tagging operation. {message}",
        "operationPrefixes": ["Untag", "Tag"], "writingVerbs": ["Add", "Remove"], "verbObject": "Tags"}


def test_what_the_suite_records_on_aws_is_kept_by_service_with_its_checks():
    result = built()
    assert result["observed"] == {
        "CloudWatchLogs": {"status": 400, "shape": "Attempts", "spelling": "named",
                           "checks": ["behavioral/logs/check_b.py"]},
        "Sqs": {"status": 403, "shape": "Attempts", "spelling": "lower", "checks": ["behavioral/sqs/check_a.py"]},
    }
    assert result["_source"]["commit"] == "abc123"


def test_a_diagnostic_after_no_access_denied_reason_is_not_a_record_of_one():
    quoted = {"behavioral/x/check.py": ["Invalid request provided: bad (Service: Sqs, Status Code: 400, "
                                        "Request ID: <id>) (SDK Attempt Count: <n>)"]}
    assert built(quoted)["observed"] == {}


def test_an_action_written_with_its_service_in_upper_case_is_recorded_so():
    quoted = {"behavioral/sns/check.py": ["is not authorized to perform: SNS:CreateTopic on resource: t because no "
                                          "identity-based policy allows the SNS:CreateTopic action (Service: Sns, "
                                          "Status Code: 403, Request ID: <id>) (SDK Attempt Count: <n>)"]}
    assert built(quoted)["observed"]["Sns"]["spelling"] == "upper"


def test_two_checks_recording_one_service_two_ways_fail_the_read():
    other = LOGS_CHECK.replace("Status Code: 400", "Status Code: 403")
    with pytest.raises(f.Unresolved, match="CloudWatchLogs"):
        built({"behavioral/logs/check_b.py": [LOGS_CHECK], "behavioral/logs/check_c.py": [other]})


def test_a_diagnostic_worded_in_no_shape_fails_the_read():
    quoted = {"behavioral/x/check.py": ["because no identity-based policy allows the sqs:x action (Service: Sqs) "
                                        "something else"]}
    with pytest.raises(f.Unresolved, match="worded in no shape"):
        built(quoted)


def test_an_arm_worded_in_a_way_the_script_does_not_read_fails_it():
    changed = DIAGNOSTICS.replace("SdkDiagnostic::Envelope => Some(envelope()),",
                                  "SdkDiagnostic::Envelope => envelope_for(code),")
    with pytest.raises(f.Unresolved, match="the shape Envelope"):
        built(**{"provisioning/sdk_diagnostics": changed})


def test_a_constant_neither_defined_nor_imported_fails_the_read():
    changed = DIAGNOSTICS.replace('const SEARCH_SDK_NAME: &str = "OpenSearch";\n', "")
    with pytest.raises(f.Unresolved, match="SEARCH_SDK_NAME"):
        built(**{"provisioning/sdk_diagnostics": changed})


def test_a_constant_imported_from_another_module_is_read_there():
    changed = DIAGNOSTICS.replace('const SEARCH_SDK_NAME: &str = "OpenSearch";\n',
                                  "use crate::state::names::SEARCH_SDK_NAME;\n")
    result = built(**{"provisioning/sdk_diagnostics": changed,
                      "names": 'pub(crate) const SEARCH_SDK_NAME: &str = "OpenSearch Service";\n'})
    assert result["sharedNames"][0]["name"] == "OpenSearch Service"


def test_a_table_naming_a_shape_the_arms_do_not_word_fails_the_read():
    changed = DIAGNOSTICS.replace('("sqs", "Sqs", SdkDiagnostic::Attempts)', '("sqs", "Sqs", SdkDiagnostic::Other)')
    with pytest.raises(f.Unresolved, match="Other"):
        built(**{"provisioning/sdk_diagnostics": changed})


def test_a_tagging_call_read_otherwise_fails_the_read():
    changed = TAGGING.replace("first.is_ascii_uppercase()", "first.is_alphabetic()")
    with pytest.raises(f.Unresolved, match="applies_tags"):
        built(**{"provisioning/sdk_diagnostics/tagging_denial": changed})


def test_a_missing_module_is_reported_as_unreadable(monkeypatch):
    monkeypatch.setattr(f, "suite_checks", lambda archive: {"commit": "abc123", "quoted": {}})

    def fetch(at: str) -> str:
        if at == f.url(f.TAGGING):
            raise OSError("404")
        return pages()[at]

    with pytest.raises(OSError, match="404"):
        f.read_all(fetch, lambda archive: b"")
