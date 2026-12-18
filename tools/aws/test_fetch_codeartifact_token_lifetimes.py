"""How long a CodeArtifact token lasts by default, and the lifetimes it can be given, are copied from the user guide,
with drift rejected."""
import pytest

import fetch_codeartifact_token_lifetimes as f

DEFAULT = "CodeArtifact authorization tokens are valid for a default period of 12 hours."
LIFETIMES = "Tokens can be configured with a lifetime between 15 minutes and 12 hours."


def page(default=DEFAULT, lifetimes=LIFETIMES):
    return ('<p>You can call <code class="code">get-authorization-token</code> directly.</p>'
            f'<p>{default} {lifetimes} When the lifetime expires, \n        you must fetch another token.</p>')


def test_copies_the_default_period_and_the_lifetimes_with_their_sentences():
    assert f.lifetimes(page()) == {"default": "12 hours", "shortest": "15 minutes", "longest": "12 hours",
                                   "sentences": [DEFAULT, LIFETIMES]}


def test_a_page_without_either_sentence_is_refused():
    with pytest.raises(ValueError, match="0 sentences on the period a token lasts by default"):
        f.lifetimes(page(default="Tokens last a while."))
    with pytest.raises(ValueError, match="0 sentences on the lifetimes a token can be given"):
        f.lifetimes(page(lifetimes="Tokens can be configured."))


def test_a_page_saying_it_twice_is_refused():
    with pytest.raises(ValueError, match="2 sentences on the period a token lasts by default"):
        f.lifetimes(page(default=DEFAULT + " " + DEFAULT.replace("12", "8")))


def test_drift_is_detected_and_dates_do_not_change_facts():
    original = f.build(page())
    original["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(original, page())
    assert f.stale(original, page(default=DEFAULT.replace("12", "8")))
