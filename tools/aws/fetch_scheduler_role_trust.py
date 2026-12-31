#!/usr/bin/env python3
"""Vendor what the trust policy of a schedule's execution role is read with when EventBridge Scheduler assumes it into
src/main/resources/aws/scheduler-role-trust.json, which SchedulerExecutionRole reads, from the Scheduler User Guide's
page on the confused deputy problem:

    The value of aws:SourceArn must be your EventBridge Scheduler schedule group ARN to which you want to scope this
    condition. Do not scope the aws:SourceArn statement to a specific schedule or a schedule name prefix.

    {"Principal": {"Service": "scheduler.amazonaws.com"}, "Action": "sts:AssumeRole", "Condition": {"StringEquals":
      {"aws:SourceAccount": "123456789012",
       "aws:SourceArn": "arn:aws:scheduler:us-west-2:123456789012:schedule-group/your-schedule-group"}}}

    https://docs.aws.amazon.com/scheduler/latest/UserGuide/cross-service-confused-deputy-prevention.html

The principal and the action are copied, and the conditions with each value the page marks as replaceable written
${value}. The policy copied is the one naming a whole schedule group: the page prints another with wildcards for every
group of the account, which has to have the same principal, action and condition keys. A page that no longer gives this
is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_scheduler_role_trust.py           # rewrite the vendored file from the guide
    python3 tools/aws/fetch_scheduler_role_trust.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, text
from fetch_redshift_role_trust import conditions, marked, statements

PAGE = "https://docs.aws.amazon.com/scheduler/latest/UserGuide/cross-service-confused-deputy-prevention.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/scheduler-role-trust.json"
FIELDS = ("principal", "action", "conditions")

GROUP_RE = re.compile(r"The value of aws:SourceArn must be your EventBridge Scheduler schedule group ARN")
SOURCE_ARN = "aws:SourceArn"


def trust(statement: dict) -> dict:
    """The principal, the action and the conditions, by key, of a statement of a trust policy the page prints."""
    return {
        "principal": statement["Principal"]["Service"],
        "action": statement["Action"],
        "conditions": dict(sorted(conditions(statement).items())),
    }


def build(fetch) -> dict:
    page = fetch(PAGE)
    if GROUP_RE.search(text(page)) is None:
        raise ValueError(f"{PAGE} no longer says the value of {SOURCE_ARN} is a schedule group's ARN")
    policies = [trust(statement) for statement in statements(marked(page))]
    exact = [policy for policy in policies if "*" not in policy["conditions"].get(SOURCE_ARN, "*")]
    said = {(policy["principal"], policy["action"], *sorted(policy["conditions"])) for policy in policies}
    if len(exact) != 1 or len(said) != 1:
        raise ValueError(f"{PAGE} prints {len(exact)} trust policies naming one schedule group, and {len(said)} "
                         f"different sets of a principal, an action and condition keys, not one of each")
    if not re.search(r"/\$\{[^}]+\}$", exact[0]["conditions"][SOURCE_ARN]):
        raise ValueError(f"{PAGE} gives {exact[0]['conditions'][SOURCE_ARN]}, which does not end in a group's name")
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the trust policy of a schedule's execution role is read with when EventBridge Scheduler "
                    "assumes it, from the policy its User Guide prints: the principal, the action, and the value of "
                    "each condition key, ${...} where the page marks it as replaceable.",
        },
        **exact[0],
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (PAGE,), FIELDS, fetch, build,
                                "the EventBridge Scheduler User Guide", None,
                                lambda built: ", ".join(built["conditions"]))


if __name__ == "__main__":
    sys.exit(main())
