#!/usr/bin/env python3
"""Tests for fetch_codeartifact_permissions.py, on pages in the AWS CodeArtifact user guide's markup."""
from __future__ import annotations

import pytest

import fetch_codeartifact_permissions as f

COPY = ('<html><body><h2 id="copypackageversions-iam-actions">Required IAM permissions to copy packages</h2>'
        '<p>To copy package versions in CodeArtifact, the calling user must have the required IAM permissions.</p>'
        '<p>The user calling <code class="code">copy-package-versions</code> must have the '
        '<code class="code">ReadFromRepository</code> permission on the source repository and the '
        '<code class="code">CopyPackageVersions</code> permission on the destination repository.</p>'
        '<p>The source repository must have the <code class="code">ReadFromRepository</code> permission.</p>'
        '</body></html>')
POLICIES = ('<html><body><p>The ARN for an npm package without a scope has the empty string for the namespace field. '
            'For example, the following is the ARN for a package without a scope and with name '
            '<code class="code">react</code>.</p>'
            '<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">'
            '<awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: cli ()--><code class="nohighlight">'
            'arn:aws:codeartifact:<code class="replaceable">region-id</code>:<code class="replaceable">111122223333'
            '</code>:package/<code class="replaceable">my_domain</code>/<code class="replaceable">my_repo</code>/'
            '<code class="replaceable">npm</code>//<code class="replaceable">react</code></code></pre>'
            '<p>The following policy grants account 123456789012 permission.</p><pre>{"Version":"2012-10-17"}</pre>'
            '<h2 id="granting-write-access-to-specific-packages">Grant write access to packages</h2>'
            '<p> The <code class="code">codeartifact:PublishPackageVersion</code> action is used to control\n'
            ' permission to publish new versions of a package. The resource used with this action\n'
            ' must be a package. The format of CodeArtifact package ARNs is as follows.</p>'
            '<div class="awsdocs-note awsdocs-important"><div class="awsdocs-note-text"><p>To grant permission to '
            'publish Maven and NuGet package versions, add the following permissions in\n addition to '
            '<code class="code">codeartifact:PublishPackageVersion</code>.</p><div class="orderedlist">\n  \n'
            ' <ol><li><p>NuGet: <code class="code">codeartifact:ReadFromRepository</code> and specify the repository '
            'resource</p></li><li><p>Maven: <code class="code">codeartifact:PutPackageMetadata</code></p></li></ol>'
            '</div></div></div>'
            '</body></html>')

ARN = ('<code class="code">arn:aws:codeartifact:<code class="replaceable">region-ID</code>:'
       '<code class="replaceable">account-ID</code>:repository/<code class="replaceable">my_domain</code>/'
       '<code class="replaceable">my_repo</code></code>')
REFERENCE = ('<html><body><table id="w1"><tr><th>Resource type</th><th>ARN format</th></tr>'
             '<tr><td tabindex="-1">Domain</td><td tabindex="-1"><p>arn</p></td></tr></table>'
             '<table id="w2"><tr><th>AWS CodeArtifact API operations</th><th>Required permissions (API actions)</th>'
             '<th>Resources</th></tr>'
             '<tr><td tabindex="-1"><code class="code">CopyPackageVersions</code></td><td tabindex="-1">'
             '<p>To copy package versions from a source repository to a destination\n repository:</p>'
             '<p><code class="code">codeartifact:CopyPackageVersions</code></p>'
             '<p>Required on the destination repository.</p>'
             '<p><code class="code">codeartifact:ReadFromRepository</code></p>'
             '<p>Required on the source repository.</p></td>'
             f'<td tabindex="-1"><p>{ARN}</p></td></tr>'
             '<tr><td tabindex="-1"><code class="code">GetAuthorizationToken</code></td><td tabindex="-1">'
             '<p><code class="code">codeartifact:GetAuthorizationToken</code></p>'
             '<p><code class="code">sts:GetServiceBearerToken</code></p>'
             '<p>Required to get a temporary authorization token for accessing repositories.</p></td>'
             f'<td tabindex="-1">{ARN}</td></tr>'
             '<tr><td tabindex="-1"><code class="code">ReadFromRepository</code></td><td tabindex="-1">'
             '<p><code class="code">codeartifact:ReadFromRepository</code></p>'
             '<p>Required to read from a repository using a package manager\n client.</p></td>'
             f'<td tabindex="-1"><p>{ARN}</p></td></tr></table></body></html>')
REPOSITORY = "arn:aws:codeartifact:region-ID:account-ID:repository/my_domain/my_repo"


def test_the_copy_page_gives_each_permission_and_the_resource_it_is_on():
    assert f.read_caller_permissions(COPY) == [{
        "operation": "CopyPackageVersions",
        "sentence": "The user calling copy-package-versions must have the ReadFromRepository permission on the source "
                    "repository and the CopyPackageVersions permission on the destination repository.",
        "permissions": [{"action": "codeartifact:ReadFromRepository", "resource": "source repository"},
                        {"action": "codeartifact:CopyPackageVersions", "resource": "destination repository"}]}]


def test_the_policies_page_gives_each_example_arn_with_its_paragraph():
    assert f.read_arn_examples(POLICIES) == [{
        "paragraph": "The ARN for an npm package without a scope has the empty string for the namespace field. For "
                     "example, the following is the ARN for a package without a scope and with name react .",
        "arn": "arn:aws:codeartifact:region-id:111122223333:package/my_domain/my_repo/npm//react"}]


