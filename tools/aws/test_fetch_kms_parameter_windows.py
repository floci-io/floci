"""The values KMS takes in a request parameter are copied from its API reference, with drift rejected."""
import pytest

import fetch_kms_parameter_windows as f

WINDOW = "If you include a value, it must be between 7 and 30, inclusive."
DEFAULT = "If you do not include a value, it defaults to 30."


def page(window=WINDOW, default=DEFAULT, parameter="PendingWindowInDays"):
    return ('<h2 id="API_ScheduleKeyDeletion_RequestParameters">Request Parameters</h2>'
            '<dt id="KMS-ScheduleKeyDeletion-request-KeyId"><span class="term"><b><a>KeyId</a></b></span></dt>'
            '<dd><p>The unique identifier of the KMS key to delete.</p></dd>'
            f'<dt id="KMS-ScheduleKeyDeletion-request-{parameter}"><span class="term">\n<b>\n'
            f'<a href="#API_ScheduleKeyDeletion_RequestSyntax">{parameter}</a>\n</b>\n</span></dt>'
            f'<dd><p>The waiting period, specified in number of days.</p><p>This value is optional. {window}\n'
            f'{default} You can use the condition key to further constrain the values.</p></dd>'
            '<h2 id="API_ScheduleKeyDeletion_ResponseElements">Response Elements</h2>')


def test_copies_the_parameter_its_window_and_its_default_with_their_sentences():
    assert f.windows("ScheduleKeyDeletion", page()) == [{
        "operation": "ScheduleKeyDeletion", "parameter": "PendingWindowInDays", "min": 7, "max": 30, "default": 30,
        "sentences": [WINDOW, DEFAULT]}]


def test_a_window_without_a_default_is_refused():
    with pytest.raises(ValueError, match="gives PendingWindowInDays the values it must be between but no default"):
        f.windows("ScheduleKeyDeletion", page(default="It defaults to the longest period."))


def test_a_page_giving_no_window_is_refused():
    for source in ("", page(window="It is a number of days.")):
        with pytest.raises(ValueError, match="gives no parameter the values it must be between"):
            f.windows("ScheduleKeyDeletion", source)


def test_window_drift_is_detected_and_dates_do_not_change_facts():
    original = f.build({"ScheduleKeyDeletion": page()})
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, {"ScheduleKeyDeletion": page()})
    assert f.stale(original, {"ScheduleKeyDeletion": page(window=WINDOW.replace("30", "45"))})
