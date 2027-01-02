"""Tests for fetch_ssm_kms_permissions.py."""
import json

import pytest

import fetch_ssm_kms_permissions as f

PERMISSIONS = ('<p>To encrypt a standard <code class="code">SecureString</code> parameter value, the user needs '
               '<code class="code">kms:Encrypt</code> permission. To encrypt an advanced <code>SecureString</code> '
               'parameter value, the user needs <code>kms:GenerateDataKey</code> permission. To decrypt either type '
               'of <code>SecureString</code> parameter value, the user needs <code>kms:Decrypt</code> permission. '
               '</p>')
OPTION = ('<p>To decrypt the parameter value before returning it, set the <code>WithDecryption</code> parameter of '
          '<code>GetParameter</code> to <code>true</code>. When you use <code>WithDecryption</code>, Parameter Store '
          'calls the AWS KMS <a href="https://docs.aws.amazon.com/kms/latest/APIReference/API_Decrypt.html">Decrypt</a> '
          'operation on your behalf to decrypt the parameter value. As a result, the request returns the value.</p>')
STANDARD = ('<p>To create a standard <code>SecureString</code> parameter, use the <code>PutParameter</code> '
            'operation in the Systems Manager API. Omit the <code>Tier</code> parameter or specify a value of '
            '<code>Standard</code>, which is the default. Include a <code>Type</code> parameter with a value of '
            '<code>SecureString</code>.</p>')
ADVANCED = ('<p>To create an advanced <code>SecureString</code> parameter, use the <code>PutParameter</code> '
            'operation in the Systems Manager API. Set the value of <code>Tier</code> parameter to '
            '<code>Advanced</code>. Include a <code>Type</code> parameter with a value of '
            '<code>SecureString</code>.</p>')
CONTEXT = ('<p>Parameter Store uses the following encryption context in its cryptographic operations:</p><ul>'
           '<li><p>Key: <code class="code">PARAMETER_ARN</code></p></li>'
           '<li><p>Value: The Amazon Resource Name (ARN) of the parameter that is being encrypted. </p></li></ul>')


def page(*parts: str) -> str:
    return f'<html><div id="main-col-body">{"".join(parts)}<div class="prev-next"></div></html>'


# The page says how a read decrypts once for each tier, in the same words.
PAGE = page(STANDARD, PERMISSIONS, OPTION, ADVANCED, CONTEXT, OPTION)


def test_the_permissions_are_copied_with_the_use_the_tier_and_the_action_each_names():
    built = f.build(PAGE)
    assert [(each["use"], each["tier"], each["action"]) for each in built["permissions"]] == [
        ("encrypt", "standard", "kms:Encrypt"), ("encrypt", "advanced", "kms:GenerateDataKey"),
        ("decrypt", "either", "kms:Decrypt")]
    assert built["permissions"][2]["sentence"] == ("To decrypt either type of SecureString parameter value, the user "
                                                   "needs kms:Decrypt permission.")


def test_the_parameter_a_read_decrypts_with_and_the_context_are_copied_with_what_they_name():
    built = f.build(PAGE)
    assert {key: value for key, value in built["option"].items() if key != "sentences"} == {
        "member": "WithDecryption", "operation": "GetParameter", "value": "true", "kmsOperation": "Decrypt"}
    assert built["option"]["sentences"][1].startswith("When you use WithDecryption, Parameter Store calls")
    assert {key: value for key, value in built["context"].items() if key != "sentences"} == {
        "named": "encryption context", "key": "PARAMETER_ARN", "arn": "parameter"}


def test_each_tier_is_copied_with_the_operation_writing_it_and_the_parameter_holding_it():
    built = f.build(PAGE)
    assert [{key: value for key, value in each.items() if key != "sentences"} for each in built["tiers"]] == [
        {"tier": "standard", "operation": "PutParameter", "member": "Tier", "value": "Standard", "default": True},
        {"tier": "advanced", "operation": "PutParameter", "member": "Tier", "value": "Advanced", "default": False}]
    assert built["tiers"][1]["sentences"] == [
        "To create an advanced SecureString parameter, use the PutParameter operation in the Systems Manager API.",
        "Set the value of Tier parameter to Advanced."]


@pytest.mark.parametrize("changed", [
    # A permission reworded, given twice, gone or the decrypt one for one tier only.
    PAGE.replace("the user needs <code>kms:Decrypt</code> permission", "the user should have kms:Decrypt"),
    PAGE.replace(PERMISSIONS, PERMISSIONS + PERMISSIONS),
    PAGE.replace("To decrypt either type of <code>SecureString</code> parameter value, the user needs "
                 "<code>kms:Decrypt</code> permission. ", ""),
    PAGE.replace("To decrypt either type of", "To decrypt an advanced"),
    PAGE.replace('To encrypt a standard <code class="code">SecureString</code> parameter value, the user needs '
                 '<code class="code">kms:Encrypt</code> permission. ', ""),
    PAGE.replace("To encrypt an advanced <code>SecureString</code> parameter value, the user needs "
                 "<code>kms:GenerateDataKey</code> permission. ", ""),
    # The parameter a read decrypts with: reworded, said in other words for one tier, gone, or named twice over.
    PAGE.replace("set the <code>WithDecryption</code> parameter", "turn on the <code>WithDecryption</code> parameter"),
    page(PERMISSIONS, OPTION, CONTEXT, OPTION.replace("to <code>true</code>", "to <code>false</code>")),
    page(PERMISSIONS, CONTEXT),
    PAGE.replace("When you use <code>WithDecryption</code>", "When you use <code>Decrypted</code>"),
    PAGE.replace("calls the AWS KMS", "asks AWS KMS for the"),
    # The context, reworded, gone or said twice.
    PAGE.replace("Key: <code", "Key name: <code"),
    PAGE.replace("of the parameter that is being encrypted", "of whatever is being encrypted"),
    PAGE.replace(CONTEXT, ""),
    PAGE.replace(CONTEXT, CONTEXT + CONTEXT),
    # A tier's operation reworded, its parameter gone or reworded, a tier gone or given twice, or the tiers written by
    # different operations or parameters.
    PAGE.replace("use the <code>PutParameter</code> operation in the Systems Manager API. Set the value",
                 "call PutParameter. Set the value"),
    PAGE.replace("Set the value of <code>Tier</code> parameter to <code>Advanced</code>. ", ""),
    PAGE.replace("Omit the <code>Tier</code> parameter", "Leave out the <code>Tier</code> parameter"),
    PAGE.replace(ADVANCED, ""),
    PAGE.replace(STANDARD, STANDARD + STANDARD),
    PAGE.replace("Set the value of <code>Tier</code>", "Set the value of <code>Level</code>"),
    PAGE.replace("To create an advanced <code>SecureString</code> parameter, use the <code>PutParameter</code>",
                 "To create an advanced <code>SecureString</code> parameter, use the <code>CreateParameter</code>"),
])
def test_a_page_in_another_form_fails_rather_than_dropping_a_check(changed):
    assert changed != PAGE
    with pytest.raises(ValueError):
        f.build(changed)


def test_the_file_is_stale_when_the_page_says_something_else_its_date_aside():
    vendored = json.loads(json.dumps(f.build(PAGE)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, PAGE)
    assert f.stale(vendored, PAGE.replace("<code>kms:GenerateDataKey</code>", "<code>kms:Encrypt</code>"))


def test_a_page_that_cannot_be_read_is_not_the_files_fault(capsys):
    def unreachable(url):
        raise OSError("timed out")

    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read" in capsys.readouterr().err
