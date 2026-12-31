"""What each Elastic Beanstalk condition key holds is copied from the developer guide's list, AWS's evaluation suite and
AWS's emulator, with drift rejected."""
import io
import json
import tarfile

import pytest

import fetch_elasticbeanstalk_conditions as f

FORMATS = {
    "applicationversion": "arn:${Partition}:elasticbeanstalk:${Region}:${Account}:applicationversion/${ApplicationName}"
                          "/${VersionLabel}",
    "environment": "arn:${Partition}:elasticbeanstalk:${Region}:${Account}:environment/${ApplicationName}"
                   "/${EnvironmentName}",
    "solutionstack": "arn:${Partition}:elasticbeanstalk:${Region}::solutionstack/${SolutionStackName}",
}
REFERENCE = json.dumps({"Resources": [{"Name": name, "ARNFormats": [arn]} for name, arn in FORMATS.items()]})


def term(name: str, *paragraphs: str) -> str:
    return (f'<dt><span class="term"><code class="code">{name}</code></span></dt><dd>'
            + "".join(f"<p>{paragraph}</p>" for paragraph in paragraphs) + "<awsdocs-tabs></awsdocs-tabs></dd>")


def page(*terms: str) -> str:
    return ('<p>Most condition keys mentioned in this topic are specific to Elastic Beanstalk, and their names contain '
            'the <code class="code">elasticbeanstalk:</code> prefix.</p>'
            '<h2 id="AWSHowTo.iam.policies.conditions">Condition keys for Elastic Beanstalk actions</h2><dl>'
            + "".join(terms)
            + '<dt><span class="term"><code class="code">aws:TagKeys</code></span></dt><dd><p>Specify tag-based '
              'conditions.</p></dd></dl><h2 id="next">Next</h2>' + term("InOther", "Specifies the application that "
                                                                      "contains the resource that the action operates "
                                                                      "on."))


CONTAINER = term("InApplication", "Specifies the application that contains the resource that the action operates on.",
                 "The following example allows the <code class=\"code\">UpdateApplicationVersion</code> action.")
DEPENDENCY = term("FromApplicationVersion", "Specifies an application version as a dependency or a constraint on an "
                  "input parameter.", "The following example allows the <code class=\"code\">UpdateEnvironment</code> "
                  "action to update the environment. The <code class=\"code\">FromApplicationVersion</code> condition "
                  "constrains the <code class=\"code\">VersionLabel</code> parameter to allow only the application "
                  "version .")
STACK = term("FromSolutionStack", "Specifies a solution stack as a dependency or a constraint on an input parameter.",
             "The following policy allows the <code class=\"code\">CreateConfigurationTemplate</code> action to create "
             "templates. The <code class=\"code\">FromSolutionStack</code> condition constrains the "
             "<code class=\"code\">solutionstack</code> parameter to allow only the solution stack .")

CHECK = '''
import json


def run(ctx) -> None:
    allowed_stack, other_stack = _two_stacks(eb)
    iam.put_role_policy(RoleName=role, PolicyName="one-stack", PolicyDocument=json.dumps({
        "Statement": [{
            "Effect": "Allow",
            "Action": "elasticbeanstalk:CreateConfigurationTemplate",
            "Resource": f"{arn_base}:configurationtemplate/{app}/*",
            "Condition": {"StringEquals": {
                "elasticbeanstalk:FromSolutionStack":
                    f"arn:aws:elasticbeanstalk:{ctx.region}::solutionstack/{allowed_stack}",
            }},
        }],
    }))
    scoped.create_configuration_template(ApplicationName=app, TemplateName="on", SolutionStackName=allowed_stack)
'''


