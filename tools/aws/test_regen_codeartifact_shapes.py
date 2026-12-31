"""The values CodeArtifact takes in a request member, and the one it reads when none is given, are read from botocore's
documentation of the member and from the user guide's lifetimes the fetcher vendors."""
from __future__ import annotations

from copy import deepcopy

import pytest

import regen_codeartifact_shapes as c

DOCUMENTED = ("<p>The time, in seconds, that the generated authorization token is valid. Valid values are "
              "<code>0</code> and any number between <code>900</code> (15 minutes) and <code>43200</code> "
              "(12 hours). A value of <code>0</code> will set the expiration.</p>")
MODEL = {
    "operations": {
        "GetAuthorizationToken": {"input": {"shape": "GetAuthorizationTokenRequest"}},
        "ListDomains": {"input": {"shape": "ListDomainsRequest"}},
        "ListTagsForResource": {},
    },
    "shapes": {
        "GetAuthorizationTokenRequest": {"type": "structure", "members": {
            "domain": {"shape": "DomainName", "documentation": "<p>The name of the domain.</p>"},
            "durationSeconds": {"shape": "AuthorizationTokenDurationSeconds", "documentation": DOCUMENTED}}},
        "ListDomainsRequest": {"type": "structure", "members": {
            "maxResults": {"shape": "ListDomainsMaxResults", "documentation": "<p>The maximum per page.</p>"}}},
        "AuthorizationTokenDurationSeconds": {"type": "long", "min": 0, "max": 43200},
        "DomainName": {"type": "string"},
        "ListDomainsMaxResults": {"type": "integer", "min": 1, "max": 1000},
    },
}
LIFETIMES = {"default": "12 hours", "shortest": "15 minutes", "longest": "12 hours"}


def read(model: dict = MODEL, lifetimes: dict = LIFETIMES, kept: tuple[str, ...] = c.OPERATIONS) -> dict:
    document = {"operations": {name: model["operations"][name]["input"]["shape"] for name in kept}}
    c.parameter_windows(model, document, lifetimes)
    return document["parameterWindows"]


def documented(text: str) -> dict:
    model = deepcopy(MODEL)
    model["shapes"]["GetAuthorizationTokenRequest"]["members"]["durationSeconds"]["documentation"] = text
    return model


def test_a_documented_member_takes_its_number_alone_its_window_and_the_guides_default():
    assert read() == {"GetAuthorizationToken": {"durationSeconds": {"alone": [0], "min": 900, "max": 43200,
                                                                    "default": 43200}}}


def test_the_default_is_the_number_the_documentation_pairs_with_the_guides_period():
    assert read(lifetimes={**LIFETIMES, "default": "15 minutes"})["GetAuthorizationToken"]["durationSeconds"][
        "default"] == 900
    with pytest.raises(ValueError, match="pairs no number with the user guide's default of 8 hours"):
        read(lifetimes={**LIFETIMES, "default": "8 hours"})


def test_the_guides_lifetimes_must_be_the_periods_the_documentation_gives():
    with pytest.raises(ValueError, match="takes 15 minutes to 12 hours, the user guide 15 minutes to 8 hours"):
        read(lifetimes={**LIFETIMES, "longest": "8 hours"})


def test_values_outside_the_members_range_are_refused():
    with pytest.raises(ValueError, match="takes 0 and 900 to 86400, outside its range"):
        read(documented(DOCUMENTED.replace("<code>43200</code>", "<code>86400</code>")))


def test_a_documented_member_of_an_operation_not_kept_is_refused():
    with pytest.raises(ValueError, match="GetAuthorizationToken is not one of the operations kept"):
        read(kept=("ListDomains",))


def test_a_model_documenting_no_members_values_is_refused():
    with pytest.raises(ValueError, match="documents no member's values: its wording changed"):
        read(documented("<p>The time, in seconds, that the token is valid.</p>"))


def test_the_vendored_file_holds_what_the_generator_reads_from_the_vendored_guide():
    assert c.fetch_codeartifact_token_lifetimes.OUTPUT.exists()
    assert c.main(["--check"]) == 0
