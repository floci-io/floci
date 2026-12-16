#!/usr/bin/env python3
"""Tests for fetch_eks_roles.py, on pages in the Amazon EKS API reference's and user guide's markup."""
from __future__ import annotations

import pytest

import fetch_eks_roles as f

API = f.API_REFERENCE
GUIDE = f.USER_GUIDE


def trust(service: str) -> str:
    return ('<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">'
            '<awsui-icon name="copy"></awsui-icon></div></div><code class="json ">{ "Version":"2012-10-17", '
            '"Statement": [ { "Effect": "Allow", "Principal": { "Service": "' + service + '" }, '
            '"Action": "sts:AssumeRole" } ] }</code></pre>')


PAGES = {
    API + "API_CreateCluster.html": (
        '<dl><dt id="AmazonEKS-CreateCluster-request-roleArn"><a id="AmazonEKS-CreateCluster-request-roleArn"></a>'
        '<b><code class="code">roleArn</code></b></dt><dd><p>The Amazon Resource Name (ARN) of the IAM role that '
        'provides permissions for the Kubernetes control plane to make calls to AWS API operations on your behalf. '
        'For more information, see <a href="https://docs.aws.amazon.com/eks/latest/userguide/service_IAM_role.html">'
        'Amazon EKS Service IAM Role</a> in the <i>Amazon EKS User Guide</i>.</p><p>Type: String</p></dd></dl>'),
    API + "API_ComputeConfigRequest.html": (
        '<dl><dt id="AmazonEKS-Type-ComputeConfigRequest-nodeRoleArn"><b><code class="code">nodeRoleArn</code></b>'
        '</dt><dd><p>The ARN of the IAM Role EKS will assign to EC2 Managed Instances in your EKS Auto Mode cluster. '
        'For more information, see the IAM Reference in the <i>Amazon EKS User Guide</i>.</p><p>Type: String</p>'
        '</dd></dl>'),
    GUIDE + "service_IAM_role.html": "<title>Amazon EKS cluster IAM role</title>" + trust("eks.amazonaws.com"),
    GUIDE + "auto-learn-iam.html": (
        '<h2 id="auto-learn-cluster-iam-role">Cluster IAM role</h2><p>The Cluster IAM role is used by Amazon EKS.</p>'
        '<h2 id="auto-learn-node-iam-role">Node IAM role</h2><p>This role grants EC2 instances running as Kubernetes '
        'nodes the necessary permissions.</p><p>See <a href="./security-iam-awsmanpol.html">AWS managed policies</a> '
        'and <a href="./create-node-role.html">Amazon EKS node IAM role</a>.</p>'
        '<h2 id="auto-learn-slr">Service-linked role</h2><p>Other.</p>'),
    GUIDE + "security-iam-awsmanpol.html": "<title>AWS managed policies</title><p>No trust policy here.</p>",
    GUIDE + "create-node-role.html": "<title>Amazon EKS node IAM role</title>" + trust("ec2.amazonaws.com"),
    **{API + f"API_{operation}.html": (
        f'<dl><dt id="AmazonEKS-{operation}-request-targetRoleArn"><b><code class="code">targetRoleArn</code></b>'
        '</dt><dd><p>The Amazon Resource Name (ARN) of the target IAM role to associate with the service account. '
        'This role is assumed by using the EKS Pod Identity association role, then the credentials for this role are '
        'injected into the Pod.</p><p>Type: String</p></dd></dl>')
       for operation in ("CreatePodIdentityAssociation", "UpdatePodIdentityAssociation")},
    GUIDE + "pod-id-assign-target-role.html": (
        "<p>The EKS Pod Identity role must be in your EKS cluster&#8217;s account due to IAM PassRole requirements, "
        "while the Target IAM Role can be in any AWS account. PassRole enables an AWS entity to delegate role "
        "assumption to another service.</p>"),
    API + "API_CreateAccessEntry.html": (
        '<dl><dt id="AmazonEKS-CreateAccessEntry-request-principalArn"><b><code class="code">principalArn</code></b>'
        '</dt><dd><p>The ARN of the IAM principal for the <code class="code">AccessEntry</code>.</p><p>Type: String'
        '</p></dd><dt id="AmazonEKS-CreateAccessEntry-request-type"><b><code class="code">type</code></b></dt><dd>'
        '<p>The type of the new access entry. Valid values are <code class="code">STANDARD</code>, '
        '<code class="code">EC2_LINUX</code>, <code class="code">EC2_WINDOWS</code>, and '
        '<code class="code">HYBRID_LINUX</code>.</p><p>Type: String</p></dd></dl>'),
    GUIDE + "creating-access-entries.html": (
        "<p>If you create an access entry with type <code>EC2_LINUX</code> or <code>EC2_WINDOWS</code>, the IAM "
        "principal creating the access entry must have the <code>iam:PassRole</code> permission.</p>"),
}
TARGET_SENTENCE = ("This role is assumed by using the EKS Pod Identity association role, then the credentials for "
                   "this role are injected into the Pod.")
