#!/usr/bin/env python3
"""Tests for fetch_s3_object_tag_keys.py, on pages in the markup of the S3 user guide and the Service Authorization
Reference."""
from __future__ import annotations

import pytest

import fetch_s3_object_tag_keys as f

EXISTING = "Use this condition key to verify that an existing object tag has the specific tag key and value."
NOTE = ("When granting permissions for the PUT Object and DELETE Object operations, this condition key is not "
        "supported.")
OVERWRITE = ("That is, you cannot create a policy to grant or deny a user permissions to delete or overwrite an object "
             "based on its existing tags.")
TAG_KEYS = ("Use this condition key to restrict the tag keys that you want to allow on objects. This is useful when "
            "adding tags to objects using the PutObjectTagging and PutObject, and POST object requests.")
TAGS = ("Use this condition key to restrict the tag keys and values that you want to allow on objects. This is useful "
        "when adding tags to objects using the PutObjectTagging and PutObject, and POST Bucket requests.")


def bullet(key: str, sentence: str, note: str = "") -> str:
    # The guide's markup: the placeholder in its own code element, a dash, the note in a box of its own.
    name, _, placeholder = key.partition("/")
    shown = f'<code class="code">{name}/</code><code class="replaceable">&lt;{placeholder}&gt;</code>' \
        if placeholder else f'<code class="code">{name}</code>'
    boxed = f'<div class="awsdocs-note"><div class="awsdocs-note-title">Note</div><p>{note}</p></div>' if note else ""
    return f"<li><p>{shown} \u2013 {sentence}</p>{boxed}</li>"


def guide(existing: str = EXISTING, tag_keys: str = TAG_KEYS, tags: str = TAGS, extra: str = "",
          overwrite: str = OVERWRITE) -> str:
    return ("<ul>" + bullet("s3:ExistingObjectTag/tag-key", existing, f"{NOTE} {overwrite}")
            + bullet("s3:RequestObjectTagKeys", tag_keys) + bullet("s3:RequestObjectTag/tag-key", tags) + extra
            + "</ul>")


def row(key: str) -> str:
    anchor = key.split("/")[0].replace(":", "_")
    return f'<tr><td><a id="amazons3-{anchor}">{key.replace("<", "&lt;").replace(">", "&gt;")}</a></td>' \
           f"<td><p>x</p></td><td>String</td></tr>"


ROWS = (row("s3:ExistingObjectTag/<key>") + row("s3:RequestObjectTagKeys") + row("s3:RequestObjectTag/<key>")
        + row("s3:prefix"))


def reference(rows: str = ROWS) -> str:
    return f"<table><tr><th>Condition keys</th><th>Description</th><th>Type</th></tr>{rows}</table>"


def pages(user_guide: str | None = None, rows: str = ROWS):
    return {f.GUIDE: guide() if user_guide is None else user_guide, f.REFERENCE: reference(rows)}.__getitem__


def test_each_bullet_gives_its_key_what_it_holds_as_the_reference_spells_it():
    assert f.build(pages())["keys"] == [
        {"key": "s3:ExistingObjectTag/<key>", "holds": "existingTags", "guideKey": "s3:ExistingObjectTag/<tag-key>",
         "sentence": EXISTING, "notSupported": {"operations": ["PUT Object", "DELETE Object"], "sentence": NOTE,
                                                "overwriteOrDeleteSentence": OVERWRITE}},
        {"key": "s3:RequestObjectTagKeys", "holds": "requestTagKeys", "guideKey": "s3:RequestObjectTagKeys",
         "sentence": TAG_KEYS, "requests": ["PutObjectTagging", "PutObject", "POST object"]},
        {"key": "s3:RequestObjectTag/<key>", "holds": "requestTags", "guideKey": "s3:RequestObjectTag/<tag-key>",
         "sentence": TAGS, "requests": ["PutObjectTagging", "PutObject", "POST Bucket"]}]


def test_a_page_saying_something_else_is_refused():
    with pytest.raises(ValueError, match="0 bullets saying a key holds existingTags"):
        f.build(pages(guide(existing=EXISTING.replace("verify", "check"))))
    # A note no longer saying no policy decides an object's deletion or overwrite by the key.
    with pytest.raises(ValueError, match="0 bullets saying a key holds existingTags"):
        f.build(pages(guide(overwrite=OVERWRITE.replace("delete or overwrite", "read"))))
    with pytest.raises(ValueError, match="0 bullets saying a key holds requestTagKeys"):
        f.build(pages(guide(tag_keys=TAG_KEYS.replace("restrict", "limit"))))
    with pytest.raises(ValueError, match="2 bullets saying a key holds requestTags"):
        f.build(pages(guide(extra=bullet("s3:RequestBucketTag/tag-key", TAGS))))
    with pytest.raises(ValueError, match="has no table of condition keys"):
        f.build(pages(rows=""))


def test_a_key_the_reference_does_not_give_once_is_refused():
    with pytest.raises(ValueError, match="gives 0 keys for .*s3:RequestObjectTagKeys"):
        f.build(pages(rows=row("s3:ExistingObjectTag/<key>") + row("s3:RequestObjectTag/<key>")))
    # The key with a placeholder is not the key without one.
    with pytest.raises(ValueError, match="gives 0 keys for .*s3:ExistingObjectTag"):
        f.build(pages(rows=row("s3:ExistingObjectTag") + row("s3:RequestObjectTagKeys")
                      + row("s3:RequestObjectTag/<key>")))


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages())
    assert not f.stale(vendored, guide(), reference())
    assert f.stale(vendored, guide(tags=TAGS.replace("POST Bucket", "POST object")), reference())
    assert f.stale(vendored, guide(), reference(ROWS.replace("&lt;key&gt;", "${TagKey}")))
