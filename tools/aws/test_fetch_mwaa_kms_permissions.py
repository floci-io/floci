"""What an MWAA environment's customer managed key needs is copied from AWS's pages, with drift refused."""
import json

import pytest

import fetch_mwaa_kms_permissions as f

SENTENCE = ("To use a customer managed key, the IAM principal must have permission to access AWS KMS resources using "
            "the key stored in your account.")
ATTACHES = ("When you create an Amazon MWAA environment and specify a customer-managed KMS key, Amazon MWAA attaches "
            "the grant policies to your customer-managed KMS key.")
ACTIONS = ["kms:DescribeKey", "kms:CreateGrant", "kms:Decrypt"]
GRANT = {"Name": "mwaa-grant-for-x-environment name", "GranteePrincipal": "airflow.us-east-1.amazonaws.com",
         "RetiringPrincipal": "airflow.us-east-1.amazonaws.com", "Operations": ["kms:Encrypt", "kms:ReEncrypt*"]}


def pre(document):
    return f'<pre class="programlisting"><code>{json.dumps(document, indent=2)}</code></pre>'


def policies(*actions, sentence=SENTENCE, resource="arn:aws:kms:*:111122223333:key/YOUR_KMS_ID"):
    return "<p>Other.</p>" + pre({"Statement": []}) + "".join(
        f"<p>Use the following policy. {sentence}</p>" + pre({"Statement": [
            {"Effect": "Allow", "Action": "airflow:*", "Resource": "*"},
            {"Effect": "Allow", "Action": each, "Resource": resource}]}) for each in actions or (ACTIONS, ACTIONS))


def grants(*given, count="one", sentence=ATTACHES):
    return (f"<p>Amazon MWAA uses and attaches {count} grant policies to your customer-managed KMS key. More.</p>"
            f"<p>{sentence} These policies allow it.</p>" + "".join(map(pre, given or (GRANT,)))
            + pre({"Effect": "Allow", "Principal": {"Service": "logs.us-east-1.amazonaws.com"}}))


def via(service="Amazon Managed Workflows for Apache Airflow (MWAA)"):
    row = "<tr>\n<td tabindex=\"-1\">{}</td>\n<td tabindex=\"-1\"><code>{}.<em>AWS_region</em>.amazonaws.com</code></td>\n</tr>"
    return "<table>" + row.format("Amazon MQ", "mq") + row.format(service, "airflow") + "</table>"


def test_copies_the_policy_the_grants_and_the_name_requests_are_sent_from():
    built = f.build(policies(), grants(), via())
    assert built["caller"] == {"page": f.POLICIES_PAGE, "sentence": SENTENCE, "actions": ACTIONS}
    assert (built["grants"]["sentence"], built["grants"]["grants"]) == (ATTACHES, [GRANT])
    assert built["viaService"] == {"page": f.VIA_SERVICE_PAGE, "viaService": "airflow.AWS_region.amazonaws.com",
                                   "service": "Amazon Managed Workflows for Apache Airflow (MWAA)"}


@pytest.mark.parametrize("pages, refusal", [
    ((policies(sentence="A key is optional."), grants(), via()), "not one and the same after each sentence"),
    ((policies(ACTIONS, ACTIONS[:1]), grants(), via()), "not one and the same after each sentence"),
    ((policies(resource="*"), grants(), via()), "0 statements on a key"),
    ((policies(), grants(count="four"), via()), "says there are four grants and gives 1"),
    ((policies(), grants({**GRANT, "Constraints": {}}), via()), "gives a grant the members"),
    ((policies(), grants(sentence="Grants are attached."), via()), "gives 0 sentences"),
    ((policies(), grants(), via("Amazon Airflow")), "gives 0 rows"),
])
def test_a_changed_page_is_refused(pages, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(*pages)


def test_drift_is_detected_and_the_date_changes_nothing():
    pages = (policies(), grants(), via())
    original = f.build(*pages)
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, pages)
    assert f.stale(original, (policies(ACTIONS[:2]), *pages[1:]))
