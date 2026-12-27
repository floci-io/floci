"""The IAM and STS operations a GetFederationToken or GetSessionToken session cannot call are copied from the STS API
reference, with drift rejected."""
import pytest

import fetch_sts_session_limits as f

IAM = "You cannot call any IAM API operations unless MFA authentication information is included in the request."
STS = ('You cannot call any AWS STS API except <code class="code">AssumeRole</code>,\n'
       '               <code class="code">GetCallerIdentity</code>, or <code class="code">GetWebIdentityToken</code>.')


CALLER = "The {} operation must be called by using the long-term AWS security credentials of an IAM user."


def page(*items, operation="GetSessionToken", caller=CALLER):
    listed = "".join(f'<li class="listitem">\n         <p>{item}</p>\n      </li>' for item in items)
    return (f'<p>{caller.replace('{}', operation)}</p><p>The temporary security credentials created by <code class="code">GetSessionToken</code> can be used'
            ' to make API calls to any AWS service with the following exceptions:</p><div class="itemizedlist">\n'
            f'   <ul class="itemizedlist">{listed}</ul></div><p>You can use the credentials for SSO.</p>')


def test_reads_the_mfa_condition_and_the_sts_operations_with_their_sentences():
    assert f.limits("GetSessionToken", page(IAM, STS)) == {
        "longTermCaller": True, "iamWithMfa": True,
        "stsOperations": ["AssumeRole", "GetCallerIdentity", "GetWebIdentityToken"],
        "sentences": [CALLER.format("GetSessionToken"), IAM, "You cannot call any AWS STS API except AssumeRole, GetCallerIdentity, or "
                           "GetWebIdentityToken."]}


def test_a_federated_session_reaches_no_iam_operation_whatever_mfa_says():
    iam = ("You cannot call any IAM operations using the AWS CLI or the AWS API. This\n"
           "               limitation does not apply to console sessions.")
    sts = 'You cannot call any AWS STS operations except <code class="code">GetCallerIdentity</code> or Other.'
    read = f.limits("GetFederationToken", page(
        iam, sts, operation="GetFederationToken",
        caller='You must call the <code class="code">{}</code> operation using the long-term security credentials '
               "of an IAM user."))
    assert read["iamWithMfa"] is False
    assert read["stsOperations"] == ["GetCallerIdentity", "Other"]


def test_an_exception_it_cannot_read_is_refused():
    with pytest.raises(ValueError, match="lists an exception this does not read: You cannot call S3"):
        f.limits("GetSessionToken", page(IAM, STS, "You cannot call S3."))


def test_a_missing_or_repeated_exception_is_refused():
    with pytest.raises(ValueError, match="lists 0 IAM and 1 STS exceptions"):
        f.limits("GetSessionToken", page(STS))
    with pytest.raises(ValueError, match="lists 1 IAM and 2 STS exceptions"):
        f.limits("GetSessionToken", page(IAM, STS, STS))
    with pytest.raises(ValueError, match="lists no exceptions"):
        f.limits("GetSessionToken", "<p>No list.</p>")


@pytest.mark.parametrize("caller", ["", CALLER + " " + CALLER, CALLER.format("AssumeRole")])
def test_a_page_not_saying_once_who_calls_its_operation_is_refused(caller):
    with pytest.raises(ValueError, match="does not say once that GetSessionToken is called with long-term"):
        f.limits("GetSessionToken", page(IAM, STS, caller=caller))


def test_drift_is_detected_and_dates_do_not_change_facts():
    pages = {"GetFederationToken": page(IAM, STS, operation="GetFederationToken"), "GetSessionToken": page(IAM, STS)}
    original = f.build(pages)
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, pages)
    assert f.stale(original, {**pages, "GetSessionToken": page(IAM, STS.replace("AssumeRole", "AssumeRoot"))})