TARGET_DESCRIPTION = ("The Amazon Resource Name (ARN) of the target IAM role to associate with the service account. "
                      + TARGET_SENTENCE)
GUIDE_SENTENCE = ("The EKS Pod Identity role must be in your EKS cluster\u2019s account due to IAM PassRole "
                  "requirements, while the Target IAM Role can be in any AWS account.")
NODE_SENTENCE = ("If you create an access entry with type EC2_LINUX or EC2_WINDOWS , the IAM principal creating the "
                 "access entry must have the iam:PassRole permission.")


def test_each_member_gives_its_description_and_the_service_its_roles_page_trusts():
    built = f.build(lambda url: PAGES[url])
    assert built["members"] == [
        {"operation": "CreateCluster", "member": "roleArn",
         "description": "The Amazon Resource Name (ARN) of the IAM role that provides permissions for the Kubernetes "
                        "control plane to make calls to AWS API operations on your behalf. For more information, see "
                        "Amazon EKS Service IAM Role in the Amazon EKS User Guide .",
         "rolePage": GUIDE + "service_IAM_role.html", "title": "Amazon EKS cluster IAM role",
         "trustedBy": ["eks.amazonaws.com"]},
        {"type": "ComputeConfigRequest", "member": "nodeRoleArn",
         "description": "The ARN of the IAM Role EKS will assign to EC2 Managed Instances in your EKS Auto Mode "
                        "cluster. For more information, see the IAM Reference in the Amazon EKS User Guide .",
         "reference": GUIDE + "auto-learn-iam.html", "section": "Node IAM role",
         "sectionText": "This role grants EC2 instances running as Kubernetes nodes the necessary permissions. See "
                        "AWS managed policies and Amazon EKS node IAM role .",
         "rolePage": GUIDE + "create-node-role.html", "title": "Amazon EKS node IAM role",
         "trustedBy": ["ec2.amazonaws.com"]},
        *({"operation": operation, "member": "targetRoleArn", "description": TARGET_DESCRIPTION,
           "sentence": TARGET_SENTENCE, "guidePage": GUIDE + "pod-id-assign-target-role.html",
           "guideSentence": GUIDE_SENTENCE, "passesNone": True}
          for operation in ("CreatePodIdentityAssociation", "UpdatePodIdentityAssociation")),
        # An access entry's principal is a passed role for the node types alone.
        *({"operation": "CreateAccessEntry", "member": "principalArn",
           "description": "The ARN of the IAM principal for the AccessEntry .",
           "guidePage": GUIDE + "creating-access-entries.html", "guideSentence": NODE_SENTENCE,
           "when": {"type": node}, "namesRole": True}
          for node in ("EC2_LINUX", "EC2_WINDOWS"))]


@pytest.mark.parametrize("pages, refusal", [
    # A value the other member's entry no longer lists, or a guide sentence no longer naming it.
    ({API + "API_CreateAccessEntry.html": PAGES[API + "API_CreateAccessEntry.html"].replace(
        '<code class="code">EC2_WINDOWS</code>, ', "")}, "does not list EC2_WINDOWS as a valid value"),
    ({GUIDE + "creating-access-entries.html": "<p>Node roles need no permission.</p>"}, "0 times, not once"),
])
def test_a_member_read_beside_another_whose_pages_changed_is_refused(pages, refusal):
    changed = dict(PAGES, **pages)
    with pytest.raises(ValueError, match=refusal):
        f.build(lambda url: changed[url])


def test_a_page_whose_layout_changed_is_refused():
    missing = dict(PAGES, **{API + "API_CreateCluster.html": "<dl></dl>"})
    with pytest.raises(ValueError, match="has no entry"):
        f.build(lambda url: missing[url])
    untrusted = dict(PAGES, **{GUIDE + "create-node-role.html": "<title>Amazon EKS node IAM role</title>"})
    with pytest.raises(ValueError, match="not one"):
        f.build(lambda url: untrusted[url])
    unsectioned = dict(PAGES, **{GUIDE + "auto-learn-iam.html": "<h2>Cluster IAM role</h2><p>Only.</p>"})
    with pytest.raises(ValueError, match="no section"):
        f.build(lambda url: unsectioned[url])


def test_a_member_passing_no_role_in_other_words_is_refused():
    reworded = dict(PAGES, **{API + "API_CreatePodIdentityAssociation.html": PAGES[
        API + "API_CreatePodIdentityAssociation.html"].replace("This role is assumed", "This role is passed")})
    with pytest.raises(ValueError, match="0 times, not once"):
        f.build(lambda url: reworded[url])
    unjoined = dict(PAGES, **{GUIDE + "pod-id-assign-target-role.html": "<p>Target roles chain.</p>"})
    with pytest.raises(ValueError, match="pod-id-assign-target-role.html says"):
        f.build(lambda url: unjoined[url])


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(lambda url: PAGES[url])
    assert not f.stale(vendored, PAGES)
    changed = dict(PAGES, **{GUIDE + "create-node-role.html": "<title>Amazon EKS node IAM role</title>"
                                                               + trust("eks.amazonaws.com")})
    assert f.stale(vendored, changed)
