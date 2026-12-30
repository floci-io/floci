"""What an Amazon MQ configuration can hold is copied from the developer guide, with drift and changed wording
rejected."""
from datetime import date

import pytest

import fetch_amazonmq_configurations as f

TODAY = date(2026, 12, 28)
PAGES = {
    "activemq-version-management": "| Apache ActiveMQ version | End of support on Amazon MQ | \n| --- | --- | \n"
                                   "| ActiveMQ 5.18 | March 15, 2027 | \n| ActiveMQ 5.19 (recommended) |   | \n"
                                   "| ActiveMQ 5.17 | June 16, 2025 | \n",
    "rabbitmq-version-management": "  Amazon MQ supports RabbitMQ 3.13 in the RabbitMQ 3 release series on mq.t3.\n"
                                   "  Amazon MQ supports RabbitMQ 4.3 and 4.2 in the RabbitMQ 4 release series.\n",
    "permitted-elements": "| Element | \n| --- | \n| broker [(attributes](a.md) \\| [child](b.md) | \n| fileCursor | \n"
                          "| policyEntry [(attributes)](a.md) | \n",
    "permitted-attributes": "- **`broker`**\n  - persistent\n  - advisorySupport (Apache ActiveMQ 5.19 and above)\n\n"
                            "- **`policyEntry`**\n  - topic\n\n- **`useExtension`**\n\n- **fileCursor**\n",
    "permitted-collections": "- **`broker`**\n  - **Child Collection Element:** plugins / **Child Element:** "
                             "[`kahaDB`](child.md)\n  - **Child Element:**\n    - queue\n",
    "child-element-details": "## systemUsage\n<a name=\"systemUsage\"></a>\n\n### Child Element\n<a name=\"c\"></a>\n\n"
                             "#### memoryUsage\n\n## Example Configuration\n",
    "network-of-brokers": "See [this](<a>).\n```xml\n<transportConnectors>\n  <transportConnector name=\"openwire\"/>\n"
                          "</transportConnectors>\n```\n",
    "configure-resource-limits": "Only the following keys are supported inside a section. Any other is an error.\n"
                                 "+ `vhost_max`\n+ `runtime_parameters.limits.shovel`\n\n",
}


def with_page(name, text):
    return {**PAGES, name: text}


def test_the_versions_whose_support_has_not_ended_are_offered_newest_first():
    assert f.engine_versions(PAGES, TODAY) == {"ACTIVEMQ": ["5.19", "5.18"], "RABBITMQ": ["4.3", "4.2", "3.13"]}
    assert f.engine_versions(PAGES, date(2027, 3, 15))["ACTIVEMQ"] == ["5.19"]


def test_every_element_is_copied_with_the_attributes_the_guide_lists():
    assert f.elements(PAGES) == {
        "broker": ["advisorySupport", "persistent"], "fileCursor": None, "kahaDB": None, "memoryUsage": None,
        "plugins": None, "policyEntry": ["topic", "useExtension"], "queue": None, "systemUsage": None,
        "transportConnector": None, "transportConnectors": None}


def test_the_keys_of_a_section_are_copied():
    assert f.section_keys(PAGES) == ["runtime_parameters.limits.shovel", "vhost_max"]


@pytest.mark.parametrize("name", list(PAGES))
def test_a_page_whose_wording_changed_is_refused(name):
    with pytest.raises(ValueError, match=f"{name}.md gives no"):
        f.build(with_page(name, "Moved."), TODAY)


def test_drift_is_detected_and_dates_do_not_change_facts():
    vendored = f.build(PAGES, date(2026, 12, 1))
    assert not f.stale(vendored, f.build(PAGES, TODAY))
    changed = with_page("permitted-elements", PAGES["permitted-elements"] + "| vmCursor | \n")
    assert f.stale(vendored, f.build(changed, TODAY))
