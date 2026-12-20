#!/usr/bin/env python3
"""Tests for fetch_resource_explorer_permissions.py, on pages in the AWS Resource Explorer API reference's markup."""
from __future__ import annotations

import pytest

import fetch_resource_explorer_permissions as f


def item(action: str, resource: str) -> str:
    return (f'<li class="listitem">\n<p>\n<b>Action</b>:\n<code class="code">{action}</code>\n</p>\n'
            f'<p>\n<b>Resource</b>: {resource} </p>\n<p><a href="x">This action supports condition keys.</a></p>\n'
            f'</li>')


def operation_page(*items: str) -> str:
    listed = ("<p>\n<b>Minimum permissions</b>\n</p><p>To call this operation, you must have the following "
              f'permissions:</p><div class="itemizedlist"><ul class="itemizedlist">{"".join(items)}</ul></div>'
              if items else "")
    return (f'<div id="main-col-body"><p>Does it.</p>{listed}<p><b>Related operations</b></p>'
            '<div class="itemizedlist"><ul class="itemizedlist"><li class="listitem"><p>Other.</p></li></ul></div>'
            '</div><div class="prev-next"></div>')


INDEX = ('<div id="nav"><a href="./API_Nav.html">Nav</a></div><div id="main-col-body"><ul>'
         '<li><a href="./API_BatchGetView.html">BatchGetView</a></li><li><a href="./API_ListViews.html">ListViews</a>'
         '</li><li><a href="./API_Search.html">Search</a></li></ul></div><div class="prev-next"></div>')
PAGES = {
    "BatchGetView": operation_page(item("resource-explorer-2:BatchGetView", "No specific resource (*)."),
                                   item("resource-explorer-2:GetView", "the ARN of each view you want to\n retrieve.")),
    "ListViews": operation_page(),
    "Search": operation_page(item("resource-explorer-2:Search", "The ARN of the view to use for the query.")),
}


def test_each_listed_operations_minimum_permissions_are_read_with_the_words_giving_their_resource():
    built = f.build(INDEX, PAGES)
    # An operation the navigation alone names is none of the reference's, and a page listing nothing is left out.
    assert f.read_operations(INDEX) == ["BatchGetView", "ListViews", "Search"]
    assert built["minimumPermissions"] == [
        {"operation": "BatchGetView", "permissions": [
            {"action": "resource-explorer-2:BatchGetView", "resource": "No specific resource (*)."},
            {"action": "resource-explorer-2:GetView", "resource": "the ARN of each view you want to retrieve."}]},
        {"operation": "Search", "permissions": [
            {"action": "resource-explorer-2:Search", "resource": "The ARN of the view to use for the query."}]}]
    assert built["_source"]["pages"][1:] == [f"{f.REFERENCE}API_BatchGetView.html", f"{f.REFERENCE}API_Search.html"]


def test_a_list_under_an_items_resource_gives_its_words_and_the_items_after_it_are_read():
    nested = ('<li class="listitem">\n<p>\n<b>Action</b>: <code class="code">resource-explorer-2:CreateView</code>\n'
              '</p>\n<p>\n<b>Resource</b>:</p>\n<div class="itemizedlist">\n<ul class="itemizedlist">'
              '<li class="listitem">\n<p>This can be <code class="code">*</code>.</p>\n</li><li class="listitem">\n'
              '<p>The ARN of the view.</p>\n</li></ul></div>\n<p><a href="x">This action supports condition keys.</a>'
              '</p>\n</li>')
    assert f.read_permissions("CreateView", operation_page(nested, item("iam:PassRole", "The role."))) == [
        {"action": "resource-explorer-2:CreateView", "resource": "This can be * . The ARN of the view."},
        {"action": "iam:PassRole", "resource": "The role."}]


def test_pages_whose_layout_or_wording_changed_are_refused():
    with pytest.raises(ValueError, match="lists no operation"):
        f.build("<div id=\"main-col-body\"></div>", PAGES)
    with pytest.raises(ValueError, match="minimum permissions with no action"):
        f.build(INDEX, {**PAGES, "ListViews": operation_page("<p>Ask.</p>")})
    # An item read otherwise than the others is refused, not left out with the permission it lists.
    with pytest.raises(ValueError, match="'Ask.', which gives no action and resource"):
        f.build(INDEX, {**PAGES, "ListViews": operation_page("<li class=\"listitem\"><p>Ask.</p></li>")})
    with pytest.raises(ValueError, match="API_Search.html lists a minimum permission as"):
        f.build(INDEX, {**PAGES, "Search": operation_page(
            item("resource-explorer-2:Search", "The view."),
            '<li class="listitem"><p><b>Action</b>: resource-explorer-2:GetView</p></li>')})
    with pytest.raises(ValueError, match="no operation more than one permission"):
        f.build(INDEX, {**PAGES, "BatchGetView": operation_page(item("resource-explorer-2:BatchGetView", "*"))})


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(INDEX, PAGES)
    assert not f.stale(vendored, INDEX, PAGES)
    assert f.stale(vendored, INDEX, {**PAGES, "Search": PAGES["Search"].replace("to use", "used")})