AUTHORIZATION = """
pub const ACTION_PREFIX: &str = "elasticbeanstalk";
pub const KEY_IN_APPLICATION: &str = "elasticbeanstalk:InApplication";
pub const KEY_FROM_SOLUTION_STACK: &str = "elasticbeanstalk:FromSolutionStack";
pub const KEY_TAG_KEYS: &str = "aws:TagKeys";

/// `arn:aws:elasticbeanstalk:<region>::solutionstack/<name>`.
#[must_use]
pub fn solution_stack_arn(region: &str, solution_stack_name: &str) -> String {
    format!(
        "arn:aws:{ACTION_PREFIX}:{region}::solutionstack/{solution_stack_name}"
    )
}

impl RequestConditions {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// The application the resource is in: `pub fn in_other(mut self, region: &str, x: &str) -> Self`.
    #[must_use]
    pub fn in_application(mut self, region: &str, application_name: &str) -> Self {
        self.published.push(KEY_IN_APPLICATION);
        self.context.push((
            KEY_IN_APPLICATION.to_string(),
            crate::state::application_arn(region, application_name),
        ));
        self
    }

    #[must_use]
    pub fn from_solution_stack(mut self, region: &str, solution_stack_name: Option<&str>) -> Self {
        self.published.push(KEY_FROM_SOLUTION_STACK);
        if let Some(name) = solution_stack_name.filter(|name| !name.is_empty()) {
            self.context.push((
                KEY_FROM_SOLUTION_STACK.to_string(),
                solution_stack_arn(region, name),
            ));
        }
        self
    }

    #[must_use]
    pub fn with_tags(mut self, tags: &[crate::ops::types::Tag]) -> Self {
        self.published.push(KEY_TAG_KEYS);
        self
    }
}
"""

HANDLER = """
impl smithy_server_runtime::Operation for CreateEnvironment {
    const NAME: &'static str = "CreateEnvironment";

    async fn handle(&self, input: Self::Input, ctx: &OperationContext<'_>) -> Result<Self::Output, Self::Error> {
        let region = crate::state::request_region(ctx);
        // RequestConditions::new().from_solution_stack(&region, input.other.as_deref())
        if let Some(message) = crate::service::authorization::refusal_in_context(
            &*self.engine,
            ctx,
            <Self as smithy_server_runtime::Operation>::NAME,
            &resource,
            &crate::service::authorization::RequestConditions::new()
                .in_application(&region, &input.application_name)
                .from_solution_stack(&region, input.solution_stack_name.as_deref())
                .with_tags(input.tags.as_deref().unwrap_or_default()),
        ) {
            return Err(CreateEnvironmentError::access_denied(message));
        }
        Ok(output)
    }
}
"""


# A handler building its condition context with a method whose value the authorization module does not format, which
# gives no key a member.
DELETE = """
impl smithy_server_runtime::Operation for DeleteApplicationVersion {
    const NAME: &'static str = "DeleteApplicationVersion";

    async fn handle(&self, input: Self::Input, ctx: &OperationContext<'_>) -> Result<Self::Output, Self::Error> {
        let region = crate::state::request_region(ctx);
        let conditions = crate::service::authorization::RequestConditions::new()
            .in_application(&region, &input.application_name);
        Ok(output)
    }
}
"""


def emulator(handlers: dict[str, str] | None = None, authorization: str = AUTHORIZATION) -> dict:
    handlers = {"create_environment.rs": HANDLER} if handlers is None else handlers
    listing = [{"name": name, "type": "file"} for name in [*handlers, "mod.rs"]] + [{"name": "types", "type": "dir"}]
    return {f.LISTING: json.dumps(listing), f.AUTHORIZATION: authorization,
            **{f.RAW + "ops/" + name: source for name, source in handlers.items()}}


def archive(checks: dict[str, str], commit: str = "a" * 40) -> bytes:
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w:gz", format=tarfile.PAX_FORMAT, pax_headers={"comment": commit}) as tar:
        for path, source in checks.items():
            body = source.encode("utf-8")
            info = tarfile.TarInfo(f"aws-emulator-evaluation-suite-main/{path}")
            info.size = len(body)
            tar.addfile(info, io.BytesIO(body))
    return data.getvalue()


def built(guide: str, checks: dict[str, str] | None = None, emulated: dict | None = None) -> dict:
    suite = archive(checks if checks is not None else {"behavioral/elasticbeanstalk/check_other.py": "x = 1\n"})
    pages = {f.PAGE: guide, f.REFERENCE: REFERENCE, f.ARCHIVE: suite,
             **(emulated or emulator({"delete_application_version.rs": DELETE}))}
    return f.build(pages.__getitem__)


