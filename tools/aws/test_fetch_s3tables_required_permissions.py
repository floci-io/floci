import pytest

import fetch_s3tables_required_permissions as f


def page(*bullets):
    items = "".join(f'<li class="listitem"><p>{bullet}</p></li>' for bullet in bullets)
    return f'<dl><dt><span class="term">Permissions</span></dt><dd><ul>{items}</ul></dd></dl>'


def pages():
    examples = {
        "CreateTable": ("table", "metadata", "PutTableData"),
        "CreateTableBucket": ("table bucket", "encryptionConfiguration", "PutTableBucketEncryption"),
    }
    return {
        operation: page(
            f'You must have the <code>s3tables:{operation}</code> permission to use this operation.',
            f'If you use this operation with the optional <code>{member}</code> request parameter '
            f'you must have the <code>s3tables:{action}</code> permission.',
            f'To create a {resource} with tags, you must have the <code>s3tables:TagResource</code> permission '
            f'in addition to <code>s3tables:{operation}</code> permission.',
        )
        for operation, (resource, member, action) in examples.items()
    }


def test_fetches_api_pages_and_parses_the_permissions_bullets():
    source = {f.API_PAGE.format(operation=operation): value for operation, value in pages().items()}
    fetched = f.fetch_all(source.__getitem__)
    document = f.build(fetched)
    assert document["required"][0] == {
        "operation": "CreateTable",
        "permissions": [
            {"action": "s3tables:CreateTable"},
            {"action": "s3tables:PutTableData", "member": "metadata"},
            {"action": "s3tables:TagResource", "member": "tags"},
        ],
    }
    assert document["required"][1]["permissions"][1] == {
        "action": "s3tables:PutTableBucketEncryption", "member": "encryptionConfiguration",
    }
    assert not f.stale(document, fetched)
    fetched["CreateTable"] = fetched["CreateTable"].replace("metadata", "otherField")
    assert f.stale(document, fetched)


def test_refuses_changed_permissions_wording():
    changed = pages()["CreateTable"].replace("you must have the", "you may need the")
    with pytest.raises(ValueError, match="unrecognized Permissions bullet"):
        f.read_required("CreateTable", changed)


def test_refuses_a_page_without_its_permissions_section():
    with pytest.raises(ValueError, match="missing its required or conditional"):
        f.read_required("CreateTable", "<html>Amazon S3 API Reference</html>")
