#!/usr/bin/env python3
"""Vendor what the Amazon Cognito developer guide says an SES identity's sending authorization policy must let Cognito
do into tools/aws/sources/cognito-ses-senders.json, a source of the IAM authorized actions table.

A user pool sending email with Cognito's own account from a custom FROM address of an SES verified identity needs that
identity's policy to let Cognito send for it, the guide's page on email settings says:

    Complete this step only if you configure your user pool to Send email with Cognito or set EmailSendingAccount to
    COGNITO_DEFAULT. ... If you use a custom address, Amazon Cognito needs additional permissions to email users from
    that address. These permissions are granted by a sending authorization policy for the address or domain in Amazon
    SES.

It gives the statement for each kind of user pool Region, naming the service principal Cognito sends as:

    If your User pool Region matches at least one value in Amazon SES Region, configure your sending authorization
    policy with the global service principal in the following example.
    {... "Principal": {"Service": ["email.cognito-idp.amazonaws.com"]}, "Action": ["SES:SendEmail",
      "SES:SendRawEmail"], "Resource": "arn:aws:ses:us-east-1:111122223333:identity/support@example.com", ...}

    If your Region is marked as Alternate Region, configure your sending authorization policies with the Regional
    service principal as in the following example. Replace the example Region identifier me-central-1 with the
    required Region ID as needed.
    {... "Principal": {"Service": ["cognito-idp.me-central-1.amazonaws.com"]}, ...}

and, in a Region marked Alternate Region, what a user pool sending with its own SES configuration needs:

    With the Amazon SES email configuration of DEVELOPER in these Regions, you must use a verified identity in the
    first listed Region and configure it to trust the Amazon Cognito service principal in the user pool Region. For
    example, in a user pool in Middle East (UAE), configure a verified identity in Europe (Frankfurt) to trust
    cognito-idp.me-central-1.amazonaws.com.

and the Regions table those sentences refer to, with the footnote its second alternate Regions are marked with:

    User pool Region        Region option          Amazon SES supported Regions
    US East (N. Virginia)   Backwards compatible   US East (N. Virginia), US West (Oregon), Europe (Ireland)
    Middle East (UAE)       Alternate Region       Europe (Frankfurt), Europe (London)1
    ...
    1 Used in user pools with the default email configuration. Amazon Cognito distributes email messages among
    verified identities with the same email address in each Region. To use a custom FROM address, configure
    EmailConfiguration with a SourceArn parameter in the format arn:${Partition}:ses:*:${Account}:identity/${IdentityName}.

    https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-email.html

This script copies the sentence saying when the policy is needed, with the member and value it names; each sentence
naming a service principal, with the columns or Region option it reads and its statement's principals, actions,
resource and conditions; the sentence on the other value of that member, with the Region its example names for the
user pool and for the identity and the principal it trusts; each row of the Regions table, its Regions as the page
names them, with those its footnote marks; and that footnote's sentences, with the member and the ARN format it
names. A page that words any of them otherwise, or whose table has other columns, is refused, so a reworded page
fails rather than giving a principal. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_cognito_ses_senders.py           # rewrite the vendored file
    python3 tools/aws/fetch_cognito_ses_senders.py --verify  # online: the file still says what the page does
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

PAGE = "https://docs.aws.amazon.com/cognito/latest/developerguide/user-pool-email.html"
TABLE_ID = "ses-regions-table"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/cognito-ses-senders.json"

# The table's columns, as the page heads them.
COLUMNS = ["User pool Region", "Region option", "Amazon SES supported Regions"]
# The sentence naming the member and value a user pool sets to send from a custom FROM address as Cognito.
WHEN_RE = re.compile(r"^Complete this step only if you configure your user pool to Send email with Cognito or set "
                     r"(?P<member>[A-Z][A-Za-z]+) to (?P<value>[A-Z][A-Z_]+)\.$")
# The sentence naming the global service principal, with the columns it compares.
GLOBAL_RE = re.compile(r"^If your (?P<pool>[A-Z][A-Za-z ]+) matches at least one value in (?P<ses>[A-Z][A-Za-z ]+), "
                       r"configure your sending authorization policy with the global service principal in the "
                       r"following example\.$")
# The sentence naming the Regional service principal, with the Region option it is for.
REGIONAL_RE = re.compile(r"^If your Region is marked as (?P<option>[A-Z][A-Za-z ]+), configure your sending "
                         r"authorization policies with the Regional service principal as in the following example\.$")
# The sentence naming the Region its example statement is written for.
EXAMPLE_RE = re.compile(r"^Replace the example Region identifier (?P<example>[a-z]{2}(?:-[a-z]+)+-\d+) with the "
                        r"required Region ID as needed\.$")
# The sentence naming the other value of that member, in the Regions the paragraph is about, and the identity's Region.
OTHER_RE = re.compile(r"^With the Amazon SES email configuration of (?P<value>[A-Z][A-Z_]+) in these Regions, you must use "
                      r"a verified identity in the first listed Region and configure it to trust the Amazon Cognito "
                      r"service principal in the user pool Region\.$")
# Its example: a user pool's Region, the Region of the identity it uses and the principal that identity trusts.
OTHER_EXAMPLE_RE = re.compile(r"^For example, in a user pool in (?P<pool>[A-Z][^,]+), configure a verified identity in "
                              r"(?P<ses>[A-Z].+?) to trust (?P<principal>[a-z0-9.-]+)\.amazonaws\.com\.$")
PRINCIPAL_RE = re.compile(r"^(?P<service>[a-z0-9-]+(?:\.[a-z0-9-]+)*)\.amazonaws\.com$")
PARAGRAPH_RE = re.compile(r"<p\b[^>]*>(?P<body>.*?)</p>", re.S)
PRE_RE = re.compile(r"<pre\b[^>]*>(?P<pre>.*?)</pre>", re.S)
FOOTNOTE_RE = re.compile(r"<sup\b.*?</sup>", re.S)
FOOTNOTE_TARGET_RE = re.compile(r'<sup\b[^>]*>\s*<a\b[^>]*href="#(?P<target>[^"]+)"', re.S)
# The footnote's sentences: who its Regions are used by, and the SourceArn a custom FROM address is then given in.
FOOTNOTE_USED_RE = re.compile(r"^Used in user pools with the default email configuration\.$")
FOOTNOTE_FORMAT_RE = re.compile(r"^To use a custom FROM address, configure (?P<configuration>[A-Z][A-Za-z]+) with a "
                                r"(?P<member>[A-Z][A-Za-z]+) parameter in the format (?P<format>arn:\S+?)\.$")


def _text(fragment: str) -> str:
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", fragment))).strip()


def _sentences(paragraph: str) -> list[str]:
    return [sentence for sentence in re.split(r"(?<=\.)\s+", paragraph) if sentence]


def _one(pattern: re.Pattern, page: str, what: str) -> tuple[re.Match, int]:
    """The one sentence of the page's paragraphs `pattern` matches, and where its paragraph ends in the page."""
    found = [(match, paragraph.end()) for paragraph in PARAGRAPH_RE.finditer(page)
             for match in map(pattern.match, _sentences(_text(paragraph.group("body")))) if match is not None]
    if len(found) != 1:
        raise ValueError(f"{PAGE} no longer says in one sentence {what}: its wording changed")
    return found[0]