def test_copies_each_key_of_the_list_with_the_prefix_the_page_gives():
    read = built(page(CONTAINER, DEPENDENCY, term("FromEnvironment", "Specifies an environment as a dependency or a "
                                                                     "constraint on an input parameter.")))
    assert read["prefix"] == "elasticbeanstalk:"
    assert read["containers"] == [{"key": "elasticbeanstalk:InApplication", "kind": "application",
                                   "description": "Specifies the application that contains the resource that the "
                                                  "action operates on."}]
    sentence = ("The following example allows the UpdateEnvironment action to update the environment. The "
                "FromApplicationVersion condition constrains the VersionLabel parameter to allow only the application "
                "version.")
    assert read["dependencies"] == [
        {"key": "elasticbeanstalk:FromApplicationVersion", "kind": "application version",
         "description": "Specifies an application version as a dependency or a constraint on an input parameter.",
         "parameter": "VersionLabel", "sentence": sentence, "operation": "UpdateEnvironment"},
        {"key": "elasticbeanstalk:FromEnvironment", "kind": "environment",
         "description": "Specifies an environment as a dependency or a constraint on an input parameter."}]
    assert read["keys"] == [{"key": "elasticbeanstalk:FromApplicationVersion", "operation": "UpdateEnvironment",
                             "member": "VersionLabel", "type": "applicationversion",
                             "arn": FORMATS["applicationversion"], "sentence": sentence}]
    assert read["_source"]["commit"] == "a" * 40


def test_a_suite_check_gives_the_member_the_value_of_a_key_it_allows_an_action_under_ends_in():
    read = built(page(CONTAINER, STACK), {"behavioral/elasticbeanstalk/check_stack.py": CHECK,
                                          "behavioral/s3/check_other.py": CHECK.replace("Stack", "Other")})
    check = "behavioral/elasticbeanstalk/check_stack.py"
    assert read["checks"] == [{"key": "elasticbeanstalk:FromSolutionStack", "operation": "CreateConfigurationTemplate",
                               "member": "SolutionStackName",
                               "value": "arn:aws:elasticbeanstalk:{ctx.region}::solutionstack/{allowed_stack}",
                               "check": check}]
    # The guide's `solutionstack` is no member of the request; the check's SolutionStackName is.
    assert read["keys"] == [{"key": "elasticbeanstalk:FromSolutionStack", "operation": "CreateConfigurationTemplate",
                             "member": "SolutionStackName", "type": "solutionstack", "arn": FORMATS["solutionstack"],
                             "check": check}]


def test_a_check_value_other_than_the_type_s_arn_or_a_name_passed_to_another_call_gives_no_member():
    for changed in (CHECK.replace("::solutionstack/", ":{ctx.account}:solutionstack/"),
                    CHECK.replace("SolutionStackName=allowed_stack", "SolutionStackName=other_stack"),
                    CHECK.replace("scoped.create_configuration_template", "scoped.describe_applications")):
        read = built(page(CONTAINER, STACK), {"behavioral/elasticbeanstalk/check_stack.py": changed})
        assert read["keys"] == []


def test_two_members_given_one_key_of_one_operation_are_refused():
    two = DEPENDENCY.replace("UpdateEnvironment", "CreateConfigurationTemplate").replace(
        "FromApplicationVersion", "FromSolutionStack").replace("application version", "solution stack").replace(
        "VersionLabel", "TemplateName")
    with pytest.raises(ValueError):
        built(page(CONTAINER, two), {"behavioral/elasticbeanstalk/check_stack.py": CHECK})


def test_a_key_described_otherwise_or_outside_the_list_is_not_copied():
    read = built(page(CONTAINER, term("Other", "Specifies something else.")))
    assert [entry["key"] for entry in read["containers"]] == ["elasticbeanstalk:InApplication"]
    assert read["dependencies"] == []


def test_a_page_without_the_list_its_prefix_or_a_container_key_or_a_suite_without_a_check_is_refused():
    for changed in ("", page(DEPENDENCY), page(CONTAINER).replace("their names contain", "their names hold")):
        with pytest.raises(ValueError):
            built(changed)
    with pytest.raises(ValueError):
        built(page(CONTAINER), {"behavioral/s3/check_other.py": CHECK})


def test_the_emulator_gives_the_member_a_key_is_read_from_with_the_arn_its_authorization_formats():
    read = built(page(CONTAINER, STACK), emulated=emulator())
    handler = f.RAW + "ops/create_environment.rs"
    assert read["emulated"] == [
        {"key": "elasticbeanstalk:FromSolutionStack", "operation": "CreateEnvironment", "member": "SolutionStackName",
         "value": "arn:aws:elasticbeanstalk:{region}::solutionstack/{solution_stack_name}", "file": handler},
        {"key": "elasticbeanstalk:InApplication", "operation": "CreateEnvironment", "member": "ApplicationName",
         "function": "crate::state::application_arn", "file": handler}]
    # The dependency key whose ARN is the type's is read from the member; the container key, whose ARN the module
    # does not format, is not.
    assert read["keys"] == [{"key": "elasticbeanstalk:FromSolutionStack", "operation": "CreateEnvironment",
                             "member": "SolutionStackName", "type": "solutionstack", "arn": FORMATS["solutionstack"],
                             "emulator": handler}]


