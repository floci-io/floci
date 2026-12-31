"""What names an EKS access entry is copied from the user guide and the API reference, with drift refused."""
import pytest

import fetch_eks_access_entry_principals as f

SENTENCE = ("An access entry includes the Amazon Resource Name (ARN) of one, and only one, existing IAM principal. An "
            "IAM principal can’t be included in more than one access entry.")


def guide(sentence=SENTENCE):
    return (f'<div id="main-col-body"><ul class="itemizedlist"><li class="listitem"><p>An <em>access entry</em>'
            f'{sentence[len("An access entry"):]} Additional considerations follow.</p></li></ul></div>')


def data_type(member="principalArn", description="The ARN of the IAM principal for the access entry."):
    return ('<h1 class="topictitle" id="API_AccessEntry">AccessEntry</h1>'
            '<dt id="AmazonEKS-Type-AccessEntry-clusterName"><span class="term">\n<b>\n clusterName\n</b>\n</span></dt>'
            '<dd><p>The name of your cluster.</p></dd>'
            f'<dt id="AmazonEKS-Type-AccessEntry-{member}"><span class="term">\n<b>\n {member}\n</b>\n</span></dt>'
            f'<dd><p>{description} If you ever delete the IAM\n principal with this ARN, the access entry isn\'t '
            'automatically deleted.</p><p>Type: String</p></dd>')


def test_copies_the_type_the_data_type_and_the_member_holding_the_principal_s_arn():
    assert f.build(guide(), data_type())["entries"] == [{
        "type": "access-entry", "shape": "AccessEntry", "member": "principalArn", "sentence": SENTENCE,
        "described": "The ARN of the IAM principal for the access entry."}]


@pytest.mark.parametrize("pages, refusal", [
    ((guide("An access entry includes the ARN of an IAM principal."), data_type()), "which principal's ARN"),
    ((guide(), data_type(description="The ARN of the cluster.")), "describes 0 members"),
    ((guide(), data_type() + data_type(member="principalIdentifier")), "describes 2 members"),
    ((guide(), "<h1>AccessEntry</h1>"), "no longer names its data type"),
])
def test_a_changed_sentence_or_member_is_refused(pages, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(*pages)


def test_drift_is_detected_and_the_date_changes_nothing():
    original = f.build(guide(), data_type())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, guide(), data_type())
    assert f.stale(original, guide(), data_type(member="principalIdentifier"))
