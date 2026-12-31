"""The KMS resource quotas and the operations meeting each are copied from the developer guide, with drift rejected."""
import pytest

import fetch_kms_resource_quotas as f

ALIASES = ('<p>You can associate up to 50 <a href="./kms-alias.html">aliases</a> with each customer managed key. '
           'Aliases that AWS associates with\n AWS managed keys do not count against this quota.\n You might encounter '
           'this quota when you <a href="./alias-create.html">create</a> or <a href="./alias-update.html">update</a> '
           'an alias.</p>')
ROTATION = ('<p>You can perform on-demand key rotation a \n maximum of 25 times per KMS key. If you try to perform '
            'more on-demand rotations, the \n <a href="https://x/API_RotateKeyOnDemand.html">RotateKeyOnDemand</a> '
            'operation\n fails.</p><p>This quota is not adjustable.</p>')
GRANTS = ('<p>Each customer managed key can have up to 50,000 grants. One effect of this quota is that you cannot '
          'perform more than 50,000 grant-authorized operations that use the same KMS key at the same time.</p>')


def row(anchor: str, name: str, value: str, applies: str, adjustable: str) -> str:
    return (f'<tr>\n<td tabindex="-1"><a href="#{anchor}">{name}</a></td>\n<td tabindex="-1">{value}</td>\n'
            f'<td tabindex="-1">{applies}</td>\n<td tabindex="-1">{adjustable}</td>\n</tr>')


ROWS = (row("aliases-per-key", "Aliases per KMS key", "50", "Customer created aliases", "Yes")
        + row("grants-per-key", "Grants per KMS key", "50,000", "Customer managed keys", "Yes")
        + row("on-demand-rotation", "On-demand rotation", "25", "Customer managed keys", "No"))


def page(rows: str = ROWS, aliases: str = ALIASES, rotation: str = ROTATION) -> str:
    return ('<html><h1 class="topictitle" id="resource-limits">Resource quotas</h1><table><tr><th>Region</th></tr>'
            '<tr><td>x</td></tr></table><table id="d0e1"><thead>\n<tr>\n<th>Quota name</th>\n<th>Default value</th>\n'
            '<th>Applies to</th>\n<th>Adjustable</th>\n</tr>\n</thead>' + rows + '</table>'
            '<h2 id="aliases-per-key">Aliases per KMS key: 50</h2>' + aliases
            + '<h2 id="grants-per-key">Grants per KMS key: 50,000</h2>' + GRANTS
            + '<h2 id="on-demand-rotation">On-demand rotation: 25</h2>' + rotation
            + '<div class="prev-next"><p>Request quotas.</p></div></html>')


def test_each_quota_is_copied_with_the_operations_its_section_says_meet_it():
    assert f.quotas(page()) == [
        {"name": "Aliases per KMS key", "value": 50, "appliesTo": "Customer created aliases", "adjustable": True,
         "operations": ["CreateAlias", "UpdateAlias"],
         "sentences": ["You might encounter this quota when you create or update an alias."]},
        # A section naming no operation gives none, its operations of another sense aside.
        {"name": "Grants per KMS key", "value": 50000, "appliesTo": "Customer managed keys", "adjustable": True,
         "operations": [], "sentences": []},
        {"name": "On-demand rotation", "value": 25, "appliesTo": "Customer managed keys", "adjustable": False,
         "operations": ["RotateKeyOnDemand"],
         "sentences": ["If you try to perform more on-demand rotations, the RotateKeyOnDemand operation fails."]}]


def test_a_section_naming_its_operations_in_other_words_is_refused():
    with pytest.raises(ValueError, match="says of Aliases per KMS key which operations meet it in words"):
        f.quotas(page(aliases=ALIASES.replace("when you <a", "whenever you <a")))
    with pytest.raises(ValueError, match="says of On-demand rotation which operations meet it in words"):
        f.quotas(page(rotation=ROTATION.replace("the \n <a", "then <a")))
    with pytest.raises(ValueError, match="says of no quota which operations meet it"):
        f.quotas(page(aliases="<p>Aliases.</p>", rotation="<p>Rotations.</p>"))


def test_a_table_whose_layout_changed_is_refused():
    with pytest.raises(ValueError, match="has no table of quotas"):
        f.quotas(page().replace("<th>Applies to</th>", "<th>Scope</th>"))
    with pytest.raises(ValueError, match="gives a row of its table of quotas"):
        f.quotas(page(ROWS.replace('<a href="#grants-per-key">Grants per KMS key</a>', "Grants per KMS key")))
    with pytest.raises(ValueError, match="gives a row of its table of quotas"):
        f.quotas(page(ROWS.replace("<td tabindex=\"-1\">No</td>", "<td tabindex=\"-1\">Sometimes</td>")))
    with pytest.raises(ValueError, match="gives a row of its table of quotas"):
        f.quotas(page(ROWS.replace(">25<", ">twenty-five<")))
    with pytest.raises(ValueError, match="has no section 'grants-per-key'"):
        f.quotas(page().replace('<h2 id="grants-per-key">', '<h2 id="grants">'))


def test_drift_is_detected_and_dates_do_not_change_facts():
    original = f.build(page())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, page())
    assert f.stale(original, page(ROWS.replace(">50<", ">100<")))
    assert f.stale(original, page(aliases=ALIASES.replace("create</a> or", "create</a> or delete</a> or")))
