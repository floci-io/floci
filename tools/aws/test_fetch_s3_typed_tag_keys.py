#!/usr/bin/env python3
"""Tests for fetch_s3_typed_tag_keys.py, on a table of contents and pages in the markup of the S3 user guide."""
from __future__ import annotations

import json

import pytest

import fetch_s3_typed_tag_keys as f

BUCKETS = f.GUIDE + "buckets-tagging.html"
TABLES = f.GUIDE + "table-bucket-tagging.html"
TABLE = f.GUIDE + "table-tagging.html"
INDEXES = f.GUIDE + "vector-index-tagging.html"
OTHER = f.GUIDE + "object-lock.html"
IN_BUCKETS = "Use this condition key to grant permissions to specific data in buckets using tags."
IN_TABLE_BUCKETS = "Use this condition key to grant permissions to specific data in table buckets using tags."
ABAC = " This condition key is applicable only after ABAC is enabled on your bucket."
CONTAINING = (" Even when you create a table with tags, this condition key acts on the tags applied to the table "
              "bucket that contains that table.")


def toc(*entries: tuple[str, str]) -> str:
    # The guide's table of contents, a page nested under another.
    return json.dumps({"contents": [{"title": "Using tags", "href": "tagging.html", "contents": [
        {"title": title, "href": href} for title, href in entries]}]})


def listed(key: str, sentence: str, rest: str = ABAC) -> str:
    # The buckets page's markup: the key in a list item, its bullet in a list of its own.
    return (f'<li class="listitem"><p><code class="code">{key}</code></p><div class="itemizedlist"><ul><li>'
            f'<p class="para">{sentence}{rest}</p></li></ul></div></li>')


def defined(key: str, sentence: str, rest: str = CONTAINING) -> str:
    # The vector buckets page's markup: the key a term, its bullet the definition.
    return f'<dt><span class="term"><code class="code">{key}</code></span></dt><dd><p>{sentence}{rest}</p></dd>'


TOC = toc(("Tagging buckets", "buckets-tagging.html"), ("Tagging table buckets", "table-bucket-tagging.html"),
          ("Tagging tables", "table-tagging.html"), ("Tagging vector indexes", "vector-index-tagging.html"),
          ("Locking objects", "object-lock.html"))
PAGES = {f.TOC_PAGE: TOC, BUCKETS: listed("s3:BucketTag/tag-key", IN_BUCKETS),
         TABLES: defined("s3tables:TableBucketTag/tag-key", IN_TABLE_BUCKETS),
         TABLE: defined("s3tables:TableBucketTag/tag-key", IN_TABLE_BUCKETS),
         INDEXES: "<p>Tag a vector index.</p>",
         OTHER: listed("s3:ObjectLockTag/tag-key", IN_BUCKETS)}


def pages(**changed: str):
    return {**PAGES, **changed}.__getitem__


def test_each_tagging_page_s_bullet_gives_its_key_with_the_pages_giving_it():
    built = f.build(pages())
    assert built["_source"]["pages"] == [f.TOC_PAGE, f.GUIDE + "buckets-tagging.html", TABLES, TABLE, INDEXES]
    # A page whose title begins otherwise is not read; a key two pages give is given once, with both.
    # Each with the whole paragraph its sentence opens.
    assert built["keys"] == [
        {"prefix": "s3:BucketTag/", "key": "s3:BucketTag/tag-key", "sentence": IN_BUCKETS,
         "paragraph": IN_BUCKETS + ABAC, "pages": [BUCKETS]},
        {"prefix": "s3tables:TableBucketTag/", "key": "s3tables:TableBucketTag/tag-key", "sentence": IN_TABLE_BUCKETS,
         "paragraph": IN_TABLE_BUCKETS + CONTAINING, "pages": [TABLES, TABLE]}]


def test_a_key_two_pages_give_in_other_words_is_refused():
    with pytest.raises(ValueError, match="give s3tables:TableBucketTag/ in other words"):
        f.build(pages(**{TABLE: defined("s3tables:TableBucketTag/tag-key",
                                        IN_TABLE_BUCKETS.replace("table buckets", "tables"))}))
    # The same opening sentence, saying otherwise later on whose tags the key holds.
    with pytest.raises(ValueError, match="give s3tables:TableBucketTag/ in other words"):
        f.build(pages(**{TABLE: defined("s3tables:TableBucketTag/tag-key", IN_TABLE_BUCKETS,
                                        CONTAINING.replace("the table bucket that contains that table", "the table"))}))


def test_a_page_whose_bullets_and_paragraphs_do_not_pair_is_refused():
    # The bullet's sentence split over two paragraphs, so none opens with it.
    unopened = listed("s3:BucketTag/tag-key", IN_BUCKETS).replace(" to specific data", "</p><p>to specific data")
    with pytest.raises(ValueError, match="1 keys granting permissions .* and 0 paragraphs opening with their "):
        f.build(pages(**{BUCKETS: unopened}))


def test_a_guide_giving_no_such_key_or_listing_no_tagging_page_is_refused():
    with pytest.raises(ValueError, match="gives a key granting permissions"):
        f.build(pages(**{BUCKETS: listed("s3:BucketTag/tag-key", IN_BUCKETS.replace("grant", "give")),
                         TABLES: "", TABLE: ""}))
    with pytest.raises(ValueError, match="lists no page titled Tagging"):
        f.build(pages(**{f.TOC_PAGE: toc(("Locking objects", "object-lock.html"))}))


def test_the_file_is_stale_when_the_pages_say_something_else():
    vendored = f.build(pages())
    read = f.fetch_all(pages())[0]
    assert set(read) == {f.TOC_PAGE, BUCKETS, TABLES, TABLE, INDEXES}
    assert not f.stale(vendored, read)
    assert f.stale(vendored, {**read, TABLE: ""})
    assert f.stale(vendored, {**read, BUCKETS: listed("s3:BucketTag/tag-key", IN_BUCKETS.replace(" in ", " via "))})
    # A later sentence of the paragraph changed, the opening one the same.
    assert f.stale(vendored, {**read, BUCKETS: listed("s3:BucketTag/tag-key", IN_BUCKETS, " It needs nothing.")})