def test_an_emulated_arn_other_than_the_type_s_or_a_key_no_dependency_gives_no_member():
    for changed in (emulator(authorization=AUTHORIZATION.replace("{region}::", "{region}:x:")),
                    emulator(authorization=AUTHORIZATION.replace("solutionstack/{", "stack/{"))):
        assert built(page(CONTAINER, STACK), emulated=changed)["keys"] == []
    assert built(page(CONTAINER), emulated=emulator())["keys"] == []


def test_an_emulator_written_otherwise_is_refused():
    refused = [
        emulator(authorization=AUTHORIZATION.replace("impl RequestConditions", "impl Other")),
        emulator(authorization=AUTHORIZATION.replace("        self.published.push(KEY_FROM_SOLUTION_STACK);\n", "")),
        emulator(authorization=AUTHORIZATION.replace("solution_stack_arn(region, name)",
                                                     "solution_stack_arn(region, other)")),
        emulator(authorization=AUTHORIZATION.replace("format!(", "make!(")),
        emulator(authorization=AUTHORIZATION.replace("{solution_stack_name}\"", "{solution_stack_name}{account}\"")),
        emulator({"create_environment.rs": HANDLER.replace("&input.application_name", "&application_name")}),
        emulator({"create_environment.rs": HANDLER.replace("solution_stack_name.as_deref()", "stack_label")}),
        emulator({"create_environment.rs": HANDLER.replace("\"CreateEnvironment\"", "\"LaunchEnvironment\"")}),
        emulator({"create_environment.rs": HANDLER
                  + "\nfn later(c: RequestConditions) { c.in_application(&r, &n); }\n"}),
        {**emulator(), f.LISTING: json.dumps({"message": "API rate limit exceeded"})},
        # A listing naming no handler, or handlers none of which builds a condition context, reads as no key at all.
        emulator({}),
        emulator({"list_platform_versions.rs": DELETE.replace("DeleteApplicationVersion", "ListPlatformVersions")
                  .replace(".in_application(&region, &input.application_name)", "")}),
    ]
    for changed in refused:
        with pytest.raises(ValueError):
            built(page(CONTAINER, STACK), emulated=changed)
    with pytest.raises(ValueError):
        built(page(CONTAINER, STACK), emulated=emulator(authorization=AUTHORIZATION.replace(
            "mut self, region: &str, ", "mut self, ")))


def test_a_changed_description_is_stale_and_a_new_date_or_commit_is_not():
    suite = archive({"behavioral/elasticbeanstalk/check_stack.py": CHECK})
    pages = emulator()
    vendored = f.build({f.PAGE: page(CONTAINER), f.REFERENCE: REFERENCE, f.ARCHIVE: suite, **pages}.__getitem__)
    vendored["_source"]["retrieved"] = "2000-01-01"
    listing, authorization = pages[f.LISTING], pages[f.AUTHORIZATION]
    assert not f.stale(vendored, page(CONTAINER), REFERENCE,
                       archive({"behavioral/elasticbeanstalk/check_stack.py": CHECK}, "b" * 40), listing,
                       authorization, pages.__getitem__)
    assert f.stale(vendored, page(CONTAINER.replace("application that", "application which"),
                                  term("InApplicationTwo", "Specifies the environment that contains the resource that "
                                                           "the action operates on.")), REFERENCE, suite, listing,
                   authorization, pages.__getitem__)
    assert f.stale(vendored, page(CONTAINER), REFERENCE, archive({"behavioral/elasticbeanstalk/check_stack.py": CHECK
                                                                  .replace("allowed_stack}", "other_stack}")}),
                   listing, authorization, pages.__getitem__)
    moved = {**pages, f.RAW + "ops/create_environment.rs": HANDLER.replace("solution_stack_name.as_deref()",
                                                                           "platform_arn.as_deref()")}
    assert f.stale(vendored, page(CONTAINER), REFERENCE, suite, listing, authorization, moved.__getitem__)


def test_the_vendored_file_reads_the_stack_of_both_creates():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert {(entry["operation"], entry["member"]) for entry in vendored["keys"]
            if entry["key"] == "elasticbeanstalk:FromSolutionStack"} == {
        ("CreateConfigurationTemplate", "SolutionStackName"), ("CreateEnvironment", "SolutionStackName")}