def test_the_policies_page_gives_what_a_publish_is_checked_for_and_what_a_formats_publish_needs_beside_it():
    assert f.read_publish_permissions(POLICIES) == {
        "sentence": "The codeartifact:PublishPackageVersion action is used to control permission to publish new "
                    "versions of a package. The resource used with this action must be a package.",
        "action": "codeartifact:PublishPackageVersion", "resource": "package",
        "formats": {"lead": "To grant permission to publish Maven and NuGet package versions, add the following "
                            "permissions in addition to codeartifact:PublishPackageVersion .",
                    "permissions": [
                        {"sentence": "NuGet: codeartifact:ReadFromRepository and specify the repository resource",
                         "format": "NuGet", "action": "codeartifact:ReadFromRepository", "resource": "repository"},
                        {"sentence": "Maven: codeartifact:PutPackageMetadata", "format": "Maven",
                         "action": "codeartifact:PutPackageMetadata"}]}}


@pytest.mark.parametrize("page, message", [
    (POLICIES.replace("is used to control", "controls"), "1 times, not once"),
    (POLICIES.replace("<p>To grant permission", "<p>To let"), "0 times, not once"),
    (POLICIES.replace("</body>", POLICIES[POLICIES.index("<h2"):POLICIES.index("</body>")] + "</body>"),
     "2 times and the permissions a format's publish needs beside it 2 times"),
    (POLICIES.replace("Maven: <code", "For Maven, <code"), "does not give a format"),
    (POLICIES.replace('<li><p>NuGet: <code class="code">codeartifact:ReadFromRepository</code> and specify the '
                      'repository resource</p></li><li><p>Maven: <code class="code">codeartifact:PutPackageMetadata'
                      '</code></p></li>', ""), "lists no permission"),
])
def test_a_policies_page_whose_publish_section_changed_is_refused(page, message):
    with pytest.raises(ValueError, match=message):
        f.read_publish_permissions(page)


def test_the_permissions_reference_gives_each_operation_its_actions_their_sentences_and_its_resources():
    assert f.read_permissions_reference(REFERENCE) == [
        {"operation": "CopyPackageVersions",
         "lead": "To copy package versions from a source repository to a destination repository:",
         "permissions": [{"action": "codeartifact:CopyPackageVersions",
                          "sentences": ["Required on the destination repository."]},
                         {"action": "codeartifact:ReadFromRepository",
                          "sentences": ["Required on the source repository."]}],
         "resources": [REPOSITORY]},
        {"operation": "GetAuthorizationToken",
         "permissions": [{"action": "codeartifact:GetAuthorizationToken", "sentences": []},
                         {"action": "sts:GetServiceBearerToken",
                          "sentences": ["Required to get a temporary authorization token for accessing "
                                        "repositories."]}],
         "resources": [REPOSITORY]},
        {"operation": "ReadFromRepository",
         "permissions": [{"action": "codeartifact:ReadFromRepository",
                          "sentences": ["Required to read from a repository using a package manager client."]}],
         "resources": [REPOSITORY]}]


@pytest.mark.parametrize("page, message", [
    ("<html><body><p>Nothing here.</p></body></html>", "0 tables of operations"),
    (REFERENCE + REFERENCE, "2 tables of operations"),
    (REFERENCE.replace(f'<td tabindex="-1"><p>{ARN}</p></td></tr></table>', "</tr></table>"), "cells"),
    (REFERENCE.replace('<p><code class="code">codeartifact:ReadFromRepository</code></p><p>Required to read',
                       '<p>Required to read'), "gives ReadFromRepository 0 actions"),
    (REFERENCE.replace(f'<td tabindex="-1">{ARN}</td>', '<td tabindex="-1"> </td>'), "0 resources"),
    (REFERENCE.replace("<p>To copy", "<p>First.</p><p>To copy"), "2 leading sentences"),
    ('<table><tr><th>AWS CodeArtifact API operations</th></tr></table>', "lists no operation"),
])
def test_a_permissions_reference_whose_layout_changed_is_refused(page, message):
    with pytest.raises(ValueError, match=message):
        f.read_permissions_reference(page)


def test_a_page_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="no permissions"):
        f.read_caller_permissions("<html><body><p>Nothing here.</p></body></html>")
    with pytest.raises(ValueError, match="does not name each permission"):
        f.read_caller_permissions(COPY.replace("permission on the source repository", "rights on the source"))
    with pytest.raises(ValueError, match="no example ARN"):
        f.read_arn_examples("<html><body><p>Nothing here.</p></body></html>")


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(COPY, POLICIES, REFERENCE)
    assert not f.stale(vendored, COPY, POLICIES, REFERENCE)
    assert f.stale(vendored, COPY.replace("destination repository", "target repository"), POLICIES, REFERENCE)
    assert f.stale(vendored, COPY, POLICIES.replace("npm</code>//", "npm</code>/none/"), REFERENCE)
    assert f.stale(vendored, COPY, POLICIES.replace("Maven: <code", "Gradle: <code"), REFERENCE)
    assert f.stale(vendored, COPY, POLICIES, REFERENCE.replace("package manager", "package-manager"))