def _strings(value) -> list[str]:
    return [value] if isinstance(value, str) else [each for each in value or [] if isinstance(each, str)]


def _condition(statement: dict, key: str) -> list[str]:
    """What a statement's conditions give `key`, under any operator, its key in any case."""
    return [value for operator in (statement.get("Condition") or {}).values() if isinstance(operator, dict)
            for name, values in operator.items() if name.lower() == key.lower() for value in _strings(values)]


def statement(page: str, after: int, what: str) -> dict:
    """The one allowing statement of the first policy the page gives after `after`: the services its principal names,
    without `.amazonaws.com`, its actions and resources, and what its conditions give `aws:SourceArn` and
    `aws:SourceAccount`."""
    pre = PRE_RE.search(page, after)
    if pre is None:
        raise ValueError(f"{PAGE} gives no policy after the sentence naming {what}: its layout changed")
    try:
        document = json.loads(_text(pre.group("pre")))
    except ValueError as e:
        raise ValueError(f"{PAGE} gives a policy after the sentence naming {what} that is no JSON ({e})") from e
    statements = document.get("Statement") if isinstance(document, dict) else None
    statements = [statements] if isinstance(statements, dict) else statements or []
    allowing = [each for each in statements if isinstance(each, dict) and each.get("Effect") == "Allow"]
    if len(allowing) != 1:
        raise ValueError(f"{PAGE} gives {len(allowing)} allowing statements after the sentence naming {what}, not one")
    principal = allowing[0].get("Principal")
    named = _strings(principal.get("Service")) if isinstance(principal, dict) else []
    services = [match.group("service") for match in map(PRINCIPAL_RE.match, named) if match]
    if not services or len(services) != len(named):
        raise ValueError(f"{PAGE} gives a statement after the sentence naming {what} whose principal {named} is not "
                         f"each a service")
    return {"principals": services, "actions": _strings(allowing[0].get("Action")),
            "resources": _strings(allowing[0].get("Resource")),
            "sourceArns": _condition(allowing[0], "aws:SourceArn"),
            "sourceAccounts": _condition(allowing[0], "aws:SourceAccount")}


