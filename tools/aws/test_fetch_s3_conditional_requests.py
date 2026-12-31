"""Tests for fetch_s3_conditional_requests.py, on pages in the S3 user guide's markup."""
import pytest

import fetch_s3_conditional_requests as f


def page(*parts: str) -> str:
    return f'<html><div id="main-col-body">{"".join(parts)}<div class="prev-next"></div></html>'


def apis(header: str, *operations: str, value: str | None = None) -> str:
    """The paragraph introducing the operations taking a header, and their list, as the guide lays them out."""
    named = f' with the <code class="code">{value}</code> value for' if value else " with"
    items = "".join(f'<li class="listitem"><p><a href="https://docs.aws.amazon.com/AmazonS3/latest/API/'
                    f'API_{name}.html">{name}</a></p></li>' for name in operations)
    return (f'<p>You can use the <code class="code">{header}</code> header{named} the following APIs:</p>\n'
            f'  <div class="itemizedlist">\n  <ul class="itemizedlist">{items}</ul></div>')


WRITES = page(
    '<p>To perform conditional writes with the HTTP <code class="code">If-None-Match</code> header you must have\n'
    '  the <code class="code">s3:PutObject</code> permission. This enables the caller to check.</p>',
    apis("If-None-Match", "PutObject", "CompleteMultipartUpload", "CopyObject"),
    '<p>To perform conditional writes with an HTTP <code class="code">If-Match</code> header you must have the '
    '<code class="code">s3:PutObject</code> and <code class="code">s3:GetObject</code> permissions.</p>',
    apis("If-Match", "PutObject", "CompleteMultipartUpload", "CopyObject"))
DELETES = page(
    '<p>For conditionally deleting multiple objects using the <code class="code">DeleteObjects</code> operation, '
    'you must provide the <code class="code">ETag</code> value in the <code class="code">ETag</code> element of the '
    'object in the XML request body.</p>',
    '<div class="awsdocs-note-text"><p>To perform conditional deletes with the <code class="code">If-Match</code> '
    'header with the <code class="code">ETag</code> value, you must have the <code class="code">s3:DeleteObject'
    '</code> and <code class="code">s3:GetObject</code> permissions. </p></div>',
    apis("If-Match", "DeleteObject", "DeleteObjects", value="ETag"),
    '<p>To conditionally delete multiple objects using the <code class="code">DeleteObjects</code> operation, you '
    'can provide the <code class="code">*</code> in the <code class="code">ETag</code> element of the object in the '
    'XML request body.</p>',
    '<div class="awsdocs-note-text"><p> To perform conditional deletes with <code class="code">If-Match:*</code>, '
    'you must have <code class="code">s3:DeleteObject</code> permissions. </p></div>',
    apis("If-Match", "DeleteObject", "DeleteObjects", value="*"))
PAGES = {f.WRITES_PAGE: WRITES, f.DELETES_PAGE: DELETES}


def test_each_permission_sentence_is_copied_with_its_header_value_actions_and_operations():
    built = f.build(PAGES)
    assert [(condition["header"], condition.get("value"), condition["actions"], condition["operations"])
            for condition in built["conditions"]] == [
        ("If-None-Match", None, ["s3:PutObject"], ["PutObject", "CompleteMultipartUpload", "CopyObject"]),
        ("If-Match", None, ["s3:PutObject", "s3:GetObject"], ["PutObject", "CompleteMultipartUpload", "CopyObject"]),
        ("If-Match", "ETag", ["s3:DeleteObject", "s3:GetObject"], ["DeleteObject", "DeleteObjects"]),
        ("If-Match", "*", ["s3:DeleteObject"], ["DeleteObject", "DeleteObjects"])]
    assert built["conditions"][3]["sentence"] == ("To perform conditional deletes with If-Match:*, you must have "
                                                  "s3:DeleteObject permissions.")
    assert built["conditions"][0]["page"] == f.WRITES_PAGE


def test_the_element_a_request_carries_its_precondition_in_is_copied_with_each_sentence_naming_it():
    assert [(element["operation"], element["element"], len(element["sentences"]))
            for element in f.build(PAGES)["elements"]] == [("DeleteObjects", "ETag", 2)]


@pytest.mark.parametrize("pages", [
    # A permission sentence whose header and value no list of operations follows.
    {**PAGES, f.DELETES_PAGE: DELETES.replace(apis("If-Match", "DeleteObject", "DeleteObjects", value="*"), "")},
    # A list of operations no permission sentence names.
    {**PAGES, f.WRITES_PAGE: WRITES.replace("If-None-Match</code> header you must", "If-None-Match</code> header "
                                                                                    "you may")},
    # One list given twice.
    {**PAGES, f.WRITES_PAGE: WRITES.replace('<div class="prev-next">',
                                            apis("If-Match", "PutObject") + '<div class="prev-next">')},
    # Two elements named for one operation.
    {**PAGES, f.DELETES_PAGE: DELETES.replace('the <code class="code">ETag</code> element', "the Tag element", 1)},
    # No element named at all.
    {**PAGES, f.DELETES_PAGE: DELETES.replace("element of the object", "member of the object")},
])
def test_a_page_not_saying_what_it_did_fails_rather_than_being_read_wrong(pages):
    with pytest.raises(ValueError):
        f.build(pages)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(PAGES)
    assert not f.stale(vendored, PAGES)
    assert f.stale(vendored, {**PAGES, f.WRITES_PAGE: WRITES.replace("CopyObject.html\">CopyObject", "X.html\">X")})