def regions(page: str) -> list[dict]:
    """Each row of the Regions table: the user pool Region, its Region option and the Amazon SES Regions it may send
    with, as the page names them, a footnote mark dropped."""
    start = page.find(f'id="{TABLE_ID}"')
    table = re.search(r"<table\b.*?</table>", page[start:], re.S) if start >= 0 else None
    if table is None:
        raise ValueError(f"{PAGE} has no table {TABLE_ID}: its layout changed")
    header = [_text(cell) for cell in re.findall(r"<th\b[^>]*>(.*?)</th>", table.group(0), re.S)]
    if header != COLUMNS:
        raise ValueError(f"{PAGE} heads its Regions table {header}, not {COLUMNS}")
    rows = []
    for row in re.findall(r"<tr\b[^>]*>(.*?)</tr>", table.group(0), re.S):
        raw = re.findall(r"<td\b[^>]*>(.*?)</td>", row, re.S)
        cells = [_text(FOOTNOTE_RE.sub("", cell)) for cell in raw]
        if not cells:
            continue
        if len(cells) != len(COLUMNS) or not all(cells):
            raise ValueError(f"{PAGE}'s Regions table has a row {cells} that is not a Region, its option and its "
                             f"SES Regions")
        # Each SES Region as the page names it, and those a footnote mark follows.
        named = [_text(each) for each in FOOTNOTE_RE.sub("\x00", raw[2]).split(",")]
        rows.append({"region": cells[0], "option": cells[1], "ses": [each.rstrip("\x00") for each in named],
                     "marked": [each.rstrip("\x00") for each in named if each.endswith("\x00")]})
    if not rows or len({row["region"] for row in rows}) != len(rows):
        raise ValueError(f"{PAGE}'s Regions table gives no Region, or one twice: its layout changed")
    return rows


def footnote(page: str) -> dict:
    """The footnote the Regions table marks Regions with: the sentence saying who those Regions are used by, and the
    one naming the member and ARN format a custom FROM address is then given in."""
    start = page.find(f'id="{TABLE_ID}"')
    table = re.search(r"<table\b.*?</table>", page[start:], re.S) if start >= 0 else None
    targets = {match.group("target") for match in FOOTNOTE_TARGET_RE.finditer(table.group(0))} if table else set()
    if len(targets) != 1:
        raise ValueError(f"{PAGE}'s Regions table marks its Regions with {len(targets)} footnotes, not one")
    target = targets.pop()
    paragraph = next((match.group("body") for match in PARAGRAPH_RE.finditer(page)
                      if f'id="{target}"' in match.group("body")), None)
    sentences = _sentences(_text(FOOTNOTE_RE.sub("", paragraph))) if paragraph is not None else []
    used = [each for each in sentences if FOOTNOTE_USED_RE.match(each)]
    shaped = [match for match in map(FOOTNOTE_FORMAT_RE.match, sentences) if match]
    if len(used) != 1 or len(shaped) != 1:
        raise ValueError(f"{PAGE}'s footnote {target} no longer says in one sentence who its Regions are used by and "
                         f"in another the format of a custom FROM address: its wording changed")
    return {"sentence": used[0], "configuration": shaped[0].group("configuration"),
            "member": shaped[0].group("member"), "format": shaped[0].group("format"),
            "formatSentence": shaped[0].group(0)}


def build(page: str) -> dict:
    when, _ = _one(WHEN_RE, page, "when a user pool needs a sending authorization policy")
    global_, global_end = _one(GLOBAL_RE, page, "the global service principal")
    regional, regional_end = _one(REGIONAL_RE, page, "the Regional service principal")
    example, _ = _one(EXAMPLE_RE, page, "the Region its Regional example is written for")
    other, _ = _one(OTHER_RE, page, "what a user pool sending with its own SES configuration needs")
    other_example, _ = _one(OTHER_EXAMPLE_RE, page, "the example of a user pool sending with its own SES configuration")
    return {
        "_source": {
            "page": PAGE,
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Amazon Cognito developer guide's sentences on the sending authorization policy a user pool "
                    "sending from a custom FROM address as Cognito needs, the statement each gives for the global and "
                    "the Regional service principal, what one sending with its own SES configuration in an "
                    "alternate Region needs, and its Regions table, copied as they stand.",
        },
        "when": {"member": when.group("member"), "value": when.group("value"), "sentence": when.group(0)},
        "global": {"pool": global_.group("pool"), "ses": global_.group("ses"), "sentence": global_.group(0),
                   "statement": statement(page, global_end, "the global service principal")},
        "regional": {"option": regional.group("option"), "example": example.group("example"),
                     "sentence": regional.group(0), "exampleSentence": example.group(0),
                     "statement": statement(page, regional_end, "the Regional service principal")},
        "other": {"value": other.group("value"), "sentence": other.group(0),
                  "example": {"pool": other_example.group("pool"), "ses": other_example.group("ses"),
                              "principal": other_example.group("principal"), "sentence": other_example.group(0)}},
        "regions": regions(page),
        "footnote": footnote(page),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page = fetch(PAGE)
    except OSError as e:
        print(f"error: could not read the Amazon Cognito developer guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what {PAGE} does: run "
                  f"tools/aws/fetch_cognito_ses_senders.py and then make iam-authorized-actions-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the Amazon Cognito developer guide")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['regions'])} Region(s))")
    return 0


if __name__ == "__main__":
    sys.exit(main())
